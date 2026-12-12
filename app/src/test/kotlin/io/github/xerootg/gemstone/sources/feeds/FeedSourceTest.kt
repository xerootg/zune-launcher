package io.github.xerootg.gemstone.sources.feeds

import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.PlayReport
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.gatedClient
import io.github.xerootg.gemstone.sources.ServerAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FeedSourceTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val state = MemoryBlobs()
    private val lists = MemoryBlobs()
    private var now = 1_000_000L
    private val store = FeedStore(state, lists) { now }
    private val source = FeedSource(store, FeedFetcher(http, FeedCanned.parser()), {}) { now }

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() = server.shutdown()

    private fun answer(body: String, code: Int = 200, etag: String? = null) =
        server.enqueue(MockResponse().setResponseCode(code).setBody(body).apply { etag?.let { setHeader("ETag", it) } })

    private fun url(path: String = "/feed.xml") = server.url(path).toString()

    private suspend fun subscribed(): MediaId {
        answer(FeedCanned.rss, etag = "\"v1\"")
        assertNull(source.subscribe(url()))
        return source.podcastPage(0, 10).single().id
    }

    @Test
    fun subscribingListsTheShowAndItsEpisodesWithNoAddressInAnyId() = runBlocking {
        val show = subscribed()
        val podcast = source.podcastPage(0, 10).single()
        assertEquals("Night Shift", podcast.title)
        assertEquals("Ann Host", podcast.author)
        assertEquals(2, podcast.episodeCount)
        val episodes = source.episodes(show)
        assertEquals(listOf("Newer one", "Older one"), episodes.map { it.title })
        val newer = episodes[0]
        // A private feed's file address carries a token: it must be in no id, uri or artwork.
        for (text in listOf(newer.id.encoded, newer.uri, newer.artwork.orEmpty(), show.encoded, podcast.artwork.orEmpty())) {
            assertFalse(text, text.contains("token") || text.contains("cdn.example.com") || text.contains(server.hostName + ":"))
        }
        assertEquals(newer.id, LateAddress.mediaOf(newer.uri))
        // The player asks for the real address only as it loads.
        assertEquals("https://cdn.example.com/2.mp3?token=secret", source.stream(newer.id)?.uri)
        assertEquals("https://example.com/ep2.jpg", source.cover(newer.artwork!!, 100)?.uri)
        assertEquals("https://example.com/show.jpg", source.cover(podcast.artwork!!, 100)?.uri)
        assertEquals("Night Shift", newer.show)
    }

    @Test
    fun withNoNetworkTheShowsListFromWhatWasKeptAndSayOfflineWithoutAsking() = runBlocking {
        subscribed()
        val network = FakeNetwork(Reach.None)
        val offline = FeedSource(FeedStore(state, lists) { now }, FeedFetcher(gatedClient(network), FeedCanned.parser()), {}) { now }
        val asked = server.requestCount
        offline.freshen(Shelf.Podcasts, force = true)
        val access = withTimeout(5_000) { offline.access.first { it.trouble != null } }
        assertEquals(SourceTrouble.Offline, access.trouble)
        assertEquals("offline: the feeds are read again once the phone has a network", FeedSource.everyFeedLine(access.trouble!!))
        // Still listed, episodes and all, from what was kept; nothing went out.
        val show = offline.podcastPage(0, 10).single()
        assertEquals(listOf("Newer one", "Older one"), offline.episodes(show.id).map { it.title })
        assertEquals(asked, server.requestCount)
    }

    @Test
    fun theListOfShowsReadsNoEpisodeList() = runBlocking {
        subscribed()
        val again = FeedSource(FeedStore(state, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        lists.reads = 0
        assertEquals(2, again.podcastPage(0, 10).single().episodeCount)
        assertEquals(0, lists.reads)
    }

    @Test
    fun anAppLinkToAFeedSubscribesToTheFeed() = runBlocking {
        answer(FeedCanned.rss)
        assertNull(source.subscribe("feed:" + url()))
        assertEquals(listOf(url()), source.subscribed()!!.map { it.url })
    }

    @Test
    fun picturesGivenRelativeToTheFeedAreResolvedAndOthersDropped() {
        val base = "https://example.com/shows/feed.xml".toHttpUrl()
        val feed = Feed("t", image = "art/show.jpg", episodes = listOf(FeedEpisode("https://x.org/1.mp3", "one", image = "data:image/png;base64,AAAA")))
        val resolved = FeedFetcher.withPictures(feed, base)
        assertEquals("https://example.com/shows/art/show.jpg", resolved.image)
        assertNull(resolved.episodes.single().image)
    }

    @Test
    fun theSameFeedTwiceIsRefused() = runBlocking {
        subscribed()
        assertEquals(FeedSource.ALREADY, source.subscribe(url()))
    }

    @Test
    fun aWebPageThatNamesItsFeedSubscribesToTheFeed() = runBlocking {
        answer(FeedCanned.page)
        answer(FeedCanned.rss)
        assertNull(source.subscribe(url("/show")))
        assertEquals("/show", server.takeRequest().path)
        assertEquals("/feed.xml", server.takeRequest().path)
        assertEquals(listOf(url("/feed.xml")), source.subscribed()!!.map { it.url })
    }

    @Test
    fun whatIsNotAFeedSaysSoInOneLine() = runBlocking {
        answer(FeedCanned.html)
        assertEquals(FeedSource.NOT_A_FEED, source.subscribe(url()))
        answer("gone", code = 404)
        assertEquals(FeedSource.NOT_A_FEED, source.subscribe(url()))
        answer("oops", code = 500)
        assertEquals(FeedSource.lineFor(SourceTrouble.Failed), source.subscribe(url()))
        assertEquals(ServerAddress.BAD_ADDRESS, source.subscribe("not an address"))
        assertTrue(source.subscribed()!!.isEmpty())
    }

    @Test
    fun aDeadAddressSaysSo() = runBlocking {
        val dead = url()
        server.shutdown()
        assertEquals(FeedSource.lineFor(SourceTrouble.Unreachable), source.subscribe(dead))
    }

    @Test
    fun aRefreshAsksWithTheLastAnswersTagAndKeepsTheEpisodesWhenUnchanged() = runBlocking {
        val show = subscribed()
        server.takeRequest()
        answer("", code = 304)
        source.freshen(Shelf.Podcasts, force = true)
        val asked = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("\"v1\"", asked.getHeader("If-None-Match"))
        waitFor { source.troubles.value.isEmpty() && store.subscriptions().single().refreshedAt == now }
        assertEquals(2, source.episodes(show).size)
    }

    @Test
    fun aFeedThatCannotBeReadKeepsItsEpisodesAndSaysWhy() = runBlocking {
        val show = subscribed()
        answer("down", code = 503)
        now += FeedSource.STALE_MS + 1
        source.freshen(Shelf.Podcasts, force = false)
        waitFor { source.troubles.value.isNotEmpty() }
        assertEquals(SourceTrouble.Failed, source.troubles.value[url()])
        // The only feed failing is reported as the source's trouble too.
        waitFor { source.access.value.trouble == SourceTrouble.Failed }
        assertEquals(2, source.episodes(show).size)

        // Unsubscribing from the only failing feed leaves nothing failing.
        source.unsubscribe(url())
        assertNull(source.access.value.trouble)
    }

    @Test
    fun placesAreKeptAndAnEpisodeHeardToTheEndIsFinished() = runBlocking {
        val show = subscribed()
        val newer = source.episodes(show)[0]
        assertEquals(0L, source.resumeMs(newer.id))
        source.report(newer.id, PlayReport(PlayReport.Stage.Started, 0, paused = false))
        source.report(newer.id, PlayReport(PlayReport.Stage.Progress, 30_000, paused = true))
        assertEquals(30_000L, source.resumeMs(newer.id))
        assertEquals(30_000L, source.episodes(show)[0].resumeMs)
        // Written to storage, so it outlives the app.
        val again = FeedSource(FeedStore(state, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        assertEquals(30_000L, again.resumeMs(newer.id))

        source.played(newer.id)
        val heard = source.episodes(show)[0]
        assertTrue(heard.finished)
        assertEquals(0L, heard.resumeMs)
        assertEquals(0L, source.resumeMs(newer.id))
    }

    @Test
    fun aStopReportAfterHearingThroughDoesNotUndoIt() = runBlocking {
        val show = subscribed()
        val newer = source.episodes(show)[0]
        source.attach(object : FeedSync {
            override val key = "gpodder-1/phone"
            override fun changed() {}
        })
        source.report(newer.id, PlayReport(PlayReport.Stage.Started, 0, paused = false))
        // The feed says 125 s; the real file ended at 110 s, and the player says so after the fact.
        source.played(newer.id)
        source.report(newer.id, PlayReport(PlayReport.Stage.Stopped, 110_000, paused = false))
        assertTrue(source.episodes(show)[0].finished)
        assertEquals(0L, source.resumeMs(newer.id))
        assertEquals(125L, store.pendingPlays().single().positionS)

        // Played again, it keeps places as before.
        source.report(newer.id, PlayReport(PlayReport.Stage.Started, 0, paused = false))
        source.report(newer.id, PlayReport(PlayReport.Stage.Stopped, 40_000, paused = true))
        assertEquals(40_000L, source.resumeMs(newer.id))
    }

    @Test
    fun changesAreRecordedForSyncOnlyWhileAnAccountSyncs() = runBlocking {
        val show = subscribed()
        val newer = source.episodes(show)[0]
        source.report(newer.id, PlayReport(PlayReport.Stage.Stopped, 10_000, paused = true))
        assertTrue(store.sync().plays.isEmpty())
        assertTrue(store.sync().added.isEmpty())

        val told = ArrayList<String>()
        source.attach(object : FeedSync {
            override val key = "gpodder-1/phone"
            override fun changed() { told += "changed" }
        })
        // Every subscription is news to a new account.
        assertEquals(setOf(url()), store.sync().added)
        source.report(newer.id, PlayReport(PlayReport.Stage.Started, 10_000, paused = false))
        source.report(newer.id, PlayReport(PlayReport.Stage.Stopped, 70_000, paused = true))
        val play = store.pendingPlays().single()
        assertEquals("https://cdn.example.com/2.mp3?token=secret", play.episode)
        assertEquals(url(), play.podcast)
        assertEquals(10L, play.startedS)
        assertEquals(70L, play.positionS)
        assertEquals(125L, play.totalS)
        source.unsubscribe(url())
        assertEquals(setOf(url()), store.sync().removed)
        assertTrue(store.sync().added.isEmpty())
        assertTrue(told.size >= 3)
    }

    @Test
    fun aMangledStateFileReadsAsNothingKeptAndIsSetAside() = runBlocking {
        state.texts["feeds.json"] = "{not json"
        assertTrue(source.podcastPage(0, 10).isEmpty())
        // The next change writes over the state file, but what was in it is not lost.
        answer(FeedCanned.rss)
        assertNull(source.subscribe(url()))
        assertEquals("{not json", state.texts[FeedStore.SET_ASIDE])
    }

    @Test
    fun aMangledStateFileThatCannotBeSetAsideIsNotWrittenOver() = runBlocking {
        var full = true
        val disk = object : Blobs by state {
            override fun write(name: String, text: String?) = if (full) throw java.io.IOException("no space") else state.write(name, text)
        }
        state.texts["feeds.json"] = "{not json"
        val tight = FeedSource(FeedStore(disk, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        assertTrue(tight.podcastPage(0, 10).isEmpty())
        full = false
        answer(FeedCanned.rss)
        assertNull(tight.subscribe(url()))
        assertEquals("{not json", state.texts[FeedStore.SET_ASIDE])
    }

    @Test
    fun aChangeTheStorageWouldNotTakeSaysSoAndCanBeTriedAgain() = runBlocking {
        var full = true
        val disk = object : Blobs by state {
            override fun write(name: String, text: String?) = if (full) throw java.io.IOException("no space") else state.write(name, text)
        }
        val tight = FeedSource(FeedStore(disk, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        answer(FeedCanned.rss)
        assertEquals(FeedSource.NOT_SAVED, tight.subscribe(url()))
        assertTrue(tight.subscribed()!!.isEmpty())
        full = false
        answer(FeedCanned.rss)
        assertNull(tight.subscribe(url()))
        full = true
        assertEquals(FeedSource.NOT_SAVED, tight.unsubscribe(url()))
        assertEquals(listOf(url()), tight.subscribed()!!.map { it.url })
    }

    @Test
    fun aFullPhoneNeverThrowsFromPlayingOrSyncing() = runBlocking {
        var full = false
        val disk = object : Blobs by state {
            override fun write(name: String, text: String?) = if (full) throw java.io.IOException("no space") else state.write(name, text)
        }
        val tight = FeedSource(FeedStore(disk, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        answer(FeedCanned.rss)
        assertNull(tight.subscribe(url()))
        val newer = tight.episodes(tight.podcastPage(0, 10).single().id)[0]
        full = true
        // Heard through on a full phone: no crash, and the pages still show it heard.
        tight.played(newer.id)
        assertTrue(tight.episodes(tight.podcastPage(0, 10).single().id)[0].finished)
        var told = 0
        val account = object : FeedSync {
            override val key = "gpodder-1/phone"
            override fun changed() { told++ }
        }
        tight.attach(account)
        assertEquals(1, told)
        tight.forgetSync(account.key)
        // Once there is room, the next write keeps the play that could not be written.
        full = false
        tight.attach(account)
        val reread = FeedSource(FeedStore(state, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        assertTrue(reread.episodes(reread.podcastPage(0, 10).single().id)[0].finished)
    }

    // What [store] says about pictures while [act] runs.
    private fun picturesChangedBy(act: () -> Unit): List<Set<String>> = runBlocking {
        val heard = ArrayList<Set<String>>()
        val listening = launch(start = CoroutineStart.UNDISPATCHED) { store.pictures.collect { heard += it } }
        act()
        yield()
        listening.cancel()
        heard
    }

    @Test
    fun aChangedEpisodePictureLetsOnlyThatOneGo() {
        val feed = "https://x.org/feed"
        val episode = FeedEpisode("https://x.org/1.mp3", "one", image = "https://x.org/a.jpg")
        val other = FeedEpisode("https://x.org/2.mp3", "two", image = "https://x.org/c.jpg")
        store.subscribe(feed, Feed("t", image = "https://x.org/show.jpg", episodes = listOf(episode, other)), null, null)
        assertEquals(emptyList<Set<String>>(), picturesChangedBy { store.refreshed(feed, Feed("t", image = "https://x.org/show.jpg", episodes = listOf(episode, other)), null, null) })
        val changed = picturesChangedBy {
            store.refreshed(feed, Feed("t", image = "https://x.org/show.jpg", episodes = listOf(episode.copy(image = "https://x.org/b.jpg"), other)), null, null)
        }
        assertEquals(listOf(setOf("${FeedStore.keyOf(feed)}/${episode.key}")), changed)
        // The show's own picture changing names the show alone.
        val show = picturesChangedBy {
            store.refreshed(feed, Feed("t", image = "https://x.org/show2.jpg", episodes = listOf(episode.copy(image = "https://x.org/b.jpg"), other)), null, null)
        }
        assertEquals(listOf(setOf(FeedStore.keyOf(feed))), show)
    }

    @Test
    fun aPictureAddressChangedOnlyInItsQueryKeepsTheRememberedOne() {
        val feed = "https://x.org/feed"
        val episode = FeedEpisode("https://x.org/1.mp3", "one", image = "https://x.org/a.jpg?token=1")
        store.subscribe(feed, Feed("t", image = "https://x.org/show.jpg?v=1", episodes = listOf(episode)), null, null)
        val changed = picturesChangedBy {
            store.refreshed(feed, Feed("t", image = "https://x.org/show.jpg?v=2", episodes = listOf(episode.copy(image = "https://x.org/a.jpg?token=2"))), null, null)
        }
        assertEquals(emptyList<Set<String>>(), changed)
        assertTrue(FeedStore.samePicture("https://x.org/a.jpg#top", "https://x.org/a.jpg"))
        assertFalse(FeedStore.samePicture("https://x.org/a.jpg", "https://x.org/b.jpg"))
    }

    @Test
    fun theShowNowAtAnAddressIsFoundBeforeOneThatWasOnceThere() {
        val first = "https://x.org/feed"
        val moved = "https://x.org/feed/"
        store.subscribe(first, Feed("moved"), null, null)
        store.subscriptionsSent(emptySet(), emptySet(), mapOf(first to moved))
        // Subscribed again at the address the first show left.
        store.subscribe(first, Feed("again"), null, null)
        assertEquals(first, store.subscription(FeedStore.keyOf(first))?.url)
        assertEquals(moved, store.subscription(FeedStore.keyOf(moved))?.url)
    }

    @Test
    fun aKeptListThatNoLongerDecodesIsReadAgainWhole() = runBlocking {
        subscribed()
        server.takeRequest()
        lists.texts["feed-${FeedStore.keyOf(url())}.json"] = "{not json"
        val again = FeedSource(FeedStore(state, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        answer(FeedCanned.rss, etag = "\"v2\"")
        again.freshen(Shelf.Podcasts, force = true)
        val asked = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertNull(asked.getHeader("If-None-Match"))
        waitFor { again.troubles.value.isEmpty() && again.store.subscriptions().single().etag == "\"v2\"" }
        assertEquals(2, again.episodes(again.podcastPage(0, 10).single().id).size)
    }

    @Test
    fun aPlaceSavedOnAFullPhoneIsHeldAndKeptByTheNextWrite() = runBlocking {
        var full = false
        val disk = object : Blobs by state {
            override fun write(name: String, text: String?) = if (full) throw java.io.IOException("no space") else state.write(name, text)
        }
        val tight = FeedSource(FeedStore(disk, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        answer(FeedCanned.rss)
        assertNull(tight.subscribe(url()))
        val newer = tight.episodes(tight.podcastPage(0, 10).single().id)[0]
        full = true
        tight.report(newer.id, PlayReport(PlayReport.Stage.Started, 0, paused = false))
        tight.report(newer.id, PlayReport(PlayReport.Stage.Progress, 42_000, paused = true))
        assertEquals(42_000L, tight.resumeMs(newer.id))
        full = false
        tight.report(newer.id, PlayReport(PlayReport.Stage.Stopped, 43_000, paused = true))
        val reread = FeedSource(FeedStore(state, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        assertEquals(43_000L, reread.resumeMs(newer.id))
    }

    @Test
    fun aSubscriptionsFileThatCannotBeReadIsSaidInOneLineAndNeverThrown() = runBlocking {
        val broken = object : Blobs by state {
            override fun read(name: String): String? = if (name == "feeds.json") throw java.io.IOException("bad sector") else state.read(name)
        }
        val unread = FeedSource(FeedStore(broken, lists) { now }, FeedFetcher(http, FeedCanned.parser()), {}) { now }
        assertNull(unread.subscribed())
        assertEquals(FeedSource.NOT_READ, unread.subscribe(url()))
        assertTrue(unread.podcastPage(0, 10).isEmpty())
        unread.freshen(Shelf.Podcasts, force = true)
        unread.readNew(listOf(url()))
        waitFor { unread.access.value.trouble == SourceTrouble.Failed }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aShowRenamedOntoOneAlreadySubscribedKeepsEveryKeyAndItsWaitingPlays() {
        val old = "https://x.org/feed"
        val kept = "https://x.org/feed/"
        val episode = FeedEpisode("https://x.org/1.mp3", "one")
        store.subscribe(kept, Feed("kept"), null, null)
        store.subscribe(old, Feed("old", episodes = listOf(episode)), null, null)
        store.beginSync("gpodder-1/phone")
        store.setPlay(old, episode, PlayState(10_000, 60_000, at = now), 0, save = true)
        store.subscriptionsSent(emptySet(), emptySet(), mapOf(old to kept))
        assertEquals(listOf(kept), store.subscriptions().map { it.url })
        assertEquals(kept, store.subscription(FeedStore.keyOf(old))?.url)
        assertEquals(kept, store.pendingPlays().single().podcast)
    }

    @Test
    fun aQueuedEpisodeStillPlaysAfterTheSyncServerRenamesItsShow() = runBlocking {
        val show = subscribed()
        val queued = source.episodes(show)[0].id
        val renamed = url("/feed.xml/")
        store.subscriptionsSent(emptySet(), emptySet(), mapOf(url() to renamed))
        assertEquals(listOf(renamed), source.subscribed()!!.map { it.url })
        // The kept episode list moved with the show: nothing is read again to play it.
        assertTrue(store.hasList(renamed))
        assertFalse(store.hasList(url()))
        assertEquals("https://cdn.example.com/2.mp3?token=secret", source.stream(queued)?.uri)
        assertEquals(2, source.episodes(show).size)
        assertEquals(0, server.requestCount - 1)
    }

    private suspend fun waitFor(check: () -> Boolean) {
        repeat(100) {
            if (check()) return
            delay(50)
        }
        assertTrue("timed out waiting", check())
    }
}
