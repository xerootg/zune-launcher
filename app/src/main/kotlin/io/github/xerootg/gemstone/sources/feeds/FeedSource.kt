package io.github.xerootg.gemstone.sources.feeds

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Episode
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.LocalLibrary
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.PlayReport
import io.github.xerootg.gemstone.media.Podcast
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Stream
import io.github.xerootg.gemstone.media.Track
import io.github.xerootg.gemstone.sources.ServerAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Something that keeps the subscriptions in step elsewhere, told whenever they or a place in an episode change here. */
interface FeedSync {
    /** Names the account and device, so a different one starts its record over. */
    val key: String

    /** Something changed here worth telling the server about soon. */
    fun changed()
}

/** One feed subscribed to, as the subscriptions page lists it. */
data class Subscribed(val url: String, val title: String)

/**
 * Podcasts subscribed to by pasting a feed address, kept on this phone: the shows in name
 * order, each one's episodes newest first, played straight from the feed's own files, each
 * episode carrying on from where it was left. Feeds are read again when the podcasts page opens
 * (those not read for a while) or is pulled down (all of them); never on a timer.
 *
 * Ids name feeds and episodes by a short hash of their addresses, never the addresses, and the
 * file and picture addresses are given out late (see [LateAddress]): a private feed's address
 * is as good as a password, and ids and queued items can be read by other apps.
 *
 * A feed that cannot be read keeps the episodes it had; the subscriptions page says which and
 * why ([troubles]), and when no feed at all could be read the source says so like a server.
 * At most one [FeedSync] at a time is told of changes.
 */
