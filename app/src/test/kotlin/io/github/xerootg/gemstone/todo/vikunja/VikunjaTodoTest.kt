package io.github.xerootg.gemstone.todo.vikunja

import io.github.xerootg.gemstone.sources.feeds.Blobs
import io.github.xerootg.gemstone.todo.TodoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

class VikunjaTodoTest {
    private lateinit var server: MockWebServer
    private lateinit var rig: VikunjaRig

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        rig = VikunjaRig(server)
        rig.signedIn(VikunjaSession(rig.freshJwt(), "r1"))
    }

    @After
    fun stop() = server.shutdown()

    private val todo get() = rig.vikunja.todo
    private val user = """{"id":7,"username":"sam","settings":{"default_project_id":3}}"""
    private val projects = """[{"id":3,"title":"Inbox","is_archived":false},{"id":4,"title":"House","is_archived":false},{"id":9,"title":"Old","is_archived":true}]"""
    private val tasks = """[
        {"id":11,"title":"Bins out","done":false,"due_date":"2027-01-15T18:00:00-08:00","priority":3,"project_id":4,"labels":[{"id":1,"title":"chores"}]},
        {"id":12,"title":"Someday","done":false,"due_date":"0001-01-01T00:00:00Z","priority":0,"project_id":3,"labels":null},
        {"id":13,"title":"In an old project","done":false,"due_date":null,"project_id":9},
        {"id":14,"title":"Already done","done":true,"due_date":"2027-01-15T09:00:00Z","project_id":3}
    ]"""

    private fun read(tasksAnswer: String = tasks) {
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(tasksAnswer))
        runBlocking { todo.refresh(manual = true) }
    }

    private fun items() = todo.lists.value.flatMap { it.items }

    @Test
    fun aTaskMadeByAServerWhoseClockIsBehindThePhonesIsStillFound() {
        val phone = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()
        val api = VikunjaApi(rig.http, rig.http) { phone }
        // The server's clock is two hours behind; it made the task a minute ago by its own.
        val serverNow = Instant.ofEpochMilli(phone - 2 * 60 * 60_000L)
        val made = serverNow.minusSeconds(60)
        server.enqueue(
            json("""[{"id":20,"title":"Call back","done":false,"project_id":3,"created":"$made","description":"mark"}]""")
                .setHeader("Date", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(serverNow.atZone(java.time.ZoneOffset.UTC))),
        )
        val found = runBlocking { api.tasksMadeSince(server.url("/"), "jwt", phone - 10 * 60_000L) }
        assertEquals(listOf(20L), found.map { it.id })
    }

    @Test
    fun aGatewayGivingUpOnAChangeIsUnconfirmedButOnAReadIsAFailure() {
        for (code in listOf(502, 504)) {
            server.enqueue(json("gateway", code))
            val made = try {
                runBlocking { rig.api.create(server.url("/"), "jwt", 3, kotlinx.serialization.json.buildJsonObject { put("title", kotlinx.serialization.json.JsonPrimitive("Call back")) }) }
                null
            } catch (e: VikunjaException) {
                e
            }
            assertEquals(VikunjaException.Kind.Unconfirmed, made?.kind)
        }
        server.enqueue(json("gateway", 504))
        val read = try {
            runBlocking { rig.api.user(server.url("/"), "jwt") }
            null
        } catch (e: VikunjaException) {
            e
        }
        assertEquals(VikunjaException.Kind.Failed, read?.kind)
    }

    @Test
    fun aChangeTakenWithAnAnswerThatCannotBeReadIsUnconfirmedNotRefused() {
        server.enqueue(json(""))
        val made = try {
            runBlocking { rig.api.create(server.url("/"), "jwt", 3, kotlinx.serialization.json.buildJsonObject { put("title", kotlinx.serialization.json.JsonPrimitive("Call back")) }) }
            null
        } catch (e: VikunjaException) {
            e
        }
        assertEquals(VikunjaException.Kind.Unconfirmed, made?.kind)
        // A read whose answer cannot be read is only a failure.
        server.enqueue(json("<html>"))
        val read = try {
            runBlocking { rig.api.user(server.url("/"), "jwt") }
            null
        } catch (e: VikunjaException) {
            e
        }
        assertEquals(VikunjaException.Kind.Failed, read?.kind)
    }

    @Test
    fun tasksAreReadAcrossProjectsWithDueDatePriorityDoneStateProjectAndLabels() {
        read()
        server.takeRequest()
        server.takeRequest()
        val listed = server.takeRequest().requestUrl!!
        assertEquals("/api/v1/tasks", listed.encodedPath)
        assertEquals("done = false", listed.queryParameter("filter"))
        assertEquals("1", listed.queryParameter("page"))

        assertEquals(listOf("Inbox", "House"), todo.lists.value.map { it.title })
        val bins = items().single { it.id == "11" }
        assertEquals(TodoItem("11", "4", "Bins out", false, OffsetDateTime.parse("2027-01-15T18:00:00-08:00").toInstant().toEpochMilli(), "House", 3, listOf("chores")), bins)
        // The zero time is no due date.
        assertNull(items().single { it.id == "12" }.dueMillis)
        // Archived projects and done tasks are left out, whatever an older server sends.
        assertEquals(setOf("11", "12"), items().map { it.id }.toSet())
        assertEquals(3L, todo.defaultProject.value)
        assertEquals(listOf(3L, 4L), todo.projects.value.map { it.id })
        assertNull(todo.line.value)
    }

    @Test
    fun favoritesAndSavedFiltersAreNotProjectsAndAreNeverOfferedForNewTasks() {
        val withViews = """[{"id":-1,"title":"Favorites"},{"id":-2,"title":"Due this week"},{"id":-7,"title":"Waiting"},{"id":3,"title":"Inbox"},{"id":4,"title":"House"}]"""
        server.enqueue(json(user))
        server.enqueue(json(withViews))
        server.enqueue(json(tasks))
        runBlocking { todo.refresh(manual = true) }
        assertEquals(listOf(3L, 4L), todo.projects.value.map { it.id })
        assertEquals(listOf("3", "4"), todo.lists.value.map { it.id })
    }

    @Test
    fun aProjectIsNamedAfterThoseItSitsIn() {
        val all = listOf(
            VikunjaProject(1, "Home"),
            VikunjaProject(2, "Inbox", parent = 1),
            VikunjaProject(3, "Work"),
            VikunjaProject(4, "Inbox", parent = 3),
            VikunjaProject(5, "Lost", parent = 99),
            VikunjaProject(6, "", parent = 4),
        )
        assertEquals("Home / Inbox", VikunjaTodo.pathOf(all[1], all))
        assertEquals("Work / Inbox", VikunjaTodo.pathOf(all[3], all))
        assertEquals("Home", VikunjaTodo.pathOf(all[0], all))
        // A parent not listed ends the path; a project with no title still says so.
        assertEquals("Lost", VikunjaTodo.pathOf(all[4], all))
        assertEquals("Work / Inbox / (no title)", VikunjaTodo.pathOf(all[5], all))
        // A loop in what a server sends stops.
        val loop = listOf(VikunjaProject(7, "A", parent = 8), VikunjaProject(8, "B", parent = 7))
        assertTrue(VikunjaTodo.pathOf(loop[0], loop).isNotEmpty())
    }

    @Test
    fun anOlderServerIsAskedAtTasksAll() {
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json("""{"message":"Not Found"}""", 404))
        server.enqueue(json(tasks))
        runBlocking { todo.refresh(manual = true) }
        repeat(3) { server.takeRequest() }
        assertEquals("/api/v1/tasks/all", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals(2, items().size)
    }

    @Test
    fun everyPageIsReadUntilTheLastOne() {
        val page1 = (1..50).joinToString(",", "[", "]") { """{"id":$it,"title":"t$it","project_id":3}""" }
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(page1).addHeader("x-pagination-total-pages", "2"))
        server.enqueue(json("""[{"id":51,"title":"t51","project_id":3}]""").addHeader("x-pagination-total-pages", "2"))
        runBlocking { todo.refresh(manual = true) }
        assertEquals(51, items().size)
        repeat(3) { server.takeRequest() }
        assertEquals("2", server.takeRequest().requestUrl!!.queryParameter("page"))
    }

    @Test
    fun moreTaskPagesThanAreEverAskedForFailTheReadAndKeepWhatWasShown() {
        read()
        val before = todo.lists.value
        server.enqueue(json(user))
        server.enqueue(json(projects))
        repeat(40) { page -> server.enqueue(json("""[{"id":${100 + page},"title":"t","project_id":3}]""").addHeader("x-pagination-total-pages", "99")) }
        runBlocking { todo.refresh(manual = true) }
        assertEquals(before, todo.lists.value)
        assertNotNull(todo.line.value)
    }

    @Test
    fun theServersPageCountIsFollowedEvenWhenItSendsShortPages() {
        // A server that caps pages below the size asked for.
        val page1 = (1..30).joinToString(",", "[", "]") { """{"id":$it,"title":"t$it","project_id":3}""" }
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(page1).addHeader("x-pagination-total-pages", "2"))
        server.enqueue(json("""[{"id":31,"title":"t31","project_id":3}]""").addHeader("x-pagination-total-pages", "2"))
        runBlocking { todo.refresh(manual = true) }
        assertEquals(31, items().size)
    }

    @Test
    fun aTaskPushedOntoTheNextPageDuringTheReadShowsOnce() {
        // A task joined the open set between the two pages, so the last of page one comes again first on page two.
        val page1 = (1..50).joinToString(",", "[", "]") { """{"id":$it,"title":"t$it","project_id":3}""" }
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(page1).addHeader("x-pagination-total-pages", "2"))
        server.enqueue(json("""[{"id":50,"title":"t50","project_id":3},{"id":51,"title":"t51","project_id":3}]""").addHeader("x-pagination-total-pages", "2"))
        runBlocking { todo.refresh(manual = true) }
        val ids = items().map { it.id }
        assertEquals(51, ids.size)
        assertEquals(ids.toSet().size, ids.size)
        // Nor is it kept twice for the next start.
        val again = VikunjaTodo(rig.account, rig.api, VikunjaTokens(rig.account, rig.api) { rig.now }, rig.cache, rig.outboxes, { rig.now })
        server.enqueue(json("""{"message":"Internal error"}""", 500))
        runBlocking { again.refresh(manual = false) }
        assertEquals(ids, again.lists.value.flatMap { it.items }.map { it.id })
    }

    @Test
    fun aCacheThatCannotBeReadIsPassedOverAndTheServerAsked() {
        val unreadable = object : Blobs {
            override fun read(name: String): String = throw IOException("disk")
            override fun has(name: String) = true
            override fun write(name: String, text: String?) = Unit
        }
        val again = VikunjaTodo(rig.account, rig.api, VikunjaTokens(rig.account, rig.api) { rig.now }, unreadable, rig.outboxes, { rig.now })
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(tasks))
        runBlocking { again.refresh(manual = false) }
        assertEquals(listOf("11", "12"), again.lists.value.flatMap { it.items }.map { it.id }.sorted())
    }

    @Test
    fun aTaskKeptTwiceShowsOnce() {
        val item = """{"id":"5","listId":"3","text":"a","checked":false}"""
        rig.cache.write("tasks.json", """{"server":"${rig.address}","user":7,"lists":[{"id":"3","title":"Inbox","items":[$item,$item]},{"id":"3","title":"Inbox","items":[$item]}]}""")
        server.enqueue(json("""{"message":"Internal error"}""", 500))
        runBlocking { todo.refresh(manual = false) }
        assertEquals(listOf("3"), todo.lists.value.map { it.id })
        assertEquals(listOf("5"), items().map { it.id })
    }

    @Test
    fun aPageShowingAgainSoonAfterDoesNotReadAgainButAskingDoes() {
        read()
        runBlocking { todo.refresh(manual = false) }
        assertEquals(3, server.requestCount)
        rig.now += VikunjaTodo.FRESH_MS
        rig.signedIn(VikunjaSession(rig.freshJwt(), "r1"))
        read()
        assertEquals(6, server.requestCount)
    }

    @Test
    fun whatWasReadIsKeptForTheNextStartAndGoesWithSignOut() {
        read()
        val again = VikunjaTodo(rig.account, rig.api, VikunjaTokens(rig.account, rig.api) { rig.now }, rig.cache, rig.outboxes, { rig.now })
        // Nothing is read from storage when the app starts, only when a page first asks.
        assertTrue(again.lists.value.isEmpty())
        server.enqueue(json("""{"message":"Internal error"}""", 500))
        runBlocking { again.refresh(manual = false) }
        assertEquals(todo.lists.value, again.lists.value)
        assertEquals(todo.projects.value, again.projects.value)
        assertEquals(3L, again.defaultProject.value)
        server.enqueue(json("{}"))
        runBlocking { rig.vikunja.signOut() }
        assertTrue(rig.cache.map.isEmpty())
        assertTrue(todo.lists.value.isEmpty())
    }

    @Test
    fun aTickAndATaskTheServerTookAreKeptForTheNextStart() {
        read()
        val bins = items().single { it.id == "11" }
        server.enqueue(json("""{"id":11,"title":"Bins out","done":false,"project_id":4}"""))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":true,"project_id":4}"""))
        runBlocking { todo.setChecked(bins, true) }
        server.enqueue(json("""{"id":15,"title":"Call back","done":false,"project_id":3}"""))
        assertNull(runBlocking { todo.add("Call back", dueToday = false) })
        // The next start is offline: what it shows is what was kept.
        val again = VikunjaTodo(rig.account, rig.api, VikunjaTokens(rig.account, rig.api) { rig.now }, rig.cache, rig.outboxes, { rig.now })
        server.enqueue(json("""{"message":"Internal error"}""", 500))
        runBlocking { again.refresh(manual = false) }
        val kept = again.lists.value.flatMap { it.items }
        assertTrue(kept.single { it.id == "11" }.checked)
        assertEquals("Call back", kept.single { it.id == "15" }.text)
    }

    @Test
    fun whatWasReadForAnotherUserOnTheSameServerIsNeverShown() {
        read()
        rig.signedIn(VikunjaSession(rig.freshJwt(), "r1"), userId = 8)
        val again = VikunjaTodo(rig.account, rig.api, VikunjaTokens(rig.account, rig.api) { rig.now }, rig.cache, rig.outboxes, { rig.now })
        server.enqueue(json("""{"message":"Internal error"}""", 500))
        runBlocking { again.refresh(manual = false) }
        assertTrue(again.lists.value.isEmpty())
    }

    @Test
    fun aTickTheServerTookDuringAReadIsNotUndoneByThatRead() {
        read()
        rig.now += VikunjaTodo.FRESH_MS
        val bins = items().single { it.id == "11" }
        // The read's task list is answered as it stood before the tick, after the tick went through.
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(tasks).setHeadersDelay(400, TimeUnit.MILLISECONDS))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":false,"project_id":4}"""))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":true,"project_id":4}"""))
        runBlocking {
            val reading = launch(Dispatchers.IO) { todo.refresh(manual = true) }
            // The first read made three calls; this one's third is the task list.
            while (server.requestCount < 6) delay(10)
            todo.setChecked(bins, true)
            reading.join()
        }
        assertNull(todo.line.value)
        assertTrue(items().single { it.id == "11" }.checked)
    }

    @Test
    fun aTickWaitingWhenTheAccountChangesIsNeverSent() {
        read()
        val someday = items().single { it.id == "12" }
        val bins = items().single { it.id == "11" }
        val before = server.requestCount
        // The first tick holds the writes while the second waits behind it.
        server.enqueue(json("""{"id":12,"title":"Someday","done":false,"project_id":3}""").setHeadersDelay(400, TimeUnit.MILLISECONDS))
        server.enqueue(json("""{"id":12,"title":"Someday","done":true,"project_id":3}"""))
        runBlocking {
            val first = launch(Dispatchers.IO) { todo.setChecked(someday, true) }
            while (server.requestCount < before + 1) delay(10)
            val second = launch(Dispatchers.IO) { todo.setChecked(bins, true) }
            delay(100)
            // Signed out, or into another account, meanwhile.
            todo.clear()
            first.join()
            second.join()
        }
        // The first tick's read of the task, and nothing after: its write is not sent once the account changed.
        assertEquals(before + 1, server.requestCount)
        assertTrue(items().isEmpty())
        assertNull(todo.line.value)
    }

    @Test
    fun aTickTurnedDownWhileTheAccountChangesIsNotTriedAgainUnderTheNewOne() {
        read()
        val bins = items().single { it.id == "11" }
        val before = server.requestCount
        server.enqueue(json("""{"message":"expired"}""", 401).setHeadersDelay(400, TimeUnit.MILLISECONDS))
        runBlocking {
            val tick = launch(Dispatchers.IO) { todo.setChecked(bins, true) }
            while (server.requestCount < before + 1) delay(10)
            // Signed into another account while the refusal was on its way.
            todo.clear()
            tick.join()
        }
        // Neither a renewal nor the call again.
        assertEquals(before + 1, server.requestCount)
        assertNull(todo.line.value)
    }

    @Test
    fun aTickIsSeenThroughWhenThePageThatAskedGoes() {
        read()
        val bins = items().single { it.id == "11" }
        val before = server.requestCount
        server.enqueue(json("""{"id":11,"title":"Bins out","done":false,"project_id":4}"""))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":true,"project_id":4}""").setHeadersDelay(400, TimeUnit.MILLISECONDS))
        runBlocking {
            val tick = launch(Dispatchers.IO) { todo.setChecked(bins, true) }
            while (server.requestCount < before + 2) delay(10)
            // The page goes while the write is on its way: the write finishes, and is kept.
            tick.cancel()
            tick.join()
            todo.idle()
        }
        assertEquals(before + 2, server.requestCount)
        assertTrue(items().single { it.id == "11" }.checked)
        assertNull(todo.line.value)
    }

    @Test
    fun aTickIsSentAsTheWholeTaskWithDoneSetAndShowsAtOnce() {
        read()
        repeat(3) { server.takeRequest() }
        val bins = items().single { it.id == "11" }
        server.enqueue(json("""{"id":11,"title":"Bins out","description":"<p>the green one</p>","done":false,"project_id":4,"repeat_after":0}"""))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":true,"project_id":4}"""))
        runBlocking { todo.setChecked(bins, true) }

        assertEquals("/api/v1/tasks/11", server.takeRequest().requestUrl!!.encodedPath)
        val write = server.takeRequest()
        assertEquals("POST", write.method)
        assertEquals("/api/v1/tasks/11", write.requestUrl!!.encodedPath)
        val body = Json.parseToJsonElement(write.body.readUtf8()).jsonObject
        assertEquals("true", body["done"]!!.jsonPrimitive.content)
        // Every field the server gave goes back, so nothing is cleared.
        assertEquals("<p>the green one</p>", body["description"]!!.jsonPrimitive.content)
        assertTrue(items().single { it.id == "11" }.checked)
        assertNull(todo.line.value)
    }

    @Test
    fun aTickTheServerDoesNotTakeIsUndoneWithOneLine() {
        read()
        val bins = items().single { it.id == "11" }
        server.enqueue(json("""{"id":11,"title":"Bins out","done":false,"project_id":4}"""))
        server.enqueue(json("""{"message":"Internal error"}""", 500))
        runBlocking { todo.setChecked(bins, true) }
        assertFalse(items().single { it.id == "11" }.checked)
        assertEquals("could not mark it done: vikunja answered with an error", todo.line.value)
    }

    @Test
    fun untickingATaskNoLongerListedPutsItBackAndARefusalTakesItOutAgain() {
        read()
        val bins = items().single { it.id == "11" }
        // Read again after it was done elsewhere: it is gone from the lists.
        rig.now += VikunjaTodo.FRESH_MS
        read(tasksAnswer = "[]")
        assertTrue(items().isEmpty())
        server.enqueue(json("""{"id":11,"done":true}"""))
        server.enqueue(json("""{"id":11,"done":false}"""))
        runBlocking { todo.setChecked(bins.copy(checked = true), false) }
        assertEquals(listOf("11"), items().map { it.id })
        assertFalse(items().single().checked)

        server.enqueue(json("", 503))
        runBlocking { todo.setChecked(items().single(), true) }
        assertFalse(items().single().checked)
        assertNotNull(todo.line.value)
    }

    @Test
    fun quickAddGoesToTheDefaultProjectWithItsTitleAndTodaysDueDate() {
        read()
        repeat(3) { server.takeRequest() }
        server.enqueue(json("""{"id":20,"title":"Call the vet","project_id":3,"due_date":"2027-01-01T23:59:00Z"}"""))
        assertNull(runBlocking { todo.add("  Call the vet ", dueToday = true) })
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/v1/projects/3/tasks", put.requestUrl!!.encodedPath)
        val body = Json.parseToJsonElement(put.body.readUtf8()).jsonObject
        assertEquals("Call the vet", body["title"]!!.jsonPrimitive.content)
        val due = OffsetDateTime.parse(body["due_date"]!!.jsonPrimitive.content)
        val zone = ZoneId.systemDefault()
        assertEquals(Instant.ofEpochMilli(rig.now).atZone(zone).toLocalDate(), due.atZoneSameInstant(zone).toLocalDate())
        assertEquals(23, due.atZoneSameInstant(zone).hour)
        assertEquals(59, due.atZoneSameInstant(zone).minute)
        assertEquals("Inbox", items().single { it.id == "20" }.listName)
    }

    @Test
    fun quickAddWithoutTodayHasNoDueDateAndGoesToTheProjectPickedInSettings() {
        rig.account.chooseProject(4)
        read()
        repeat(3) { server.takeRequest() }
        server.enqueue(json("""{"id":21,"title":"Paint","project_id":4}"""))
        assertNull(runBlocking { todo.add("Paint", dueToday = false) })
        val put = server.takeRequest()
        assertEquals("/api/v1/projects/4/tasks", put.requestUrl!!.encodedPath)
        val sent = Json.parseToJsonElement(put.body.readUtf8()).jsonObject
        // No due date: only the title, and the hidden mark the task is known by if its answer never comes.
        assertEquals(setOf("title", "description"), sent.keys)
        assertTrue(Regex("<!-- gemstone request [0-9a-f-]{36} -->").matches(sent["description"]!!.jsonPrimitive.content))
    }

    @Test
    fun withNoDefaultProjectAndNonePickedAddingIsBlockedAndSaysWhere() {
        server.enqueue(json("""{"username":"sam","settings":{"default_project_id":0}}"""))
        server.enqueue(json(projects))
        server.enqueue(json("[]"))
        runBlocking { todo.refresh(manual = true) }
        assertEquals(VikunjaTodo.NO_PROJECT, todo.addBlocked.value)
        assertEquals(VikunjaTodo.NO_PROJECT, runBlocking { todo.add("x", false) })
        assertEquals(3, server.requestCount)
    }

    @Test
    fun beforeTheFirstReadAddingIsNotBlockedAndAsksForTheDefaultProject() {
        // Signed in, nothing read or kept yet: the default project is not known, which is not "none set".
        runBlocking { todo.accountChanged() }
        assertNull(todo.defaultProject.value)
        assertNull(todo.addBlocked.value)
        server.enqueue(json(user))
        server.enqueue(json("""{"id":22,"title":"Milk","project_id":3}"""))
        assertNull(runBlocking { todo.add("Milk", dueToday = false) })
        assertEquals("/api/v1/user", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals("/api/v1/projects/3/tasks", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals(3L, todo.defaultProject.value)
        // Shown at once, though no project has been read yet.
        assertEquals(listOf("22"), items().map { it.id })
    }

    @Test
    fun keptTasksOpenAddingBeforeTheReadAnswers() {
        read()
        val again = VikunjaTodo(rig.account, rig.api, VikunjaTokens(rig.account, rig.api) { rig.now }, rig.cache, rig.outboxes, { rig.now })
        assertNull(again.addBlocked.value)
        // The read hangs; what was kept already says where new tasks go.
        server.enqueue(json(user).setHeadersDelay(400, TimeUnit.MILLISECONDS))
        server.enqueue(json(projects))
        server.enqueue(json(tasks))
        runBlocking {
            val reading = launch(Dispatchers.IO) { again.refresh(manual = false) }
            while (again.defaultProject.value == null) delay(10)
            assertEquals(3L, again.defaultProject.value)
            assertNull(again.addBlocked.value)
            reading.join()
        }
    }

    @Test
    fun aReadFinishingAfterASignOutShowsAndKeepsNothing() {
        read()
        rig.now += VikunjaTodo.FRESH_MS
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(tasks).setHeadersDelay(400, TimeUnit.MILLISECONDS))
        runBlocking {
            val reading = launch(Dispatchers.IO) { todo.refresh(manual = true) }
            while (server.requestCount < 6) delay(10)
            todo.clear()
            reading.join()
        }
        assertTrue(items().isEmpty())
        assertTrue(rig.cache.map.isEmpty())
    }

    @Test
    fun aTickTheServerTookStaysWhatARefusedUntickGoesBackToAfterAFailedRead() {
        read()
        val bins = items().single { it.id == "11" }
        server.enqueue(json("""{"id":11,"title":"Bins out","done":false,"project_id":4}"""))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":true,"project_id":4}"""))
        runBlocking { todo.setChecked(bins, true) }
        server.enqueue(json("""{"message":"Internal error"}""", 500))
        runBlocking { todo.refresh(manual = true) }
        server.enqueue(json("", 503))
        runBlocking { todo.setChecked(bins.copy(checked = true), false) }
        assertTrue(items().single { it.id == "11" }.checked)
    }

    @Test
    fun twoRefusedTapsPutTheTaskBackAsTheServerHasIt() {
        read()
        val bins = items().single { it.id == "11" }
        val before = server.requestCount
        // Done, then not done again while the first is on its way; the server takes neither.
        server.enqueue(json("", 503).setHeadersDelay(300, TimeUnit.MILLISECONDS))
        server.enqueue(json("", 503))
        runBlocking {
            val first = launch(Dispatchers.IO) { todo.setChecked(bins, true) }
            while (server.requestCount < before + 1) delay(10)
            val second = launch(Dispatchers.IO) { todo.setChecked(bins.copy(checked = true), false) }
            first.join()
            second.join()
        }
        assertFalse(items().single { it.id == "11" }.checked)
    }

    @Test
    fun aTasksPageIsOnTheServersWebPages() {
        assertEquals(rig.address + "tasks/11", todo.pageOf(TodoItem("11", "4", "x", false)))
    }

    @Test
    fun offlineTheLastTasksStayWithALineSayingSo() {
        read()
        rig.now += VikunjaTodo.FRESH_MS
        server.shutdown()
        runBlocking { todo.refresh(manual = true) }
        assertEquals(2, items().size)
        // A server that does not answer, with the phone online, is unreachable; the line says how old the tasks are.
        assertEquals("vikunja unreachable · showing what was saved 2 min ago", todo.line.value)
    }
}
