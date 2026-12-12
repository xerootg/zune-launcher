package io.github.xerootg.gemstone.todo.vikunja

import io.github.xerootg.gemstone.backup.InstallBox
import io.github.xerootg.gemstone.backup.MapBlobs
import io.github.xerootg.gemstone.backup.MapFile
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.sources.feeds.Blobs
import io.github.xerootg.gemstone.todo.TodoItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** The server's side of the to-do, answered by hand, so every interleaving is played out in one order on one thread. */
internal class FakeCalls(private val account: VikunjaAccount) : VikunjaTodo.Calls {
    /** A call that reached the server: what it was, and the user whose JWT it carried. */
    class Call(val what: String, val user: Long?) {
        val answer = CompletableDeferred<Any>()
    }

    val sent = ArrayList<Call>()

    // The answer arrives whether or not the session that asked is still there, as a real one would.
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> send(guard: () -> Unit, what: String): T {
        guard()
        val call = Call(what, account.owner()?.second)
        sent += call
        return withContext(NonCancellable) { call.answer.await() } as T
    }

    fun waiting(what: String): Call = sent.first { it.what == what && !it.answer.isCompleted }

    override suspend fun user(guard: () -> Unit): VikunjaUser = send(guard, "user")

    override suspend fun projects(guard: () -> Unit): List<VikunjaProject> = send(guard, "projects")

    override suspend fun openTasks(guard: () -> Unit): List<VikunjaTask> = send(guard, "tasks")

    override suspend fun tasksMadeSince(guard: () -> Unit, since: Long): List<VikunjaTask> = send(guard, "recent")

    override suspend fun task(guard: () -> Unit, id: Long): JsonObject = send(guard, "task $id")

    override suspend fun update(guard: () -> Unit, id: Long, task: JsonObject) = send<Unit>(guard, "update $id ${task["done"]!!.jsonPrimitive.content}")

    /** What each task made was sent with, in order. */
    val made = ArrayList<JsonObject>()

    override suspend fun create(guard: () -> Unit, project: Long, body: JsonObject): VikunjaTask {
        made += body
        return send(guard, "create $project")
    }
}

class VikunjaQueueTest {
    private val cache = MapBlobs()
    private val account = VikunjaAccount(MapFile(), InstallBox())
    private val fake = FakeCalls(account)

    private val user7 = VikunjaUser(7, "sam", settings = VikunjaUserSettings(3))
    private val projects = listOf(VikunjaProject(3, "Inbox"), VikunjaProject(4, "House"))
    private val tasks = listOf(VikunjaTask(11, "Bins out", projectId = 4), VikunjaTask(12, "Someday", projectId = 3))

    private fun signIn(user: Long) = account.save("https://tasks.example/", "https://tasks.example/", "sam", "authentik", VikunjaSession("jwt-$user", "r-$user"), user)

    // Where changes wait to be sent, shared by every source made in a test, as the app's is across starts.
    private val waiting = MapBlobs()

    private fun TestScope.source(calls: VikunjaTodo.Calls = fake, kept: Blobs = cache) =
        VikunjaTodo(account, calls, kept, { 1_800_000_000_000L }, { ZoneOffset.UTC }, StandardTestDispatcher(testScheduler), Outboxes(waiting, "vikunja", Held.serializer()))

    private fun task(id: Long, done: Boolean) = JsonObject(mapOf("id" to JsonPrimitive(id), "done" to JsonPrimitive(done)))

    private fun TestScope.answer(what: String, value: Any) {
        runCurrent()
        fake.waiting(what).answer.complete(value)
        runCurrent()
    }

