package io.github.xerootg.gemstone.sources.audiobookshelf

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Book
import io.github.xerootg.gemstone.media.Chapter
import io.github.xerootg.gemstone.media.Episode
import io.github.xerootg.gemstone.media.FilteredPages
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.MergedPages
import io.github.xerootg.gemstone.media.PlayReport
import io.github.xerootg.gemstone.media.Podcast
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Stream
import io.github.xerootg.gemstone.media.StreamPart
import io.github.xerootg.gemstone.media.Track
import io.github.xerootg.gemstone.net.Outbox
import io.github.xerootg.gemstone.net.OutboxEntry
import io.github.xerootg.gemstone.net.Outcome
import io.github.xerootg.gemstone.net.outOfReach
import io.github.xerootg.gemstone.sources.ServerCalls
import io.github.xerootg.gemstone.sources.ServerSource
import io.github.xerootg.gemstone.sources.through
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Where a book or episode was left while the server could not be told: the place, the item's
 * length (0 when not known), and when. [before] are the older places for the same item this
 * one replaced in the outbox, newest last: any may have reached the server with no answer
 * coming back, or the app may have stopped since, so the server's note of one of them is told
 * apart from a place heard elsewhere, and never stops this newer one going.
 */
@Serializable
data class WaitingPlace(val positionMs: Long, val durationMs: Long, val at: Long, val before: List<PlaceTried> = emptyList())

/** An older place this phone may have written to the server: where, and when it was reported. */
@Serializable
data class PlaceTried(val positionMs: Long, val at: Long)

/** What "who am I" says that the lists need, as kept on the phone: where the owner is in each item, and how titles sort. */
@Serializable
internal class KeptWho(val places: List<Progress>, val ignorePrefix: Boolean)

/** When the server last heard where the owner is in an item, in milliseconds. */
@Serializable
internal class HeardPlace(val lastUpdate: Long = 0, val currentTime: Double? = null)

/** How this app names itself and the phone in the server's list of listening sessions. */
class AbsDevice(val version: String, val model: String)

/**
 * An Audiobookshelf server's audiobooks and podcasts, through one account. Lists are asked of
 * the server a page at a time and kept a few minutes; how trouble comes and goes is [ServerCalls].
 * Where the owner left off in each book and episode comes with "who am I", asked once for all of
 * them rather than once per row.
 *
 * Playing opens a listening session on the server, which names the item's files (a book is
 * often one file per chapter, heard one after another as one item) and where the owner left it.
 * That session is kept for the item while it plays, so every part the player loads comes from
 * it, and the place reached is sent to it as playing goes, so the server's other apps carry on
 * from there. Once an item stops, the session is closed and kept lists dropped, so the places
 * left off show anew.
 *
 * A place that could not reach the server (the phone offline, or the server out of reach) is kept
 * in [places], the account's outbox, and written to the owner's progress once the server answers
 * again, unless the server has heard of a later place since, from this phone or another. Reports
 * made while playing take turns with those writes in the outbox's one actor, so a place waiting
 * can never be written over a newer one reported meanwhile; a report that lands lets go of any
 * place still waiting for the item.
 *
 * Nothing here holds a password; [client] carries the token, and the addresses that need it
 * are given out only when the player or the artwork loader asks.
 */
