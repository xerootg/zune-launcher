package io.github.xerootg.gemstone.updates

import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.internetOnly
import io.github.xerootg.gemstone.sources.KeyValues
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The release check against a server on this machine standing in for GitHub. */
class LauncherUpdatesTest {
    private val server = MockWebServer().apply { start() }
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val values = object : KeyValues {
        val map = HashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }
    private var now = 1_700_000_000_000L

    @After
    fun stop() {
        scope.cancel()
        server.shutdown()
    }

    private fun updates(code: Long = 90) = LauncherUpdates(http, values, code, "0.2.9", scope, { now }, server.url("/latest").toString())

    @Test
    fun aNewerReleaseIsFoundAndShownAgainAfterARestart() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"tag_name": "v0.2.10"}"""))
        val updates = updates()
        updates.check()
        withTimeout(5_000) { updates.state.first { it is ReleaseState.Newer } }
        assertEquals("application/vnd.github+json", server.takeRequest().getHeader("Accept"))
        // A fresh start knows it without asking.
        assertTrue(updates().state.value is ReleaseState.Newer)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun theUnaskedCheckWaitsADayAndAFailureLeavesWhatWasShown() = runBlocking {
        val updates = updates()
        updates.checkIfDue(unmetered = false)
        assertEquals(0, server.requestCount)

        server.enqueue(MockResponse().setResponseCode(500))
        updates.checkIfDue(unmetered = true)
        withTimeout(5_000) { while (server.requestCount < 1) delay(10) }
        delay(200)
        assertEquals(ReleaseState.NotChecked, updates.state.value)

        now += DAY_MS - 1
        updates.checkIfDue(unmetered = true)
        delay(200)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aCheckTheOwnerAskedForSaysWhyItFailed() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        val updates = updates()
        updates.check()
        val failed = withTimeout(5_000) { updates.state.first { it is ReleaseState.Failed } }
        assertEquals(ReleaseState.Failed("github has no release to compare with yet"), failed)
    }

    @Test
    fun theOwnerOpeningThePageDuringAnUnaskedCheckSeesItsOutcome() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setHeadersDelay(300, TimeUnit.MILLISECONDS))
        val updates = updates()
        updates.checkIfDue(unmetered = true)
        withTimeout(5_000) { while (server.requestCount < 1) delay(10) }
        updates.check()
        assertEquals(ReleaseState.Checking, updates.state.value)
        val failed = withTimeout(5_000) { updates.state.first { it is ReleaseState.Failed } }
        assertEquals(ReleaseState.Failed("github answered with an error"), failed)
        // The page's ask was taken by the one already out, not sent again.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aCertificateThePhoneDoesNotTrustIsNamedSoNotAsGithubOutOfReach() = runBlocking {
        val updates = LauncherUpdates(okhttp3.OkHttpClient.Builder().callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).addInterceptor { throw javax.net.ssl.SSLPeerUnverifiedException("not its certificate") }.build(), values, 90, "0.2.9", scope, { now }, server.url("/latest").toString())
        updates.check()
        val failed = withTimeout(5_000) { updates.state.first { it is ReleaseState.Failed } }
        assertEquals(ReleaseState.Failed("github's certificate is not trusted by this phone"), failed)
    }

    @Test
    fun onANetworkThatReachesOnlyHomeGithubIsNotAskedAndTheDailyCheckStaysDue() = runBlocking {
        val network = FakeNetwork(Reach.Local)
        val updates = LauncherUpdates(http.internetOnly(Gate(network)), values, 90, "0.2.9", scope, { now }, server.url("/latest").toString())
        updates.check()
        val failed = withTimeout(5_000) { updates.state.first { it is ReleaseState.Failed } }
        assertEquals(ReleaseState.Failed("offline: github is asked once the phone reaches the internet"), failed)
        updates.checkIfDue(unmetered = true)
        delay(200)
        assertEquals(0, server.requestCount)

        // Nothing was sent, so the day's check is still due once the internet is back.
        network.reach.value = Reach.Internet
        server.enqueue(MockResponse().setBody("""{"tag_name": "v0.2.10"}"""))
        updates.checkIfDue(unmetered = true)
        withTimeout(5_000) { while (server.requestCount < 1) delay(10) }
    }
}
