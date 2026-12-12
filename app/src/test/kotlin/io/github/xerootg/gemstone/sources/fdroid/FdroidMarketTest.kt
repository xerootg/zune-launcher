package io.github.xerootg.gemstone.sources.fdroid

import io.github.xerootg.gemstone.media.InstallStep
import io.github.xerootg.gemstone.media.MarketResult
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.internetOnly
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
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
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The provider's rules for its copy and its installs, against a server on this machine and a clock of its own. */
class FdroidMarketTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val dir: File = Files.createTempDirectory("fdroid").toFile()
    private val store = CatalogueStore(File(dir, "kept"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Runs what is launched at once, in the caller, up to its first suspension, so a test can put
    // what the installer does ahead of the moment install returns. A dispatcher that says it needs
    // no dispatch (Dispatchers.Unconfined among them) would instead queue a launch made from inside
    // one of its own coroutines until that one suspends.
    private val inline = CoroutineScope(
        SupervisorJob() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        },
    )
    private var now = 1_700_000_000_000L

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() {
        scope.cancel()
        inline.cancel()
        server.shutdown()
    }

    private fun market(
        installer: Installs = Installs { _, _, _, _ -> },
        installed: InstalledApps = InstalledApps { null },
        unmetered: Boolean = false,
        scope: CoroutineScope = this.scope,
        http: OkHttpClient = this.http,
    ) = FdroidMarket(
        store,
        CatalogueFetcher(
            http, File(dir, "cache"), store, IndexParser(FdroidCanned.phone), FdroidCanned.TEST_PIN,
            entryAddress = server.url("/entry.jar").toString(),
            address = { server.url(it).toString() },
        ),
        installed,
        installer,
        { unmetered },
        scope,
        clock = { now },
    )

    private fun serveEntry(name: String) = server.enqueue(MockResponse().setBody(Buffer().write(FdroidCanned.bytes(name))))

    private fun serveCatalogue() {
        serveEntry("entry-signed.jar")
        server.enqueue(MockResponse().setBody(Buffer().write(FdroidCanned.bytes("index-v2.json"))))
    }

    private suspend fun until(what: () -> Boolean) = withTimeout(5_000) { while (!what()) delay(10) }

    // A first copy, read as opening the apps section does.
    private suspend fun FdroidMarket.firstCopy() {
        serveCatalogue()
        freshen(force = false)
        revision.first { it == 1 }
    }

    @Test
    fun theCopyIsReadAgainOnOpeningOnlyOnceADayOld() = runBlocking {
        val market = market()
        market.firstCopy()
        assertEquals(now, store.checkedAt())
        assertEquals(2, server.requestCount)

        market.freshen(force = false)
        delay(300)
        assertEquals(2, server.requestCount)

        now += 24L * 60 * 60 * 1000
        serveEntry("entry-signed.jar")
        market.freshen(force = false)
        until { store.checkedAt() == now }
        assertEquals(3, server.requestCount)
        // The same catalogue again changes nothing on the pages.
        assertEquals(1, market.revision.value)
    }

    @Test
    fun aPullReadsTheCopyWhateverItsAge() = runBlocking {
        val market = market()
        market.firstCopy()
        now += 1000
        serveEntry("entry-signed.jar")
        market.freshen(force = true)
        until { store.checkedAt() == now }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aFailedReadKeepsTheCopyAndSaysSoUntilTheCopyIsFoundCurrent() = runBlocking {
        val market = market()
        market.firstCopy()
        serveEntry("entry-other.jar")
        market.freshen(force = true)
        val failed = market.status.first { it?.failed == true }!!
        assertTrue(failed.line, failed.line.contains("the last good one stays"))
        assertTrue(market.app("org.example.notes") is MarketResult.Found)

        // Opening the section again within the day finds the copy current and drops the warning.
        market.freshen(force = false)
        until { market.status.value == null }
    }

    @Test
    fun withNoCopyAShelfWaitsAndThenHearsWhyNoneCame() = runBlocking {
        val market = market()
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(MarketResult.Refused(MarketTrouble.Preparing), market.app("org.example.notes"))
        market.status.first { it?.failed == true }
        assertEquals(MarketResult.Refused(MarketTrouble.Failed), market.app("org.example.notes"))
        assertNull(store.load())
    }

    @Test
    fun aCertificateThePhoneDoesNotTrustIsNamedSoNotAsTheCatalogueOutOfReach() = runBlocking {
        val market = market(http = okhttp3.OkHttpClient.Builder().callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).addInterceptor { throw javax.net.ssl.SSLPeerUnverifiedException("not its certificate") }.build())
        assertEquals(MarketResult.Refused(MarketTrouble.Preparing), market.app("org.example.notes"))
        val failed = market.status.first { it?.failed == true }!!
        assertEquals(MarketTrouble.Untrusted.line, failed.line)
        assertEquals(MarketResult.Refused(MarketTrouble.Untrusted), market.app("org.example.notes"))
    }

    @Test
    fun onANetworkThatReachesOnlyHomeTheCatalogueIsNotAskedForAndTheShelfSaysOffline() = runBlocking {
        val market = market(http = http.internetOnly(Gate(FakeNetwork(Reach.Local))))
        assertEquals(MarketResult.Refused(MarketTrouble.Preparing), market.app("org.example.notes"))
        val failed = market.status.first { it?.failed == true }!!
        assertEquals(MarketTrouble.Offline.line, failed.line)
        assertEquals(MarketResult.Refused(MarketTrouble.Offline), market.app("org.example.notes"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun anInstallThatThrowsEndsAsAFailedLineAndFreesTheButton() = runBlocking {
        val market = market(Installs { _, _, _, _ -> throw IllegalStateException("too many sessions") })
        market.firstCopy()
        assertEquals(MarketResult.Found(Unit), market.install("org.example.notes"))
        val step = market.installing("org.example.notes").first { it is InstallStep.Failed }
        assertTrue(!step.busy)
    }

    @Test
    fun aFinishedInstallsLineIsLetGoWhenItsPageIsLeft() = runBlocking {
        val market = market(Installs { _, _, _, _ -> throw IllegalStateException("too many sessions") })
        market.firstCopy()
        market.install("org.example.notes")
        market.installing("org.example.notes").first { it is InstallStep.Failed }
        market.forget("org.example.notes")
        assertEquals(InstallStep.Idle, market.installing("org.example.notes").value)
    }

    @Test
    fun updatesFollowTheCopyAndTheAppsOnThePhone() = runBlocking {
        // Notes is on the phone at 2.0 and calculator at its newest; armonly has no version for this phone.
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20), "org.example.calculator" to InstalledVersion("5", 5), "org.example.armonly" to InstalledVersion("0", 0))
        val market = market(installed = InstalledApps { onPhone[it] })
        // With no copy yet they are not known, and nothing is downloaded for them.
        market.checkUpdates(onPhone.keys)
        assertNull(market.updates.value)
        assertEquals(0, server.requestCount)

        market.firstCopy()
        market.checkUpdates(onPhone.keys)
        val update = market.updates.value!!.single()
        assertEquals("org.example.notes", update.app.key)
        assertEquals("3.0", update.version)
        assertEquals("2.0", update.installedVersion)
        assertNull(update.blocked)

        market.checkUpdates(setOf("org.example.calculator"))
        assertEquals(emptyList<Any>(), market.updates.value)
    }

    @Test
    fun updatingAllInstallsOneAtATimeAndStopsWhenTheOwnerSaysNo() = runBlocking {
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20), "org.example.calculator" to InstalledVersion("4", 4))
        val asked = mutableListOf<String>()
        val market = market(
            installer = Installs { name, _, updating, step ->
                assertTrue(updating)
                synchronized(asked) { asked += name }
                // The first (by name) the owner turns down; nothing after it is asked.
                step(InstallStep.Failed("not installed: it was cancelled", cancelled = true))
            },
            installed = InstalledApps { onPhone[it] },
        )
        market.firstCopy()
        market.checkUpdates(onPhone.keys)
        assertEquals(2, market.updates.value?.size)
        market.updateAll()
        until { !market.updatingAll.value && synchronized(asked) { asked.isNotEmpty() } }
        assertEquals(listOf("org.example.notes"), synchronized(asked) { asked.toList() })
    }

    @Test
    fun updatingAllGoesOnPastAFailureThatIsNotARefusal() = runBlocking {
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20), "org.example.calculator" to InstalledVersion("4", 4))
        val asked = mutableListOf<String>()
        val market = market(
            installer = Installs { name, _, _, step ->
                synchronized(asked) { asked += name }
                step(if (name == "org.example.notes") InstallStep.Failed("the system could not install it") else InstallStep.Done)
            },
            installed = InstalledApps { onPhone[it] },
        )
        market.firstCopy()
        market.checkUpdates(onPhone.keys)
        market.updateAll()
        until { synchronized(asked) { asked.size == 2 } && !market.updatingAll.value }
        // Notes ("Beispiel-Notizen" in the owner's language) comes first by name.
        assertEquals(listOf("org.example.notes", "org.example.calculator"), synchronized(asked) { asked.toList() })
    }

    // Makes the kept copy look like one an older version of the app made, before it kept the
    // keys versions are signed with: its head names the phone without the copy's format.
    private fun ageTheCopy() {
        val file = File(dir, "kept/catalogue.jsonl")
        val head = Regex("\"madeFor\":\"\\d+;")
        assertTrue(head.containsMatchIn(file.readText()))
        file.writeText(file.readText().replace(head, "\"madeFor\":\""))
    }

    @Test
    fun aCopyFromAnOlderVersionGivesNoUpdatesAndIsReadAnewOnAnUnmeteredNetwork() = runBlocking {
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20))
        market().firstCopy()
        ageTheCopy()

        // On mobile data nothing is downloaded unasked, and still no update is offered.
        val metered = market(installed = InstalledApps { onPhone[it] })
        metered.checkUpdates(onPhone.keys)
        assertNull(metered.updates.value)
        delay(300)
        assertEquals(2, server.requestCount)

        // Unmetered, the read starts at once though the copy was confirmed current today.
        serveCatalogue()
        val market = market(installed = InstalledApps { onPhone[it] }, unmetered = true)
        market.checkUpdates(onPhone.keys)
        assertNull(market.updates.value)
        market.revision.first { it == 1 }
        assertEquals(4, server.requestCount)
        market.checkUpdates(onPhone.keys)
        assertEquals("org.example.notes", market.updates.value!!.single().app.key)
    }

    @Test
    fun anAppPageOnACopyFromAnOlderVersionHoldsItsUpdateBackAndReadsTheCopyAnew() = runBlocking {
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20))
        market().firstCopy()
        ageTheCopy()
        serveCatalogue()
        val market = market(installed = InstalledApps { onPhone[it] })
        val details = (market.app("org.example.notes") as MarketResult.Found).value
        assertTrue(details.update)
        assertEquals(FdroidMarket.REREADING, details.blocked)
        market.revision.first { it == 1 }
        assertNull((market.app("org.example.notes") as MarketResult.Found).value.blocked)
    }

    @Test
    fun updatingAllWaitsOnTheInstallerEvenWhenAnAppsPageLetsItsStepGo() = runBlocking {
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20), "org.example.calculator" to InstalledVersion("4", 4))
        val asked = mutableListOf<String>()
        val answers = mutableMapOf<String, (InstallStep) -> Unit>()
        val market = market(
            installer = Installs { name, _, _, step ->
                synchronized(asked) { asked += name; answers[name] = step }
                step(InstallStep.Confirming)
            },
            installed = InstalledApps { onPhone[it] },
        )
        market.firstCopy()
        market.checkUpdates(onPhone.keys)
        market.updateAll()
        until { synchronized(asked) { asked.size == 1 } }
        market.installing("org.example.notes").first { it == InstallStep.Confirming }
        // Leaving the app's page lets its step go while the installer still asks.
        market.forget("org.example.notes")
        delay(300)
        assertEquals(1, synchronized(asked) { asked.size })
        synchronized(asked) { answers.getValue("org.example.notes") }(InstallStep.Done)
        until { synchronized(asked) { asked.size == 2 } }
    }

    @Test
    fun updatingAllGoesOnWhenTheAppItWaitsOnIsInstalledAgainFromItsPage() = runBlocking {
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20), "org.example.calculator" to InstalledVersion("4", 4))
        val asked = mutableListOf<String>()
        val market = market(
            installer = Installs { name, _, _, step ->
                val first = synchronized(asked) { asked += name; asked.size == 1 }
                // The first question never reaches the owner, and the installer drops that session
                // without a word when the app is tapped again; the second try goes through.
                step(if (first) InstallStep.Confirming else InstallStep.Done)
            },
            installed = InstalledApps { onPhone[it] },
        )
        market.firstCopy()
        market.checkUpdates(onPhone.keys)
        market.updateAll()
        market.installing("org.example.notes").first { it == InstallStep.Confirming }
        market.install("org.example.notes")
        until { synchronized(asked) { asked.size == 3 } && !market.updatingAll.value }
        assertEquals(listOf("org.example.notes", "org.example.notes", "org.example.calculator"), synchronized(asked) { asked.toList() })
    }

    // Both of these run the installer inside install, so each app's install has ended and its
    // page's step has been let go before updating all first looks at how it went.

    @Test
    fun updatingAllGoesOnWhenANewWorkingOutOfTheUpdatesLetsAFinishedInstallGoBeforeItLooks() = runBlocking {
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20), "org.example.calculator" to InstalledVersion("4", 4))
        val asked = mutableListOf<String>()
        val shown = mutableListOf<InstallStep>()
        lateinit var market: FdroidMarket
        market = market(
            installer = Installs { name, _, _, step ->
                step(InstallStep.Done)
                // The app on the phone looks just as it was, so the updates worked out again still list it.
                runBlocking { market.checkUpdates(onPhone.keys) }
                synchronized(asked) { asked += name; shown += market.installing(name).value }
            },
            installed = InstalledApps { onPhone[it] },
            scope = inline,
        )
        market.firstCopy()
        market.checkUpdates(onPhone.keys)
        market.updateAll()
        until { synchronized(asked) { asked.size == 2 } && !market.updatingAll.value }
        assertEquals(listOf("org.example.notes", "org.example.calculator"), synchronized(asked) { asked.toList() })
        assertEquals(listOf(InstallStep.Idle, InstallStep.Idle), synchronized(asked) { shown.toList() })
    }

    @Test
    fun updatingAllGoesOnWhenAnAppsPageLetsAFailedInstallGoBeforeItLooks() = runBlocking {
        val onPhone = mapOf("org.example.notes" to InstalledVersion("2.0", 20), "org.example.calculator" to InstalledVersion("4", 4))
        val asked = mutableListOf<String>()
        val shown = mutableListOf<InstallStep>()
        lateinit var market: FdroidMarket
        market = market(
            installer = Installs { name, _, _, step ->
                step(InstallStep.Failed("the system could not install it"))
                market.forget(name)
                synchronized(asked) { asked += name; shown += market.installing(name).value }
            },
            installed = InstalledApps { onPhone[it] },
            scope = inline,
        )
        market.firstCopy()
        market.checkUpdates(onPhone.keys)
        market.updateAll()
        until { synchronized(asked) { asked.size == 2 } && !market.updatingAll.value }
        assertEquals(listOf("org.example.notes", "org.example.calculator"), synchronized(asked) { asked.toList() })
        assertEquals(listOf(InstallStep.Idle, InstallStep.Idle), synchronized(asked) { shown.toList() })
    }
}