class AudiobookshelfSource internal constructor(
    override val name: String,
    private val client: AbsClient,
    private val device: AbsDevice,
    private val warn: (String) -> Unit,
    private val places: Outbox<WaitingPlace>? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : ServerSource {
    // Sends the places left waiting; let go when the source is.
    private val sending = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Places left waiting by an earlier run go out as soon as the source is made, off the
        // thread that made it; with no network they fail at once and wait on.
        sendPlaces()
    }

    private val map = AbsMapping(name)
    private val calls = ServerCalls(client.auth != null, SourceAccess(audio = true, video = false), clock, keeps = client.kept != null)

    override val shelves = setOf(Shelf.Audiobooks, Shelf.Podcasts)
    override val access = calls.access
    override val revision = calls.revision

    /** Where the owner is in everything, and how the server sorts titles. */
    private class Who(val places: Places, val ignorePrefix: Boolean)

    /** One file of a play, at its full address; [own] says it is on this server, so the token may go with it. */
    private class File(val url: String, val own: Boolean, val durationMs: Long)

    /**
     * A listening session open on the server for one item, where it said the owner left the
     * item, and how its reports are going.
     */
    private class Play(val session: String, val files: List<File>, val durationMs: Long, val startMs: Long, val at: Long) {
        var reportedAt = at
        var listening = false

        // Whether the item has been heard. Only a heard item is ever reported stopped, so one
        // opened and never played (the next episode loaded ahead, or a tap replaced at once)
        // is let go by other means; see [kept].
        var started = false
    }

    // The play under way for each item, by its key; guarded by itself. Opening is one at a time,
    // so the player asking twice as an item starts opens one session, not two.
    private val plays = HashMap<String, Play>()
    private val opening = Mutex()

    // The length of each item whose session the server closed while it played, by its key, so
    // the places written straight to the owner's progress still carry how far through it is;
    // guarded by [plays].
    private val lengths = HashMap<String, Long>()

    // The list kept for each library type; guarded by itself. See [listing].
    private val listings = HashMap<String, Listing>()

    override fun refresh() = calls.refresh()

    override fun retry() {
        calls.retry()
        sendPlaces()
    }

    override fun sendWaiting() {
        sendPlaces()
    }

    override fun close() {
        sending.cancel()
        calls.close()
    }

    /** Writes each place left waiting to the owner's progress, in turn, unless the server knows a later one. */
    internal fun sendPlaces(): Job? {
        val box = places ?: return null
        if (client.auth == null) return null
        return sending.launch { box.deliver(::sendPlace) }
    }

    // The places this outbox's actor last wrote, by progress path: the place's own time and when
    // the write was answered, both on the phone's clock. Only touched in the outbox's turn.
    private class Wrote(val placeAt: Long, val answeredAt: Long)

    // How far the server's note of a write and the phone's clock may be apart: the clocks are set
    // against each other only to the second.
    private val clockSlackMs = 2_000L

    // How many older places a waiting place names, of those it replaced.
    private val triedKept = 4
    private val wrote = HashMap<String, Wrote>()

    // One place waiting, read again under the outbox's turn just before it goes.
    private suspend fun sendPlace(entry: OutboxEntry<WaitingPlace>): Outcome {
        val path = entry.target
        val place = entry.value
        try {
            val heard = client.get(path, emptyList(), HeardPlace.serializer())
            // The server notes on its own clock: the phone's time is put on it first, so clocks
            // set apart cannot let an older place win or a newer one go. A later place there
            // leaves nothing to write, unless that later note is this actor's own write of an
            // older place, made while this newer one was being reported.
            val ahead = client.serverAheadMs ?: 0
            if (heard.lastUpdate > place.at + ahead && !ownWrite(path, place, heard.lastUpdate - ahead) && !triedHere(place, heard)) return Outcome.Sent
        } catch (e: AbsException) {
            // None kept there yet is no later place; anything else says how this attempt went.
            if (e.status != 404) return placeOutcome(e)
        }
        return try {
            client.patch(path, placeBody(place.positionMs, place.durationMs))
            wrote[path] = Wrote(place.at, clock())
            Outcome.Sent
        } catch (e: AbsException) {
            placeOutcome(e)
        }
    }

    // Whether the server's place is one of the older ones [place] replaced here
    // ([WaitingPlace.before]), to the second it is kept to: this phone's own write, not a place
    // heard elsewhere. Known from what the outbox kept, so it holds after a lost answer or a
    // restart.
    private fun triedHere(place: WaitingPlace, heard: HeardPlace): Boolean {
        val there = heard.currentTime ?: return false
        return place.before.any { tried -> tried.at < place.at && kotlin.math.abs(there * 1000 - tried.positionMs) < 1_000 }
    }

    // Whether the server's latest note for [path], at [noted] on the phone's clock, is this
    // actor's own write of a place older than [place]: noted no later than that write was
    // answered (give or take the clocks' rounding), so nothing from elsewhere came after it.
    private fun ownWrite(path: String, place: WaitingPlace, noted: Long): Boolean {
        val own = wrote[path] ?: return false
        return own.placeAt < place.at && noted <= own.answeredAt + clockSlackMs
    }

    // Writing a place again changes nothing, and the server is asked first each time, so one the
    // server could not be reached for simply waits; any other refusal lets it go.
    private fun placeOutcome(e: AbsException): Outcome {
        warn("could not keep the place: ${e.message}")
        return if (outOfReach(e.trouble)) Outcome.NotSent else Outcome.Refused(e.message.orEmpty())
    }

    // Answers are kept a few minutes; pulled down, the page wants the server's word now.
    override fun freshen(shelf: Shelf, force: Boolean) {
        if (force && shelf in shelves) calls.changed()
    }

    override suspend fun signOut() {
        val auth = client.auth ?: return
        try {
            // The refresh token is what the server ends; an API key or an old token has none to end.
            if (auth.refresh != null) client.post<Unit>("logout", null, null, mapOf("x-refresh-token" to auth.refresh))
        } catch (e: AbsException) {
            warn("could not sign out on the server: ${e.message}")
        }
    }

    // An audiobook and podcast server has no music or video to list.
    override suspend fun artists() = emptyList<Artist>()

    override suspend fun albums(within: MediaId, limit: Int) = emptyList<Album>()

    override suspend fun albumPage(from: Int, count: Int) = emptyList<Album>()

    override suspend fun tracks(within: MediaId) = emptyList<Track>()

    override suspend fun trackPage(from: Int, count: Int) = emptyList<Track>()

    override suspend fun genres() = emptyList<Genre>()

    override suspend fun bookPage(from: Int, count: Int): List<Book> = calls.guard(emptyList(), warn) {
        val who = who()
        listing(Library.BOOK, who.ignorePrefix, ::playable).get(from, count).map { map.book(it, who.places, who.ignorePrefix) }
    }

    override suspend fun podcastPage(from: Int, count: Int): List<Podcast> = calls.guard(emptyList(), warn) {
        val who = who()
        listing(Library.PODCAST, who.ignorePrefix) { true }.get(from, count).map { map.podcast(it, who.ignorePrefix) }
    }

    override suspend fun book(id: MediaId): Book? = calls.guard(null, warn) {
        if (id.source != name || id.kind != MediaId.Kind.Book) return@guard null
        val who = who()
        map.book(expanded(id.key), who.places, who.ignorePrefix)
    }

    override suspend fun episodes(podcast: MediaId): List<Episode> = calls.guard(emptyList(), warn) {
        if (podcast.source != name || podcast.kind != MediaId.Kind.Podcast) return@guard emptyList()
        val item = expanded(podcast.key)
        val places = who().places
        item.media?.episodes.orEmpty()
            .sortedByDescending { it.publishedAt ?: 0 }
            .take(MediaSource.WITHIN_LIMIT)
            .map { map.episode(item, it, places) }
    }

    override suspend fun chapters(item: MediaId): List<Chapter> = calls.guard(emptyList(), warn) {
        if (item.source != name || item.kind != MediaId.Kind.Book) return@guard emptyList()
        map.chapters(expanded(item.key))
    }

    override suspend fun stream(id: MediaId): Stream? {
        val play = playOf(id) ?: return null
        val header = client.authorization() ?: return null
        val parts = play.files.map { StreamPart(it.url, it.durationMs) }
        // A file elsewhere (a full address the server named) gets no token, nor do its fellows.
        val headers = if (play.files.all { it.own }) mapOf("Authorization" to header) else emptyMap()
        return Stream(parts.first().uri, headers, parts = if (parts.size > 1) parts else emptyList())
    }

    override suspend fun cover(artwork: String, sizePx: Int): Stream? {
        if (client.auth == null || LateAddress.artSourceOf(artwork) != name) return null
        val item = LateAddress.artKeyOf(artwork) ?: return null
        val url = client.url("api/items/$item/cover", listOf("width" to "$sizePx", "format" to "jpeg"))
        return Stream(url.toString(), client.authorization()?.let { mapOf("Authorization" to it) }.orEmpty())
    }

    // The session's own answer, which is the server's place now; a list's copy may be minutes old.
    override suspend fun resumeMs(id: MediaId): Long? = playOf(id)?.startMs

    override suspend fun report(id: MediaId, report: PlayReport) {
        if (client.auth == null || id.source != name) return
        val stopped = report.stage == PlayReport.Stage.Stopped
        val started = report.stage == PlayReport.Stage.Started
        // When the place was reported: what it is weighed against on the server, however long
        // the report then takes to go or fail.
        val reportedAt = clock()
        // A stopped play is let go before the report goes out, so the item opened again while
        // it is on its way opens a session of its own rather than reusing this one.
        val play = synchronized(plays) {
            // Another item starting means any play opened but never heard will not be heard
            // as it is: its place is let go with it, so a later play asks the server afresh.
            if (started) plays.values.removeAll { !it.started && it !== plays[id.key] }
            val length = if (stopped) lengths.remove(id.key) else lengths[id.key]
            (if (stopped) plays.remove(id.key) else plays[id.key]) to (length ?: 0L)
        }.let { (play, length) ->
            if (play != null) return@let play
            // No session for it: the server closed it and the player has not loaded the item
            // again since. The place still goes straight to the owner's progress.
            if (!started) keepPlace(id, report.positionMs, length, reportedAt)
            if (stopped) calls.changed()
            return
        }
        val heard = listenedSeconds(play.listening, play.reportedAt, reportedAt)
        play.reportedAt = reportedAt
        play.listening = !stopped && !report.paused
        if (started) {
            play.started = true
            return
        }
        val body = buildJsonObject {
            put("currentTime", report.positionMs / 1000.0)
            put("timeListened", heard)
            put("duration", play.durationMs / 1000.0)
        }
        val box = places
        val path = progressPath(id)
        // In the outbox's turn, so no place waiting is written between this report and the next.
        val place = WaitingPlace(report.positionMs, play.durationMs, reportedAt)
        val gone = if (box != null && path != null) box.turn { sync(id, play, body, stopped, place, path, this) } else sync(id, play, body, stopped, place, path, null)
        if (gone) keepPlace(id, report.positionMs, play.durationMs, reportedAt)
        // Lists show where this play was left.
        if (stopped) calls.changed()
    }

    // The play for a book or episode: the one kept for it, or a session opened now.
    private suspend fun playOf(id: MediaId): Play? {
        if (client.auth == null || id.source != name || (id.kind != MediaId.Kind.Book && id.kind != MediaId.Kind.Episode)) return null
        return kept(id.key) ?: opening.withLock {
            kept(id.key) ?: try {
                open(id)?.also { synchronized(plays) { plays[id.key] = it } }
            } catch (e: AbsException) {
                warn("cannot open a listening session: ${e.message}")
                null
            }
        }
    }

    // A play is kept while its item may still be playing; one never heard only briefly, since
    // its place is the server's at the moment it opened and may since have moved on elsewhere.
    private fun kept(key: String): Play? = synchronized(plays) {
        plays[key]?.takeIf { clock() - it.at < if (it.started) PLAY_KEPT_MS else UNHEARD_KEPT_MS }
    }

    // Opens a listening session for a book, or an episode of a podcast. The files are asked for
    // as they are: the player reads every common audio format, and a transcode would need a
    // signed address of its own for each piece.
    private suspend fun open(id: MediaId): Play? {
        val path = when (id.kind) {
            MediaId.Kind.Book -> "api/items/${id.key}/play"
            else -> episodeKey(id.key)?.let { (item, episode) -> "api/items/$item/play/$episode" } ?: return null
        }
        val auth = client.auth ?: return null
        val body = buildJsonObject {
            putJsonObject("deviceInfo") {
                put("deviceId", auth.deviceId)
                put("clientName", CLIENT)
                put("clientVersion", device.version)
                put("model", device.model)
            }
            put("forceDirectPlay", true)
            put("forceTranscode", false)
            putJsonArray("supportedMimeTypes") { MIME_TYPES.forEach { add(JsonPrimitive(it)) } }
            put("mediaPlayer", "exoplayer")
        }
        val session = client.post(path, body, PlaySession.serializer())
        val files = session.audioTracks.mapNotNull { track ->
            val url = fileUrl(client.base, track.contentUrl) ?: return@mapNotNull null
            File(url.toString(), sameServer(url, client.base), AbsMapping.msOf(track.duration))
        }
        if (files.isEmpty()) return null
        val durationMs = AbsMapping.msOf(session.duration).takeIf { it > 0 } ?: files.sumOf { it.durationMs }
        return Play(session.id, files, durationMs, startOf(AbsMapping.msOf(session.currentTime), durationMs), clock())
    }

    // Reports a play's place to its session; true when the server had closed the session, so the
    // place must go straight to the owner's progress instead. Run in the outbox's [turn] when
    // there is one: a report that lands lets go of any place still waiting for the item, and one
    // the server could not be reached for waits in its place as [place], stamped when reported.
    private suspend fun sync(id: MediaId, play: Play, body: JsonObject, stopped: Boolean, place: WaitingPlace, path: String?, turn: Outbox<WaitingPlace>.Turn?): Boolean {
        try {
            client.post<Unit>("api/session/${play.session}/${if (stopped) "close" else "sync"}", body, null)
            if (path != null) turn?.forget(path)
        } catch (e: AbsException) {
            if (e.status == 404) {
                // The server closed the session itself (it does after a long pause): keep the
                // place anyway, and open a new session the next time the item loads.
                synchronized(plays) {
                    if (plays[id.key] === play) plays.remove(id.key)
                    if (!stopped) lengths[id.key] = play.durationMs
                }
                return true
            }
            // A missed report only leaves the place a little behind; not worth troubling the owner.
            warn("could not report listening: ${e.message}")
            // Out of reach, the place waits on the phone to be written when the server is back.
            if (outOfReach(e.trouble) && path != null) turn?.put(path, place, coalesce = true)
        }
        return false
    }

    // Where a session that went away left the item, as reported at [reportedAt]: written to the
    // owner's progress through the outbox, which asks the server first and waits while it cannot
    // be reached. A length of zero is not known, and then only the place is sent. Only with no
    // outbox at all is it written at once: with one, every place goes through its actor, so one
    // the phone cannot write down is not sent around it, where it could land before an older
    // place the actor is sending and be overwritten by it.
    private suspend fun keepPlace(id: MediaId, positionMs: Long, durationMs: Long, reportedAt: Long) {
        val path = progressPath(id) ?: return
        val box = places
        if (box != null) {
            val kept = withContext(Dispatchers.IO) {
                // The older places for it this one replaces are named in it (a few, newest last),
                // as any may have reached the server already: its note of one is known for this
                // phone's own write.
                val older = box.entries.value.lastOrNull { it.target == path }?.value
                val before = older?.let { (it.before + PlaceTried(it.positionMs, it.at)).takeLast(triedKept) }.orEmpty()
                box.put(path, WaitingPlace(positionMs, durationMs, reportedAt, before), coalesce = true)
            }
            if (kept == null) {
                warn("could not keep the place: this phone could not write it down")
                return
            }
            box.deliver(::sendPlace)
            return
        }
        try {
            client.patch(path, placeBody(positionMs, durationMs))
        } catch (e: AbsException) {
            warn("could not keep the place: ${e.message}")
        }
    }

    private fun progressPath(id: MediaId): String? = when (id.kind) {
        MediaId.Kind.Book -> "api/me/progress/${id.key}"
        else -> episodeKey(id.key)?.let { (item, episode) -> "api/me/progress/$item/$episode" }
    }

    private fun placeBody(positionMs: Long, durationMs: Long) = buildJsonObject {
        put("currentTime", positionMs / 1000.0)
        if (durationMs > 0) {
            put("duration", durationMs / 1000.0)
            put("progress", (positionMs.toDouble() / durationMs).coerceIn(0.0, 1.0))
        }
    }

    // Kept as only the places and the sorting rule: the answer itself also carries the sign-in's tokens.
    private suspend fun who(): Who = calls.call("authorize") {
        client.kept.through("authorize", {
            val reply = client.post("api/authorize", null, LoginReply.serializer())
            AbsClient.json.encodeToString(KeptWho.serializer(), KeptWho(reply.user?.mediaProgress.orEmpty(), reply.serverSettings?.sortingIgnorePrefix == true))
        }) { text ->
            val kept = AbsClient.json.decodeFromString(KeptWho.serializer(), text)
            Who(kept.places.associateBy(AbsMapping::placeKey), kept.ignorePrefix)
        }
    }

    private suspend fun libraries(type: String): List<Library> =
        calls.call("libraries") { client.get("api/libraries", emptyList(), LibraryList.serializer()).libraries }.filter { it.mediaType == type }

    private suspend fun expanded(item: String): LibraryItem =
        calls.call("item/$item") { client.get("api/items/$item", listOf("expanded" to "1"), LibraryItem.serializer()) }

    // Every library of [type] as one list in name order, the items not to [keep] left out: one
    // library is read as it is, several are merged a page from each at a time. The list is kept
    // until the content changes, so each page reads on from the last rather than from the top.
    // It holds the server's items, not what they become, so places are mapped fresh each time.
    private suspend fun listing(type: String, ignorePrefix: Boolean, keep: (LibraryItem) -> Boolean): Listing {
        val revision = calls.revision.value
        val libraries = libraries(type).map(Library::id)
        synchronized(listings) {
            listings[type]?.takeIf { it.revision == revision && it.libraries == libraries && it.ignorePrefix == ignorePrefix }?.let { return it }
        }
        val readers = libraries.map { library -> FilteredPages({ f, c -> itemsOf(library, f, c) }, keep, PAGE) }
        val nameOf = { item: LibraryItem -> map.sortName(item, ignorePrefix) }
        val pages: suspend (Int, Int) -> List<LibraryItem> = when (readers.size) {
            0 -> { _, _ -> emptyList() }
            1 -> readers[0]::get
            else -> MergedPages(readers.map { it::get }, nameOf)::get
        }
        return Listing(revision, libraries, ignorePrefix, pages).also { synchronized(listings) { listings[type] = it } }
    }

    // A book with no audio is only an ebook, which the server will not play; older servers do
    // not say, and their books are taken as playable.
    private fun playable(item: LibraryItem) = item.media?.numTracks != 0

    private class Listing(
        val revision: Int,
        val libraries: List<String>,
        val ignorePrefix: Boolean,
        private val pages: suspend (Int, Int) -> List<LibraryItem>,
    ) {
        suspend fun get(from: Int, count: Int) = pages(from, count)
    }

    // [count] items of a library in title order from place [from]. The server pages by number,
    // so the pages that cover the stretch are read (each kept like any answer) and cut to it.
    private suspend fun itemsOf(library: String, from: Int, count: Int): List<LibraryItem> {
        val pages = pagesFor(from, count, PAGE)
        val found = ArrayList<LibraryItem>()
        for (page in pages) {
            val params = listOf(
                "limit" to "$PAGE",
                "page" to "$page",
                "sort" to "media.metadata.title",
                "minified" to "1",
                "collapseseries" to "0",
            )
            val items = calls.call("items/$library/$page") { client.get("api/libraries/$library/items", params, ItemPage.serializer()) }.results
            found += items
            if (items.size < PAGE) break
        }
        return found.drop(from - pages.first * PAGE).take(count)
    }

    internal companion object {
        /** How many items one call asks a library for. */
        const val PAGE = 100

        /** How long a listening session is kept for its item when no stop is reported. */
        const val PLAY_KEPT_MS = 6 * 60 * 60 * 1000L

        /** How long a listening session opened for an item that has not been heard is trusted. */
        const val UNHEARD_KEPT_MS = 60 * 1000L

        /** The most listening one report claims, so a report delayed long after the last counts no more than a few. */
        const val MOST_HEARD_S = 60.0

        const val CLIENT = "gemstone"

        /** What the phone's player reads, so the server offers the files themselves. */
        val MIME_TYPES = listOf("audio/mpeg", "audio/mp4", "audio/x-m4a", "audio/x-m4b", "audio/aac", "audio/flac", "audio/ogg", "audio/opus", "audio/wav", "audio/webm")

        /** The server's page numbers that hold places [from] to [from] + [count], at [size] a page. */
        fun pagesFor(from: Int, count: Int, size: Int): IntRange {
            val first = from.coerceAtLeast(0) / size
            val last = (from.coerceAtLeast(0) + count.coerceAtLeast(1) - 1) / size
            return first..last
        }

        /**
         * How many seconds were heard since the last report, for the server's listening
         * statistics: the time since then while it was playing, never more than [MOST_HEARD_S].
         */
        fun listenedSeconds(wasPlaying: Boolean, sinceMs: Long, nowMs: Long): Double =
            if (!wasPlaying) 0.0 else ((nowMs - sinceMs).coerceAtLeast(0) / 1000.0).coerceAtMost(MOST_HEARD_S)

        /**
         * Where a play starts from the place the server gave: there, unless that is at the very
         * end, as for an item heard through, which starts again from the beginning.
         */
        fun startOf(placeMs: Long, durationMs: Long): Long = if (durationMs > 0 && placeMs >= durationMs - END_MS) 0 else placeMs

        /** How near its end a place counts as the end. */
        const val END_MS = 5_000L

        /** An episode's key split into its podcast's id and its own; null for a key that is not one. */
        fun episodeKey(key: String): Pair<String, String>? {
            val at = key.indexOf('/')
            if (at <= 0 || at == key.lastIndex) return null
            return key.substring(0, at) to key.substring(at + 1)
        }

        /**
         * A file's full address. The server names its files by path from its root, without any
         * path it lives under, so that path is put in front; a full address is taken as it is.
         */
        fun fileUrl(base: HttpUrl, contentUrl: String): HttpUrl? = when {
            contentUrl.isBlank() -> null
            "://" in contentUrl -> contentUrl.toHttpUrlOrNull()
            else -> (base.toString().trimEnd('/') + "/" + contentUrl.trimStart('/')).toHttpUrlOrNull()
        }

        /** Whether [url] is on the server at [base], so a token for it may go there. */
        fun sameServer(url: HttpUrl, base: HttpUrl): Boolean = url.scheme == base.scheme && url.host == base.host && url.port == base.port
    }
}