class FeedSource internal constructor(
    internal val store: FeedStore,
    private val fetcher: FeedFetcher,
    private val warn: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : MediaSource {
    override val name = NAME
    override val shelves = setOf(Shelf.Podcasts)
    override val revision: StateFlow<Int> = store.revision

    private val _access = MutableStateFlow(SourceAccess(audio = true, video = false))
    override val access: StateFlow<SourceAccess> = _access

    /** The art addresses of the pictures whose address changed, so only those remembered are let go. */
    val pictureChanges: Flow<Set<String>> = store.pictures.map { keys -> keys.mapTo(HashSet()) { LateAddress.art(NAME, it) } }

    private val _troubles = MutableStateFlow<Map<String, SourceTrouble>>(emptyMap())

    /** Why each feed that could not be read last time could not, by its address. */
    val troubles: StateFlow<Map<String, SourceTrouble>> = _troubles

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = Mutex()
    private val fetching = Semaphore(AT_ONCE)

    @Volatile
    private var sync: FeedSync? = null

    /** Where each episode playing now began being heard, by its id's key, for the sync server. */
    private val started = HashMap<String, Long>()

    // When each episode's place was last written, by its id's key; guarded by [started].
    private val savedAt = HashMap<String, Long>()

    // Episodes just heard to their end, by their id's key; guarded by [started]. The player's
    // report of where it stopped comes after it says an item was heard through, and a feed's
    // stated length often runs past the real file's end, so that place would read as unfinished.
    private val heardOut = HashSet<String>()

    /**
     * Starts telling [sync] about changes; what was recorded for another account is let go. When
     * the phone is too full to write that, it is told anyway: each round starts by trying again.
     */
    fun attach(sync: FeedSync) {
        saving { store.beginSync(sync.key) }
        this.sync = sync
        sync.changed()
    }

    /** Stops telling [sync] about changes, keeping what is waiting for it should it come back. */
    fun detach(sync: FeedSync) {
        if (this.sync === sync) this.sync = null
    }

    /** Forgets what was waiting for the account [key]: it was signed out of. */
    fun forgetSync(key: String) {
        saving { store.endSync(key) }
    }

    /** The feeds subscribed to, in name order; null when the phone's storage could not be read. */
    suspend fun subscribed(): List<Subscribed>? = withContext(Dispatchers.IO) {
        shows()?.sortedBy { LocalLibrary.sortKey(titleOf(it)) }?.map { Subscribed(it.url, titleOf(it)) }
    }

    // The subscriptions, or null when the file they are kept in could not be read; every caller
    // that is not inside a write has nothing to throw to but the app itself.
    private fun shows(): List<Subscription>? = try {
        store.subscriptions()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        warn("feeds could not be read: ${e.javaClass.simpleName}")
        null
    }

    /**
     * Subscribes to the feed at the address [typed], read once now to prove it is a feed. Null
     * when it worked, otherwise the one line that says why not. A web page that names its feed
     * subscribes to that feed. The links podcast sites give to hand a feed to an app (feed:,
     * itpc:, pcast:, podcast:) are taken as the web address they wrap.
     */
    suspend fun subscribe(typed: String): String? = withContext(Dispatchers.IO) { subscribeNow(typed) }

    private suspend fun subscribeNow(typed: String): String? {
        val text = typed.trim().replace(APP_LINK, "")
        if (text.isEmpty() || text.any(Char::isWhitespace)) return ServerAddress.BAD_ADDRESS
        val address = (if ("://" in text) text else "https://$text").toHttpUrlOrNull() ?: return ServerAddress.BAD_ADDRESS
        val shows = shows() ?: return NOT_READ
        if (shows.any { it.url == address.toString() }) return ALREADY
        val read = try {
            fetcher.fetch(address.toString()) as? Fetched.Read ?: return NOT_A_FEED
        } catch (e: FeedException) {
            warn(e.message.orEmpty())
            return when {
                e.notAFeed -> NOT_A_FEED
                e.trouble == SourceTrouble.Unreachable && ServerAddress.guessedHttps(text) -> ServerAddress.NO_HTTPS
                else -> lineFor(e.trouble)
            }
        }
        val url = read.address.toString()
        val added = saving { store.subscribe(url, read.feed, read.etag, read.modified) } ?: return NOT_SAVED
        if (!added) return ALREADY
        sync?.changed()
        return null
    }

    /** Unsubscribes from the feed at [url]. Null when it worked, otherwise the one line that says why not. */
    suspend fun unsubscribe(url: String): String? = withContext(Dispatchers.IO) {
        saving { store.unsubscribe(url) } ?: return@withContext NOT_SAVED
        _troubles.update { it - url }
        // With nothing left to read, nothing is failing.
        if (shows()?.isEmpty() == true) _access.value = SourceAccess(audio = true, video = false)
        sync?.changed()
        null
    }

    // What [write] gave, or null when the phone's storage would not take the change; nothing
    // changed then, so it can be tried again. Every write that can come from a background job
    // goes through here: a full phone must never crash the launcher or the player.
    private inline fun <T : Any> saving(write: () -> T): T? = try {
        write()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        warn("feeds could not be saved: ${e.javaClass.simpleName}")
        null
    }

    /** Reads the feeds a sync server just subscribed this phone to, so their episodes show. */
    internal fun readNew(urls: List<String>) {
        if (urls.isEmpty()) return
        scope.launch {
            // After any round already running, so no feed is read twice at once.
            refreshing.withLock {
                val shows = shows() ?: return@withLock
                coroutineScope { shows.filter { it.url in urls }.map { async { read(it) } }.awaitAll() }
                store.announceHeld()
            }
        }
    }

    override fun freshen(shelf: Shelf, force: Boolean) {
        if (shelf != Shelf.Podcasts) return
        sync?.changed()
        scope.launch { readAll(force) }
    }

    // Reads every feed not read for a while, or all with [force], a few at a time, and tells the
    // pages once at the end. One round at a time: asked again while one runs, the running one is
    // enough. A feed that failed was not marked read, so it is always due: none due, none failing.
    private suspend fun readAll(force: Boolean) {
        if (!refreshing.tryLock()) return
        try {
            val now = clock()
            val shows = shows()
            if (shows == null) {
                _access.value = SourceAccess(audio = true, video = false, trouble = SourceTrouble.Failed)
                return
            }
            val due = try {
                shows.filter { force || now - it.refreshedAt > STALE_MS || !store.hasList(it.url) }
            } catch (e: Exception) {
                // A kept list that cannot even be looked for is read again like one never kept.
                warn("feeds could not be read: ${e.javaClass.simpleName}")
                shows
            }
            if (due.isEmpty()) {
                _access.value = SourceAccess(audio = true, video = false)
                return
            }
            val failed = coroutineScope { due.map { async { read(it) } }.awaitAll() }.filterNotNull()
            store.announceHeld()
            // Every feed failing the same way says more about the phone than the feeds: offline, say.
            val all = failed.size == due.size && failed.distinct().size == 1 && due.size == shows.size
            _access.value = SourceAccess(audio = true, video = false, trouble = failed.firstOrNull()?.takeIf { all })
        } finally {
            refreshing.unlock()
        }
    }

    // Reads one feed; null when that worked, otherwise why not. Without the episodes kept, or
    // with a kept list that no longer decodes, an unchanged answer would leave none to show, so
    // the feed is asked for whole.
    private suspend fun read(subscription: Subscription): SourceTrouble? = fetching.withPermit {
        val url = subscription.url
        try {
            val kept = store.feed(url) != null
            when (val fetched = fetcher.fetch(url, subscription.etag.takeIf { kept }, subscription.modified.takeIf { kept })) {
                is Fetched.Read -> store.refreshed(url, fetched.feed, fetched.etag, fetched.modified)
                Fetched.Unchanged -> store.unchanged(url)
            }
            _troubles.update { it - url }
            null
        } catch (e: FeedException) {
            warn(e.message.orEmpty())
            _troubles.update { it + (url to e.trouble) }
            e.trouble
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Anything else (storage full, a fault in reading) fails this feed only, never the app.
            warn("feed could not be read: ${e.javaClass.simpleName}")
            _troubles.update { it + (url to SourceTrouble.Failed) }
            SourceTrouble.Failed
        }
    }

    // Feeds have no music or video.
    override suspend fun artists() = emptyList<Artist>()

    override suspend fun albums(within: MediaId, limit: Int) = emptyList<Album>()

    override suspend fun albumPage(from: Int, count: Int) = emptyList<Album>()

    override suspend fun tracks(within: MediaId) = emptyList<Track>()

    override suspend fun trackPage(from: Int, count: Int) = emptyList<Track>()

    override suspend fun genres() = emptyList<Genre>()

    override suspend fun podcastPage(from: Int, count: Int): List<Podcast> {
        val kept = shows() ?: run {
            // Said on the podcasts page like a server that cannot be read; tapping it reads again.
            _access.value = SourceAccess(audio = true, video = false, trouble = SourceTrouble.Failed)
            return emptyList()
        }
        val shows = kept.sortedBy { LocalLibrary.sortKey(titleOf(it)) }
        return LocalLibrary.pageOf(shows, from, count).map { subscription ->
            val key = subscription.key
            Podcast(
                id = MediaId(name, MediaId.Kind.Podcast, key),
                title = titleOf(subscription),
                author = subscription.author,
                episodeCount = subscription.episodeCount,
                artwork = subscription.image?.let { LateAddress.art(name, key) },
                sortName = titleOf(subscription),
            )
        }
    }

    override suspend fun episodes(podcast: MediaId): List<Episode> {
        if (podcast.source != name || podcast.kind != MediaId.Kind.Podcast) return emptyList()
        val subscription = store.subscription(podcast.key) ?: return emptyList()
        // Subscribed by a sync server and not read yet: read it now, for the page waiting on it,
        // and tell the list of shows it now has episodes.
        if (store.feed(subscription.url) == null) {
            read(subscription)
            store.announceHeld()
        }
        val feed = store.feed(subscription.url) ?: return emptyList()
        val show = store.subscription(podcast.key) ?: subscription
        return feed.episodes.map { episodeOf(show, it) }
    }

    private fun episodeOf(show: Subscription, episode: FeedEpisode): Episode {
        val showKey = show.key
        val id = MediaId(name, MediaId.Kind.Episode, "$showKey/${episode.key}")
        val play = store.play(episode.url)
        return Episode(
            id = id,
            title = episode.title,
            show = titleOf(show),
            publishedMs = episode.publishedMs,
            durationMs = episode.durationMs.takeIf { it > 0 } ?: play?.durationMs ?: 0,
            artwork = when {
                episode.image != null -> LateAddress.art(name, id.key)
                show.image != null -> LateAddress.art(name, showKey)
                else -> null
            },
            uri = LateAddress.media(id),
            description = episode.description,
            resumeMs = play?.takeUnless { it.finished }?.positionMs ?: 0,
            finished = play?.finished == true,
        )
    }

    // The show and the episode an episode's id names; null for any other id, or one no longer listed.
    private fun find(id: MediaId): Pair<Subscription, FeedEpisode>? {
        if (id.source != name || id.kind != MediaId.Kind.Episode) return null
        val (showKey, episodeKey) = id.key.split('/').takeIf { it.size == 2 } ?: return null
        val show = store.subscription(showKey) ?: return null
        val episode = store.episode(show.url, episodeKey) ?: return null
        return show to episode
    }

    override suspend fun stream(id: MediaId): Stream? = find(id)?.let { Stream(it.second.url) }

    override suspend fun cover(artwork: String, sizePx: Int): Stream? {
        if (LateAddress.artSourceOf(artwork) != name) return null
        val key = LateAddress.artKeyOf(artwork) ?: return null
        val image = if ('/' in key) {
            find(MediaId(name, MediaId.Kind.Episode, key))?.second?.image
        } else {
            store.subscription(key)?.image
        }
        return image?.let(::Stream)
    }

    override suspend fun resumeMs(id: MediaId): Long? {
        val (_, episode) = find(id) ?: return null
        return store.play(episode.url)?.takeUnless { it.finished }?.positionMs ?: 0
    }

    override suspend fun report(id: MediaId, report: PlayReport) {
        val (show, episode) = find(id) ?: return
        val now = clock()
        val durationMs = episode.durationMs.takeIf { it > 0 } ?: store.play(episode.url)?.durationMs ?: 0
        val (from, save) = synchronized(started) {
            if (report.stage == PlayReport.Stage.Started) {
                heardOut.remove(id.key)
                started[id.key] = report.positionMs
            } else if (id.key in heardOut) {
                // Heard through already: the place at the end stands until the episode starts again.
                if (report.stage == PlayReport.Stage.Stopped) heardOut.remove(id.key)
                return
            }
            val stopped = report.stage == PlayReport.Stage.Stopped
            val from = (if (stopped) started.remove(id.key) else started[id.key]) ?: report.positionMs
            val save = report.stage != PlayReport.Stage.Progress || report.paused || now - (savedAt[id.key] ?: 0) >= SAVE_EVERY_MS
            // A stop is always written, so nothing need be remembered about an episode no longer playing.
            if (stopped) savedAt.remove(id.key) else if (save) savedAt[id.key] = now
            from to save
        }
        if (report.stage == PlayReport.Stage.Started) return
        val finished = durationMs > 0 && report.positionMs >= durationMs - END_MS
        // A stop or a pause is worth showing on the pages; the write now and then while playing is not.
        val settled = report.stage == PlayReport.Stage.Stopped || report.paused
        place(show, episode, PlayState(report.positionMs, durationMs, finished, now), from, save, announce = settled)
        if (settled) sync?.changed()
    }

    override suspend fun played(id: MediaId) {
        val (show, episode) = find(id) ?: return
        // A length the feed never gave is taken as the last place reported, the nearest to the end
        // known, so the sync server hears a play to the end rather than one at the start.
        val last = store.play(episode.url)
        val durationMs = episode.durationMs.takeIf { it > 0 } ?: last?.durationMs?.takeIf { it > 0 } ?: last?.positionMs ?: 0
        // Heard through: nothing more is kept about this play.
        val from = synchronized(started) {
            heardOut += id.key
            savedAt.remove(id.key)
            started.remove(id.key)
        } ?: 0
        val heard = PlayState(durationMs, durationMs, finished = true, at = clock())
        place(show, episode, heard, from, save = true, announce = true)
        sync?.changed()
    }

    // Sets where the owner is in [episode]. Too full to write, the place is still held, so the
    // pages show it and the next write that works keeps it.
    private fun place(show: Subscription, episode: FeedEpisode, play: PlayState, from: Long, save: Boolean, announce: Boolean) {
        if (!save) return store.setPlay(show.url, episode, play, from, save = false)
        saving { store.setPlay(show.url, episode, play, from, save = true, announce = announce) } ?: store.setPlay(show.url, episode, play, from, save = false)
    }

    companion object {
        const val NAME = "feeds"
        const val LABEL = "podcast feeds"
        const val ALREADY = "already subscribed to that feed"
        const val NOT_A_FEED = "that address is not a podcast feed"
        const val NOT_SAVED = "could not save that on this phone: its storage may be full; try again"
        const val NOT_READ = "could not read your subscriptions on this phone; try again"

        /** How long a feed read is trusted when the podcasts page opens. */
        const val STALE_MS = 15 * 60 * 1000L

        /** How many feeds are read at once. */
        const val AT_ONCE = 4

        /** How often a playing episode's place is written to storage. */
        const val SAVE_EVERY_MS = 60_000L

        /** How near its end an episode counts as heard. */
        const val END_MS = 5_000L

        // The schemes of links that hand a feed to a podcast app, with the slashes after them.
        private val APP_LINK = Regex("^(feed|itpc|pcast|podcast):(//)?", RegexOption.IGNORE_CASE)

        /** The one line for a feed that cannot be read. */
        fun lineFor(trouble: SourceTrouble): String = when (trouble) {
            SourceTrouble.Offline -> "offline: not read, the phone has no network"
            SourceTrouble.Unreachable -> "cannot reach that address: check it and that the phone is online"
            SourceTrouble.Untrusted -> "the feed's certificate is not trusted by this phone"
            else -> "the feed's address answered with an error, or the feed is too large"
        }

        /** The one line for when every feed failed the same way, which says more about the phone than the feeds. */
        fun everyFeedLine(trouble: SourceTrouble): String = when (trouble) {
            SourceTrouble.Offline -> "offline: the feeds are read again once the phone has a network"
            SourceTrouble.Unreachable -> "cannot reach any feed: check that the phone is online"
            SourceTrouble.Untrusted -> "no feed's certificate is trusted by this phone"
            else -> "every feed answered with an error"
        }

        private fun titleOf(subscription: Subscription) =
            subscription.title.ifEmpty { subscription.url.toHttpUrlOrNull()?.host ?: subscription.url }
    }
}
