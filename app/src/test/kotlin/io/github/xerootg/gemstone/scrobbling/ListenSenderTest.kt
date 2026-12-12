package io.github.xerootg.gemstone.scrobbling

import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.sources.SecretBox
import io.github.xerootg.gemstone.sources.feeds.Blobs
import io.github.xerootg.gemstone.sources.feeds.MemoryBlobs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenSenderTest {
    private val server = MockWebServer().apply { start() }
    private val blobs = MemoryBlobs()
    private val settings = signedInSettings(server)

    // The queue reads the account signed in from the same settings the sender reads its token from, as in the app.
    private fun queue(store: Blobs = blobs) = listenQueue(store) { settings.signedIn.value }
    private val queue = queue()

    @After
    fun stop() = server.shutdown()

    private fun ok() = MockResponse().setBody("""{"status":"ok"}""")

    private fun RecordedRequest.listenedAt(): List<Long> =
        Json.parseToJsonElement(body.readUtf8()).jsonObject["payload"]!!.jsonArray.map { it.jsonObject["listened_at"]!!.jsonPrimitive.long }

    @Test
    fun sendsOldestFirstInBatchesWithTheToken() = runBlocking {
        (1..120).forEach { queue.add(listen(it)) }
        repeat(3) { server.enqueue(ok()) }
        sender(settings, queue).flush()
        val first = server.takeRequest()
        assertEquals("/1/submit-listens", first.path)
        assertEquals("Token tok", first.getHeader("Authorization"))
        assertEquals((1..50).map { 1_700_000_000L + it }, first.listenedAt())
        assertEquals((51..100).map { 1_700_000_000L + it }, server.takeRequest().listenedAt())
        assertEquals((101..120).map { 1_700_000_000L + it }, server.takeRequest().listenedAt())
        assertEquals(0, queue.count.value)
    }

    @Test
    fun oneListenGoesAsSingle() = runBlocking {
        server.enqueue(ok())
        sender(settings, queue).keep(listen(1))
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("single", body["listen_type"]!!.jsonPrimitive.content)
        assertEquals(0, queue.count.value)
    }

    @Test
    fun aSentListenIsNeverSentAgain() = runBlocking {
        server.enqueue(ok())
        val sending = sender(settings, queue)
        sending.keep(listen(1))
        sending.flush()
        sending.flush()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun listensKeptWithNoNetworkWaitAndAreSentOnceWhenItIsBack() = runBlocking {
        val network = FakeNetwork(Reach.None)
        val gated = ListenSender(settings, queue) { ListenBrainzClient(testHttp.newBuilder().addInterceptor(Gate(network).interceptor).build(), it, testClient) }
        gated.keep(listen(1))
        gated.keep(listen(2))
        // Nothing went out, and nothing was lost.
        assertEquals(0, server.requestCount)
        assertEquals(2, queue.count.value)

        network.reach.value = Reach.Internet
        server.enqueue(ok())
        gated.flushOnConnection(changed = true)
        assertEquals((1..2).map { 1_700_000_000L + it }, server.takeRequest().listenedAt())
        assertEquals(0, queue.count.value)
        // The network reported again: nothing is left to send twice.
        gated.flushOnConnection(changed = true)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun noAnswerAfterSendingDropsRatherThanRisksATwin() = runBlocking {
        (1..3).forEach { queue.add(listen(it)) }
        // The listens arrive whole but no answer ever comes back.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        sender(settings, queue).flush()
        assertEquals(1, server.requestCount)
        assertEquals(0, queue.count.value)
    }

    @Test
    fun aServerThatNeverAnswersCostsOneBatchATryNotTheQueue() = runBlocking {
        (1..120).forEach { queue.add(listen(it)) }
        // Every request is read whole and never answered, as behind a proxy whose own wait is longer.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        }
        sender(settings, queue).flush()
        assertEquals(1, server.requestCount)
        assertEquals(70, queue.count.value)
        assertEquals((51..120).map(::listen), queue(blobs).oldest(100))
    }

    @Test
    fun aRedirectIsNotTakenForTheServerTakingTheListens() = runBlocking {
        (1..3).forEach { queue.add(listen(it)) }
        // A sign-in page in front of the server, which itself answers 200 to anything.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/1/submit-listens" -> MockResponse().setResponseCode(302).setHeader("Location", "/sign-in")
                else -> MockResponse().setBody("<html>sign in</html>")
            }
        }
        sender(settings, queue).flush()
        assertEquals(1, server.requestCount)
        assertEquals("/1/submit-listens", server.takeRequest().path)
        assertEquals(3, queue.count.value)
        assertEquals(null, settings.stuck.value)
    }

    @Test
    fun aTokenThePhoneCanNoLongerOpenSendsNothingAndSaysSo() = runBlocking {
        // The key store was reset: what is sealed no longer opens.
        val signIns = MapValues()
        ScrobbleSettings(MapValues(), signIns, FakeBox()).save(server.url("/").toString(), "owner", "tok")
        val lost = ScrobbleSettings(MapValues(), signIns, object : SecretBox by FakeBox() {
            override fun open(sealed: String): String? = null
        })
        queue.add(listen(1))
        sender(lost, queue).flush()
        assertEquals(0, server.requestCount)
        assertTrue(lost.unreadable.value)
        assertEquals(1, queue.count.value)
    }

    @Test
    fun whatNeverArrivedOrFailedStaysForLater() = runBlocking {
        (1..3).forEach { queue.add(listen(it)) }
        server.enqueue(MockResponse().setResponseCode(503))
        sender(settings, queue).flush()
        assertEquals(3, queue.count.value)
        // The server gone altogether: nothing can arrive.
        server.shutdown()
        sender(settings, queue).flush()
        assertEquals(3, queue.count.value)
        assertEquals((1..3).map(::listen), queue(blobs).oldest(10))
    }

    @Test
    fun aRefusedTokenStopsSendingAndKeepsTheQueue() = runBlocking {
        (1..3).forEach { queue.add(listen(it)) }
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":401,"error":"Invalid authorization token."}"""))
        val sending = sender(settings, queue)
        sending.flush()
        assertTrue(settings.refused.value)
        assertEquals(3, queue.count.value)
        sending.flush()
        sending.playingNow(listen(9))
        assertEquals(1, server.requestCount)
        // Saving a token again lets sending start again.
        settings.save(server.url("/").toString(), "owner", "tok2")
        assertFalse(settings.refused.value)
    }

    @Test
    fun aMalformedListenIsFoundAndDroppedAlone() = runBlocking {
        (1..4).forEach { queue.add(listen(it)) }
        val rejected = MockResponse().setResponseCode(400).setBody("""{"code":400,"error":"bad"}""")
        // 4 turned down, then the first 2 (with the bad one), then the bad one alone, which is
        // dropped; the other 3 then go together.
        repeat(3) { server.enqueue(rejected) }
        server.enqueue(ok())
        sender(settings, queue).flush()
        val sizes = List(server.requestCount) {
            Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["payload"]!!.jsonArray.size
        }
        assertEquals(listOf(4, 2, 1, 3), sizes)
        assertEquals(0, queue.count.value)
    }

    @Test
    fun playingNowIsSentOnceAndNeverQueued() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        sender(settings, queue).playingNow(listen(1))
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("playing_now", body["listen_type"]!!.jsonPrimitive.content)
        assertEquals(1, body["payload"]!!.jsonArray.size)
        assertEquals(null, body["payload"]!!.jsonArray[0].jsonObject["listened_at"])
        assertEquals(0, queue.count.value)
        assertTrue(blobs.texts.isEmpty())
    }

    @Test
    fun fastSkipsSendPlayingNowInOrderAndDropTheStale() = runBlocking {
        // The first report is slow to be answered; two skips follow while it is on its way. The
        // server notes when each request reached it and which song it named.
        val arrived = CopyOnWriteArrayList<Pair<Long, String>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val track = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["payload"]!!.jsonArray[0]
                    .jsonObject["track_metadata"]!!.jsonObject["track_name"]!!.jsonPrimitive.content
                arrived += System.nanoTime() to track
                return if (arrived.size == 1) ok().setHeadersDelay(500, TimeUnit.MILLISECONDS) else ok()
            }
        }
        val sending = sender(settings, queue)
        val first = sending.nextTurn()
        val slow = launch(Dispatchers.IO) { sending.playingNow(listen(1), first) }
        server.takeRequest(3, TimeUnit.SECONDS)
        val second = sending.nextTurn()
        val third = sending.nextTurn()
        // Started newest first, so only the turns, not the order they start in, keep the order.
        val newest = launch(Dispatchers.IO) { sending.playingNow(listen(3), third) }
        val skipped = launch(Dispatchers.IO) { sending.playingNow(listen(2), second) }
        listOf(slow, newest, skipped).forEach { it.join() }
        // The skipped song never went, and the newest reached the server only once the slow one
        // had been answered, not while it was still on its way.
        assertEquals(listOf("song 1", "song 3"), arrived.map { it.second })
        assertTrue(arrived[1].first - arrived[0].first >= TimeUnit.MILLISECONDS.toNanos(450))
    }

    @Test
    fun aPlayingNowForAnItemNoLongerPlayingIsDropped() = runBlocking {
        val sending = sender(settings, queue)
        val turn = sending.nextTurn()
        // The player moved on to something not reported before the report's turn came.
        sending.nextTurn()
        sending.playingNow(listen(1), turn)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun noSecondFlushRightAfterABatchWithNoAnswer() = runBlocking {
        (1..60).forEach { queue.add(listen(it)) }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        }
        val sending = sender(settings, queue)
        sending.flush()
        assertEquals(1, server.requestCount)
        // The system answering a new registration with the connection already there is no change.
        sending.flushOnConnection(changed = false)
        assertEquals(1, server.requestCount)
        assertEquals(10, queue.count.value)
        // A new connection does send again.
        sending.flushOnConnection(changed = true)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun theNextListenSendsAgainAfterABatchWithNoAnswer() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repeat(2) { server.enqueue(ok()) }
        val sending = sender(settings, queue)
        sending.keep(listen(1))
        sending.keep(listen(2))
        assertEquals(2, server.requestCount)
        assertEquals(0, queue.count.value)
        // Once a batch was answered, the connection already there flushes as before.
        queue.add(listen(3))
        sending.flushOnConnection(changed = false)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun nothingGoesOutWhileScrobblingIsOff() = runBlocking {
        queue.add(listen(1))
        settings.chooseOn(false)
        sender(settings, queue).flush()
        sender(settings, queue).playingNow(listen(2))
        assertEquals(0, server.requestCount)
        assertEquals(1, queue.count.value)
    }

    @Test
    fun aBatchInFlightWhenSendingIsStoppedIsTakenOffAndNeverSentAgain() = runBlocking {
        (1..3).forEach { queue.add(listen(it)) }
        // The answer comes, but only after the service has begun to go away.
        server.enqueue(ok().setHeadersDelay(300, TimeUnit.MILLISECONDS))
        val sending = sender(settings, queue)
        val flushing = launch(Dispatchers.IO) { sending.flush() }
        server.takeRequest()
        flushing.cancelAndJoin()
        assertEquals(0, queue.count.value)
        assertEquals(0, queue(blobs).oldest(10).size)
        sending.flush()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aServerThatDoesNotTakeListensMakesSendingWait() = runBlocking {
        (1..3).forEach { queue.add(listen(it)) }
        server.enqueue(MockResponse().setResponseCode(404))
        val sending = sender(settings, queue)
        sending.flush()
        assertEquals(Stuck.NotTaken, settings.stuck.value)
        assertEquals(3, queue.count.value)
        sending.flush()
        assertEquals(1, server.requestCount)
        // Saving the account again lets sending start again.
        settings.save(server.url("/").toString(), "owner", "tok")
        assertEquals(null, settings.stuck.value)
    }

    @Test
    fun aServerTurningEveryListenDownDropsOnlyAFew() = runBlocking {
        (1..10).forEach { queue.add(listen(it)) }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(400).setBody("""{"code":400,"error":"bad"}""")
        }
        sender(settings, queue).flush()
        assertEquals(Stuck.Malformed, settings.stuck.value)
        assertEquals(7, queue.count.value)
        assertEquals((4..10).map(::listen), queue.oldest(10))
    }

    @Test
    fun aBatchOutWhenTheProcessDiedIsNeverPostedAfterARestart() = runBlocking {
        (1..5).forEach { queue.add(listen(it)) }
        // A flush wrote the first two down as out and sent them; the process was killed before the answer.
        assertEquals(2, queue.out(2, settings.signedIn.value!!).size)
        val restarted = queue(blobs)
        server.enqueue(ok())
        sender(settings, restarted).flush()
        assertEquals(1, server.requestCount)
        assertEquals((3..5).map { 1_700_000_000L + it }, server.takeRequest().listenedAt())
        assertEquals(0, restarted.count.value)
    }

    @Test
    fun aGatewayGivingUpAfterTheListensWentOutDropsRatherThanRisksATwin() = runBlocking {
        (1..3).forEach { queue.add(listen(it)) }
        server.enqueue(MockResponse().setResponseCode(504))
        sender(settings, queue).flush()
        assertEquals(1, server.requestCount)
        assertEquals(0, queue.count.value)
    }

    @Test
    fun aListenHeardAsTheTokenIsForgottenIsNotKept() = runBlocking {
        settings.forget()
        queue.clear()
        sender(settings, queue).keep(listen(1))
        assertEquals(0, server.requestCount)
        assertEquals(0, queue.count.value)
        assertTrue(blobs.texts.isEmpty())
    }

    @Test
    fun aLateAnswerFromTheOldServerDoesNotHoldUpTheNewOne() = runBlocking {
        val newer = MockWebServer().apply { start() }
        try {
            queue.add(listen(1))
            // The old server answers only once the owner has saved another one.
            server.enqueue(MockResponse().setResponseCode(404).setHeadersDelay(300, TimeUnit.MILLISECONDS))
            val flushing = launch(Dispatchers.IO) { sender(settings, queue).flush() }
            server.takeRequest()
            settings.save(newer.url("/").toString(), "owner", "tok")
            flushing.join()
            assertEquals(null, settings.stuck.value)
        } finally {
            newer.shutdown()
        }
    }

    @Test
    fun readingTheQueueDuringASendTheServiceTurnsAwayLosesNothing() = runBlocking {
        (1..60).forEach { queue.add(listen(it)) }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // The scrobbling page opens while the batch is on its way.
                queue.load()
                return MockResponse().setResponseCode(503)
            }
        }
        sender(settings, queue).flush()
        assertEquals(1, server.requestCount)
        assertEquals(60, queue.count.value)
        assertEquals((1..50).map(::listen), queue.out(50, settings.signedIn.value!!))
    }

    @Test
    fun aSecondSenderDuringASendWaitsItsTurnAndLosesNothing() = runBlocking {
        (1..60).forEach { queue.add(listen(it)) }
        val inside = java.util.concurrent.atomic.AtomicInteger()
        var most = 0
        var second: kotlinx.coroutines.Job? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                most = maxOf(most, inside.incrementAndGet())
                // Something else sends from the same queue while the first batch is out: it must
                // neither carry that batch again at the same time nor drop it.
                if (server.requestCount == 1) second = launch(Dispatchers.IO) { sender(settings, queue).flush() }
                Thread.sleep(100)
                inside.decrementAndGet()
                return MockResponse().setResponseCode(429)
            }
        }
        sender(settings, queue).flush()
        second?.join()
        assertEquals(1, most)
        assertEquals(60, queue.count.value)
    }

    @Test
    fun aServerFailingBetweenRejectionsStillDropsOnlyAFew() = runBlocking {
        (1..10).forEach { queue.add(listen(it)) }
        // Every listen turned down as malformed, but the server fails after every two single ones,
        // which ends each flush before the count of rejections in a row is reached.
        var singles = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val size = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["payload"]!!.jsonArray.size
                if (size == 1 && singles++ % 3 == 2) return MockResponse().setResponseCode(503)
                return MockResponse().setResponseCode(400).setBody("""{"code":400,"error":"bad"}""")
            }
        }
        val sending = sender(settings, queue)
        repeat(5) { sending.flush() }
        assertEquals(Stuck.Malformed, settings.stuck.value)
        assertEquals(7, queue.count.value)
    }

    @Test
    fun aLateRefusalFromTheOldAddressLeavesTheNewOneWithTheSameTokenAlone() = runBlocking {
        val newer = MockWebServer().apply { start() }
        try {
            queue.add(listen(1))
            server.enqueue(MockResponse().setResponseCode(401).setHeadersDelay(300, TimeUnit.MILLISECONDS))
            val flushing = launch(Dispatchers.IO) { sender(settings, queue).flush() }
            server.takeRequest()
            // The same token, saved for another address while the old one was answering.
            settings.save(newer.url("/").toString(), "owner", "tok")
            flushing.join()
            assertFalse(settings.refused.value)
        } finally {
            newer.shutdown()
        }
    }

    @Test
    fun listensOfAnotherAccountNeverGoWithTheTokenTheSenderHolds() = runBlocking {
        // The queue already reads another account signed in while the settings still hold the token before.
        val other = ScrobbleAccount("https://other.example/", "someone")
        val theirs = listenQueue(blobs) { other }
        (1..3).forEach { theirs.add(listen(it)) }
        server.enqueue(ok())
        sender(settings, theirs).flush()
        assertEquals(0, server.requestCount)
        assertEquals((1..3).map(::listen), theirs.oldest(10))
    }
}
