package io.github.xerootg.gemstone.sources.subsonic

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.ArtistInfo
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.LocalLibrary
import io.github.xerootg.gemstone.media.MarketProvider
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.Ratings
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Stream
import io.github.xerootg.gemstone.media.Track
import io.github.xerootg.gemstone.media.Unratable
import io.github.xerootg.gemstone.sources.ServerCalls
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.ServerSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap

/**
 * A server that speaks the Subsonic API, such as Navidrome, through one account. Everything is
 * asked of the server when wanted, a page at a time for the long lists; how answers are kept and
 * how trouble comes and goes is [ServerCalls].
 *
 * Artist information is a side feature like ratings; see [artistInfo].
 *
 * Ratings are two playlists on the server; see [SubsonicRatings]. They keep their own record of
 * the server failing: for [ServerCalls.FAIL_FAST_MS] after a read or save of them finds the
 * server out of use (no answer, a refused sign-in), a rating fails at once and no read goes out
 * unasked, but the lists are left alone. An error about the one request asked starts no such
 * wait: it came back at once, so asking again costs no waiting, and any answer ends a wait. Ratings are a side feature,
 * and a slow read of a long playlist timing out says little about whether the lists can load.
 * A server the lists found in trouble fails a rating at once as well; a read the owner asked
 * for goes out regardless, since it never holds up a list.
 *
 * Nothing here holds a password: [client] signs with the token, key or (where the server
 * insists) password stored for the account, and the signed addresses for streams and covers
 * are made only when the player or the artwork loader asks for them.
 */
