package io.github.xerootg.gemstone.sources.feeds

import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Named texts kept on the phone; files there, a map in tests. */
interface Blobs {
    fun read(name: String): String?

    /** Whether a text named [name] is kept, without reading it. */
    fun has(name: String): Boolean

    /** Writes [text] whole, or removes it when null. */
    fun write(name: String, text: String?)

    /** The names of every text kept; none for a store that cannot say. */
    fun names(): List<String> = emptyList()
}

/**
 * Each text a file in [dir], written whole or not at all, so a write cut short leaves the last one.
 * Every read and write of one file goes under one lock for that file, shared by every instance:
 * reading a file mid-write would otherwise let the reader's recovery undo the writer's work, and
 * the settings export reads these files beside the stores that write them.
 */
class FileBlobs(private val dir: File) : Blobs {
    override fun read(name: String): String? = locked(name) {
        try {
            it.readFully().toString(Charsets.UTF_8)
        } catch (e: FileNotFoundException) {
            null
        }
    }

    override fun has(name: String) = locked(name) { it.baseFile.exists() }

    override fun write(name: String, text: String?) = locked(name) { file ->
        if (text == null) return@locked file.delete()
        dir.mkdirs()
        val out = file.startWrite()
        try {
            out.write(text.toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    // A file being written whole leaves a backup or a new copy beside it for a moment: only the names themselves count.
    override fun names(): List<String> = dir.list()?.filter { !it.endsWith(".bak") && !it.endsWith(".new") }.orEmpty()

    private fun <T> locked(name: String, use: (AtomicFile) -> T): T {
        val file = File(dir, name)
        return synchronized(locks.computeIfAbsent(file.absolutePath) { Any() }) { use(AtomicFile(file)) }
    }

    private companion object {
        val locks = ConcurrentHashMap<String, Any>()
    }
}

/**
 * The podcasts subscribed to by feed address, where the owner is in each episode, and what is
 * waiting to go to a sync server, kept in [state]; each feed's episodes as last read are kept
 * apart in [lists], outside backups, since they can always be read again.
 *
 * Read lazily, on first use, which is always off the main thread. Every change is written at
 * once except a playing episode's place, which is written now and then and whenever it stops
 * (see [setPlay]). Only the few episode lists last used are held in memory. Changes are recorded for sync only while an account is syncing ([beginSync]),
 * so a phone that never syncs keeps no growing list of them.
 */
internal class FeedStore(private val state: Blobs, private val lists: Blobs, private val clock: () -> Long) {
    private val lock = Any()
    private var loaded: FeedState? = null

    // The lists last used, by their feed's key; a list not kept is held as null so it is not looked for again.
    private val feeds = object : LinkedHashMap<String, Kept?>(HELD, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Kept?>) = size > HELD
    }

    /** One feed's episode list, with its episodes by their keys, worked out once when first asked. */
    private class Kept(val feed: Feed) {
        val byKey by lazy { feed.episodes.associateBy { it.key } }
    }

    private val _revision = MutableStateFlow(0)

    // Never full: a picture changing is rare, and one not let go would show the old one for good.
    private val _pictures = MutableSharedFlow<Set<String>>(extraBufferCapacity = Int.MAX_VALUE)

    /**
     * The pictures whose address changed, each named by the key its art address carries: a
     * show's [Subscription.key], or an episode's show and episode keys, so only those remembered
     * are let go.
     */
    val pictures: SharedFlow<Set<String>> = _pictures

    /** Goes up when anything a page shows has changed: subscriptions, episodes, or where the owner is. */
    val revision: StateFlow<Int> = _revision

    private fun now(): FeedState = loaded ?: read().also { loaded = it }

    // A state file that could not be decoded nor set aside yet; guarded by [lock]. No change is
    // written over it until it has been.
    private var unsetAside: String? = null

    private fun read(): FeedState {
        val text = state.read(STATE) ?: return FeedState()
        return try {
            json.decodeFromString(FeedState.serializer(), text)
        } catch (e: Exception) {
            // Undecodable means nothing kept, so the page still works; the file is set aside first,
            // as the next change would write over it and every subscription would be gone for good.
            unsetAside = text
            runCatching { setAside() }
            FeedState()
        }
    }

    // Places of playing episodes not written yet, by their file's address; guarded by [lock]. Kept
    // apart so the report made every second while playing does not copy every place kept.
    private val unsaved = HashMap<String, PlayState>()

    private fun change(announce: Boolean = true, update: (FeedState) -> FeedState) = synchronized(lock) {
        // Unwritten places go out with the next write of anything, so none is lost when the app stops.
        if (unsaved.isNotEmpty()) {
            loaded = now().let { it.copy(plays = pruned(it.plays + unsaved)) }
            unsaved.clear()
        }
        val before = now()
        val next = update(before)
        if (next === before) return@synchronized
        // Written before it is taken as the state, so a change that could not be saved can be tried again.
        setAside()
        state.write(STATE, json.encodeToString(FeedState.serializer(), next))
        loaded = next
        if (announce) _revision.update { it + 1 }
    }

    private fun setAside() {
        val text = unsetAside ?: return
        state.write(SET_ASIDE, text)
        unsetAside = null
    }

    // Lists read afresh that pages have not been told of yet.
    private val held = AtomicBoolean(false)

    /** Tells pages of the episode lists read afresh since they were last told, if any. */
    fun announceHeld() {
        if (held.getAndSet(false)) _revision.update { it + 1 }
    }

    fun subscriptions(): List<Subscription> = synchronized(lock) { now().subscriptions }

    /**
     * The subscription whose [keyOf] is [key] now or, failing that, under an address it had
     * before: a show whose address is now [key] is the one meant, even when another show once
     * answered to it.
     */
    fun subscription(key: String): Subscription? = synchronized(lock) {
        val shows = now().subscriptions
        shows.firstOrNull { it.key == key } ?: shows.firstOrNull { key in it.formerKeys }
    }

    /** The feed's episodes as last read, or null when it has not been read yet. */
    fun feed(url: String): Feed? = kept(url)?.feed

    /** The episode of the feed at [url] whose file's address has the key [key]. */
    fun episode(url: String, key: String): FeedEpisode? = kept(url)?.byKey?.get(key)

    /**
     * Whether the feed's episode list is kept, without reading it. A subscription that was
     * read can still have lost its list: lists are left out of a move to a new phone.
     */
    fun hasList(url: String): Boolean = synchronized(lock) {
        val key = keyOf(url)
        // A list already found unreadable counts as none, even while its file is still there.
        if (feeds.containsKey(key)) feeds[key] != null else lists.has(listName(url))
    }

    private fun kept(url: String): Kept? = synchronized(lock) {
        val key = keyOf(url)
        if (feeds.containsKey(key)) return@synchronized feeds[key]
        val read = try {
            lists.read(listName(url))?.let { Kept(json.decodeFromString(Feed.serializer(), it)) }
        } catch (e: Exception) {
            null
        }
        read.also { feeds[key] = it }
    }

    /** Subscribes to [url], read as [feed]; false when already subscribed. */
    fun subscribe(url: String, feed: Feed, etag: String?, modified: String?): Boolean {
        var added = false
        change { now ->
            if (now.subscriptions.any { it.url == url }) return@change now
            added = true
            keep(url, feed)
            // Subscribed to before, its picture may still be remembered from then.
            _pictures.tryEmit(setOf(keyOf(url)))
            val subscription = Subscription(url, feed.title, feed.author, feed.image, etag, modified, clock(), episodeCount = feed.episodes.size)
            now.copy(subscriptions = now.subscriptions + subscription, sync = now.sync.recording { it.copy(added = it.added + url, removed = it.removed - url) })
        }
        return added
    }

    /** Unsubscribes from [url] and lets its episode list go; the places in its episodes stay, should it come back. */
    fun unsubscribe(url: String) = change { now ->
        forget(url)
        now.copy(subscriptions = now.subscriptions.filter { it.url != url }, sync = now.sync.recording { it.copy(added = it.added - url, removed = it.removed + url) })
    }

    /** The feed at [url] was read afresh as [feed]. Pages are not told yet: a round of reading tells them once, at its end ([announceHeld]). */
    fun refreshed(url: String, feed: Feed, etag: String?, modified: String?) = change(announce = false) { now ->
        val show = now.subscriptions.firstOrNull { it.url == url } ?: return@change now
        // Compared before the kept list is replaced, after which it would always match.
        val changed = changedEpisodePictures(url, feed)
        // A picture not given before was never asked for, so nothing remembered is wrong.
        if (show.image != null && !samePicture(show.image, feed.image)) changed += show.key
        if (changed.isNotEmpty()) _pictures.tryEmit(changed)
        keep(url, feed)
        held.set(true)
        val read = clock()
        now.copy(
            subscriptions = now.subscriptions.map {
                if (it.url != url) it else it.copy(title = feed.title, author = feed.author, image = feed.image, etag = etag, modified = modified, refreshedAt = read, episodeCount = feed.episodes.size)
            },
        )
    }

    // The art keys of the episodes kept from the last read of [url] that now have another picture.
    private fun changedEpisodePictures(url: String, feed: Feed): HashSet<String> {
        val changed = HashSet<String>()
        val before = kept(url)?.feed?.episodes?.associate { it.url to it.image } ?: return changed
        val show = keyOf(url)
        for (episode in feed.episodes) {
            val was = before[episode.url] ?: continue
            if (!samePicture(was, episode.image)) changed += "$show/${episode.key}"
        }
        return changed
    }

    /** The feed at [url] was asked for and had not changed. */
    fun unchanged(url: String) = change(announce = false) { now ->
        if (now.subscriptions.none { it.url == url }) return@change now
        now.copy(subscriptions = now.subscriptions.map { if (it.url == url) it.copy(refreshedAt = clock()) else it })
    }

    /** Where the owner is in the episode whose file is at [episode]. */
    fun play(episode: String): PlayState? = synchronized(lock) { unsaved[episode] ?: now().plays[episode] }

    /**
     * Sets where the owner is in [episode] of the feed at [podcast]. Written to storage only when
     * [save] (a stop, a pause, the end, or a while since the last write), and a play heard from
     * [startedMs] recorded for sync then; screens are told only when [announce], as the write made
     * now and then while playing changes nothing a page would show differently.
     */
    fun setPlay(podcast: String, episode: FeedEpisode, play: PlayState, startedMs: Long, save: Boolean, announce: Boolean = save) {
        if (!save) {
            synchronized(lock) { unsaved[episode.url] = play }
            return
        }
        change(announce) { now ->
            val pending = PendingPlay(podcast, episode.url, episode.guid, startedMs / 1000, play.positionMs / 1000, play.durationMs / 1000, play.at)
            now.copy(plays = pruned(now.plays + (episode.url to play)), sync = now.sync.recording { it.copy(plays = it.plays + (episode.url to pending)) })
        }
    }

    // ---- Sync, for the one account syncing at a time.

    fun sync(): SyncState = synchronized(lock) { now().sync }

    /**
     * Starts recording changes for [account]. A different account than last time starts over:
     * the server's timestamps mean nothing to it, and every subscription here is news to it.
     */
    fun beginSync(account: String) = change(announce = false) { now ->
        if (now.sync.account == account) now else now.copy(sync = SyncState(account = account, added = now.subscriptions.mapTo(LinkedHashSet()) { it.url }))
    }

    /** Stops recording changes for [account] and forgets what was waiting for it: it was signed out of. */
    fun endSync(account: String) = change(announce = false) { now ->
        if (now.sync.account == account) now.copy(sync = SyncState()) else now
    }

    /**
     * What the server says changed in the subscriptions since last asked, at its timestamp
     * [since]. A change made here and not yet sent is newer, and wins. Returns the addresses
     * newly subscribed to, which have no episodes until they are read.
     */
    fun remoteSubscriptions(added: List<String>, removed: List<String>, since: Long): List<String> {
        val fresh = ArrayList<String>()
        var dropped = false
        // Pages are told only when the list changed; most rounds bring nothing new.
        change(announce = false) { now ->
            val pending = now.sync
            val have = now.subscriptions.mapTo(HashSet()) { it.url }
            val drop = removed.filter { it !in pending.added && it in have }.toSet()
            drop.forEach(::forget)
            dropped = drop.isNotEmpty()
            // Only web addresses: anything else could never be read, and would sit in the list failing.
            val add = added.filter { it.toHttpUrlOrNull() != null && it !in have && it !in pending.removed && it !in drop }.distinct()
            fresh += add
            if (drop.isEmpty() && add.isEmpty() && since == pending.subscriptionsSince) return@change now
            now.copy(
                subscriptions = now.subscriptions.filter { it.url !in drop } + add.map { Subscription(it) },
                sync = pending.copy(subscriptionsSince = since),
            )
        }
        if (dropped || fresh.isNotEmpty()) _revision.update { it + 1 }
        return fresh
    }

    /**
     * The server took [added] and [removed], and gave cleaned addresses for some ([rewrites], old
     * to new; an empty new address means it would not take that one). Its timestamp for the
     * upload is not taken as where to ask from next: another phone's change made between asking
     * and sending would be later than the last word heard and earlier than that, and so never
     * heard. Asking from the last word heard brings this phone's own changes back once, which
     * changes nothing. A renamed show keeps answering to its old key, so episodes already queued
     * and pages already open still find it.
     */
    fun subscriptionsSent(added: Set<String>, removed: Set<String>, rewrites: Map<String, String>) = change { now ->
        val renamed = rewrites.filter { (old, new) -> new.isNotBlank() && new != old }
        // The kept list moves to the new name, so the show keeps its episodes without reading its feed again.
        for ((old, new) in renamed) {
            lists.read(listName(old))?.let { lists.write(listName(new), it) }
            lists.write(listName(old), null)
            feeds.remove(keyOf(old))
        }
        val moved = now.subscriptions.map { sub -> renamed[sub.url]?.let { sub.copy(url = it, formerKeys = sub.formerKeys + sub.key) } ?: sub }
        // Renamed onto an address already subscribed to, the two become one show answering to every key either had.
        val shows = moved.groupBy { it.url }.values.map { same -> if (same.size == 1) same[0] else same[0].copy(formerKeys = same.flatMapTo(LinkedHashSet()) { it.formerKeys }) }
        // Plays waiting to go up name their show the way the server now does.
        val plays = now.sync.plays.mapValues { (_, play) -> renamed[play.podcast]?.let { play.copy(podcast = it) } ?: play }
        now.copy(
            subscriptions = shows,
            sync = now.sync.copy(added = now.sync.added - added, removed = now.sync.removed - removed, plays = plays),
        )
    }

    /** The plays waiting to be sent, oldest first. */
    fun pendingPlays(): List<PendingPlay> = synchronized(lock) { now().sync.plays.values.sortedBy { it.at } }

    /** The server took [sent]; any of them played on since stays to be sent again. */
    fun playsSent(sent: List<PendingPlay>) = change(announce = false) { now ->
        now.copy(sync = now.sync.copy(plays = now.sync.plays.filter { (episode, play) -> sent.none { it.episode == episode && it.at == play.at } }))
    }

    /**
     * What the server says about episodes, all of a round's word at once: where each was left, or
     * that it is new again. Each is taken only when it is of a show subscribed to here and newer
     * than what is known here, waiting to be sent included. Written once, and pages told once, and
     * only when anything was taken: a first round can bring an account's whole history.
     */
    fun remotePlays(heard: List<RemotePlay>) = change { now ->
        val shows = now.subscriptions.mapTo(HashSet()) { it.url }
        val plays = HashMap(now.plays)
        var taken = false
        for (word in heard) {
            if (word.podcast !in shows) continue
            val known = maxOf(plays[word.episode]?.at ?: Long.MIN_VALUE, now.sync.plays[word.episode]?.at ?: Long.MIN_VALUE)
            if (word.at <= known) continue
            // New again is kept as a place at the start with its time, so an older play heard later cannot undo it.
            plays[word.episode] = word.play ?: PlayState(durationMs = plays[word.episode]?.durationMs ?: 0, at = word.at)
            taken = true
        }
        if (taken) now.copy(plays = pruned(plays)) else now
    }

    /** Sets the timestamp of the episode actions heard so far. */
    fun actionsHeard(since: Long) = change(announce = false) { it.copy(sync = it.sync.copy(actionsSince = since)) }

    // Places are kept for episodes no longer listed too, should their show come back; only the
    // newest are kept, so the file does not grow without end.
    private fun pruned(plays: Map<String, PlayState>): Map<String, PlayState> =
        if (plays.size <= MOST_PLAYS) plays else plays.entries.sortedByDescending { it.value.at }.take(MOST_PLAYS).associate { it.key to it.value }

    private fun SyncState.recording(change: (SyncState) -> SyncState) = if (account == null) this else change(this)

    private fun keep(url: String, feed: Feed) {
        feeds[keyOf(url)] = Kept(feed)
        lists.write(listName(url), json.encodeToString(Feed.serializer(), feed))
    }

    private fun forget(url: String) {
        feeds.remove(keyOf(url))
        lists.write(listName(url), null)
    }

    private fun listName(url: String) = "feed-${keyOf(url)}.json"

    companion object {
        /** The subscriptions, places in episodes and what waits for sync, as one file. */
        internal const val STATE = "feeds.json"

        /** Where a state file that could not be decoded is kept, rather than lost. */
        const val SET_ASIDE = "feeds.json.bad"

        /** How many episode lists are held in memory. */
        private const val HELD = 4

        /** How many episodes' places are kept. */
        const val MOST_PLAYS = 2_000
        private val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

        /**
         * Whether two picture addresses name the same picture. One that differs only after a
         * "?" or "#" is the same file asked for another way (a fresh token, a cache buster), so
         * a remembered copy of it stays.
         */
        fun samePicture(a: String?, b: String?): Boolean = a?.let(::withoutQuery) == b?.let(::withoutQuery)

        private fun withoutQuery(address: String) = address.substringBefore('#').substringBefore('?')

        /**
         * The short name of an address, used in ids and file names instead of the address
         * itself: a private feed's address is a password of sorts, and ids reach the media
         * session and the queue.
         */
        fun keyOf(url: String): String =
            MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    }
}