    private fun TestScope.refuse(what: String) {
        runCurrent()
        fake.waiting(what).answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Failed, 500))
        runCurrent()
    }

    // A tick the server takes: the task read, then written back.
    private fun TestScope.take(id: Long, done: Boolean) {
        answer("task $id", task(id, !done))
        answer("update $id $done", Unit)
    }

    private fun TestScope.read(todo: VikunjaTodo, answer: List<VikunjaTask> = tasks, user: VikunjaUser = user7) {
        val reading = launch { todo.refresh(manual = true) }
        answer("user", user)
        answer("projects", projects)
        answer("tasks", answer)
        advanceUntilIdle()
        assertTrue(reading.isCompleted)
    }

    private fun VikunjaTodo.item(id: String): TodoItem? = lists.value.flatMap { it.items }.firstOrNull { it.id == id }

    private fun kept(id: String): Boolean? {
        val text = cache.read("tasks.json") ?: return null
        val found = Regex("""\{"id":"$id"[^}]*"checked":(true|false)""").find(text) ?: return null
        return found.groupValues[1].toBoolean()
    }

    @Test
    fun aTickQueuedBehindAnotherIsNeverSentOnceAnotherAccountSignsIn() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        launch { todo.setChecked(todo.item("11")!!, true) }
        launch { todo.setChecked(todo.item("12")!!, true) }
        runCurrent()
        val before = fake.sent.size
        launch { todo.replace { signIn(8) } }
        runCurrent()
        // The first tick's answer still comes back; nothing more goes out for it or the one behind it.
        fake.waiting("task 11").answer.complete(task(11, false))
        advanceUntilIdle()
        assertEquals(before, fake.sent.size)
        assertTrue(todo.lists.value.isEmpty())
        // The new account's own calls carry its JWT.
        backgroundScope.launch { todo.refresh(manual = true) }
        runCurrent()
        assertEquals(8L, fake.sent.last().user)
    }

    @Test
    fun aTickMadeWhileTheAccountChangesIsNeitherShownNorSent() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val bins = todo.item("11")!!
        val saving = CompletableDeferred<Unit>()
        val switching = launch { todo.replace { saving.await(); signIn(8) } }
        runCurrent()
        val before = fake.sent.size
        val tick = launch { todo.setChecked(bins, true) }
        runCurrent()
        assertTrue(tick.isCompleted)
        assertNull(todo.item("11"))
        saving.complete(Unit)
        advanceUntilIdle()
        assertTrue(switching.isCompleted)
        assertEquals(before, fake.sent.size)
        assertTrue(todo.lists.value.isEmpty())
    }

    @Test
    fun anAccountChangeBetweenReadingATaskAndWritingItStopsTheWrite() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        launch { todo.setChecked(todo.item("11")!!, true) }
        runCurrent()
        launch { todo.clear() }
        runCurrent()
        fake.waiting("task 11").answer.complete(task(11, false))
        advanceUntilIdle()
        assertTrue(fake.sent.none { it.what.startsWith("update") })
        assertTrue(todo.lists.value.isEmpty())
        assertNull(cache.read("tasks.json"))
    }

    // Answers every tick of [id] on its way as a server holding [done] would, until none is left;
    // the updates it took, in order.
    private fun TestScope.serve(id: Long, done: Boolean): List<Boolean> {
        var now = done
        val taken = ArrayList<Boolean>()
        while (true) {
            runCurrent()
            val call = fake.sent.firstOrNull { !it.answer.isCompleted } ?: break
            when {
                call.what == "task $id" -> call.answer.complete(task(id, now))
                call.what.startsWith("update $id ") -> {
                    now = call.what.substringAfterLast(' ').toBoolean()
                    taken += now
                    call.answer.complete(Unit)
                }
                else -> break
            }
        }
        advanceUntilIdle()
        return taken
    }

    @Test
    fun aNewerTickReplacesOneStillWaitingAndTheLastOneStands() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val bins = todo.item("11")!!
        launch { todo.setChecked(bins, true) }
        launch { todo.setChecked(bins.copy(checked = true), false) }
        runCurrent()
        // The newest shows at once.
        assertFalse(todo.item("11")!!.checked)
        val taken = serve(11, done = false)
        // Whatever went, nothing older landed after the newest: the server ends as last tapped.
        assertTrue(taken.isEmpty() || taken.last() == false)
        assertFalse(todo.item("11")!!.checked)
        assertEquals(false, kept("11"))
    }

    @Test
    fun tickUntickTickEndsTicked() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val bins = todo.item("11")!!
        launch { todo.setChecked(bins, true) }
        launch { todo.setChecked(bins.copy(checked = true), false) }
        launch { todo.setChecked(bins, true) }
        runCurrent()
        assertTrue(todo.item("11")!!.checked)
        val taken = serve(11, done = false)
        assertEquals(true, taken.last())
        assertTrue(todo.item("11")!!.checked)
        assertEquals(true, kept("11"))
    }

    @Test
    fun aTickOnItsWayGoesOnAndTheNewerOneFollowsIt() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val bins = todo.item("11")!!
        launch { todo.setChecked(bins, true) }
        runCurrent()
        // The first is on its way (its task read is out) when the owner taps again.
        assertEquals("task 11", fake.sent.last().what)
        launch { todo.setChecked(bins.copy(checked = true), false) }
        runCurrent()
        assertFalse(todo.item("11")!!.checked)
        assertEquals(listOf(true, false), serve(11, done = false))
        assertFalse(todo.item("11")!!.checked)
        assertEquals(false, kept("11"))
    }

    @Test
    fun aTickTakenWhileAReadIsOnItsWayOutlastsThatRead() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val reading = launch { todo.refresh(manual = true) }
        answer("user", user7)
        launch { todo.setChecked(todo.item("11")!!, true) }
        take(11, true)
        // The read's answer was made before the tick reached the server.
        answer("projects", projects)
        answer("tasks", tasks)
        advanceUntilIdle()
        assertTrue(reading.isCompleted)
        assertTrue(todo.item("11")!!.checked)
        assertEquals(true, kept("11"))
        assertNull(todo.line.value)
    }

    @Test
    fun aReadFinishingWhileATickIsOnItsWayShowsTheTickButKeepsItOnlyOnceTaken() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        launch { todo.setChecked(todo.item("11")!!, true) }
        runCurrent()
        read(todo)
        assertTrue(todo.item("11")!!.checked)
        assertEquals(false, kept("11"))
        take(11, true)
        advanceUntilIdle()
        assertTrue(todo.item("11")!!.checked)
        assertEquals(true, kept("11"))
    }

    @Test
    fun aTaskAddedDuringAReadStaysAfterIt() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val reading = launch { todo.refresh(manual = true) }
        answer("user", user7)
        val adding = async { todo.add("Call back", dueToday = false) }
        answer("create 3", VikunjaTask(15, "Call back", projectId = 3))
        assertNull(adding.await())
        answer("projects", projects)
        answer("tasks", tasks)
        advanceUntilIdle()
        assertTrue(reading.isCompleted)
        assertEquals("Call back", todo.item("15")!!.text)
        assertEquals(false, kept("15"))
    }

    @Test
    fun aNewTaskSentWithNoAnswerIsLookedForAgainAfterACheckThatNeverLeftAndMadeOnce() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val adding = async { todo.add("Call back", dueToday = false) }
        runCurrent()
        // The create went and no answer came back.
        fake.waiting("create 3").answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Offline))
        advanceUntilIdle()
        assertNull(adding.await())
        // The next round looks for it first, and that look never leaves the phone.
        launch { todo.sendWaiting() }
        runCurrent()
        fake.waiting("recent").answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Offline, notSent = true, noNetwork = true))
        advanceUntilIdle()
        // The round after still looks first, and only then makes it.
        val before = fake.sent.size
        launch { todo.sendWaiting() }
        runCurrent()
        assertEquals("recent", fake.sent[before].what)
        answer("recent", tasks)
        answer("create 3", VikunjaTask(15, "Call back", projectId = 3))
        advanceUntilIdle()
        assertEquals(2, fake.sent.count { it.what == "create 3" })
        assertEquals(listOf("recent", "create 3"), fake.sent.drop(before).map { it.what })
        assertEquals("Call back", todo.item("15")!!.text)
    }

    @Test
    fun aNewTaskTakenWithAnAnswerThatCannotBeReadIsLookedForBeforeItIsSentAgain() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val adding = async { todo.add("Call back", dueToday = false) }
        runCurrent()
        // The server said it was made, but what it sent back could not be read.
        fake.waiting("create 3").answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Unconfirmed, 200))
        advanceUntilIdle()
        assertNull(adding.await())
        // Not taken as refused: the next round looks for it first, finds it by its mark, and makes nothing again.
        launch { todo.sendWaiting() }
        runCurrent()
        val mark = fake.made.single()["description"]!!.jsonPrimitive.content
        answer("recent", tasks + VikunjaTask(15, "Call back", projectId = 3, created = "2027-01-15T08:00:00Z", description = mark))
        advanceUntilIdle()
        assertEquals(1, fake.sent.count { it.what == "create 3" })
        assertEquals("Call back", todo.item("15")!!.text)
    }

    @Test
    fun anOutboxLeftByAnotherAccountGoesWhenTheSessionLoads() = runTest {
        // Left by a run that stopped before letting it go, or by restored settings.
        val other = VikunjaTodo.identity("https://tasks.example/", 9)
        Outboxes(waiting, "vikunja", Held.serializer()).of(other).put("12", Held(TodoItem("12", "3", "Someday", true)), coalesce = true)
        assertTrue(waiting.map.isNotEmpty())
        signIn(7)
        val todo = source()
        read(todo)
        // Only the account signed in now keeps an outbox: the other one's is gone, never to be sent.
        assertTrue(Outboxes(waiting, "vikunja", Held.serializer()).snapshot().keys.none { it == other })
    }

    @Test
    fun aNewTaskSentWithNoAnswerThatArrivedAndWasTickedDoneElsewhereIsNeverMadeAgain() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val adding = async { todo.add("Call back", dueToday = false) }
        runCurrent()
        fake.waiting("create 3").answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Offline))
        advanceUntilIdle()
        assertNull(adding.await())
        launch { todo.sendWaiting() }
        runCurrent()
        fake.waiting("recent").answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Offline, notSent = true, noNetwork = true))
        advanceUntilIdle()
        launch { todo.sendWaiting() }
        // Known by the mark it was sent with, not by its title.
        val mark = fake.made.single()["description"]!!.jsonPrimitive.content
        answer("recent", tasks + VikunjaTask(15, "Call back", done = true, projectId = 3, created = "2027-01-15T08:00:00Z", description = mark))
        advanceUntilIdle()
        assertEquals(1, fake.sent.count { it.what == "create 3" })
        // Taken as the server's: nothing of it waits any more.
        launch { todo.sendWaiting() }
        advanceUntilIdle()
        assertEquals(1, fake.sent.count { it.what == "create 3" })
        assertFalse(fake.sent.any { !it.answer.isCompleted })
    }

    @Test
    fun aSecondTaskOfTheSameTitleWhoseAnswerNeverCameIsNotTakenForTheFirst() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        // Two tasks of one title, on purpose: the first is made, the second's answer never comes.
        val first = async { todo.add("Call back", dueToday = false) }
        answer("create 3", VikunjaTask(15, "Call back", projectId = 3, created = "2027-01-15T08:00:00Z"))
        assertNull(first.await())
        val second = async { todo.add("Call back", dueToday = false) }
        runCurrent()
        fake.waiting("create 3").answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Offline))
        advanceUntilIdle()
        assertNull(second.await())
        val (firstMark, secondMark) = fake.made.map { it["description"]!!.jsonPrimitive.content }
        assertTrue(firstMark != secondMark)
        // Looked for: only the first is there, carrying its own mark, so the second is made now.
        launch { todo.sendWaiting() }
        answer("recent", tasks + VikunjaTask(15, "Call back", projectId = 3, created = "2027-01-15T08:00:00Z", description = firstMark))
        answer("create 3", VikunjaTask(16, "Call back", projectId = 3))
        advanceUntilIdle()
        assertEquals(3, fake.sent.count { it.what == "create 3" })
        assertEquals(secondMark, fake.made.last()["description"]!!.jsonPrimitive.content)
        assertEquals(listOf("15", "16"), todo.lists.value.flatMap { it.items }.filter { it.text == "Call back" }.map { it.id })
    }

    @Test
    fun aNewTaskWhoseLookCannotTellWaitsForTheOwnerRatherThanGoingAgain() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        val adding = async { todo.add("Call back", dueToday = false) }
        runCurrent()
        fake.waiting("create 3").answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Offline))
        advanceUntilIdle()
        assertNull(adding.await())
        launch { todo.sendWaiting() }
        runCurrent()
        // The server's lists are longer than are read: whether it is there cannot be told.
        fake.waiting("recent").answer.completeExceptionally(VikunjaException(VikunjaException.Kind.Unsure))
        advanceUntilIdle()
        assertEquals(1, fake.sent.count { it.what == "create 3" })
        assertEquals("“Call back” not added yet: " + VikunjaTodo.lineOf(VikunjaException(VikunjaException.Kind.Unsure)), todo.line.value)
        // Not tried again by itself.
        launch { todo.sendWaiting() }
        advanceUntilIdle()
        assertFalse(fake.sent.any { !it.answer.isCompleted })
    }

    @Test
    fun aTaskAddedWhileATickIsOnItsWayShowsWithTheTickStillOverIt() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        launch { todo.setChecked(todo.item("11")!!, true) }
        val adding = async { todo.add("Call back", dueToday = false) }
        runCurrent()
        // The change lane sends the tick first: its read is answered, its write is still out.
        answer("task 11", task(11, false))
        assertTrue(todo.item("11")!!.checked)
        answer("update 11 true", Unit)
        answer("create 3", VikunjaTask(15, "Call back", projectId = 3))
        assertNull(adding.await())
        advanceUntilIdle()
        assertTrue(todo.item("11")!!.checked)
        assertEquals("Call back", todo.item("15")!!.text)
        assertEquals(true, kept("11"))
        assertEquals(false, kept("15"))
    }

    @Test
    fun signingOutWithChangesOnTheirWaySendsAndShowsNothingAfter() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        launch { todo.setChecked(todo.item("11")!!, true) }
        launch { todo.setChecked(todo.item("12")!!, true) }
        val adding = async { todo.add("Call back", dueToday = false) }
        runCurrent()
        val before = fake.sent.size
        launch { todo.replace { account.forget() } }
        runCurrent()
        fake.waiting("task 11").answer.complete(task(11, false))
        advanceUntilIdle()
        assertEquals(before, fake.sent.size)
        assertTrue(todo.lists.value.isEmpty())
        assertNull(todo.line.value)
        assertNull(cache.read("tasks.json"))
        // Not added, and it says so.
        assertNotNull(adding.await())
    }

    @Test
    fun signingInAsAnotherAccountRightAfterShowsOnlyThatAccountsTasks() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        launch { todo.setChecked(todo.item("11")!!, true) }
        runCurrent()
        launch { todo.replace { signIn(8) } }
        runCurrent()
        val before = fake.sent.size
        read(todo, answer = listOf(VikunjaTask(30, "Theirs", projectId = 3)), user = VikunjaUser(8, "kim", settings = VikunjaUserSettings(3)))
        // The old account's tick answers late; it changes nothing.
        fake.waiting("task 11").answer.complete(task(11, false))
        advanceUntilIdle()
        assertEquals(listOf("30"), todo.lists.value.flatMap { it.items }.map { it.id })
        assertTrue(fake.sent.drop(before).all { it.user == 8L })
        assertNull(kept("11"))
        assertEquals(false, kept("30"))
    }

    @Test
    fun afterARestartTheCacheHoldsOnlyWhatTheServerTookAndWhatWaitsStillShows() = runTest {
        signIn(7)
        val todo = source()
        read(todo)
        launch { todo.setChecked(todo.item("11")!!, true) }
        take(11, true)
        launch { todo.setChecked(todo.item("12")!!, true) }
        refuse("task 12")
        backgroundScope.launch { todo.setChecked(todo.item("11")!!, false) }
        runCurrent()
        backgroundScope.launch { todo.add("Call back", dueToday = false) }
        runCurrent()
        // Restarted here: the untick and the new task never had an answer.
        val again = source(FakeCalls(account))
        val reading = backgroundScope.launch { again.refresh(manual = false) }
        runCurrent()
        // Kept for the next start: only what the server took.
        assertEquals(true, kept("11"))
        assertEquals(false, kept("12"))
        assertNull(kept("15"))
        // Shown: that, with the changes still waiting on the phone laid over it.
        val shown = again.lists.value.flatMap { it.items }
        assertFalse(shown.single { it.id == "11" }.checked)
        assertFalse(shown.single { it.id == "12" }.checked)
        assertTrue(shown.any { it.text == "Call back" })
        assertFalse(reading.isCompleted)
    }
}
