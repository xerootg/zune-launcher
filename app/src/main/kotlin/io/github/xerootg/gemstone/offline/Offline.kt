package io.github.xerootg.gemstone.offline

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import io.github.xerootg.gemstone.data.StoredFiles
import io.github.xerootg.gemstone.media.CombinedSource
import io.github.xerootg.gemstone.media.KeptStreams
import io.github.xerootg.gemstone.media.LateStreamResolver
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.Playable
import io.github.xerootg.gemstone.media.Stream
import io.github.xerootg.gemstone.media.StreamShape
import io.github.xerootg.gemstone.media.streamHttp
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.sources.PreferenceValues
import io.github.xerootg.gemstone.sources.feeds.FileBlobs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors

/** How much room offline listening takes, in bytes: what plays is cached, what is kept stays, and what the phone has left. */
data class OfflineUsage(val cachedBytes: Long, val keptBytes: Long, val freeBytes: Long)

/**
 * Offline listening, at the level of the player, for every source whose items load late: what
 * plays is cached as it streams, and what the owner keeps is downloaded and stays. One store
 * holds both, under the app's private storage that backups leave out, filed by each item's own
 * late address (see [OfflineRules.keyOf]); the real, signed address is still made only inside
 * the player or the download, as each file loads, and goes nowhere.
 *
 * [library] is every source as one (the same the player reads); [accountIds] the saved accounts,
 * whose kept items go when the account does; [http] the app's client, whose connections streams
 * share. Made once, on the main thread, with the app.
 */
