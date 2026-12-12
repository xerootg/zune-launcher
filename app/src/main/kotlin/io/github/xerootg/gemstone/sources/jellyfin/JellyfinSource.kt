package io.github.xerootg.gemstone.sources.jellyfin

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.PlayReport
import io.github.xerootg.gemstone.media.Series
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.Stream
import io.github.xerootg.gemstone.media.Track
import io.github.xerootg.gemstone.media.Video
import io.github.xerootg.gemstone.sources.ServerCalls
import io.github.xerootg.gemstone.sources.ServerSource
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * A Jellyfin server's films and television, through one account. Lists are asked of the server
 * a page at a time and kept a few minutes; how trouble comes and goes is [ServerCalls].
 *
 * Playing asks the server how this phone should get the item: the file itself when the server
 * says the phone can play it as it is (see [JellyfinProfile]), otherwise the server's adaptive
 * transcode. That answer is kept for the item while it plays, so every part the player loads
 * goes to the same stream, and the server is told how playing goes under the same play session
 * so that "continue watching" on its other clients is right. Once an item stops, kept lists are
 * dropped so the places left off show anew.
 *
 * Nothing here holds a password; [client] carries the token, and the addresses that need it are
 * made only when the player or the artwork loader asks.
 */
class JellyfinSource internal constructor(
    override val name: String,
    private val client: JellyfinClient,
    private val codecs: () -> PhoneCodecs,
    private val warn: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : ServerSource {
    private val map = JellyfinMapping(name)
    private val auth = client.auth
    private val calls = ServerCalls(auth != null, SourceAccess(audio = false, video = true), clock, keeps = client.kept != null)

    override val shelves = setOf(Shelf.Films, Shelf.Television)
    override val access = calls.access
    override val revision = calls.revision

    /** How one item is being played: its stream, and the server's names for the play. */
    private class Play(val stream: Stream, val mediaSourceId: String?, val session: String?, val method: String, val at: Long)

    // The play under way for each item, by the server's item id; guarded by itself.
    private val plays = HashMap<String, Play>()

    override fun refresh() = calls.refresh()

    override fun retry() = calls.retry()

    override fun close() = calls.close()

    override suspend fun signOut() {
        if (auth == null) return
        try {
            client.post("Sessions/Logout", emptyList(), null, null)
        } catch (e: JellyfinException) {
            // The token is forgotten here either way; the server lets it lapse.
            warn("could not sign out on the server: ${e.message}")
        }
    }

    // A film and television server has no music to list.
    override suspend fun artists() = emptyList<Artist>()

    override suspend fun albums(within: MediaId, limit: Int) = emptyList<Album>()

    override suspend fun albumPage(from: Int, count: Int) = emptyList<Album>()

    override suspend fun tracks(within: MediaId) = emptyList<Track>()

    override suspend fun trackPage(from: Int, count: Int) = emptyList<Track>()

    override suspend fun genres() = emptyList<Genre>()

    override suspend fun videoPage(shelf: Shelf, from: Int, count: Int): List<Video> {
        if (shelf != Shelf.Films) return emptyList()
        return calls.guard(emptyList(), warn) { paged(from, count, "Movie").map(map::film) }
    }

    override suspend fun showPage(from: Int, count: Int): List<Series> =
        calls.guard(emptyList(), warn) { paged(from, count, "Series").map(map::show) }

    override suspend fun seasons(show: MediaId): List<Series> = calls.guard(emptyList(), warn) {
        if (show.source != name || show.kind != MediaId.Kind.Show) return@guard emptyList()
        list("Shows/${show.key}/Seasons", userParams() + ("Fields" to FIELDS)).map { map.season(show.key, it) }
    }

    override suspend fun videos(within: MediaId): List<Video> = calls.guard(emptyList(), warn) {
        val (show, season) = JellyfinMapping.seasonKey(within.key)?.takeIf { within.source == name && within.kind == MediaId.Kind.Season }
            ?: return@guard emptyList()
        val params = userParams() + listOf("seasonId" to season, "Fields" to FIELDS, "Limit" to "${MediaSource.WITHIN_LIMIT}")
        list("Shows/$show/Episodes", params).map(map::episode)
    }

    // Only films: an episode is read again with the rest of its season.
    override suspend fun video(id: MediaId): Video? = calls.guard<Video?>(null, warn) {
        if (id.source != name || id.kind != MediaId.Kind.Video) return@guard null
        list("Items", userParams() + listOf("Ids" to id.key, "Fields" to FIELDS)).firstOrNull { it.id == id.key && it.type == "Movie" }?.let(map::film)
    }

    override suspend fun stream(id: MediaId): Stream? {
        if (auth == null || id.source != name || id.kind != MediaId.Kind.Video) return null
        synchronized(plays) { plays[id.key]?.takeIf { clock() - it.at < PLAY_KEPT_MS } }?.let { return it.stream }
        val play = try {
            playOf(id.key)
        } catch (e: JellyfinException) {
            warn("cannot get a stream: ${e.message}")
            null
        } ?: return null
        synchronized(plays) { plays[id.key] = play }
        return play.stream
    }

    override suspend fun cover(artwork: String, sizePx: Int): Stream? {
        if (auth == null || LateAddress.artSourceOf(artwork) != name) return null
        val key = LateAddress.artKeyOf(artwork) ?: return null
        val at = key.lastIndexOf('/')
        if (at <= 0) return null
        // Pictures are served without a sign-in, so no token goes with them.
        val url = client.url(
            "Items/${key.substring(0, at)}/Images/${JellyfinMapping.PRIMARY}",
            listOf("tag" to key.substring(at + 1), "maxWidth" to "$sizePx", "quality" to "90"),
        )
        return Stream(url.toString())
    }

    override suspend fun report(id: MediaId, report: PlayReport) {
        if (auth == null || id.source != name || id.kind != MediaId.Kind.Video) return
        val stopped = report.stage == PlayReport.Stage.Stopped
        // A stopped play is let go before the report goes out, so the item opened again while
        // it is on its way asks for a play of its own rather than reusing this one.
        val play = synchronized(plays) { if (stopped) plays.remove(id.key) else plays[id.key] }
        val path = when (report.stage) {
            PlayReport.Stage.Started -> "Sessions/Playing"
            PlayReport.Stage.Progress -> "Sessions/Playing/Progress"
            PlayReport.Stage.Stopped -> "Sessions/Playing/Stopped"
        }
        try {
            client.post(path, emptyList(), reportBody(id.key, report, play), null)
        } catch (e: JellyfinException) {
            // A missed report only leaves the place a little behind; not worth troubling the owner.
            warn("could not report playing: ${e.message}")
        }
        // Lists show where this play was left.
        if (stopped) calls.changed()
    }

    private fun reportBody(item: String, report: PlayReport, play: Play?): JsonObject = buildJsonObject {
        put("ItemId", item)
        play?.mediaSourceId?.let { put("MediaSourceId", it) }
        play?.session?.let { put("PlaySessionId", it) }
        put("PositionTicks", report.positionMs * JellyfinMapping.TICKS_PER_MS)
        if (report.stage != PlayReport.Stage.Stopped) {
            put("IsPaused", report.paused)
            put("CanSeek", true)
            put("PlayMethod", play?.method ?: DIRECT)
        }
    }

    /** Asks the server how this phone should play [item], and turns the answer into a stream. */
    private suspend fun playOf(item: String): Play? {
        val auth = auth ?: return null
        val phone = codecs()
        val body = buildJsonObject {
            put("UserId", auth.userId)
            put("MaxStreamingBitrate", JellyfinProfile.MAX_BITRATE)
            put("DeviceProfile", JellyfinProfile.of(phone.video, phone.audio))
            // No subtitles and the default sound: choosing them is not offered yet.
            put("SubtitleStreamIndex", -1)
            put("EnableDirectPlay", true)
            put("EnableDirectStream", true)
            put("EnableTranscoding", true)
            put("AllowVideoStreamCopy", true)
            put("AllowAudioStreamCopy", true)
            put("AutoOpenLiveStream", false)
        }
        val info = client.post("Items/$item/PlaybackInfo", listOf("userId" to auth.userId), body, PlaybackInfo.serializer())
        if (info == null || info.errorCode != null) return null
        val source = info.mediaSources.firstOrNull() ?: return null
        return choose(item, source, info.playSessionId, auth)
    }

    private fun choose(item: String, source: MediaSourceInfo, session: String?, auth: JellyfinAuth): Play? {
        val now = clock()
        if (source.supportsDirectPlay) {
            val params = listOfNotNull(
                "static" to "true",
                source.id?.let { "mediaSourceId" to it },
                session?.let { "playSessionId" to it },
                "deviceId" to auth.deviceId,
            )
            val stream = Stream(client.url("Videos/$item/stream", params).toString(), mapOf("Authorization" to client.authorization()))
            return Play(stream, source.id, session, DIRECT, now)
        }
        val path = source.transcodingUrl?.takeIf { source.supportsTranscoding } ?: return null
        val url = transcodeUrl(client.base.toString(), path, auth.token) ?: return null
        val adaptive = source.transcodingSubProtocol.equals("hls", ignoreCase = true) || ".m3u8" in path.substringBefore('?')
        return Play(Stream(url, mapOf("Authorization" to client.authorization()), if (adaptive) HLS else null), source.id, session, TRANSCODE, now)
    }

    private fun userParams() = listOf("userId" to (auth?.userId ?: ""), "EnableUserData" to "true")

    private suspend fun list(path: String, params: List<Pair<String, String>>): List<Item> =
        calls.call(path + params.joinToString("&", "?") { "${it.first}=${it.second}" }) {
            client.get(path, params + IMAGE_PARAMS, ItemList.serializer())
        }.items

    // Every film or show in name order, [count] from place [from], asked in pieces of at most
    // MAX_PAGE; fewer than asked means the end.
    private suspend fun paged(from: Int, count: Int, type: String): List<Item> {
        val found = ArrayList<Item>()
        while (found.size < count) {
            val size = (count - found.size).coerceAtMost(MAX_PAGE)
            val params = userParams() + listOf(
                "IncludeItemTypes" to type,
                "Recursive" to "true",
                "SortBy" to "SortName",
                "SortOrder" to "Ascending",
                "Fields" to FIELDS,
                "StartIndex" to "${from + found.size}",
                "Limit" to "$size",
                "EnableTotalRecordCount" to "false",
            )
            val page = list("Items", params)
            found += page
            if (page.size < size) break
        }
        return found
    }

    internal companion object {
        /** The most items asked for in one call. */
        const val MAX_PAGE = 500

        /** How long a play's stream is kept for its item when no stop is reported. */
        const val PLAY_KEPT_MS = 6 * 60 * 60 * 1000L

        const val HLS = "application/x-mpegURL"
        const val DIRECT = "DirectPlay"
        const val TRANSCODE = "Transcode"
        const val FIELDS = "SortName,ChildCount,Overview"
        private val IMAGE_PARAMS = listOf("EnableImageTypes" to "Primary", "ImageTypeLimit" to "1")

        /**
         * The full address of a transcode the server named by its path under its own address
         * ([base] may itself have a path), with the token as a query parameter: an adaptive
         * stream's playlists and pieces are fetched by the player alone, which can only carry
         * the token in the address. Null when the result is not an address.
         */
        fun transcodeUrl(base: String, path: String, token: String): String? {
            val url = (base.trimEnd('/') + "/" + path.trimStart('/')).toHttpUrlOrNull() ?: return null
            val signed = url.queryParameterNames.any { it.equals("api_key", ignoreCase = true) || it.equals("ApiKey", ignoreCase = true) }
            return if (signed) url.toString() else url.newBuilder().addQueryParameter("ApiKey", token).build().toString()
        }
    }
}
