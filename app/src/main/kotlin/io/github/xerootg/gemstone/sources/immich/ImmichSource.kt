package io.github.xerootg.gemstone.sources.immich

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Stream
import io.github.xerootg.gemstone.media.Track
import io.github.xerootg.gemstone.media.Video
import io.github.xerootg.gemstone.sources.ServerCalls
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.ServerSource
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.Response
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale

/**
 * Pictures shown as one tile: an album, or one month of the library. [count] is how many
 * pictures and videos it holds as the server counts them; [cover] is the artwork of the picture
 * that stands for it, or null where the folder has to be read to know (a month) or has none.
 */
data class PictureFolder(val key: String, val name: String, val count: Int, val cover: String?) {
    /** The album this folder is, or null for a month. */
    val albumId: String? get() = key.removePrefix(ALBUM).takeIf { key.startsWith(ALBUM) }

    /** The month this folder is, as the server names it, or null for an album. */
    val month: String? get() = key.removePrefix(MONTH).takeIf { key.startsWith(MONTH) }

    companion object {
        const val ALBUM = "album:"
        const val MONTH = "month:"
    }
}

/**
 * One picture or video. [ratio] is its width over its height (1 when the server does not say);
 * [artwork] a late address its thumbnails and previews load through, which carries no key.
 */
data class Picture(val id: String, val video: Boolean, val ratio: Float, val durationMs: Long, val artwork: String)

/**
 * The owner's pictures on one Immich server. It is a source of the library like the media servers,
 * but lists no music or video there ([shelves] is empty): it joins so that its thumbnails load
 * through the artwork loader and its videos play through the player by late address, the key
 * never reaching a queued item, the media session or the artwork cache's keys. Its own calls list
 * the albums, the months of the timeline, and each month's pictures, for the whole library or one
 * album; answers are kept for a few minutes and trouble is reported as for the other servers
 * ([ServerCalls]).
 */
