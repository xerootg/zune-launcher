package io.github.xerootg.gemstone.todo.vikunja

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.EntryState
import io.github.xerootg.gemstone.net.Identity
import io.github.xerootg.gemstone.net.Outbox
import io.github.xerootg.gemstone.net.OutboxEntry
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.Outcome
import io.github.xerootg.gemstone.net.savedWords
import io.github.xerootg.gemstone.net.troubleWords
import io.github.xerootg.gemstone.sources.feeds.Blobs
import io.github.xerootg.gemstone.todo.TodoItem
import io.github.xerootg.gemstone.todo.TodoList
import io.github.xerootg.gemstone.todo.TodoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.time.Instant
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** The tasks last read, as kept on the phone: the server and user they were read for, and the open tasks by project. */
@Serializable
private data class Kept(
    val server: String,
    val lists: List<TodoList>,
    val projects: List<VikunjaProject> = emptyList(),
    val defaultProject: Long = 0,
    val user: Long = 0,
    val savedAt: Long? = null,
)

/**
 * A change waiting in the account's outbox: a tick ([item] as the tap left it), or a new task
 * ([add]; [item] then stands for it until the server lists it, [project] where it goes, 0 for the
 * default one, and [due] the due date it was given). The outbox it waits in names the account.
 *
 * A new task carries a [marker] of its own, made once when it is typed and sent with it, hidden
 * in its description: when its answer never comes, the server's copy is known by that mark alone,
 * never by its title, so two tasks of one title are never taken for each other.
 */
@Serializable
data class Held(
    val item: TodoItem,
    val add: Boolean = false,
    val project: Long = 0,
    val due: String? = null,
    val marker: String? = null,
)

/** A change the server took since the latest read began: a tick, or a task [added]. */
private class Taken(val item: TodoItem, val added: Boolean)

/**
 * Everything the to-do knows for one account, as one value that is only ever replaced whole.
 * [server] is the lists as the server last had them, changes it took included; [held] the
 * changes in the account's outbox, in line; [taken] the changes it took since the latest read
 * began, which that read may have missed. What the pages show is worked out from it by [shown].
 */
private data class Model(
    val loaded: Boolean,
    val server: List<TodoList> = emptyList(),
    val projects: List<VikunjaProject> = emptyList(),
    val defaultProject: Long? = null,
    val held: List<OutboxEntry<Held>> = emptyList(),
    val taken: List<Taken> = emptyList(),
    val readAt: Long = Long.MIN_VALUE / 2,
    val savedAt: Long? = null,
    val reading: Boolean = false,
    val line: String? = null,
)

/** The lists as the pages show them: as the server last had them, with the changes waiting laid over in line. */
private fun shown(model: Model): List<TodoList> = model.held.fold(model.server) { all, entry ->
    val held = entry.value
    VikunjaTodo.place(if (held.add) VikunjaTodo.withListOf(all, held.item) else all, held.item)
}

/** [lists] with the changes in [taken] made again over them, in the order the server took them. */
private fun withTaken(lists: List<TodoList>, taken: List<Taken>): List<TodoList> = taken.fold(lists) { all, change ->
    VikunjaTodo.place(if (change.added) VikunjaTodo.withListOf(all, change.item) else all, change.item)
}

/** The session that asked has ended: an account change, not a failure. */
private class Ended : CancellationException("the vikunja account changed")

/**
 * The owner's Vikunja as the calendar's to-do: every project that is not archived as a list of its
 * open tasks. Tasks are read only when [refresh] is asked, by a page showing them, and kept in
 * [cache] (outside backups and the settings export) so pages show the last ones at once; the
 * cache goes with a sign-out. What tasks say is never logged.
 *
 * Every tick and every new task is written to the account's outbox ([outboxes], one per server
 * and user) before anything is sent, and shows from there at once; the outbox's one actor sends
 * them in line, a later tick of a task replacing one still waiting. A change that never left the
 * phone waits there and goes once the network is back ([sendWaiting]), or once a read finds the
 * server answering again. A tick that went with no answer is checked before it goes again (the
 * task is read first, and nothing is written when it already stands so); a new task that went
 * with no answer is looked for on the server before it is sent again, so it is made once. A tick
 * the server refuses is undone, with a line. A new task the server refuses, or one with nowhere
 * to go (no default project), stays, shown with its title and the line why, until the owner acts:
 * choosing a project or signing in again sends it again, and ticking it lets it go.
 *
 * Everything that changes the model runs one step at a time, in the order asked, in one session
 * per account: reads, what changes bring back, the cache read and written, and what the pages
 * show. A session owns the [Model] and is its only writer; the pages only read the snapshot it
 * publishes after each step. Calls to the server run outside its steps, in two lanes of their own
 * (reads, and rounds of the outbox), and what they bring comes back as a step of the session that
 * made them. Signing in or out ends the session and starts a new one before the new account can be
 * used, so nothing begun under one account is sent, shown or kept under the next; signing in as
 * another server or user lets the old account's outbox go unsent. The key store, the stored
 * account, the outbox and the cache are only touched off the main thread: the kept tasks are read
 * by the first [refresh], not when the app starts.
 */
