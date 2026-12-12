package io.github.xerootg.gemstone.sources.fdroid

import io.github.xerootg.gemstone.media.AppShelves
import io.github.xerootg.gemstone.media.CatalogueStatus
import io.github.xerootg.gemstone.media.InstallStep
import io.github.xerootg.gemstone.media.MarketApp
import io.github.xerootg.gemstone.media.MarketAppDetails
import io.github.xerootg.gemstone.media.MarketAppList
import io.github.xerootg.gemstone.media.MarketPage
import io.github.xerootg.gemstone.media.MarketProvider
import io.github.xerootg.gemstone.media.MarketResult
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.MarketUpdate
import io.github.xerootg.gemstone.media.PageAsk
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.classify
import io.github.xerootg.gemstone.updates.githubRepository
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * F-Droid's official repository as the marketplace's app catalogue, read from the compact copy
 * kept in [store] and brought up to date by [fetcher]: when the apps section opens and the copy
 * was last confirmed current more than a day ago, or on a pull. While a read is out, and when one
 * fails, [status] says so in one line; a failed read leaves the copy as it was.
 *
 * Its lists are the recently updated and the newly added apps; its categories each list their
 * apps by name. Installing goes through [installer]; whether an app is on the phone, and which
 * version, comes from [installed].
 *
 * Its updates are worked out from the kept copy and the apps on the phone whenever it is told
 * which those are ([checkUpdates]), never by asking the network. A copy made by an older version
 * of the app, or for the phone as it was, may not name the keys an update must be signed with, so
 * it gives no updates until it has been read anew; that read starts at once on an [unmetered]
 * network, and otherwise when the apps section or an app's page opens.
 */
