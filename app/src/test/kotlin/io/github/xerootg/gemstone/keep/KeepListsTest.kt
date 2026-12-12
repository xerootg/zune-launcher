package io.github.xerootg.gemstone.keep

import io.github.xerootg.gemstone.backup.InstallBox
import io.github.xerootg.gemstone.backup.MapBlobs
import io.github.xerootg.gemstone.backup.MapFile
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.internetOnly
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepListsTest {
    private val google = FakeGoogle()
    private val network = FakeNetwork()
    private val gate = Gate(network)

    // Held to the phone's network as the app's own client is.
    private val http = google.http.newBuilder().addInterceptor(gate.interceptor).build()
    private val values = MapFile()
    private val box = InstallBox()
    private val cache = MapBlobs()
    private val waiting = MapBlobs()
    private var cleared = 0
    private var online: Boolean
        get() = network.reach.value != Reach.None
        set(on) {
            network.reach.value = if (on) Reach.Internet else Reach.None
        }
    private var seconds = 1_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val now = Instant.parse("2025-06-01T12:00:00Z")

    private val account = KeepAccount(values, box, GoogleAuth(google.auth, google.url("/auth")), { cleared++ }, { seconds }, { "0123456789abcdef" })
    private fun outboxes() = Outboxes(waiting, "keep", Boolean.serializer())

    private val lists = KeepLists(account, KeepApi(http, google.url("/notes/v1/"), clock = { now.toEpochMilli() }), cache, scope, outboxes()) { now }

    private val first = changes(
        "v1",
        node("list-1", KeepTree.LIST, sort = 10, title = "shopping"),
        node("eggs", KeepTree.LIST_ITEM, parent = "list-1", sort = 20, text = "eggs", checked = false),
        node("milk", KeepTree.LIST_ITEM, parent = "list-1", sort = 10, text = "milk", checked = true),
    )

    @After
    fun close() {
        scope.cancel()
        google.close()
    }

    // Waits for everything the lists started to finish.
    private fun settle() = runBlocking {
        while (true) {
            val running = scope.coroutineContext.job.children.toList()
            if (running.isEmpty()) break
            running.forEach { it.join() }
        }
    }

    private fun signIn() = runBlocking { assertNull(account.signIn("oauth2_4/one-time")) }

    private fun items(of: KeepLists = lists) = of.view.value.notes!!.single { it.id == "list-1" }.items.associate { it.text to it.checked }

    private fun notesCalls() = google.bodies("/notes/v1/changes").map { Json.parseToJsonElement(it).jsonObject }

    private fun JsonObject.version() = (this["targetVersion"] as? JsonPrimitive)?.content

    private fun JsonObject.sentNodes() = this["nodes"] as JsonArray

    @Test
    fun `signing in trades the page's token, proves it with an access token, and keeps both only sealed`() {
        signIn()
        assertEquals(KeepAccount.State.SignedIn("owner@example.com"), account.state.value)
        assertNotNull(values.get(KeepAccount.KEY))
        assertNotNull(values.get(KeepAccount.ACCESS))
        for (stored in values.map.values) {
            val text = stored.toString()
            assertFalse(text.contains("aas_et") || text.contains("ya29") || text.contains("owner@"))
        }
        assertTrue(box.open(values.get(KeepAccount.KEY)!!)!!.contains("aas_et/master-1"))
    }

    @Test
    fun `reading picks up from the version last read, and what is kept names the account and that version`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        assertEquals(mapOf("eggs" to false, "milk" to true), items())

        google.reads["v1"] = changes("v2", node("eggs", KeepTree.LIST_ITEM, parent = "list-1", sort = 20, text = "eggs", checked = true, version = "2"))
        lists.refresh()
        settle()
        assertEquals(listOf(null, "v1"), notesCalls().map { it.version() })
        assertEquals(mapOf("eggs" to true, "milk" to true), items())
        val kept = Json.parseToJsonElement(cache.read(KeepLists.FILE)!!).jsonObject
        assertEquals(JsonPrimitive("owner@example.com"), kept["account"])
        assertEquals(JsonPrimitive("v2"), kept["version"])
        // The token reached only Google's own services, and only in the header.
        assertTrue(google.seen.filter { it.path == "/notes/v1/changes" }.all { it.authorization == "OAuth ya29.access-1" })
        assertFalse(google.bodies("/notes/v1/changes").any { it.contains("ya29") || it.contains("aas_et") })
    }

    @Test
    fun `a server asking for a full read starts again from nothing`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.reads["v1"] = """{"toVersion":"v1","forceFullResync":true}"""
        google.reads[null] = changes("v9", node("list-1", KeepTree.LIST, title = "shopping"), node("tea", KeepTree.LIST_ITEM, parent = "list-1", text = "tea", checked = false))
        lists.refresh()
        settle()
        assertEquals(listOf(null, "v1", null), notesCalls().map { it.version() })
        assertEquals(mapOf("tea" to false), items())
    }

    @Test
    fun `a second request to start over in one read is not taken as read, and no tick goes out on it`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        val again = """{"toVersion":"v1","forceFullResync":true}"""
        google.reads["v1"] = again
        google.reads[null] = again
        google.write = { sent -> changes("v2", Json.encodeToString(JsonObject.serializer(), sent)) }
        lists.setChecked("eggs", true)
        settle()
        assertEquals(listOf(null, "v1", null), notesCalls().map { it.version() })
        assertEquals(KeepLists.REFUSED, lists.view.value.line)
        assertTrue(notesCalls().none { it.sentNodes().isNotEmpty() })
    }

    @Test
    fun `a tick shows at once and is sent once, as the whole line with its ids and times, from the version last read`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.reads["v1"] = changes("v1")
        google.write = { sent -> changes("v2", Json.encodeToString(JsonObject.serializer(), JsonObject(sent + ("baseVersion" to JsonPrimitive("2"))))) }
        lists.setChecked("eggs", true)
        assertEquals(true, items()["eggs"])
        settle()
        assertEquals(true, items()["eggs"])
        // What changed since the last read is read just before the tick is built.
        assertEquals(listOf(null, "v1", "v1"), notesCalls().map { it.version() })
        val write = notesCalls().last()
        assertEquals("v1", write.version())
        val sent = write.sentNodes().single().jsonObject
        assertEquals(JsonPrimitive("eggs"), sent["id"])
        assertEquals(JsonPrimitive("srv-eggs"), sent["serverId"])
        assertEquals(JsonPrimitive("srv-list-1"), sent["parentServerId"])
        assertEquals(JsonPrimitive("1"), sent["baseVersion"])
        assertEquals(JsonPrimitive(true), sent["checked"])
        assertEquals(JsonPrimitive("2025-06-01T12:00:00.000000Z"), sent["timestamps"]!!.jsonObject["updated"])
        assertEquals(JsonPrimitive("2025-06-01T12:00:00.000000Z"), write["clientTimestamp"])
        assertEquals(1, notesCalls().count { it.sentNodes().isNotEmpty() })
        assertNull(lists.view.value.line)
    }

    @Test
    fun `a tick that fails is undone and the lists read again, and never sent again by itself`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.write = { null }
        google.reads["v1"] = changes("v1")
        lists.setChecked("eggs", true)
        settle()
        assertEquals(false, items()["eggs"])
        assertEquals(KeepLists.CHANGE_FAILED, lists.view.value.line)
        // Read, sent once, then read again; never sent a second time by itself.
        assertEquals(listOf(false, true, false), notesCalls().drop(1).map { it.sentNodes().isNotEmpty() })

        // Meanwhile another app ticked it: the read before the next tick finds it so, and nothing is sent.
        google.reads["v1"] = changes("v2", node("eggs", KeepTree.LIST_ITEM, parent = "list-1", sort = 20, text = "eggs", checked = true, version = "2"))
        lists.setChecked("eggs", true)
        settle()
        assertEquals(true, items()["eggs"])
        assertEquals(1, notesCalls().count { it.sentNodes().isNotEmpty() })
    }

    @Test
    fun `a tick the server could not merge counts as failed and the lists are read again`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.reads["v1"] = changes("v1")
        google.write = { sent -> changes("v2", Json.encodeToString(JsonObject.serializer(), JsonObject(sent + ("mergeConflict" to JsonPrimitive(true))))) }
        lists.setChecked("eggs", true)
        settle()
        assertEquals(false, items()["eggs"])
        assertEquals(KeepLists.CHANGE_FAILED, lists.view.value.line)
        assertEquals(listOf(false, true, false), notesCalls().drop(1).map { it.sentNodes().isNotEmpty() })
    }

    @Test
    fun `an empty answer to a tick is not taken as gone through, and the lists are read again`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.reads["v1"] = changes("v1")
        google.write = { "{}" }
        lists.setChecked("eggs", true)
        settle()
        assertEquals(false, items()["eggs"])
        assertEquals(KeepLists.CHANGE_FAILED, lists.view.value.line)
        assertEquals(listOf(false, true, false), notesCalls().drop(1).map { it.sentNodes().isNotEmpty() })
    }

    @Test
    fun `an empty answer to a read is not taken as read`() {
        signIn()
        google.reads[null] = "{}"
        lists.refresh()
        settle()
        assertNull(cache.read(KeepLists.FILE))
        assertEquals(KeepAccount.NEEDS_UPDATE, lists.view.value.line)
    }

    @Test
    fun `a tick then an untick of the same line each go out in turn, and the last one stands`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.reads["v1"] = changes("v1")
        google.reads["v2"] = changes("v2")
        google.write = { sent -> changes("v2", Json.encodeToString(JsonObject.serializer(), JsonObject(sent + ("baseVersion" to JsonPrimitive("2"))))) }
        lists.setChecked("eggs", true)
        lists.setChecked("eggs", false)
        assertEquals(false, items()["eggs"])
        settle()
        assertEquals(false, items()["eggs"])
        // The untick replaced the tick if it was still waiting (and the line already stood so on the
        // server, so nothing at all needed sending); whatever went, the untick went last.
        val sent = notesCalls().filter { it.sentNodes().isNotEmpty() }.map { it.sentNodes().single().jsonObject["checked"] }
        assertTrue(sent.isEmpty() || sent.last() == JsonPrimitive(false))
        assertTrue(sent.size in 0..2)
        assertTrue(waiting.map.isEmpty())
    }

    @Test
    fun `a line renamed on another device is ticked with its new words, never the old ones`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.reads["v1"] = changes("v2", node("eggs", KeepTree.LIST_ITEM, parent = "list-1", sort = 20, text = "free-range eggs", checked = false, version = "2"))
        google.write = { sent -> changes("v3", Json.encodeToString(JsonObject.serializer(), JsonObject(sent + ("baseVersion" to JsonPrimitive("3"))))) }
        lists.setChecked("eggs", true)
        settle()
        val write = notesCalls().last()
        assertEquals("v2", write.version())
        val sent = write.sentNodes().single().jsonObject
        assertEquals(JsonPrimitive("free-range eggs"), sent["text"])
        assertEquals(JsonPrimitive("2"), sent["baseVersion"])
        assertEquals(mapOf("free-range eggs" to true, "milk" to true), items())
    }

    @Test
    fun `a read that never reaches the newest shows what came but sends no tick on top of it`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.reads["v1"] = changes("v1", truncated = true)
        google.write = { sent -> changes("v2", Json.encodeToString(JsonObject.serializer(), sent)) }
        lists.setChecked("eggs", true)
        settle()
        assertEquals(false, items()["eggs"])
        assertEquals(KeepLists.UNFINISHED, lists.view.value.line)
        assertEquals(0, notesCalls().count { it.sentNodes().isNotEmpty() })
    }

    @Test
    fun `on a network that reaches only home, Google is never asked and the lists say offline`() {
        signIn()
        // Wired as the app wires it: through the client for internet services, the network
        // turning local only after the lists were made.
        val gated = KeepLists(account, KeepApi(http.internetOnly(gate), google.url("/notes/v1/"), clock = { now.toEpochMilli() }), cache, scope, outboxes()) { now }
        network.reach.value = Reach.Local
        gated.refresh()
        settle()
        assertTrue(google.bodies("/notes/v1/changes").isEmpty())
        assertEquals(KeepLists.OFFLINE_UNREAD, gated.view.value.line)
    }

    @Test
    fun `offline, nothing is asked and the lists say so`() {
        signIn()
        online = false
        lists.refresh()
        settle()
        // Nothing was ever read, so there are no lists as last read to fall back on.
        assertEquals(KeepLists.OFFLINE_UNREAD, lists.view.value.line)
        lists.setChecked("eggs", true)
        settle()
        // The tick waits, and says so.
        assertEquals(KeepLists.WAITING, lists.view.value.line)
        assertTrue(google.bodies("/notes/v1/changes").isEmpty())
        runBlocking { account.signOut() }
        signIn()

        online = true
        google.reads[null] = first
        lists.refresh()
        settle()
        online = false
        lists.refresh()
        settle()
        // What was read stays, with how old it is.
        assertEquals("offline · showing what was saved moments ago", lists.view.value.line)
        assertEquals(mapOf("eggs" to false, "milk" to true), items())
    }

    @Test
    fun `google turning the master token down signs out and drops everything kept`() {
        google.access = "Auth=ya29.access-1\nExpiry=1100\n"
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        assertNotNull(cache.read(KeepLists.FILE))

        // The access token is about to run out, and Google no longer takes the master token.
        google.access = "Error=BadAuthentication\n"
        lists.refresh()
        settle()
        assertEquals(KeepAccount.State.SignedOut(KeepAccount.DROPPED), account.state.value)
        assertNull(values.get(KeepAccount.KEY))
        assertNull(values.get(KeepAccount.ACCESS))
        assertNull(cache.read(KeepLists.FILE))
        assertNull(lists.view.value.notes)
        assertEquals(1, cleared)
    }

    @Test
    fun `signing out deletes the tokens and the kept notes and wipes the browser view`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        runBlocking { account.signOut() }
        assertEquals(KeepAccount.State.SignedOut(), account.state.value)
        assertTrue(values.map.isEmpty())
        assertNull(cache.read(KeepLists.FILE))
        assertEquals(1, cleared)
    }

    @Test
    fun `a sign-out while the kept notes are being read brings none of them back`() {
        signIn()
        cache.write(KeepLists.FILE, """{"account":"owner@example.com","version":"v7","nodes":[${node("list-9", KeepTree.LIST, title = "mine")}]}""")
        // The file is read, then the owner signs out before what was read is taken in.
        val racing = object : io.github.xerootg.gemstone.sources.feeds.Blobs by cache {
            override fun read(name: String): String? = cache.read(name).also { runBlocking { account.signOut() } }
        }
        val other = KeepLists(account, KeepApi(http, google.url("/notes/v1/")), racing, scope, outboxes()) { now }
        other.showKept()
        settle()
        assertNull(other.view.value.notes)
        assertNull(cache.read(KeepLists.FILE))
    }

    @Test
    fun `notes kept for another account are dropped, never shown`() {
        cache.write(KeepLists.FILE, """{"account":"someone@example.com","version":"v7","nodes":[${node("list-9", KeepTree.LIST, title = "theirs")}]}""")
        signIn()
        google.reads[null] = first
        lists.showKept()
        settle()
        assertEquals(emptyList<KeepNote>(), lists.view.value.notes)
        lists.refresh()
        settle()
        assertEquals(listOf<String?>(null), notesCalls().map { it.version() })
        assertEquals(listOf("shopping"), lists.view.value.notes!!.map { it.title })
    }

    @Test
    fun `with no sign-in found, an access token and notes left from an earlier one go`() = runBlocking {
        // As after importing settings without a sign-in: the access token and notes stayed behind.
        values.put(KeepAccount.ACCESS, box.seal("""{"email":"owner@example.com","token":"ya29.old","expires":9999999999}"""))
        cache.write(KeepLists.FILE, """{"account":"owner@example.com","version":"v7","nodes":[]}""")
        account.open()
        assertEquals(KeepAccount.State.SignedOut(), account.state.value)
        assertNull(values.get(KeepAccount.ACCESS))
        assertNull(cache.read(KeepLists.FILE))
    }

    @Test
    fun `a sealed sign-in the key store can no longer open asks to sign in again`() = runBlocking {
        values.put(KeepAccount.KEY, InstallBox().seal("""{"email":"owner@example.com","token":"aas_et/x","deviceId":"d"}"""))
        account.open()
        assertEquals(KeepAccount.State.SignedOut(KeepAccount.UNREADABLE), account.state.value)
        assertNull(values.get(KeepAccount.KEY))
    }

    @Test
    fun `a tick made offline waits on the phone, still shown, and is sent once when back`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        val before = notesCalls().size
        online = false
        lists.setChecked("eggs", true)
        settle()
        // Nothing asked of Google, the tick stands, and the line says it will go.
        assertEquals(before, notesCalls().size)
        assertEquals(true, items()["eggs"])
        assertEquals(KeepLists.WAITING, lists.view.value.line)

        // The app closed and opened again: the tick still shows.
        val again = KeepLists(account, KeepApi(http, google.url("/notes/v1/"), clock = { now.toEpochMilli() }), cache, scope, outboxes()) { now }
        again.showKept()
        settle()
        assertEquals(true, again.view.value.notes!!.single { it.id == "list-1" }.items.single { it.text == "eggs" }.checked)

        online = true
        google.reads["v1"] = changes("v1")
        google.write = { sent -> changes("v2", Json.encodeToString(JsonObject.serializer(), JsonObject(sent + ("baseVersion" to JsonPrimitive("2"))))) }
        again.sendWaiting()
        settle()
        assertEquals(1, notesCalls().count { it.sentNodes().isNotEmpty() })
        assertEquals(JsonPrimitive(true), notesCalls().last().sentNodes().single().jsonObject["checked"])
        // Sent once: a second time back finds nothing waiting.
        again.sendWaiting()
        settle()
        assertEquals(1, notesCalls().count { it.sentNodes().isNotEmpty() })
        assertTrue(waiting.map.isEmpty())
    }

    @Test
    fun `a tick held back after the read before it worked waits instead of being dropped`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        google.reads["v1"] = changes("v1")
        google.write = { sent -> changes("v2", Json.encodeToString(JsonObject.serializer(), JsonObject(sent + ("baseVersion" to JsonPrimitive("2"))))) }
        // The read before the tick reaches Google; the phone loses its network just after.
        google.onRead = { online = false }
        lists.setChecked("eggs", true)
        settle()
        google.onRead = null
        // Never sent, so not undone: it waits, and goes once back.
        assertEquals(0, notesCalls().count { it.sentNodes().isNotEmpty() })
        assertEquals(true, items()["eggs"])
        assertEquals(KeepLists.WAITING, lists.view.value.line)
        online = true
        lists.sendWaiting()
        settle()
        assertEquals(1, notesCalls().count { it.sentNodes().isNotEmpty() })
        assertEquals(true, items()["eggs"])
        assertTrue(waiting.map.isEmpty())
    }

    @Test
    fun `google not answering while the phone is online says unreachable, not offline`() {
        signIn()
        val dead = java.net.ServerSocket(0).use { it.localPort }
        val unreachable = KeepLists(account, KeepApi(http, "http://127.0.0.1:$dead/notes/v1/"), cache, scope, outboxes()) { now }
        unreachable.refresh()
        settle()
        assertEquals(KeepLists.UNREACHABLE_UNREAD, unreachable.view.value.line)
        unreachable.setChecked("eggs", true)
        settle()
        assertEquals(KeepLists.WAITING_UNREACHABLE, unreachable.view.value.line)
    }

    @Test
    fun `a certificate the phone will not take is named as such, and a tick is not left waiting for it`() {
        signIn()
        var trusted = true
        val checked = http.newBuilder().addInterceptor { chain ->
            if (!trusted) throw javax.net.ssl.SSLHandshakeException("not trusted").apply { initCause(java.security.cert.CertificateException("unknown issuer")) }
            chain.proceed(chain.request())
        }.build()
        val lists = KeepLists(account, KeepApi(checked, google.url("/notes/v1/"), clock = { now.toEpochMilli() }), cache, scope, outboxes()) { now }
        google.reads[null] = first
        lists.refresh()
        settle()
        trusted = false
        val untrusted = io.github.xerootg.gemstone.net.troubleWords(io.github.xerootg.gemstone.media.SourceTrouble.Untrusted, KeepAccount.SERVICE)
        // A read: not shown as lists saved while google keep is out of reach.
        lists.refresh()
        settle()
        assertEquals(untrusted, lists.view.value.line)
        // A tick: undone, with the same line, and nothing left to go again by itself.
        lists.setChecked("eggs", true)
        settle()
        assertEquals(untrusted, lists.view.value.line)
        assertEquals(false, items(lists)["eggs"])
        assertTrue(waiting.map.isEmpty())
    }

    @Test
    fun `signing in over a network that reaches only home fails at once without asking Google`() = runBlocking {
        network.reach.value = Reach.Local
        val gated = KeepAccount(MapFile(), InstallBox(), GoogleAuth(google.auth(gate), google.url("/auth")), {}, { seconds }, { "0123456789abcdef" })
        assertEquals(KeepAccount.SIGN_IN_OFFLINE, gated.signIn("oauth2_4/one-time"))
        assertTrue(google.seen.none { it.path == "/auth" })
    }

    @Test
    fun `a tick still waiting for its turn when its account is swapped for another is never sent as the new one`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        // A read holds the lists' lock, stuck at Google, while a tick waits for it.
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        google.reads["v1"] = """{"toVersion":"v1"}"""
        google.onRead = {
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        google.write = { node -> changes("v2", node.toString()) }
        lists.refresh()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        google.onRead = null
        lists.setChecked("eggs", true)
        val began = System.nanoTime()
        while (waiting.map.isEmpty() && System.nanoTime() - began < 5_000_000_000L) Thread.sleep(10)
        assertTrue(waiting.map.isNotEmpty())
        // The owner signs out and signs in as someone else whose lists hold the same line.
        runBlocking { account.signOut() }
        google.exchange = "Token=aas_et/master-2\nEmail=someone@example.com\nfirstName=Someone\n"
        signIn()
        release.countDown()
        settle()
        // Nothing was written to the new account: the tick was the old one's.
        assertTrue(notesCalls().none { it.sentNodes().isNotEmpty() })
    }

    @Test
    fun `a tap is never kept waiting while an earlier tick is written down`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        online = false
        val writing = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val slowDisk = object : io.github.xerootg.gemstone.sources.feeds.Blobs by waiting {
            override fun write(name: String, text: String?) {
                writing.countDown()
                release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                waiting.write(name, text)
            }
        }
        val slow = KeepLists(account, KeepApi(http, google.url("/notes/v1/"), clock = { now.toEpochMilli() }), cache, scope, Outboxes(slowDisk, "keep", Boolean.serializer())) { now }
        runBlocking { slow.showKept() }
        settle()
        // Taps come from the screen's thread: neither waits on storage, the first's write included.
        var began = System.nanoTime()
        slow.setChecked("eggs", true)
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_000)
        assertTrue(writing.await(3, java.util.concurrent.TimeUnit.SECONDS))
        // The first tick is on the disk; the next tap does not wait for it either.
        began = System.nanoTime()
        slow.setChecked("milk", false)
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_000)
        release.countDown()
        settle()
    }

    @Test
    fun `signing out lets every tick still waiting go`() {
        signIn()
        google.reads[null] = first
        lists.refresh()
        settle()
        online = false
        lists.setChecked("eggs", true)
        settle()
        assertTrue(waiting.map.isNotEmpty())
        runBlocking { account.signOut() }
        assertTrue(waiting.map.isEmpty())
    }
}