class ImmichSource internal constructor(
    override val name: String,
    private val client: ImmichClient?,
    clock: () -> Long = System::currentTimeMillis,
) : ServerSource {
    private val calls = ServerCalls(client != null, SourceAccess(audio = false, video = false), clock, keeps = client?.kept != null)

    override val shelves: Set<Shelf> = emptySet()
    override val access = calls.access
    override val revision = calls.revision

    override suspend fun artists(): List<Artist> = emptyList()
    override suspend fun albums(within: MediaId, limit: Int): List<Album> = emptyList()
    override suspend fun albumPage(from: Int, count: Int): List<Album> = emptyList()
    override suspend fun tracks(within: MediaId): List<Track> = emptyList()
    override suspend fun trackPage(from: Int, count: Int): List<Track> = emptyList()
    override suspend fun genres(): List<Genre> = emptyList()

    override fun refresh() = calls.refresh()

    override fun retry() = calls.retry()

    override fun close() = calls.close()

    /** The owner's albums, by name. Like every call here it fails only as a [ServerException]. */
    suspend fun albums(): List<PictureFolder> = calls.call("albums") {
        signedIn().get("albums", emptyList(), ListSerializer(ImmichAlbum.serializer()))
            .map { PictureFolder(PictureFolder.ALBUM + it.id, it.albumName.trim(), it.assetCount, it.albumThumbnailAssetId?.let(::artworkOf)) }
            .sortedBy { it.name.lowercase() }
    }

    /** The months of the library's timeline that hold anything, newest first, each a folder. */
    suspend fun months(): List<PictureFolder> = buckets(null).map { PictureFolder(PictureFolder.MONTH + it.timeBucket, monthName(it.timeBucket), it.count, null) }

    /**
     * The months [folder] spans, newest first, as the server names them: an album's months, or a
     * month's own one. Its pictures are read month by month with [pictures].
     */
    suspend fun monthsOf(folder: PictureFolder): List<String> =
        folder.month?.let { listOf(it) } ?: buckets(folder.albumId).map { it.timeBucket }

    /** The pictures of [month] in [folder], newest first. */
    suspend fun pictures(folder: PictureFolder, month: String): List<Picture> {
        val album = folder.albumId
        return calls.call("bucket|${album.orEmpty()}|$month") {
            val params = timelineParams(album) + ("timeBucket" to month)
            val answer = signedIn().get("timeline/bucket", params, ImmichBucketAssets.serializer())
            answer.id.mapIndexedNotNull { i, id ->
                if (!isAssetId(id)) return@mapIndexedNotNull null
                val video = answer.isImage.getOrNull(i) == false
                val ratio = answer.ratio.getOrNull(i)?.toFloat()?.takeIf { it.isFinite() && it > 0f } ?: 1f
                Picture(id, video, ratio, if (video) durationMs(answer.duration.getOrNull(i)) else 0, artworkOf(id))
            }
        }
    }

    /** The artwork of the picture that stands for [folder]: its cover, or for a month its newest picture. */
    suspend fun coverOf(folder: PictureFolder): String? =
        folder.cover ?: folder.month?.let { pictures(folder, it).firstOrNull()?.artwork }

    /** [picture], a video, as the player takes it, named [title]; it plays by late address. */
    fun video(picture: Picture, title: String): Video {
        val id = MediaId(name, MediaId.Kind.Video, picture.id)
        return Video(id, title, picture.durationMs, picture.artwork, LateAddress.media(id))
    }

    override suspend fun stream(id: MediaId): Stream? {
        val client = client ?: return null
        if (id.source != name || id.kind != MediaId.Kind.Video || !isAssetId(id.key)) return null
        return Stream(client.url("assets/${id.key}/video/playback").toString(), client.headers())
    }

    /**
     * A thumbnail for a list at up to [THUMBNAIL_PX], the screen-sized preview for anything
     * larger: the grid's tiles and the viewer both load previews, never the original.
     */
    override suspend fun cover(artwork: String, sizePx: Int): Stream? {
        val client = client ?: return null
        val id = assetOf(artwork) ?: return null
        val size = if (sizePx <= THUMBNAIL_PX) "thumbnail" else "preview"
        return Stream(client.url("assets/$id/thumbnail", listOf("size" to size)).toString(), client.headers())
    }

    /**
     * The picture [id] at its full size, for the viewer once the owner zooms in: the server's
     * full-size copy, which it makes in a format every phone reads whatever the original was, and
     * which may be a redirect to the original on the same server. Null while signed out.
     */
    fun fullSize(id: String): Stream? {
        val client = client ?: return null
        if (!isAssetId(id)) return null
        return Stream(client.url("assets/$id/thumbnail", listOf("size" to "fullsize")).toString(), client.headers())
    }

    /** What sharing [id] needs: its file name and type as uploaded. */
    internal suspend fun asset(id: String): ImmichAsset {
        require(isAssetId(id))
        return signedIn().get("assets/$id", emptyList(), ImmichAsset.serializer())
    }

    /**
     * Opens the file of [id] to share and hands the answer to [read]: the original as uploaded
     * when [asUploaded], otherwise the server's full-size copy, which is in a type any app takes
     * where a raw original would be refused by many. For sharing only.
     */
    internal suspend fun <T> shareFile(id: String, asUploaded: Boolean, read: (okhttp3.Response) -> T): T {
        require(isAssetId(id))
        val client = signedIn()
        val url = if (asUploaded) client.url("assets/$id/original") else client.url("assets/$id/thumbnail", listOf("size" to "fullsize"))
        return client.open(url, read)
    }

    private suspend fun buckets(album: String?): List<ImmichBucket> = calls.call("buckets|${album.orEmpty()}") {
        signedIn().get("timeline/buckets", timelineParams(album), ListSerializer(ImmichBucket.serializer()))
            .filter { it.count > 0 }
            .sortedByDescending { it.timeBucket }
    }

    // The library's timeline leaves out what is archived or hidden, as Immich's own does; an
    // album shows everything in it.
    private fun timelineParams(album: String?): List<Pair<String, String>> =
        if (album != null && isAssetId(album)) listOf("albumId" to album, "order" to "desc") else listOf("visibility" to "timeline", "order" to "desc")

    private fun signedIn(): ImmichClient = client ?: throw ImmichException(SourceTrouble.SignedOut)

    private fun artworkOf(id: String): String = LateAddress.art(name, ASSET + id)

    // The asset an artwork address of this source names; nothing else is ever turned into a path.
    private fun assetOf(artwork: String): String? {
        if (LateAddress.artSourceOf(artwork) != name) return null
        return LateAddress.artKeyOf(artwork)?.removePrefix(ASSET)?.takeIf(::isAssetId)
    }

    companion object {
        /** The largest size a list's thumbnail serves; Immich makes them about this size. */
        const val THUMBNAIL_PX = 256

        private const val ASSET = "asset/"
        private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        // Picture types that messaging and other apps commonly take as they are.
        private val WIDELY_TAKEN = setOf("image/jpeg", "image/png", "image/heic", "image/heif", "image/webp", "image/gif")

        /** Whether a picture uploaded as [mime] is shared as it is, rather than as the full-size copy. */
        fun sharesAsUploaded(mime: String?): Boolean = mime?.lowercase()?.trim() in WIDELY_TAKEN

        /** Whether [id] has the form of an asset or album id, the only text that goes into a path. */
        fun isAssetId(id: String): Boolean = UUID.matches(id)

        /** "2025-12-01" (or a full timestamp of that day) as "december 2025"; anything else as it is. */
        fun monthName(bucket: String): String {
            val year = bucket.take(4).toIntOrNull()
            val month = bucket.drop(5).take(2).toIntOrNull()?.takeIf { it in 1..12 }
            if (year == null || month == null || bucket.getOrNull(4) != '-') return bucket
            return Month.of(month).getDisplayName(TextStyle.FULL, Locale.ENGLISH).lowercase() + " " + year
        }
    }
}