class VikunjaTodo internal constructor(
    private val account: VikunjaAccount,
    private val calls: Calls,
    private val cache: Blobs,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
    private val dispatcher: CoroutineDispatcher,
    private val outboxes: Outboxes<Held>,
) : TodoSource {
    constructor(
        account: VikunjaAccount,
        api: VikunjaApi,
        tokens: VikunjaTokens,
        cache: Blobs,
        outboxes: Outboxes<Held>,
        clock: () -> Long,
        zone: () -> ZoneId = ZoneId::systemDefault,
    ) : this(account, ApiCalls(api, tokens), cache, clock, zone, Dispatchers.IO, outboxes)

    /**
     * The calls the to-do makes. [guard] throws once the session that asked has ended; each call
     * runs it after it has a JWT and before it sends, so a sign-in to another account meanwhile
     * never gets a call meant for this one.
     */
    internal interface Calls {
        suspend fun user(guard: () -> Unit): VikunjaUser
        suspend fun projects(guard: () -> Unit): List<VikunjaProject>
        suspend fun openTasks(guard: () -> Unit): List<VikunjaTask>
        suspend fun tasksMadeSince(guard: () -> Unit, since: Long): List<VikunjaTask>
        suspend fun task(guard: () -> Unit, id: Long): JsonObject
        suspend fun update(guard: () -> Unit, id: Long, task: JsonObject)
        suspend fun create(guard: () -> Unit, project: Long, body: JsonObject): VikunjaTask
    }

    override val name = "vikunja"

    private val _lists = MutableStateFlow(emptyList<TodoList>())
    override val lists: StateFlow<List<TodoList>> = _lists

    private val _line = MutableStateFlow<String?>(null)
    override val line: StateFlow<String?> = _line

    private val _reading = MutableStateFlow(false)
    override val reading: StateFlow<Boolean> = _reading

    private val _projects = MutableStateFlow(emptyList<VikunjaProject>())

    /** The projects that are not archived, for choosing where new tasks go. */
    val projects: StateFlow<List<VikunjaProject>> = _projects

    private val _defaultProject = MutableStateFlow<Long?>(null)

    /** The owner's default project in Vikunja: 0 when none is set, null until it has been read. */
    val defaultProject: StateFlow<Long?> = _defaultProject

    private val _addBlocked = MutableStateFlow(blockedLine(Model(loaded = false)))
    override val addBlocked: StateFlow<String?> = _addBlocked

    // One account change at a time; the session in use is only ever swapped under it.
    private val switching = Mutex()

    @Volatile
    private var session = Session(fresh = false)

    // The account's state as last seen by [accountChanged], to tell an owner's change from a repeat.
    @Volatile
    private var seenState: VikunjaAccount.State? = null

    override suspend fun refresh(manual: Boolean) = within(Unit) {
        // A pull is the owner asking again: changes waiting for them are tried again too.
        if (manual) {
            ask {
                box()?.retryNeedsYou()
                syncHeld()
            }
        }
        queue(reads) { read(manual) }
    }

    override suspend fun setChecked(item: TodoItem, checked: Boolean) = within(Unit) {
        val id = item.id.toLongOrNull()
        if (id == null) {
            // A new task still waiting has no id on the server to tick yet; one waiting for the
            // owner is let go by ticking it.
            if (item.id.startsWith(WAITING_ITEM)) ask { tickWaiting(item.id.removePrefix(WAITING_ITEM)) }
            return@within
        }
        // Written down and shown in one step, then sent in the outbox's lane, which this waits for.
        val sent = ask { put("tick:$id", Held(item.copy(checked = checked))) }
        if (sent != null) queue(writes) { deliver() }
    }

    override suspend fun add(text: String, dueToday: Boolean): String? {
        val title = text.trim()
        if (title.isEmpty()) return "type what to do first"
        return within("could not add it: " + lineOf(VikunjaException(VikunjaException.Kind.SignedOut))) {
            val put = ask<Any?> {
                blockedLine(model) ?: "add:${clock()}-${++adds}".let { key -> put(key, holdOf(key, title, dueToday)) } ?: "could not add it: this phone could not keep it"
            }
            val entry = put as? OutboxEntry<*> ?: return@within put as String
            when (val outcome = await(entry.seq)) {
                is Outcome.Refused -> outcome.line
                else -> null
            }
        }
    }

    override fun pageOf(item: TodoItem): String? =
        account.addresses()?.second?.toHttpUrlOrNull()?.newBuilder()?.addPathSegment("tasks")?.addPathSegment(item.id)?.build()?.toString()

    /**
     * Ends the session in use, runs [change] (the account saved, or forgotten), then puts a new,
     * empty session in its place, with the cache gone. Nothing of the old session runs once this
     * has begun, and the new account is only used by the new session; when it is another server
     * or user, or none, the old account's outbox goes, unsent. Seen through to its end.
     */
    internal suspend fun <T> replace(change: suspend () -> T): T = withContext(NonCancellable) {
        switching.withLock {
            session.close()
            val before = identityNow()
            val next = Session(fresh = true)
            next.ask { next.start() }
            try {
                change()
            } finally {
                if (before != null && identityNow() != before) withContext(dispatcher) { outboxes.drop(before) }
                session = next
                next.ask { next.republish() }
            }
        }
    }

    /** Drops everything read: the account is gone or another has come. */
    internal suspend fun clear() = replace {}

    /**
     * Sends every change waiting in the account's outbox, in line, for when the network is back;
     * the kept tasks are read first if nothing has read them yet.
     */
    suspend fun sendWaiting() = within(Unit) {
        val waiting = ask {
            load()
            syncHeld()
            model.held.any { it.waiting }
        }
        if (waiting) queue(writes) { deliver() }
    }

    /**
     * Says again why adding cannot be done, after the account changed; a change the owner made
     * (signed in again, chose a project) sends what waited for them again.
     */
    suspend fun accountChanged() = within(Unit) {
        val now = account.state.value
        val before = seenState
        seenState = now
        val retry = before != null && before != now && now is VikunjaAccount.State.SignedIn
        // A project the owner chose just now: new tasks waiting for them go there, whatever
        // project they were typed for (one deleted since, say). A sign-in again alone keeps
        // where each was going.
        val chosen = (now as? VikunjaAccount.State.SignedIn)?.project?.takeIf { project ->
            project != 0L && before is VikunjaAccount.State.SignedIn && before.project != project
        }
        val waiting = ask {
            republish()
            if (retry) box()?.retryNeedsYou { entry -> if (chosen != null && entry.value.add) retarget(entry.value, chosen) else entry.value }
            syncHeld()
            retry && model.held.any { it.waiting }
        }
        if (waiting) queue(writes) { deliver() }
    }

    /** Waits until every read and change asked so far has finished, shown and kept. */
    internal suspend fun idle() = within(Unit) {
        queue(reads) {}
        queue(writes) {}
    }

    // Runs [work] in the session in use; once that session has ended, it gives [ended] instead.
    private suspend fun <T> within(ended: T, work: suspend Session.() -> T): T {
        val here = session
        return try {
            here.work()
        } catch (e: CancellationException) {
            if (!here.open && currentCoroutineContext().isActive) ended else throw e
        }
    }

    // Who the account signed in is now, or null.
    private fun identityNow(): Identity? = account.owner()?.let { (server, user) -> identity(server, user) }

    /** One account's to-do: the only place its [Model] is read or changed. */
    private inner class Session(fresh: Boolean) {
        private val job = SupervisorJob()
        private val scope = CoroutineScope(job + dispatcher)
        private val steps = Channel<() -> Unit>(Channel.UNLIMITED)
        val reads = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

        @Volatile
        var open = true
            private set

        // Only ever touched by a step.
        var model = Model(loaded = fresh)
            private set

        // The account's outbox, found by the first step that needs it; only touched by steps.
        private var outbox: Outbox<Held>? = null
        private var outboxFor: Identity? = null

        // What became of each change a page is waiting to hear about, by its place in line; guarded by itself.
        private val waiters = HashMap<Long, CompletableDeferred<Outcome>>()

        // Counts the new tasks made in this session, so two in one millisecond keep apart.
        var adds = 0

        private val actor = scope.launch {
            for (step in steps) {
                if (!isActive) break
                step()
            }
        }

        init {
            scope.launch { for (work in reads) work() }
            scope.launch { for (work in writes) work() }
        }

        /** Runs [step] in its turn and gives back what it gave. Throws [Ended] once the session has ended. */
        suspend fun <T> ask(step: () -> T): T {
            val answer = CompletableDeferred<T>(job)
            if (!open || steps.trySend { answer.completeWith(runCatching(step)) }.isFailure) throw Ended()
            return answer.await()
        }

        /** Hands [work] to [lane], after everything handed to it before; what it gives can be waited for. */
        fun <T> enqueue(lane: Channel<suspend () -> Unit>, work: suspend () -> T): Deferred<T> {
            val answer = CompletableDeferred<T>(job)
            if (!open || lane.trySend { answer.completeWith(runCatching { work() }) }.isFailure) answer.cancel(Ended())
            return answer
        }

        suspend fun <T> queue(lane: Channel<suspend () -> Unit>, work: suspend () -> T): T = enqueue(lane, work).await()

        fun guard() {
            if (!open) throw VikunjaException(VikunjaException.Kind.SignedOut)
        }

        /** Ends the session: no step runs once this returns, calls on their way are cancelled, and what they bring is dropped. */
        suspend fun close() {
            open = false
            job.cancel()
            actor.join()
        }

        /** A new account's first step: nothing shown, and nothing kept from the one before. */
        fun start() {
            write(null)
            publish()
        }

        fun republish() = publish()

        fun change(next: (Model) -> Model) {
            model = next(model)
            publish()
        }

        private fun publish() {
            val now = model
            _lists.value = shown(now)
            _projects.value = now.projects
            _defaultProject.value = now.defaultProject
            _line.value = lineShown(now)
            _reading.value = now.reading
            _addBlocked.value = blockedLine(now)
        }

        // A step. The account's outbox, once it is known who that is; its changes follow into the model.
        fun box(): Outbox<Held>? {
            val identity = identityNow() ?: return null
            if (outboxFor == identity) return outbox
            val found = outboxes.of(identity)
            outbox = found
            outboxFor = identity
            // Changes the outbox's actor settles come back as steps.
            scope.launch {
                found.entries.collect { entries ->
                    try {
                        ask { if (outbox === found) change { it.copy(held = entries) } }
                    } catch (e: Ended) {
                        // The session is over; the next one shows the outbox itself.
                    }
                }
            }
            change { it.copy(held = found.entries.value) }
            return found
        }

        // A step. Writes [held] down in the outbox for [target] and shows it; null when there is
        // no account to keep it for or storage refuses, and then the line says so.
        fun put(target: String, held: Held): OutboxEntry<Held>? {
            val keep = box() ?: return null.also { change { it.copy(line = lineOf(VikunjaException(VikunjaException.Kind.SignedOut))) } }
            val entry = keep.put(target, held, coalesce = !held.add)
            change { it.copy(held = keep.entries.value, line = if (entry == null) "could not keep that change on this phone" else it.line) }
            return entry
        }

        // A step. A tap on a new task still waiting: one waiting for the owner is let go; any
        // other cannot be ticked until the server has it.
        fun tickWaiting(target: String) {
            val keep = box()
            val entry = model.held.firstOrNull { it.target == target }
            if (keep != null && entry != null && entry.state == EntryState.NeedsYou) {
                keep.dismiss(entry.seq)
                change { it.copy(held = keep.entries.value, line = "“${entry.value.item.text}” let go") }
            } else {
                change { it.copy(line = NOT_SENT_YET) }
            }
        }

        // A step. A new task as it waits: standing in the list it goes to until the server lists
        // it; project 0 when that is not known yet, and then the default one once sent.
        fun holdOf(key: String, title: String, dueToday: Boolean): Held {
            val due = if (dueToday) endOfToday() else null
            val target = target(model) ?: 0L
            val listName = model.projects.firstOrNull { it.id == target }?.title.orEmpty()
            val dueMillis = due?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
            val item = TodoItem("$WAITING_ITEM$key", target.toString(), title, checked = false, dueMillis = dueMillis, listName = listName)
            return Held(item, add = true, project = target, due = due, marker = UUID.randomUUID().toString())
        }

        // A step. [held], a new task waiting for the owner, sent to [project] instead, and shown in its list.
        fun retarget(held: Held, project: Long): Held {
            val listName = model.projects.firstOrNull { it.id == project }?.title.orEmpty()
            return held.copy(project = project, item = held.item.copy(listId = project.toString(), listName = listName))
        }

        /** What became of the change at [seq]: sent through the outbox's lane now, or waiting there. */
        suspend fun await(seq: Long): Outcome {
            val outcome = CompletableDeferred<Outcome>()
            synchronized(waiters) { waiters[seq] = outcome }
            queue(writes) { deliver() }
            // Not reached in that round (one before it could not go): it waits.
            synchronized(waiters) { waiters.remove(seq) }?.complete(Outcome.NotSent)
            return outcome.await()
        }

        // In the outbox's lane: one round of the outbox, each change read again just before it goes.
        suspend fun deliver() {
            val keep = ask { box() } ?: return
            keep.deliver(::send) { entry, outcome -> synchronized(waiters) { waiters.remove(entry.seq) }?.complete(outcome) }
            // What the round settled shows before anything waiting on it goes on.
            ask { syncHeld() }
        }

        // A step. The model's copy of the outbox brought up to date with it now.
        fun syncHeld() {
            val keep = outbox ?: return
            if (model.held != keep.entries.value) change { it.copy(held = keep.entries.value) }
        }

        // One change from the outbox, in its turn.
        private suspend fun send(entry: OutboxEntry<Held>): Outcome = if (entry.value.add) sendAdd(entry) else sendTick(entry)

        // A tick: the whole task as the server has it, sent back with done changed, unless it
        // already stands so (a tick that went with no answer may have arrived). Taken, it becomes
        // part of what the server has; refused, it goes, and the task shows as the server last had it.
        private suspend fun sendTick(entry: OutboxEntry<Held>): Outcome {
            val item = entry.value.item
            val id = item.id.toLongOrNull() ?: return Outcome.Refused(NOT_SENT_YET)
            var notSent = true
            val failed = try {
                val task = calls.task(::guard, id)
                notSent = false
                if ((task["done"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() != item.checked) {
                    calls.update(::guard, id, JsonObject(task + ("done" to JsonPrimitive(item.checked))))
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            return ask {
                if (failed == null) {
                    change { it.copy(server = place(it.server, item), taken = it.taken + Taken(item, false), line = null) }
                    keep()
                    Outcome.Sent
                } else {
                    outcomeOf(failed, notSent) { (if (item.checked) "could not mark it done" else "could not mark it not done") + ": " + lineOf(failed) }
                }
            }
        }

        // A new task. One that went with no answer is looked for first: made already, it is
        // taken as the server's. Before anything was read the default project is not known yet:
        // it is asked for now, and with none set the task waits for the owner to choose one.
        private suspend fun sendAdd(entry: OutboxEntry<Held>): Outcome {
            val held = entry.value
            val title = held.item.text
            var notSent = true
            val failed = try {
                if (entry.maybeArrived && madeAlready(held, entry.madeAt)) return Outcome.Sent
                val project = held.project.takeIf { it != 0L } ?: ask { target(model) } ?: calls.user(::guard).settings.defaultProject.also { found ->
                    ask { change { it.copy(defaultProject = found) } }
                }
                if (project == 0L) return Outcome.Refused("“$title” not added yet: $NO_PROJECT", keep = true).also { refused ->
                    ask { change { it.copy(line = refused.line) } }
                }
                val body = buildJsonObject {
                    put("title", title)
                    if (held.due != null) put("due_date", held.due)
                    if (held.marker != null) put("description", markOf(held.marker))
                }
                notSent = false
                val task = calls.create(::guard, project, body)
                ask {
                    val added = itemOf(task, model.projects.firstOrNull { it.id == project }?.title.orEmpty())
                    // Added before anything was read, its project is not listed yet.
                    change { it.copy(server = place(withListOf(it.server, added), added), taken = it.taken + Taken(added, true), line = null) }
                    keep()
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            } ?: return Outcome.Sent
            return ask {
                val outcome = outcomeOf(failed, notSent) { "“$title” not added yet: " + lineOf(failed) }
                // Turned down, nothing was made: it waits for the owner, title and all, never lost.
                if (outcome is Outcome.Refused) Outcome.Refused(outcome.line, keep = true).also { refused -> change { it.copy(line = refused.line) } } else outcome
            }
        }

        // Whether a new task sent with no answer was made after all: a task carrying its mark,
        // among every task made since it was typed (the clocks allowed to differ a little), in any
        // project, done or not: one moved or ticked done elsewhere since was still made. Only the
        // mark says it is this one. Without a mark, or when the server's lists are too long to
        // read them all, nothing can be told, and it fails as unsure: it waits for the owner
        // rather than being sent again.
        private suspend fun madeAlready(held: Held, madeAt: Long): Boolean {
            val mark = held.marker?.let(::markOf) ?: throw VikunjaException(VikunjaException.Kind.Unsure)
            val found = calls.tasksMadeSince(::guard, madeAt - CLOCKS_APART_MS).firstOrNull { it.description?.contains(mark) == true } ?: return false
            ask {
                val added = itemOf(found, model.projects.firstOrNull { it.id == found.projectId }?.title.orEmpty())
                change { it.copy(server = place(withListOf(it.server, added), added), taken = it.taken + Taken(added, true), line = null) }
                keep()
            }
            return true
        }

        // A step. What an attempt that failed with [failed] came to, the line saying so: certainly
        // never sent, it waits; sent with no answer, it is checked before it goes again; refused,
        // [refusal] says why. A session that has ended sent nothing.
        private fun outcomeOf(failed: Throwable, notSent: Boolean, refusal: () -> String): Outcome {
            val e = failed as? VikunjaException
            if (!open) return Outcome.NotSent
            if (e?.kind == VikunjaException.Kind.Offline) {
                change { it.copy(line = if (e.noNetwork) WAITING else WAITING_UNREACHABLE) }
                return if (notSent || e.notSent) Outcome.NotSent else Outcome.Unknown
            }
            // Taken, by the server's word, with an answer that could not be read: it may be made,
            // so it stays marked as maybe arrived and is looked for before it goes again.
            if (e?.kind == VikunjaException.Kind.Unconfirmed) {
                change { it.copy(line = refusal()) }
                return Outcome.Unknown
            }
            val line = refusal()
            change { it.copy(line = line) }
            return Outcome.Refused(line)
        }

        // A read, in the read lane. The kept tasks first, the first time; then the server, unless
        // a read finished moments ago and the owner did not ask.
        suspend fun read(manual: Boolean) {
            val go = ask {
                load()
                if (!manual && clock() - model.readAt < FRESH_MS) {
                    false
                } else {
                    // What the server took so far is already in [Model.server]; this read collects anew.
                    change { it.copy(reading = true, taken = emptyList()) }
                    true
                }
            }
            if (!go) return
            val read = try {
                val user = calls.user(::guard)
                val projects = calls.projects(::guard).filter { !it.archived }
                Result.success(Triple(user, projects, calls.openTasks(::guard)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            ask {
                read.onSuccess { (user, projects, tasks) ->
                    change {
                        it.copy(
                            server = withTaken(listsOf(projects, tasks), it.taken),
                            projects = projects,
                            defaultProject = user.settings.defaultProject,
                            taken = emptyList(),
                            readAt = clock(),
                            savedAt = clock(),
                            reading = false,
                            line = null,
                        )
                    }
                    keep()
                    // The server answering is the moment for what waited for it, whatever the
                    // phone's network did meanwhile.
                    if (model.held.any { it.waiting }) enqueue(writes) { deliver() }
                }.onFailure { e ->
                    val failed = e as? VikunjaException
                    val line = if (failed?.kind == VikunjaException.Kind.Offline) {
                        savedWords(if (failed.noNetwork) SourceTrouble.Offline else SourceTrouble.Unreachable, name, model.savedAt, clock())
                    } else {
                        lineOf(e)
                    }
                    change { it.copy(reading = false, line = line) }
                }
            }
        }

        // The kept tasks, once: only what was read for this same user on this same server, with
        // what the server took since this session began made again over them; and the account's
        // outbox, whose changes show over them.
        fun load() {
            // Once a session, before anything of an outbox is read: only the account signed in
            // now keeps one. One left by a run that stopped between signing in again and letting
            // the old one go, or by restored settings, goes, so it is never sent if that account
            // signs in again later.
            if (!model.loaded) outboxes.keepOnly(setOfNotNull(identityNow())) { true }
            box()
            if (model.loaded) return
            val kept = readKept()
            change {
                if (kept == null) {
                    it.copy(loaded = true)
                } else {
                    it.copy(
                        loaded = true,
                        server = withTaken(kept.lists, it.taken),
                        projects = kept.projects,
                        defaultProject = it.defaultProject ?: kept.defaultProject,
                        savedAt = it.savedAt ?: kept.savedAt,
                    )
                }
            }
            if (model.taken.isNotEmpty()) keep()
        }

        // What the server has, kept for the next start: never what is still on its way. Not before
        // the kept tasks have been read (they would be written over unread), nor while the default
        // project is unknown (it would be kept as none).
        private fun keep() {
            val now = model
            if (!now.loaded) return
            val default = now.defaultProject ?: return
            val (server, user) = account.owner() ?: return
            write(json.encodeToString(Kept.serializer(), Kept(server, now.server, now.projects, default, user, now.savedAt)))
        }

        // The cache only saves a read for the next start: when it cannot be written (a full disk)
        // the tasks are still shown; an old one that cannot be removed stays tied to its server and user.
        private fun write(text: String?) {
            try {
                cache.write(FILE, text)
            } catch (e: IOException) {
                // Read again from the server next time.
            }
        }
    }

    // The line the pages show: the latest one said, or else why a change waits for the owner, as
    // kept with it in the outbox, so the reason outlives a restart and a read that went well.
    private fun lineShown(model: Model): String? = model.line ?: model.held.firstOrNull { it.state == EntryState.NeedsYou }?.line

    // The project new tasks go to: the one picked in settings, else the default in Vikunja (0 when
    // none is set); null while that default has not been read.
    private fun target(model: Model): Long? = (account.state.value as? VikunjaAccount.State.SignedIn)?.project?.takeIf { it != 0L } ?: model.defaultProject

    // A default project not read yet does not block: adding asks for it. Signed out, it is the
    // account's own line, the same one the section shows, so the page can show it once.
    private fun blockedLine(model: Model): String? = when (val state = account.state.value) {
        is VikunjaAccount.State.SignedOut -> state.line ?: "sign in to vikunja to add tasks"
        is VikunjaAccount.State.SignedIn -> if (target(model) == 0L) NO_PROJECT else null
    }

    // Today's last minute in the phone's zone, as the server reads times.
    private fun endOfToday(): String {
        val today = Instant.ofEpochMilli(clock()).atZone(zone()).toLocalDate()
        return today.atTime(LocalTime.of(23, 59)).atZone(zone()).toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }

    // Only what was read for this same user on this same server. A cache that cannot be read or
    // understood is passed over: the tasks are read from the server instead.
    private fun readKept(): Kept? {
        val (server, user) = account.owner() ?: return null
        return try {
            val text = cache.read(FILE) ?: return null
            json.decodeFromString(Kept.serializer(), text).takeIf { it.server == server && it.user == user }?.let { it.copy(lists = unique(it.lists)) }
        } catch (e: Exception) {
            null
        }
    }

    // Each call with a current JWT; turned down, the JWT is renewed once and the call made again.
    private class ApiCalls(private val api: VikunjaApi, private val tokens: VikunjaTokens) : Calls {
        override suspend fun user(guard: () -> Unit) = authed(guard) { server, jwt -> api.user(server, jwt) }

        override suspend fun projects(guard: () -> Unit) = authed(guard) { server, jwt -> api.projects(server, jwt) }

        override suspend fun openTasks(guard: () -> Unit) = authed(guard) { server, jwt -> api.openTasks(server, jwt) }

        override suspend fun tasksMadeSince(guard: () -> Unit, since: Long) = authed(guard) { server, jwt -> api.tasksMadeSince(server, jwt, since) }

        override suspend fun task(guard: () -> Unit, id: Long) = authed(guard) { server, jwt -> api.task(server, jwt, id) }

        override suspend fun update(guard: () -> Unit, id: Long, task: JsonObject) {
            authed(guard) { server, jwt -> api.update(server, jwt, id, task) }
        }

        override suspend fun create(guard: () -> Unit, project: Long, body: JsonObject) = authed(guard) { server, jwt -> api.create(server, jwt, project, body) }

        // [guard] runs again once each JWT is in hand: an account change while one was fetched or
        // renewed would otherwise send this account's call with the next account's JWT.
        private suspend fun <T> authed(guard: () -> Unit, call: suspend (HttpUrl, String) -> T): T {
            guard()
            val (server, jwt) = tokens.current()
            guard()
            return try {
                call(server, jwt)
            } catch (e: VikunjaException) {
                if (e.kind != VikunjaException.Kind.SignedOut) throw e
                val (again, fresh) = tokens.afterRefusal(jwt)
                guard()
                call(again, fresh)
            }
        }
    }

    companion object {
        /** How long a read stays fresh enough that a page coming to the front does not read again. */
        const val FRESH_MS = 2 * 60 * 1000L
        const val NO_PROJECT = "no default project is set in vikunja: pick one for new tasks in settings, under accounts, vikunja"
        const val WAITING = "offline: changes made here are sent once back online"
        const val WAITING_UNREACHABLE = "vikunja unreachable: changes made here are sent once it answers"
        const val NOT_SENT_YET = "not sent to vikunja yet: it can be ticked once it is"
        private const val WAITING_ITEM = "waiting-"

        /** How far apart the phone's clock and the server's may be when a task made with no answer is looked for. */
        private const val CLOCKS_APART_MS = 10 * 60 * 1000L

        /** Who changes are sent as: the server and the user there. */
        fun identity(server: String, user: Long) = Identity(server, user.toString(), "vikunja")
        private const val FILE = "tasks.json"
        private val json = Json { ignoreUnknownKeys = true }

        internal fun itemOf(task: VikunjaTask, project: String) = TodoItem(
            id = task.id.toString(),
            listId = task.projectId.toString(),
            text = task.title,
            checked = task.done,
            dueMillis = task.dueMillis,
            listName = project,
            priority = task.priority,
            labels = task.labels.orEmpty().map { it.title }.filter { it.isNotBlank() },
        )

        /**
         * [project]'s title after those of the projects it sits in, "parent / child", so projects
         * of the same name in different places can be told apart. A parent not in [all] (archived,
         * or not shared) ends the path.
         */
        fun pathOf(project: VikunjaProject, all: List<VikunjaProject>): String {
            val byId = all.associateBy { it.id }
            val names = ArrayList<String>()
            var at: VikunjaProject? = project
            // Bounded, so a loop in what the server sends cannot hang the page.
            while (at != null && names.size < MOST_DEPTH) {
                val here = at
                names += here.title.ifBlank { "(no title)" }
                at = if (here.parent > 0) byId[here.parent] else null
            }
            return names.asReversed().joinToString(" / ")
        }

        private const val MOST_DEPTH = 8

        /** [projects] as lists of their [tasks], in the projects' order; tasks in an archived or unknown project are left out. */
        internal fun listsOf(projects: List<VikunjaProject>, tasks: List<VikunjaTask>): List<TodoList> {
            val byProject = tasks.groupBy { it.projectId }
            return unique(
                projects.map { project ->
                    TodoList(project.id.toString(), project.title, byProject[project.id].orEmpty().map { itemOf(it, project.title) })
                },
            )
        }

        /** [lists] with each list and each task in them once, the first one kept: the pages name their rows by id, and two rows of one name stop them. */
        internal fun unique(lists: List<TodoList>): List<TodoList> {
            val seen = HashSet<String>()
            return lists.distinctBy { it.id }.map { list -> list.copy(items = list.items.filter { seen.add(it.id) }) }
        }

        /** [item] in place of the one with its id, or added to its list when it is not there. */
        internal fun place(lists: List<TodoList>, item: TodoItem): List<TodoList> {
            val there = lists.any { list -> list.items.any { it.id == item.id } }
            return lists.map { list ->
                when {
                    there -> list.copy(items = list.items.map { if (it.id == item.id) item else it })
                    list.id == item.listId -> list.copy(items = list.items + item)
                    else -> list
                }
            }
        }

        /** [lists] with [item]'s list in them, made empty when it is not listed yet (a task added before anything was read). */
        internal fun withListOf(lists: List<TodoList>, item: TodoItem): List<TodoList> =
            if (lists.any { it.id == item.listId }) lists else lists + TodoList(item.listId, item.listName, emptyList())

        /** The one line for a failure, naming only its kind. */
        fun lineOf(e: Throwable): String = when ((e as? VikunjaException)?.kind) {
            VikunjaException.Kind.SignedOut -> VikunjaAccount.SIGN_IN_AGAIN
            VikunjaException.Kind.Offline -> "cannot reach vikunja"
            VikunjaException.Kind.Untrusted -> troubleWords(SourceTrouble.Untrusted, "vikunja")
            VikunjaException.Kind.Unsure -> "it may be in vikunja already, and this phone cannot tell: look there, then tick it here to let it go"
            VikunjaException.Kind.Unconfirmed -> "vikunja's answer could not be read; it is checked for before it is sent again"
            else -> "vikunja answered with an error"
        }

        /**
         * The mark a new task carries in its description, by which the server's copy is known: an
         * HTML comment, which Vikunja's pages do not show.
         */
        internal fun markOf(marker: String) = "<!-- gemstone request $marker -->"

    }
}