class SubsonicSource internal constructor(
    override val name: String,
    private val client: SubsonicClient,
    private val warn: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : ServerSource {
    internal val map = SubsonicMapping(name)
    internal val signedIn = client.auth != null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ratingBook = SubsonicRatings(name, client, warn) { e ->
        ratingFailure = e?.takeIf { it.aboutServer }?.let { Failure(clock(), it) }
    }

    private class Failure(val at: Long, val e: ServerException)

    // The last read or save of the ratings that said the server cannot be used, while no later
    // one has answered. Kept apart from [calls] so it never puts the lists in trouble.
    @Volatile
    private var ratingFailure: Failure? = null

    @Volatile
    private var ratingLoad: Job? = null

    // Where each read of the song list ended, in songs listed against the server's own places,
    // which run ahead wherever videos were left out; guarded by itself. See [songOffset].
    private val songPlaces = TreeMap<Int, Int>()

    // Reads of one artist's information wait on each other rather than each going out: the
    // related tiles all ask at once when the kept answer has run out. A read that failed fails
    // the ones queued behind it at once (see [ServerCalls.SIDE_FAIL_MS]). A few bytes per artist.
    private val infoReads = ConcurrentHashMap<String, Mutex>()

    // Asked afresh, the server shows whether it is still in trouble, for ratings as well.
    private val calls = ServerCalls(signedIn, SourceAccess(audio = true, video = false), clock, keeps = client.kept != null) {
        ratingFailure = null
        synchronized(songPlaces) { songPlaces.clear() }
    }

    override val shelves = setOf(Shelf.Music)
    override val access: StateFlow<SourceAccess> = calls.access
    override val revision: StateFlow<Int> = calls.revision

    override fun refresh() = calls.refresh()

    // One provider for as long as this source and its label last, so open marketplace pages keep
    // what they read when some other account is saved or removed.
    @Volatile
    private var market: SubsonicMarket? = null

    override fun market(label: String): MarketProvider =
        market?.takeIf { it.name == label } ?: SubsonicMarket(this, label).also { market = it }

    /** Also lets the ratings be tried again at once: the owner tapped a trouble line or "try again". */
    override fun retry() {
        ratingFailure = null
        calls.retry()
    }

    override suspend fun artists() = guard(emptyList()) {
        call("getArtists").artists?.index.orEmpty()
            .flatMap { it.artist }
            .filter { it.id.isNotBlank() }
            .map(map::artist)
            .sortedBy { LocalLibrary.sortKey(it.name) }
    }

    override suspend fun albums(within: MediaId, limit: Int): List<Album> = guard(emptyList()) {
        if (within.source != name) return@guard emptyList()
        when (within.kind) {
            MediaId.Kind.Artist -> artistAlbums(within.key).take(limit.coerceAtMost(MediaSource.WITHIN_LIMIT))
            MediaId.Kind.Genre -> albumList("byGenre", 0, limit.coerceAtMost(MAX_PAGE), "genre" to within.key)
            else -> emptyList()
        }.sortedBy { LocalLibrary.sortKey(it.title) }
    }

    override suspend fun albumPage(from: Int, count: Int): List<Album> = guard(emptyList()) {
        paged(from, count, { offset, size -> albumList("alphabeticalByName", offset, size) }) { it }
    }

    override suspend fun tracks(within: MediaId): List<Track> = guard(emptyList()) {
        if (within.source != name) return@guard emptyList()
        when (within.kind) {
            MediaId.Kind.Album -> albumTracks(within.key)
            MediaId.Kind.Artist -> artistTracks(within.key)
            MediaId.Kind.Genre -> call("getSongsByGenre", "genre" to within.key, "count" to "${MediaSource.WITHIN_LIMIT}", "offset" to "0")
                .songsByGenre?.song.orEmpty().filterNot { it.isVideo }.map(map::track)
            else -> emptyList()
        }
    }

    override suspend fun trackPage(from: Int, count: Int): List<Track> = guard(emptyList()) {
        // The API's search with an empty query lists every song, which is how a client pages
        // through them all. Videos are left out, so the server's places are kept apart from
        // the songs listed here.
        val tracks = paged(songOffset(from), count, { offset, size ->
            call("search3", "query" to "", "songCount" to "$size", "songOffset" to "$offset", "artistCount" to "0", "albumCount" to "0")
                .searchResult3?.song.orEmpty()
        }) { song -> song.takeUnless { it.isVideo }?.let(map::track) }
        synchronized(songPlaces) { songPlaces[from + tracks.size] = tracks.end }
        tracks
    }

    // The server's place for the [from]th song listed here. Lists are read on from where the
    // last read ended, so the place is nearly always known; otherwise it is reckoned from the
    // nearest known place before, as if no videos lay between.
    private fun songOffset(from: Int): Int = synchronized(songPlaces) {
        val known = songPlaces.floorEntry(from) ?: return from
        known.value + (from - known.key)
    }

    override suspend fun genres(): List<Genre> = guard(emptyList()) {
        call("getGenres").genres?.genre.orEmpty().mapNotNull(map::genre).sortedBy { LocalLibrary.sortKey(it.name) }
    }

    override suspend fun stream(id: MediaId): Stream? {
        if (!signedIn || id.source != name || id.kind != MediaId.Kind.Track) return null
        return Stream(client.url("stream", listOf("id" to id.key)).toString())
    }

    override fun knowsArtists(id: MediaId) =
        id.source == name && (id.kind == MediaId.Kind.Artist || id.kind == MediaId.Kind.Track)

    // Every read here is a side call: now playing asks unasked on each change of song, and a
    // server slow to gather artist information, or without the call at all, must not empty the
    // lists. Such a failure is null, the page's one line; an error about this artist or song
    // alone (not found, say) is an answer that knows nothing. Artists like this one are matched
    // against the library only when the server named some by id; the index is a kept answer,
    // shared with the artists list.
    override suspend fun artistInfo(id: MediaId): ArtistInfo? = guard(null) {
        if (!knowsArtists(id)) return@guard null
        try {
            val artistId = when (id.kind) {
                MediaId.Kind.Artist -> id.key
                else -> call("getSong", "id" to id.key, side = true).song?.artistId?.takeIf { it.isNotBlank() }
            } ?: return@guard NOTHING_KNOWN
            val info = info(artistId) ?: return@guard NOTHING_KNOWN
            val library = if (info.similarArtist.any { it.id.isNotBlank() }) {
                call("getArtists", side = true).artists?.index.orEmpty().flatMap { it.artist }.filter { it.id.isNotBlank() }.associate { it.id to map.artist(it) }
            } else {
                emptyMap()
            }
            map.artistInfo(artistId, info, library)
        } catch (e: ServerException) {
            if (e.aboutServer) throw e
            warn(e.message.orEmpty())
            NOTHING_KNOWN
        }
    }

    override suspend fun cover(artwork: String, sizePx: Int): Stream? {
        if (!signedIn || LateAddress.artSourceOf(artwork) != name) return null
        val key = LateAddress.artKeyOf(artwork) ?: return null
        InfoPicture.parse(key)?.let { return infoPicture(it, sizePx) }
        return Stream(client.url("getCoverArt", listOf("id" to key, "size" to "$sizePx")).toString())
    }

    override suspend fun played(id: MediaId) {
        if (!signedIn || id.source != name || id.kind != MediaId.Kind.Track) return
        try {
            client.get("scrobble", listOf("id" to id.key, "submission" to "true"))
        } catch (e: SubsonicException) {
            // A missed play count is not worth troubling the owner with.
            warn("could not report a play: ${e.message}")
        }
    }

    override fun unratable(id: MediaId) = when {
        id.kind != MediaId.Kind.Track -> Unratable.NotASong
        id.source != name -> Unratable.KeepsNone
        !signedIn -> Unratable.SignedOut
        else -> null
    }

    override val ratings: StateFlow<Ratings> = ratingBook.ratings

    // A server that has just failed is not kept waiting on: the tap says at once it was not saved.
    override suspend fun rate(id: MediaId, rating: Rating): SourceTrouble? {
        if (unratable(id) != null) return SourceTrouble.SignedOut
        ratingTrouble()?.let { return it.trouble }
        return ratingBook.rate(id.key, rating)
    }

    // Reading the ratings never holds up a list, so an asked-for read goes out even just after
    // the server failed; only the reads nobody asked for wait out [ServerCalls.FAIL_FAST_MS].
    override fun loadRatings(again: Boolean) {
        if (!signedIn || (!again && (ratingBook.loaded || ratingTrouble() != null))) return
        if (ratingLoad?.isActive == true) return
        ratingLoad = scope.launch { ratingBook.load() }
    }

    /** Stops a read of the ratings, and the server's answers to lists shown from what was kept, still going; the source is no longer listed. */
    override fun close() {
        scope.cancel()
        calls.close()
    }

    private fun ratingTrouble(): ServerException? =
        ratingFailure?.takeIf { clock() - it.at < ServerCalls.FAIL_FAST_MS }?.e ?: calls.recentFailure()

    // A failed call is thrown, not answered as no picture, so the loader tries it again later.
    private suspend fun infoPicture(picture: InfoPicture, sizePx: Int): Stream? {
        val info = info(picture.artistId) ?: return null
        val address = if (picture.similar == null) {
            SubsonicMapping.pictureFor(info, sizePx)
        } else {
            info.similarArtist.firstOrNull { LocalLibrary.clean(it.name) == picture.similar }?.artistImageUrl
        }
        // Only a full web address is loaded; anything else the server sent is no picture.
        return address?.takeIf { it.toHttpUrlOrNull() != null }?.let { Stream(it) }
    }

    // One shape of the call for every use, so the answer kept for the artist page also serves
    // now playing and each picture; asking for the related artists costs the server little more
    // than the picture alone. See [infoReads].
    private suspend fun info(artistId: String): ArtistInfoEntry? =
        infoReads.computeIfAbsent(artistId) { Mutex() }.withLock {
            call("getArtistInfo2", "id" to artistId, "count" to "$RELATED", "includeNotPresent" to "true", side = true).artistInfo2
        }

    private suspend fun artistAlbums(key: String): List<Album> =
        call("getArtist", "id" to key).artist?.album.orEmpty().map(map::album)

    private suspend fun albumTracks(key: String): List<Track> =
        SubsonicMapping.albumOrder(call("getAlbum", "id" to key).album?.song.orEmpty().filterNot { it.isVideo }.map(map::track))

    // The API has no call for an artist's songs: gather them album by album, up to the limit.
    private suspend fun artistTracks(key: String): List<Track> {
        val found = ArrayList<Track>()
        for (album in call("getArtist", "id" to key).artist?.album.orEmpty().sortedBy { LocalLibrary.sortKey(it.name ?: "") }) {
            if (found.size >= MediaSource.WITHIN_LIMIT) break
            found += albumTracks(album.id)
        }
        return found.take(MediaSource.WITHIN_LIMIT)
    }

    private suspend fun albumList(type: String, offset: Int, size: Int, vararg extra: Pair<String, String>): List<Album> =
        call("getAlbumList2", "type" to type, "size" to "$size", "offset" to "$offset", *extra).albumList2?.album.orEmpty().map(map::album)

    // The server answers at most MAX_PAGE at a time; a longer page is several calls. [keep]
    // drops what is not listed here (videos among songs); the end is decided on what the
    // server sent, so a page it thinned is never taken for the last, and reading goes on until
    // [count] are kept or the server runs out. No page is asked for more than is still wanted,
    // so nothing read is left over. What comes back knows the server's place after it.
    private suspend fun <E, T> paged(from: Int, count: Int, fetch: suspend (offset: Int, size: Int) -> List<E>, keep: (E) -> T?): Paged<T> {
        val found = Paged<T>(from)
        while (found.size < count) {
            val size = (count - found.size).coerceAtMost(MAX_PAGE)
            val page = fetch(found.end, size)
            found.end += page.size
            page.mapNotNullTo(found, keep)
            if (page.size < size) break
        }
        return found
    }

    private class Paged<T>(var end: Int) : ArrayList<T>()

    // Open to the marketplace's provider for this server, which reads through the same trouble,
    // its answers kept apart from the lists' ([market]).
    internal suspend fun call(endpoint: String, vararg params: Pair<String, String>, side: Boolean = false, market: Boolean = false): Response =
        calls.call(endpoint + params.joinToString("&", "?") { "${it.first}=${it.second}" }, side, market) { client.get(endpoint, params.toList()) }

    private suspend fun <T> guard(empty: T, block: suspend () -> T): T = calls.guard(empty, warn, block)

    internal companion object {
        /** The most songs or albums the API gives in one answer. */
        const val MAX_PAGE = 500

        /** The most artists like another that are asked for. */
        const val RELATED = 20

        private val NOTHING_KNOWN = ArtistInfo("", emptyList(), emptyList())
    }
}
