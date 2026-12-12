package io.github.xerootg.gemstone.todo.vikunja

import io.github.xerootg.gemstone.automation.ActionHttp
import io.github.xerootg.gemstone.backup.MapBlobs
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.gatedClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.Inet4Address
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Ticks and new tasks made while Vikunja cannot be reached wait on the phone and go once, when back. */
class VikunjaWaitingTest {
    private lateinit var server: MockWebServer
    private lateinit var rig: VikunjaRig
    private val network = FakeNetwork()
    private val blobs = MapBlobs()
    private lateinit var vikunja: Vikunja

    // What waits in the outboxes, as stored.
    private fun waitingText(): String? = blobs.map.values.joinToString().takeIf { it.isNotEmpty() }

    private val user = """{"id":7,"username":"sam","settings":{"default_project_id":3}}"""
    private val projects = """[{"id":3,"title":"Inbox","is_archived":false},{"id":4,"title":"House","is_archived":false}]"""
    private val tasks = """[{"id":11,"title":"Bins out","done":false,"project_id":4}]"""

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        rig = VikunjaRig(server)
        rig.signedIn(VikunjaSession(rig.freshJwt(), "r1"))
        vikunja = make()
    }

    @After
    fun stop() = server.shutdown()

    // Whether the server's certificate is one the phone takes; false, every call fails as one it will not.
    @Volatile
    private var trusted = true

    // The to-do as the app makes it, its calls held to the fake network.
    private fun make(): Vikunja {
        // A change is sent on one connection only, so the test server's name is held to the one
        // address it listens on, as a server's usually is.
        val ipv4 = gatedClient(network, Gate(network, restMs = 0)).newBuilder().dns(
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname).filterIsInstance<Inet4Address>()
            },
        ).addInterceptor { chain ->
            if (!trusted) throw SSLHandshakeException("not trusted").apply { initCause(CertificateException("unknown issuer")) }
            chain.proceed(chain.request())
        }.build()
        val calls = ActionHttp(ipv4)
        return Vikunja(rig.account, VikunjaApi(calls.read, calls.send), rig.cache, Outboxes(blobs, "vikunja", Held.serializer())) { rig.now }
    }

    private val todo get() = vikunja.todo

    private fun read() {
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(tasks))
        runBlocking { todo.refresh(manual = true) }
        repeat(3) { server.takeRequest() }
    }

    private fun items() = todo.lists.value.flatMap { it.items }

    @Test
    fun aTickOfflineWaitsStillShownAndIsSentOnceWhenBack() = runBlocking {
        read()
        network.reach.value = Reach.None
        val bins = items().single { it.id == "11" }
        todo.setChecked(bins, true)
        todo.idle()
        assertEquals(true, items().single { it.id == "11" }.checked)
        assertEquals(VikunjaTodo.WAITING, todo.line.value)
        assertEquals(0, server.requestCount - 3)

        // Kept on the phone, so the app closing and opening again keeps it.
        assertTrue(waitingText()!!.contains("tick:11"))
        vikunja = make()
        network.reach.value = Reach.Internet
        server.enqueue(json("""{"id":11,"title":"Bins out","done":false,"project_id":4}"""))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":true,"project_id":4}"""))
        todo.sendWaiting()
        todo.idle()
        val sent = generateSequence { server.takeRequest(1, TimeUnit.SECONDS) }.toList()
        val updates = sent.filter { it.method == "POST" && it.path == "/api/v1/tasks/11" }
        assertEquals(1, updates.size)
        assertEquals(true, Json.parseToJsonElement(updates.single().body.readUtf8()).jsonObject["done"]!!.jsonPrimitive.content.toBoolean())
        assertNull(waitingText())
        // Nothing left to send a second time.
        todo.sendWaiting()
        todo.idle()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aTickTheServerMissedWhileThePhoneStayedOnlineIsSentOnceItAnswersAgain() = runBlocking {
        read()
        // Vikunja restarting: nothing listens on its port, while the phone's network is fine.
        val port = server.port
        server.shutdown()
        todo.setChecked(items().single { it.id == "11" }, true)
        todo.idle()
        assertEquals(true, items().single { it.id == "11" }.checked)
        // Not "offline": the phone has its network, the server did not answer.
        assertEquals(VikunjaTodo.WAITING_UNREACHABLE, todo.line.value)

        // Back: the next read that works sends what waited, without the network changing.
        server = MockWebServer().apply { start(port) }
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(tasks))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":false,"project_id":4}"""))
        server.enqueue(json("""{"id":11,"title":"Bins out","done":true,"project_id":4}"""))
        todo.refresh(manual = true)
        todo.idle()
        val sent = generateSequence { server.takeRequest(1, TimeUnit.SECONDS) }.toList()
        assertEquals(1, sent.count { it.method == "POST" && it.path == "/api/v1/tasks/11" })
        assertNull(waitingText())
        todo.sendWaiting()
        todo.idle()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aTaskAddedOfflineShowsAndIsAddedOnceWhenBack() = runBlocking {
        read()
        network.reach.value = Reach.None
        assertNull(todo.add("Call the plumber", dueToday = false))
        todo.idle()
        assertTrue(items().any { it.text == "Call the plumber" })
        // Not on the server yet, it cannot be ticked, and a tap says why.
        todo.setChecked(items().single { it.text == "Call the plumber" }, true)
        todo.idle()
        assertEquals(VikunjaTodo.NOT_SENT_YET, todo.line.value)
        network.reach.value = Reach.Internet
        server.enqueue(json("""{"id":20,"title":"Call the plumber","done":false,"project_id":3}"""))
        todo.sendWaiting()
        todo.idle()
        val created = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT", created.method)
        assertEquals("/api/v1/projects/3/tasks", created.path)
        // Shown once, now as the server's own task.
        assertEquals(listOf("20"), items().filter { it.text == "Call the plumber" }.map { it.id })
        todo.sendWaiting()
        todo.idle()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aNewTaskWhoseAnswerNeverCameIsLookedForBeforeItGoesAgain() = runBlocking {
        read()
        network.reach.value = Reach.None
        todo.add("Call the plumber", dueToday = false)
        todo.idle()
        network.reach.value = Reach.Internet
        // It may have arrived: the connection drops after it was sent.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        todo.sendWaiting()
        todo.idle()
        val put = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertTrue(put.method == "PUT")
        val mark = Json.parseToJsonElement(put.body.readUtf8()).jsonObject["description"]!!.jsonPrimitive.content
        // Still shown, and still waiting: not sent again blindly, and not lost.
        assertEquals(VikunjaTodo.WAITING_UNREACHABLE, todo.line.value)
        assertTrue(items().any { it.text == "Call the plumber" })
        assertTrue(waitingText()!!.contains("Call the plumber"))
        // Next time it is looked for first: the server made it after all, so nothing more is sent.
        server.enqueue(json("""[{"id":20,"title":"Call the plumber","done":false,"project_id":3,"created":"2027-01-15T08:00:00Z","description":${Json.encodeToString(String.serializer(), mark)}}]"""))
        todo.sendWaiting()
        todo.idle()
        val sent = generateSequence { server.takeRequest(500, TimeUnit.MILLISECONDS) }.toList()
        assertEquals(listOf("GET"), sent.map { it.method })
        assertEquals(listOf("20"), items().filter { it.text == "Call the plumber" }.map { it.id })
        assertNull(waitingText())
    }

    @Test
    fun aNewTaskWhoseAnswerNeverCameAndThatTheServerLacksGoesOnce() = runBlocking {
        read()
        network.reach.value = Reach.None
        todo.add("Call the plumber", dueToday = false)
        todo.idle()
        network.reach.value = Reach.Internet
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        todo.sendWaiting()
        todo.idle()
        server.takeRequest(1, TimeUnit.SECONDS)
        // Looked for and not there: sent again, once.
        server.enqueue(json(tasks))
        server.enqueue(json("""{"id":20,"title":"Call the plumber","done":false,"project_id":3}"""))
        todo.sendWaiting()
        todo.idle()
        val sent = generateSequence { server.takeRequest(500, TimeUnit.MILLISECONDS) }.toList()
        assertEquals(listOf("GET", "PUT"), sent.map { it.method })
        assertNull(waitingText())
    }

    @Test
    fun aTaskAddedOfflineWithNoDefaultProjectWaitsForTheOwnerAndGoesOnceOneIsChosen() = runBlocking {
        // Nothing read yet, so where new tasks go is not known when it is typed.
        network.reach.value = Reach.None
        todo.accountChanged()
        assertNull(todo.add("Call the plumber", dueToday = false))
        todo.idle()
        network.reach.value = Reach.Internet
        // The server has no default project: the task cannot go, and is not dropped.
        server.enqueue(json("""{"id":7,"username":"sam","settings":{"default_project_id":0}}"""))
        todo.sendWaiting()
        todo.idle()
        assertEquals("/api/v1/user", server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)
        assertEquals("“Call the plumber” not added yet: " + VikunjaTodo.NO_PROJECT, todo.line.value)
        assertTrue(items().any { it.text == "Call the plumber" })
        assertTrue(waitingText()!!.contains("Call the plumber"))
        // Not tried again by itself.
        todo.sendWaiting()
        todo.idle()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        // The owner picks a project in settings: it goes there, once.
        rig.account.chooseProject(4)
        server.enqueue(json("""{"id":20,"title":"Call the plumber","done":false,"project_id":4}"""))
        todo.accountChanged()
        todo.idle()
        val created = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/projects/4/tasks", created.path)
        assertNull(waitingText())
    }

    @Test
    fun aTaskWaitingForTheOwnerIsLetGoByTickingIt() = runBlocking {
        network.reach.value = Reach.None
        todo.accountChanged()
        todo.add("Call the plumber", dueToday = false)
        todo.idle()
        network.reach.value = Reach.Internet
        server.enqueue(json("""{"id":7,"username":"sam","settings":{"default_project_id":0}}"""))
        todo.sendWaiting()
        todo.idle()
        todo.setChecked(items().single { it.text == "Call the plumber" }, true)
        todo.idle()
        assertTrue(items().none { it.text == "Call the plumber" })
        assertNull(waitingText())
    }

    @Test
    fun changesWaitingAreNeverSentAsAnotherServerOrUser() = runBlocking {
        read()
        network.reach.value = Reach.None
        todo.setChecked(items().single { it.id == "11" }, true)
        todo.add("Call the plumber", dueToday = false)
        todo.idle()
        assertTrue(waitingText() != null)
        // Signed in again as someone else on the same server: what waited is let go, unsent.
        todo.replace { rig.signedIn(VikunjaSession(rig.freshJwt("b"), "r9"), userId = 8) }
        network.reach.value = Reach.Internet
        todo.sendWaiting()
        todo.idle()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        assertNull(waitingText())
        assertTrue(items().none { it.text == "Call the plumber" })
    }

    @Test
    fun aTaskWaitingWhenTheSignInIsTurnedDownKeepsWaitingAndGoesOnceSignedInAgain() = runBlocking {
        read()
        // As the app does at start: the account as it stands is noted.
        todo.accountChanged()
        network.reach.value = Reach.None
        todo.add("Call the plumber", dueToday = false)
        todo.idle()
        // A long time offline: the sign-in needs renewing, and the server turns the renewal down.
        rig.now += 9 * 60_000
        network.reach.value = Reach.Internet
        server.enqueue(json("""{"code":16004,"message":"expired"}""", 401))
        todo.sendWaiting()
        todo.idle()
        assertEquals("/api/v1/user/token/refresh", server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)
        // Nothing was made, so the task is still on the phone, shown, and named in the line.
        assertTrue(items().any { it.text == "Call the plumber" })
        assertTrue(waitingText()!!.contains("Call the plumber"))
        assertEquals("“Call the plumber” not added yet: " + VikunjaAccount.SIGN_IN_AGAIN, todo.line.value)

        // The app hears the account was signed out, as it does every change of it.
        assertTrue(rig.account.state.value is VikunjaAccount.State.SignedOut)
        todo.accountChanged()
        // Not tried again by itself while the sign-in is still the refused one.
        todo.sendWaiting()
        todo.idle()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        // Signed in again: the change the owner made sends it.
        rig.signedIn(VikunjaSession(rig.freshJwt(), "r2"))
        server.enqueue(json("""{"id":20,"title":"Call the plumber","done":false,"project_id":3}"""))
        todo.accountChanged()
        todo.idle()
        val sent = generateSequence { server.takeRequest(1, TimeUnit.SECONDS) }.toList()
        assertEquals(1, sent.count { it.method == "PUT" && it.path == "/api/v1/projects/3/tasks" })
        assertNull(waitingText())
    }

    @Test
    fun signingOutLetsEveryWaitingChangeGo() = runBlocking {
        read()
        network.reach.value = Reach.None
        todo.add("Call the plumber", dueToday = false)
        todo.idle()
        assertTrue(waitingText() != null)
        vikunja.signOut()
        assertNull(waitingText())
    }

    // A task the server lists, made [minutesAfter] the test's clock reads now, with [description].
    private fun listed(id: Int, title: String, minutesAfter: Int, description: String = "") =
        """{"id":$id,"title":"$title","done":false,"project_id":3,"created":"${java.time.Instant.ofEpochMilli(rig.now + minutesAfter * 60_000L)}","description":${Json.encodeToString(String.serializer(), description)}}"""

    // A page of tasks, saying how many pages there are.
    private fun page(tasks: List<String>, pages: Int) = json(tasks.joinToString(",", "[", "]")).setHeader("x-pagination-total-pages", pages.toString())

    // Adds a task whose answer never comes; gives the mark it was sent with.
    private fun lostAdd(title: String): String = runBlocking {
        network.reach.value = Reach.None
        todo.add(title, dueToday = false)
        todo.idle()
        network.reach.value = Reach.Internet
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        todo.sendWaiting()
        todo.idle()
        val put = server.takeRequest(1, TimeUnit.SECONDS)!!
        Json.parseToJsonElement(put.body.readUtf8()).jsonObject["description"]!!.jsonPrimitive.content
    }

    @Test
    fun aNewTaskWhoseAnswerNeverCameIsFoundOnALaterPageAndNotMadeAgain() = runBlocking {
        read()
        val mark = lostAdd("Call the plumber")
        // Fifty tasks were made since, so it is on the second page now.
        server.enqueue(page((1..50).map { listed(100 + it, "Later $it", minutesAfter = 5) }, pages = 2))
        server.enqueue(page(listOf(listed(20, "Call the plumber", minutesAfter = 1, description = mark)), pages = 2))
        todo.sendWaiting()
        todo.idle()
        val sent = generateSequence { server.takeRequest(500, TimeUnit.MILLISECONDS) }.toList()
        assertEquals(listOf("GET", "GET"), sent.map { it.method })
        assertEquals(listOf("20"), items().filter { it.text == "Call the plumber" }.map { it.id })
        assertNull(waitingText())
    }

    @Test
    fun aNewTaskWhoseLookRunsOutOfPagesIsNotMadeAgainAndWaitsForTheOwner() = runBlocking {
        read()
        lostAdd("Call the plumber")
        // More tasks were made since than are ever read: whether it is there cannot be told.
        repeat(40) { n -> server.enqueue(page((1..50).map { listed(1000 + n * 50 + it, "Later", minutesAfter = 5) }, pages = 100)) }
        todo.sendWaiting()
        todo.idle()
        val sent = generateSequence { server.takeRequest(500, TimeUnit.MILLISECONDS) }.toList()
        assertTrue(sent.none { it.method == "PUT" })
        assertEquals("“Call the plumber” not added yet: " + VikunjaTodo.lineOf(VikunjaException(VikunjaException.Kind.Unsure)), todo.line.value)
        assertTrue(waitingText()!!.contains("NeedsYou"))
    }

    @Test
    fun aCertificateThePhoneWillNotTakeIsSaidAsSuchAndNeverTakenForBeingOffline() = runBlocking {
        read()
        trusted = false
        // A read: the certificate is named, not the server being out of reach.
        todo.refresh(manual = true)
        assertEquals(VikunjaTodo.lineOf(VikunjaException(VikunjaException.Kind.Untrusted)), todo.line.value)
        // A tick: turned down at once, not left waiting to go again by itself.
        todo.setChecked(items().single { it.id == "11" }, true)
        todo.idle()
        assertEquals("could not mark it done: vikunja's certificate is not trusted by this phone", todo.line.value)
        assertNull(waitingText())
        assertEquals(false, items().single { it.id == "11" }.checked)
        assertEquals(0, server.requestCount - 3)
    }

    @Test
    fun aTaskTurnedDownForItsProjectGoesWhereTheOwnerChoosesNext() = runBlocking {
        read()
        todo.accountChanged()
        network.reach.value = Reach.None
        todo.add("Call the plumber", dueToday = false)
        todo.idle()
        network.reach.value = Reach.Internet
        // Its project was deleted meanwhile.
        server.enqueue(json("""{"code":3001,"message":"The project does not exist."}""", 404))
        todo.sendWaiting()
        todo.idle()
        assertEquals("/api/v1/projects/3/tasks", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
        assertTrue(waitingText()!!.contains("NeedsYou"))
        // Tried again as it was, it would go to the deleted project once more; the owner's choice moves it.
        rig.account.chooseProject(4)
        server.enqueue(json("""{"id":20,"title":"Call the plumber","done":false,"project_id":4}"""))
        todo.accountChanged()
        todo.idle()
        assertEquals("/api/v1/projects/4/tasks", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
        assertNull(waitingText())
        assertEquals("4", items().single { it.text == "Call the plumber" }.listId)
    }

    @Test
    fun whyATaskWaitsForTheOwnerIsSaidAgainAfterARestartAndAReadThatWentWell() = runBlocking {
        read()
        network.reach.value = Reach.None
        todo.add("Call the plumber", dueToday = false)
        todo.idle()
        network.reach.value = Reach.Internet
        server.enqueue(json("""{"code":3001,"message":"The project does not exist."}""", 404))
        todo.sendWaiting()
        todo.idle()
        server.takeRequest(1, TimeUnit.SECONDS)
        val why = todo.line.value!!
        assertTrue(why.startsWith("“Call the plumber” not added yet"))
        // The launcher starts again: what waits is read back with why.
        vikunja = make()
        todo.sendWaiting()
        todo.idle()
        assertEquals(why, todo.line.value)
        // A page asks for the tasks (not a pull, which would send it again), and they read without trouble.
        server.enqueue(json(user))
        server.enqueue(json(projects))
        server.enqueue(json(tasks))
        todo.refresh(manual = false)
        repeat(3) { server.takeRequest(1, TimeUnit.SECONDS) }
        assertEquals(why, todo.line.value)
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        assertTrue(items().any { it.text == "Call the plumber" })
    }
}