class FdroidMarket(
    private val store: CatalogueStore,
    private val fetcher: CatalogueFetcher,
    private val installed: InstalledApps,
    private val installer: Installs,
    private val unmetered: () -> Boolean,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) : MarketProvider, AppShelves {
    override val id = "fdroid"
    override val name = "F-Droid"
    override val apps: AppShelves get() = this

    private val lock = Mutex()
    private var loaded = false
    @Volatile
    private var catalogue: Catalogue? = null

    // Whether a read is out, and whether a pull came in while it was, both guarded by this object.
    // Kept by hand rather than read off the read's job: the job is still active while it publishes
    // its outcome, and anything that reacts to that outcome must already see the read as over.
    private var readOut = false
    private var pulledMeanwhile = false

    // Why the last read failed, as a shelf says it, while there is no copy to show instead.
    @Volatile
    private var lastTrouble: MarketTrouble? = null

    private val _status = MutableStateFlow<CatalogueStatus?>(null)
    override val status: StateFlow<CatalogueStatus?> = _status

    private val _revision = MutableStateFlow(0)
    override val revision: StateFlow<Int> = _revision

    // Each app's step as its page shows it, which leaving the page or a new working-out of the
    // updates sets back to Idle once the install has ended.
    private val installs = ConcurrentHashMap<String, MutableStateFlow<InstallStep>>()

    // Each app's installs as the installer tells them, one flow per app that only installs write,
    // so updating all hears that one has ended however soon its page's step is let go, and hears
    // the end of an install tapped again from the page while it waits on that app.
    private val runs = ConcurrentHashMap<String, MutableStateFlow<InstallStep>>()

    // Null until worked out from a copy that names the keys updates are signed with.
    private val _updates = MutableStateFlow<List<MarketUpdate>?>(null)
    override val updates: StateFlow<List<MarketUpdate>?> = _updates

    private val _updatingAll = MutableStateFlow(false)
    override val updatingAll: StateFlow<Boolean> = _updatingAll

    // One working-out of the updates at a time, so an older one cannot land after a newer one.
    private val updatesLock = Mutex()

    // The apps on the phone the updates were last worked out for, so a finished install can work them out again.
    @Volatile
    private var phonePackages: Set<String>? = null

    // Whether a copy that does not suit has already been sent for unasked, so a read that keeps
    // failing is not started again each time the apps on the phone change.
    @Volatile
    private var unsuitedReadStarted = false

    /**
     * Works the updates out again for the apps on the phone named by [packages] (package names in
     * the owner's own profile, where installs from here go). With no copy yet they are not known;
     * the copy is read from disk the first time, but nothing is downloaded for a first copy. A
     * copy that does not suit gives none either, and is read anew once, unasked, on an unmetered
     * network.
     */
    suspend fun checkUpdates(packages: Set<String>) = updatesLock.withLock {
        phonePackages = packages
        val copy = copy()
        _updates.value = when {
            copy == null -> null
            !fetcher.suits(copy.head) -> {
                if (!unsuitedReadStarted && unmetered()) {
                    unsuitedReadStarted = true
                    freshen(force = false)
                }
                null
            }
            else -> withContext(Dispatchers.IO) { findUpdates(copy.byId, packages, installed) }.map { found ->
                val entry = found.entry
                // An app still listed after an install from here finished has a newer version
                // again, so the old install's end no longer stands for it.
                forgetDone(entry.id)
                MarketUpdate(
                    app = shown(entry),
                    version = entry.update?.name?.ifEmpty { null } ?: "unnamed",
                    installedVersion = found.installed.name.ifEmpty { "unnamed" },
                    blocked = if (found.elsewhere) ELSEWHERE else null,
                )
            }
        }
    }

    /**
     * Installs every update that can be made from here, one after another: each goes through the
     * phone's installer, which asks the owner, and the next starts only once that one has ended.
     * The owner saying no to one stops the rest; one that fails otherwise is passed over. One left
     * waiting on the owner for long stops the run too, so it never hangs; it can be tapped again.
     */
    override fun updateAll() {
        synchronized(this) {
            if (_updatingAll.value) return
            _updatingAll.value = true
        }
        val keys = _updates.value.orEmpty().filter { it.blocked == null }.map { it.app.key }
        scope.launch {
            try {
                for (key in keys) {
                    if (install(key) !is MarketResult.Found) continue
                    val step = runOf(key)
                    // The download and its check end on their own (a stalled download times out),
                    // so only the wait on the owner's answer is bounded here. Anything short of an
                    // end is still with the installer.
                    val handed = step.first { !it.busy }
                    val end = if (handed.ended) handed else withTimeoutOrNull(OWNER_WAIT_MS) { step.first { it.ended } }
                    if (end == null || (end as? InstallStep.Failed)?.cancelled == true) break
                }
            } finally {
                _updatingAll.value = false
            }
        }
    }

    // Only from a copy already read, so an app's menu never waits on the disk for it.
    override fun repository(packageName: String): String? = catalogue?.byId?.get(packageName)?.sourceCode?.let(::githubRepository)

    override fun freshen(force: Boolean) {
        synchronized(this) {
            if (readOut) {
                // A pull that lands while a read is finishing still gets a read of its own.
                if (force) pulledMeanwhile = true
                return
            }
            readOut = true
        }
        scope.launch { reads(force) }
    }

    // Reads until no pull is waiting. Each outcome is published only after the bookkeeping that
    // says whether another read follows, so a page that reacts to it asks a provider that agrees.
    private suspend fun reads(firstForced: Boolean) {
        var force = firstForced
        while (true) {
            val outcome = try {
                read(force)
            } catch (e: Throwable) {
                synchronized(this) { readOut = false; pulledMeanwhile = false }
                _status.value = null
                throw e
            }
            val again = synchronized(this) {
                pulledMeanwhile.also { pulled -> if (!pulled) readOut = false; pulledMeanwhile = false }
            }
            outcome.publish()
            if (!again) return
            force = true
        }
    }

    override suspend fun lists() = MarketResult.Found(listOf(MarketAppList(UPDATED, "recently updated"), MarketAppList(ADDED, "newly added")))

    override suspend fun categories(page: PageAsk): MarketResult<MarketPage<MarketAppList>> {
        val copy = copy() ?: return notYet()
        return MarketResult.Found(copy.categories.map { (id, name) -> MarketAppList(CATEGORY + id, name) }.paged(page))
    }

    override suspend fun apps(list: MarketAppList, page: PageAsk): MarketResult<MarketPage<MarketApp>> {
        val copy = copy() ?: return notYet()
        val entries = when {
            list.key == UPDATED -> copy.recentlyUpdated
            list.key == ADDED -> copy.newlyAdded
            list.key.startsWith(CATEGORY) -> copy.inCategory(list.key.removePrefix(CATEGORY))
            else -> return MarketResult.Refused(MarketTrouble.NotOffered)
        }
        return MarketResult.Found(entries.paged(page).map(::shown))
    }

    override suspend fun search(query: String, page: PageAsk): MarketResult<MarketPage<MarketApp>> {
        val copy = copy() ?: return notYet()
        return MarketResult.Found(copy.search(query).paged(page).map(::shown))
    }

    override suspend fun app(key: String): MarketResult<MarketAppDetails> {
        val copy = copy() ?: return notYet()
        val app = withContext(Dispatchers.IO) { copy.app(key) } ?: return MarketResult.Refused(MarketTrouble.Failed)
        val version = app.version
        val onPhone = installed.version(app.id)
        // A copy that does not suit may not name the keys, so it cannot say whether the update would be taken.
        val suits = fetcher.suits(copy.head)
        if (!suits) freshen(force = false)
        val check = updateCheck(version?.let { OfferedVersion(it.name, it.code, it.signers) }, onPhone, if (isNewer(version?.code, onPhone?.code)) installed.signers(app.id) else emptyList())
        return MarketResult.Found(
            MarketAppDetails(
                app = MarketApp(app.id, app.name, app.author.orEmpty(), app.icon?.let(FdroidRepo::address)),
                version = version?.name.orEmpty(),
                description = app.description,
                copyright = "",
                summary = app.summary,
                size = version?.size,
                licence = app.license,
                access = accessWords(version?.permissions.orEmpty()),
                warnings = version?.warnings.orEmpty().map { warning -> warningLine(warning, copy.head) },
                packageName = app.id,
                installedVersion = onPhone?.name?.ifEmpty { "unnamed" },
                update = check != UpdateCheck.None,
                blocked = when {
                    version == null -> "no version of it suits this phone"
                    check == UpdateCheck.Elsewhere -> ELSEWHERE
                    check != UpdateCheck.None && !suits -> REREADING
                    else -> null
                },
                source = githubRepository(app.sourceCode),
            ),
        )
    }

    override suspend fun screenshots(key: String, page: PageAsk): MarketResult<MarketPage<String>> {
        val copy = copy() ?: return notYet()
        val app = withContext(Dispatchers.IO) { copy.app(key) } ?: return MarketResult.Refused(MarketTrouble.Failed)
        return MarketResult.Found(app.screenshots.map(FdroidRepo::address).paged(page))
    }

    override suspend fun install(key: String): MarketResult<Unit> {
        val copy = copy() ?: return notYet()
        val app = withContext(Dispatchers.IO) { copy.app(key) } ?: return MarketResult.Refused(MarketTrouble.Failed)
        val version = app.version ?: return MarketResult.Refused(MarketTrouble.NotOffered)
        val step = flowOf(key)
        val run = runOf(key)
        // Every step goes to both, under the page step's lock so its check-then-set holds: the
        // page's line, and the run that updating all waits on.
        val tell = { it: InstallStep -> synchronized(step) { run.value = it; step.value = it } }
        synchronized(step) {
            if (step.value.busy) return MarketResult.Found(Unit)
            tell(InstallStep.Downloading(0))
        }
        scope.launch {
            // Nothing that goes wrong may leave the step busy, nor reach a scope that would end the launcher over it.
            try {
                installer.install(app.id, version, updating = installed.version(app.id) != null) {
                    tell(it)
                    // An app updated in place may leave the phone's app list looking just as it was, so the updates are worked out here too.
                    if (it == InstallStep.Done) phonePackages?.let { packages -> scope.launch { checkUpdates(packages) } }
                }
            } catch (e: CancellationException) {
                tell(InstallStep.Idle)
                throw e
            } catch (e: Exception) {
                tell(InstallStep.Failed("it could not be installed; tap to try again"))
            }
        }
        return MarketResult.Found(Unit)
    }

    override fun installing(key: String): StateFlow<InstallStep> = flowOf(key)

    override fun forget(key: String) {
        val step = installs[key] ?: return
        synchronized(step) { if (!step.value.busy) step.value = InstallStep.Idle }
    }

    private fun flowOf(key: String) = installs.getOrPut(key) { MutableStateFlow(InstallStep.Idle) }

    private fun runOf(key: String) = runs.getOrPut(key) { MutableStateFlow(InstallStep.Idle) }

    private fun forgetDone(key: String) {
        val step = installs[key] ?: return
        synchronized(step) { if (step.value == InstallStep.Done) step.value = InstallStep.Idle }
    }

    // The kept copy, read from disk the first time it is wanted.
    private suspend fun copy(): Catalogue? = lock.withLock {
        if (!loaded) {
            catalogue = withContext(Dispatchers.IO) { store.load() }
            loaded = true
        }
        catalogue
    }

    // With no copy yet: a first read is started if none has been tried, and the shelf says it is
    // coming; after a failed one, the shelf says why, and asking again is the owner's tap.
    private fun notYet(): MarketResult.Refused {
        lastTrouble?.let { if (!synchronized(this) { readOut }) return MarketResult.Refused(it) }
        freshen(force = false)
        return MarketResult.Refused(MarketTrouble.Preparing)
    }

    // What a finished read tells the pages: the status line to show, and whether their shelves should ask again.
    private class Outcome(val status: CatalogueStatus?, val askAgain: Boolean)

    private fun Outcome.publish() {
        _status.value = status
        if (askAgain) _revision.value++
    }

    private suspend fun read(force: Boolean): Outcome {
        val kept = copy()
        val checked = withContext(Dispatchers.IO) { store.checkedAt() }
        // A copy that does not suit is read anew whatever its age.
        if (!force && kept != null && fetcher.suits(kept.head) && checked != null && clock() - checked in 0 until DAY_MS) {
            // A forced read that failed leaves nothing to warn of while the copy is still current.
            return Outcome(_status.value?.takeUnless { it.failed }, askAgain = false)
        }
        return try {
            val changed = withContext(Dispatchers.IO) {
                fetcher.fetch(kept?.head) { step -> _status.value = CatalogueStatus(lineFor(step)) }
            }
            // The new file is in place, so the copy that reads it goes in before anything else can fail.
            if (changed) {
                val fresh = withContext(Dispatchers.IO) { store.load() }
                lock.withLock { catalogue = fresh ?: catalogue }
            }
            withContext(Dispatchers.IO) { store.markChecked(clock()) }
            lastTrouble = null
            Outcome(null, changed || kept == null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (trouble, line) = when (e) {
                is CatalogueRefused -> MarketTrouble.Failed to if (kept != null) "the new catalogue failed its check, so the last good one stays; tap to try again" else "the catalogue failed its check and was not used; tap to try again"
                is ServerRefused -> MarketTrouble.Failed to MarketTrouble.Failed.line
                // Held back for want of the internet: nothing was sent, and the line says offline.
                // A certificate the phone will not take is named as such, never as out of reach.
                is IOException -> when (classify(e)) {
                    SourceTrouble.Offline -> MarketTrouble.Offline to MarketTrouble.Offline.line
                    SourceTrouble.Untrusted -> MarketTrouble.Untrusted to MarketTrouble.Untrusted.line
                    else -> MarketTrouble.Unreachable to MarketTrouble.Unreachable.line
                }
                else -> MarketTrouble.Failed to "the catalogue could not be read; tap to try again"
            }
            lastTrouble = trouble
            // A page waiting on a first copy hears that none is coming.
            Outcome(CatalogueStatus(line, failed = true), askAgain = kept == null)
        }
    }

    private fun shown(entry: CatalogueEntry) = MarketApp(entry.id, entry.name, entry.author ?: entry.summary, entry.icon?.let(FdroidRepo::address))

    companion object {
        private const val UPDATED = "updated"
        private const val ADDED = "added"
        private const val CATEGORY = "category:"
        private const val DAY_MS = 24L * 60 * 60 * 1000

        /** How long updating all waits on the owner's answer to one app before it stops. */
        private const val OWNER_WAIT_MS = 10L * 60 * 1000

        /** Why an app with a newer version in the catalogue cannot be updated from here. */
        const val ELSEWHERE = "the copy on this phone came from elsewhere, so it cannot be updated from here"

        /** Why an update waits while the catalogue's copy does not suit and is to be read anew. */
        const val REREADING = "the catalogue has to be read again before this can be updated"

        private fun lineFor(step: FetchStep) = when (step) {
            FetchStep.Entry -> "checking for a new catalogue"
            is FetchStep.Index -> "downloading the catalogue, ${step.percent}%"
            FetchStep.Sorting -> "sorting the catalogue"
        }

        /** A warning as one line: its name, then the app's own reason or else what the warning means. */
        fun warningLine(warning: Warning, head: CatalogueHead): String {
            val known = head.warnings[warning.id]
            val text = warning.reason ?: known?.description?.ifEmpty { null }
            return listOfNotNull(known?.name ?: warning.id, text).joinToString(": ")
        }
    }
}

/** Puts [CatalogueVersion]s on the phone, telling a step how each goes; on the phone, [ApkInstaller]. */
fun interface Installs {
    suspend fun install(packageName: String, version: CatalogueVersion, updating: Boolean, step: (InstallStep) -> Unit)
}

/** Page [page] of this list, with whether more follows. */
internal fun <T> List<T>.paged(page: PageAsk): MarketPage<T> {
    val from = page.from.coerceIn(0, size)
    val to = (from + page.count).coerceAtMost(size)
    return MarketPage(subList(from, to).toList(), to < size)
}

private fun <T, R> MarketPage<T>.map(transform: (T) -> R) = MarketPage(items.map(transform), more, next)