@OptIn(UnstableApi::class)
class Offline(
    context: Context,
    private val library: () -> CombinedSource,
    accountIds: Flow<Set<String>>,
    http: OkHttpClient,
    reach: StateFlow<Reach>,
) : KeptStreams {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val settings = OfflineSettings(PreferenceValues(context.getSharedPreferences(StoredFiles.OFFLINE, Context.MODE_PRIVATE)))
    private val store = KeptStore(FileBlobs(File(context.noBackupFilesDir, StoredFiles.KEPT_DIR)))

    /** Everything kept on the phone, and why. */
    val kept: StateFlow<KeptBook> = store.book

    private val evictor = KeepingEvictor(settings.cacheBytes.value) { key -> OfflineRules.itemOf(key)?.encoded?.let(store.book.value::isKept) == true }
    private val database = StandaloneDatabaseProvider(context)
    private val cache = SimpleCache(File(context.noBackupFilesDir, "media"), evictor, database)

    // How every stream is opened from the network; see [streamHttp] for where its sign-in may go.
    private val http = streamHttp(http)

    // Reads an item's files from its source, asking for each real address only as it opens.
    private fun fromSource() = ResolvingDataSource.Factory(DefaultDataSource.Factory(context, http), LateStreamResolver(library, this))

    /** Runs kept items' downloads; the keep service shows them and keeps the app alive meanwhile. */
    val downloads: DownloadManager = DownloadManager(context, database, cache, NamelessDataSourceFactory(fromSource()), Executors.newFixedThreadPool(DOWNLOAD_THREADS)).apply {
        maxParallelDownloads = PARALLEL_DOWNLOADS
        requirements = Requirements(OfflineRules.requirementsFor(settings.mobileData.value))
    }

    private val _states = MutableStateFlow<Map<String, KeepState>>(emptyMap())

    /** How keeping each kept item goes, by its id. */
    val states: StateFlow<Map<String, KeepState>> = _states

    /** Whether the phone has any network now; lists then fall back on what is kept only when it has none, or their source cannot be reached. */
    val online: StateFlow<Boolean> = reach.map { it != Reach.None }.stateIn(scope, SharingStarted.Eagerly, reach.value != Reach.None)

    private var watching: Job? = null

    // Counts readings of the states, on the main thread; see [refreshStates].
    private var reading = 0

    init {
        scope.launch {
            store.load()
            // Only now can the cache tell kept items from those only played.
            evictor.holding = false
            settings.cacheBytes.collect { bytes ->
                evictor.limitBytes = bytes
                trim()
            }
        }
        scope.launch {
            store.load()
            withContext(Dispatchers.Main) { refreshStates() }
        }
        scope.launch(Dispatchers.Main) {
            settings.mobileData.collect { downloads.requirements = Requirements(OfflineRules.requirementsFor(it)) }
        }
        scope.launch {
            // Only an account that was there and went counts, as the accounts are all read at the start.
            var before: Set<String>? = null
            accountIds.collect { now ->
                before?.minus(now)?.forEach { gone -> removeIds(store.change { it.removeSource(gone) }) }
                before = now
            }
        }
        downloads.addListener(Listening())
    }

    /**
     * The player's way of loading: an audio item's files through the store, filling it as they
     * stream and read back from it when there; anything else straight from where it is.
     */
    fun playerDataSource(): DataSource.Factory {
        val source = fromSource()
        val cached = CacheDataSource.Factory()
            .setCache(cache)
            .setCacheKeyFactory(ItemKeys)
            .setUpstreamDataSourceFactory(NamelessDataSourceFactory(source))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return RoutingDataSourceFactory(cached, source, ::sourceThere)
    }

    /**
     * The player's [KeptStreams]: this, so a kept or fully cached item plays without asking its
     * source, and nothing of an item whose source is switched off plays.
     */
    override fun shapeToPlay(id: MediaId, ask: () -> Stream?): StreamShape {
        if (!OfflineRules.keepable(id)) return StreamShape.of(ask())
        val stored = storedShape(id)
        val complete = stored != null && OfflineRules.complete(id, stored, ::fullyCached)
        return OfflineRules.shapeToPlay(stored, storedRevision(id), complete, sourceThere(id), ask) { forget(id, null) }
            ?: throw FileNotFoundException("its source is switched off")
    }

    /**
     * Notes how an audio item's stream is made up (its files' lengths, and that it is plain files)
     * and which copy of the item it is, beside its first file in the store, so it can be read from
     * the phone later. A kept item in several files then has the rest of its files downloaded too.
     * A copy other than the one partly on the phone is not joined to it: what is there is let go
     * and the load fails with [StreamChanged], to be tried again from the start.
     */
    override fun noteStream(id: MediaId, stream: Stream) {
        if (!OfflineRules.keepable(id) || stream.type != null) return
        val revision = storedRevision(id)
        if (OfflineRules.changed(revision, stream.revision)) {
            forget(id, stream.revision)
            throw StreamChanged()
        }
        val shape = StreamShape.of(stream)
        val notes = ContentMetadataMutations()
        var changed = false
        if (storedShape(id) != shape) {
            notes.set(PARTS, OfflineRules.encodeParts(shape.partsMs))
            changed = true
        }
        if (stream.revision != null && stream.revision != revision) {
            notes.set(REVISION, stream.revision)
            changed = true
        }
        if (changed) {
            try {
                cache.applyContentMetadataMutations(OfflineRules.keyOf(id), notes)
            } catch (e: Exception) {
                Log.w(TAG, "cannot note how an item is made up: ${e.javaClass.simpleName}")
            }
        }
        if (store.book.value.isKept(id.encoded) && OfflineRules.partsOf(shape) > 1) {
            val missing = missingParts(id, OfflineRules.partsOf(shape))
            main.post { ask(id, missing, start = false) }
        }
    }

    /**
     * Lets go of every file of [id] on the phone, as its source now offers another copy of it,
     * whose [revision] (when known) is noted in its place. A kept item is downloaded again from
     * the start: its download is removed and asked for anew, as one under way would otherwise go
     * on from where it was and leave the start missing.
     */
    private fun forget(id: MediaId, revision: String?) {
        val keys = keysOf(id)
        keys.forEach(cache::removeResource)
        try {
            val notes = ContentMetadataMutations().remove(PARTS)
            if (revision != null) notes.set(REVISION, revision) else notes.remove(REVISION)
            cache.applyContentMetadataMutations(OfflineRules.keyOf(id), notes)
        } catch (e: Exception) {
            Log.w(TAG, "cannot note which copy an item is: ${e.javaClass.simpleName}")
        }
        if (!store.book.value.isKept(id.encoded)) return
        main.post {
            if (!store.book.value.isKept(id.encoded)) return@post
            for (key in keys) {
                downloads.removeDownload(key)
                downloads.addDownload(requestOf(key))
            }
        }
    }

    private fun sourceThere(id: MediaId) = id.source in library().names.value

    /**
     * Keeps [items] on the phone, as the members of [group] when they are kept as one (an album,
     * a playlist, a podcast), and starts downloading what is not there yet. Items that are not
     * audio from a source that loads late (the phone's own songs, say) are passed over.
     */
    fun keep(items: List<Playable>, group: KeptGroup? = null) {
        val keepable = items.filter { OfflineRules.keepable(it.id) && OfflineRules.keyFor(it.uri) != null }
        if (keepable.isEmpty()) return
        scope.launch {
            store.change { it.keep(keepable.map(KeptItem::of), group) to Unit }
            // A kept item tried again starts from a clean slate, so a failure left in the index does not stand.
            val missing = keepable.map { it.id to missingParts(it.id, partsOf(it.id), again = true) }
            withContext(Dispatchers.Main) {
                missing.forEach { (id, keys) -> ask(id, keys, start = true) }
                refreshStates()
            }
            trim()
        }
    }

    /** Takes [key] off the phone: a kept group (what nothing else keeps of it), or one item. */
    fun remove(key: String) {
        scope.launch { removeIds(store.change { it.remove(key) }) }
    }

    /**
     * Tries again every member of the kept group [key] whose download failed: their failures are
     * cleared and their downloads asked for anew. The group itself is left as it is, so its order
     * stays the album's.
     */
    fun retryFailed(key: String) {
        val failed = store.book.value.groups[key]?.members.orEmpty().filter { _states.value[it] is KeepState.Failed }
        if (failed.isEmpty()) return
        scope.launch {
            store.change { book -> failed.fold(book) { kept, id -> kept.failed(id, null) } to Unit }
            val missing = failed.mapNotNull(MediaId::decode).map { it to missingParts(it, partsOf(it), again = true) }
            withContext(Dispatchers.Main) {
                missing.forEach { (id, keys) -> ask(id, keys, start = true) }
                refreshStates()
            }
        }
    }

    /** Empties the automatic cache; kept items stay. */
    fun clearCache() {
        scope.launch {
            store.load()
            val book = store.book.value
            for (key in cache.keys) {
                if (OfflineRules.itemOf(key)?.encoded?.let(book::isKept) != true) cache.removeResource(key)
            }
        }
    }

    /** How much room the store takes now, read off the main thread. */
    suspend fun usage(): OfflineUsage = withContext(Dispatchers.IO) {
        store.load()
        val book = store.book.value
        val kept = cache.keys.filter { OfflineRules.itemOf(it)?.encoded?.let(book::isKept) == true }.sumOf { key -> cache.getCachedSpans(key).sumOf { it.length } }
        val free = try {
            StatFs(context.noBackupFilesDir.path).availableBytes
        } catch (e: IllegalArgumentException) {
            0L
        }
        OfflineUsage(cache.cacheSpace - kept, kept, free)
    }

    /** How keeping a group goes as a whole, from its members' states; null when nothing of it is kept. */
    fun groupState(key: String): KeepState? {
        val members = store.book.value.groups[key]?.members ?: return null
        val states = members.mapNotNull { _states.value[it] }
        return when {
            states.isEmpty() -> KeepState.Queued
            states.all { it == KeepState.Kept } -> KeepState.Kept
            else -> states.firstOrNull { it is KeepState.Failed }
                ?: states.firstOrNull { it is KeepState.Waiting }
                ?: KeepState.Getting(states.sumOf { if (it == KeepState.Kept) 100 else (it as? KeepState.Getting)?.percent ?: 0 } / states.size)
        }
    }

    // The keys of [id]'s first [count] files that need asking for: those the download index does
    // not hold, those being removed, a failed one only when tried [again] (the owner keeping or
    // retrying it, not a file found by the way), and one the index calls
    // done whose file is no longer on the phone. Reads the index and the store, so off the main
    // thread, where the store may be busy opening.
    private fun missingParts(id: MediaId, count: Int, again: Boolean = false): List<String> {
        if (!store.book.value.isKept(id.encoded)) return emptyList()
        return List(count) { OfflineRules.keyOf(id, it) }.filter { key ->
            val have = try {
                downloads.downloadIndex.getDownload(key)
            } catch (e: Exception) {
                Log.w(TAG, "cannot read a download: ${e.javaClass.simpleName}")
                return@filter false
            }
            OfflineRules.needsAsking(have?.state, again, gone = have?.state == Download.STATE_COMPLETED && !onPhone(key))
        }
    }

    // Asks for the downloads of [keys], files of [id]; [start] also makes sure the keep service
    // runs, which is needed only when the owner keeps something, as the rest of an item's files
    // are asked for while it already does. On the main thread, where the download manager is
    // used, and only while [id] is still kept: a call posted before it was removed asks for
    // nothing. Says whether it asked for anything.
    private fun ask(id: MediaId, keys: List<String>, start: Boolean): Boolean {
        if (keys.isEmpty() || !store.book.value.isKept(id.encoded)) return false
        for (key in keys) {
            val request = requestOf(key)
            if (start) {
                try {
                    DownloadService.sendAddDownload(context, KeepService::class.java, request, false)
                } catch (e: IllegalStateException) {
                    // The app is not in front, so the service cannot be started now: the download
                    // is asked for, and the job scheduler starts the service when it may.
                    downloads.addDownload(request)
                    KeepService.startOrLater(context, downloads.requirements)
                }
            } else {
                downloads.addDownload(request)
            }
        }
        return true
    }

    // Brings the download index and the kept list together again, as the app may have stopped
    // between changing one and the other, or the kept list been unreadable. Asks for any kept
    // file the index does not hold, or holds as done with nothing on the phone (failed ones wait
    // to be tried again), and removes the downloads of items no longer kept, whose files the
    // cache may otherwise drop while the index still calls them done. Read off the main thread.
    private suspend fun reconcile() {
        store.load()
        val book = store.book.value
        val stray = try {
            buildList {
                downloads.downloadIndex.getDownloads().use { cursor ->
                    while (cursor.moveToNext()) {
                        val key = cursor.download.request.id
                        if (OfflineRules.itemOf(key)?.encoded?.let(book::isKept) != true) add(key)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "cannot read the downloads: ${e.javaClass.simpleName}")
            emptyList()
        }
        val missing = book.items.values.mapNotNull { item -> item.mediaId?.let { it to missingParts(it, partsOf(it)) } }
        withContext(Dispatchers.Main) {
            stray.forEach(downloads::removeDownload)
            var asked = false
            missing.forEach { (id, keys) -> asked = ask(id, keys, start = false) || asked }
            if (asked) KeepService.startOrLater(context, downloads.requirements)
        }
    }

    /**
     * Starts the keep service if kept items are still downloading, for when the launcher comes to
     * the front: from the background Android may not have let it start.
     */
    fun startIfPending() {
        if (downloads.isInitialized && downloads.currentDownloads.isNotEmpty()) KeepService.startOrLater(context, downloads.requirements)
    }

    // Named only by its late address, which is also its key: the persisted request holds nothing else.
    private fun requestOf(key: String) = DownloadRequest.Builder(key, key.toUri()).setCustomCacheKey(key).build()

    // Whether the index holds every one of [id]'s [count] files as done. Off the main thread.
    private fun allDone(id: MediaId, count: Int): Boolean = (0 until count).all { part ->
        try {
            downloads.downloadIndex.getDownload(OfflineRules.keyOf(id, part))?.state == Download.STATE_COMPLETED
        } catch (e: Exception) {
            false
        }
    }

    // How many files [id] is in, as far as the store knows.
    private fun partsOf(id: MediaId) = storedShape(id)?.let(OfflineRules::partsOf) ?: 1

    // The keys of every file of [id] the store knows of.
    private fun keysOf(id: MediaId) = List(partsOf(id)) { OfflineRules.keyOf(id, it) }

    // Removes the downloads and files of items no longer kept, then makes room if the cache is over.
    private suspend fun removeIds(ids: Set<String>) {
        if (ids.isEmpty()) return
        val keys = ids.mapNotNull(MediaId::decode).flatMap(::keysOf)
        withContext(Dispatchers.Main) {
            keys.forEach(downloads::removeDownload)
            refreshStates()
        }
        keys.forEach(cache::removeResource)
    }

    // Holds the automatic cache to its size again: after a new size, or when things stop being kept.
    private fun trim() = synchronized(cache) { evictor.trim(cache, 0) }

    private fun storedShape(id: MediaId): StreamShape? {
        val text = cache.getContentMetadata(OfflineRules.keyOf(id)).get(PARTS, null as String?) ?: return null
        return OfflineRules.decodeParts(text)?.let { StreamShape(null, it) }
    }

    private fun storedRevision(id: MediaId): String? = cache.getContentMetadata(OfflineRules.keyOf(id)).get(REVISION, null as String?)

    private fun fullyCached(key: String): Boolean {
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        return length > 0 && cache.isCached(key, 0, length)
    }

    // Whether a downloaded file is still on the phone: all of it where its length is known, and
    // something of it where it is not, so a file of unknown length is not downloaded over and over.
    private fun onPhone(key: String): Boolean =
        if (ContentMetadata.getContentLength(cache.getContentMetadata(key)) > 0) fullyCached(key) else cache.getCachedSpans(key).isNotEmpty()

    // Each kept item's state, from its files' downloads; read on the main thread, where the
    // download manager is used, and every second while something downloads. Each reading is
    // numbered, and only the newest is shown, so one that finishes late never puts a row back.
    private fun refreshStates() {
        val book = store.book.value
        val notMet = downloads.notMetRequirements
        val current = downloads.currentDownloads.associateBy { it.request.id }
        val turn = ++reading
        scope.launch {
            val all = HashMap<String, MutableList<PartDownload>>()
            try {
                downloads.downloadIndex.getDownloads().use { cursor ->
                    while (cursor.moveToNext()) {
                        val download = current[cursor.download.request.id] ?: cursor.download
                        val item = OfflineRules.itemOf(download.request.id)?.encoded ?: continue
                        all.getOrPut(item) { ArrayList() } += PartDownload(download.state, download.percentDownloaded)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "cannot read the downloads: ${e.javaClass.simpleName}")
            }
            val states = book.items.values.associate { item ->
                val expected = item.mediaId?.let(::storedShape)?.let(OfflineRules::partsOf) ?: 1
                item.id to KeepStates.of(all[item.id].orEmpty(), expected, notMet, item.failure)
            }
            withContext(Dispatchers.Main) { if (turn == reading) _states.value = states }
        }
        if (current.values.any { it.state == Download.STATE_DOWNLOADING } && watching?.isActive != true) {
            watching = scope.launch(Dispatchers.Main) {
                delay(PROGRESS_MS)
                watching = null
                refreshStates()
            }
        }
    }

    // Told on the main thread of every change to a download.
    private inner class Listening : DownloadManager.Listener {
        override fun onInitialized(downloadManager: DownloadManager) {
            refreshStates()
            // Downloads left from before the app stopped carry on; the service shows them.
            if (downloadManager.currentDownloads.isNotEmpty()) KeepService.startOrLater(context, downloadManager.requirements)
            scope.launch { reconcile() }
        }

        override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) {
            val id = OfflineRules.itemOf(download.request.id)
            if (id != null) {
                if (download.state == Download.STATE_FAILED) note(id, OfflineRules.failureLine(finalException))
                if (download.state == Download.STATE_COMPLETED) {
                    // Its first file done, an item's other files are asked for, its shape known by now.
                    // Its failure is let go only once every file is done, so a chapter that
                    // failed keeps its reason while the others finish.
                    scope.launch {
                        val count = storedShape(id)?.let(OfflineRules::partsOf) ?: 1
                        val missing = missingParts(id, count)
                        if (store.book.value.items[id.encoded]?.failure != null && allDone(id, count)) note(id, null)
                        withContext(Dispatchers.Main) { ask(id, missing, start = false) }
                    }
                }
            }
            refreshStates()
        }

        // Keeps why [id] failed (or that it no longer has), then shows it.
        private fun note(id: MediaId, line: String?) {
            scope.launch {
                store.change { it.failed(id.encoded, line) to Unit }
                withContext(Dispatchers.Main) { refreshStates() }
            }
        }

        override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) = refreshStates()

        override fun onRequirementsStateChanged(downloadManager: DownloadManager, requirements: Requirements, notMetRequirements: Int) = refreshStates()

        override fun onDownloadsPausedChanged(downloadManager: DownloadManager, downloadsPaused: Boolean) = refreshStates()
    }

    private companion object {
        const val TAG = "Offline"
        const val PROGRESS_MS = 1_000L
        const val DOWNLOAD_THREADS = 2
        const val PARALLEL_DOWNLOADS = 2

        /** Where the lengths of an item's files are noted, beside its first file. */
        const val PARTS = "zune.parts"

        /** Where the copy of an item on the phone is noted, as its source names it; see [Stream.revision]. */
        const val REVISION = "zune.revision"
    }
}
