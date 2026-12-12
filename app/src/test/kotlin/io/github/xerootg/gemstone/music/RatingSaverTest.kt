package io.github.xerootg.gemstone.music

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.Ratings
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Track
import io.github.xerootg.gemstone.backup.MapBlobs
import io.github.xerootg.gemstone.net.HeldDispatcher
import io.github.xerootg.gemstone.net.Identity
import io.github.xerootg.gemstone.net.Outboxes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RatingSaverTest {
    /** A source whose saves each wait for the test to answer them, in the order they were asked. */
    private class Slow : MediaSource {
        val asked = ArrayList<Pair<Rating, CompletableDeferred<SourceTrouble?>>>()
        val held = HashMap<MediaId, Rating>()
        override val name = "local"
        override val shelves = setOf(Shelf.Music)
        override val access = MutableStateFlow(SourceAccess(audio = true, video = false))
        override val revision = MutableStateFlow(0)
        override val ratings = MutableStateFlow(Ratings.None)
        override suspend fun artists() = emptyList<Artist>()
        override suspend fun albums(within: MediaId, limit: Int) = emptyList<Album>()
        override suspend fun albumPage(from: Int, count: Int) = emptyList<Album>()
        override suspend fun tracks(within: MediaId) = emptyList<Track>()
        override suspend fun trackPage(from: Int, count: Int) = emptyList<Track>()
        override suspend fun genres() = emptyList<Genre>()
        override fun unratable(id: MediaId) = null
        override suspend fun rate(id: MediaId, rating: Rating): SourceTrouble? {
            val answer = CompletableDeferred<SourceTrouble?>()
            asked += rating to answer
            return answer.await().also {
                if (it == null) {
                    held[id] = rating
                    val now = HashMap(held)
                    ratings.value = Ratings { key -> now[key] ?: Rating.Neutral }
                }
            }
        }
    }

    private val song = MediaId("local", MediaId.Kind.Track, "1")

    // Lets every coroutine woken by an answer run as far as it can.
    private suspend fun settle() = repeat(10) { yield() }

    @Test
    fun aFailedSaveReturnsTheHeartAndSaysWhy() = runBlocking {
        val source = Slow()
        val saver = RatingSaver(source, this, holdMs = 200, settleMs = 0)
        var told: SourceTrouble? = null
        saver.set(song, Rating.Liked) { told = it }
        // Shown at once, before the source answers.
        assertEquals(Rating.Liked, saver.shown(song, source.ratings.value))
        source.asked.single().second.complete(SourceTrouble.Unreachable)
        settle()
        assertEquals(Rating.Neutral, saver.shown(song, source.ratings.value))
        assertEquals(notSavedLine(SourceTrouble.Unreachable), saver.notice.value?.line)
        assertEquals(SourceTrouble.Unreachable, told)
    }

    @Test
    fun twoQuickTapsAreSavedInTurnAndOnlyTheLastSaysHowItWent() = runBlocking {
        val source = Slow()
        val saver = RatingSaver(source, this, holdMs = 200, settleMs = 0)
        var told: SourceTrouble? = null
        saver.set(song, Rating.Liked) { told = it }
        saver.set(song, Rating.Disliked) { told = it }
        assertEquals(Rating.Disliked, saver.shown(song, source.ratings.value))
        // The second waits for the first.
        assertEquals(listOf(Rating.Liked), source.asked.map { it.first })
        source.asked[0].second.complete(SourceTrouble.Failed)
        settle()
        // The first failing says nothing while the second is still to come.
        assertNull(saver.notice.value)
        assertEquals(Rating.Disliked, saver.shown(song, source.ratings.value))
        assertEquals(listOf(Rating.Liked, Rating.Disliked), source.asked.map { it.first })
        source.asked[1].second.complete(null)
        settle()
        assertNull(saver.notice.value)
        assertNull(told)
        assertEquals(Rating.Disliked, saver.shown(song, source.ratings.value))
        assertEquals(emptyMap<MediaId, Rating>(), saver.pending.value)
    }

    @Test
    fun aRatingSteppedPastWhileSettlingIsNeverSaved() = runBlocking {
        val source = Slow()
        val saver = RatingSaver(source, this, holdMs = 200, settleMs = 100)
        saver.set(song, Rating.Liked)
        saver.set(song, Rating.Disliked)
        while (source.asked.isEmpty()) delay(10)
        assertEquals(listOf(Rating.Disliked), source.asked.map { it.first })
        source.asked.single().second.complete(null)
        settle()
        assertEquals(Rating.Disliked, saver.shown(song, source.ratings.value))
        assertEquals(emptyMap<MediaId, Rating>(), saver.pending.value)
    }

    @Test
    fun aSlowSourceDoesNotHoldUpAnotherSourcesRating() = runBlocking {
        val source = Slow()
        val saver = RatingSaver(source, this, holdMs = 200, settleMs = 0)
        val serverSong = MediaId("subsonic-1", MediaId.Kind.Track, "9")
        saver.set(serverSong, Rating.Liked)
        saver.set(song, Rating.Liked)
        settle()
        // Both are asked while the server's is still unanswered.
        assertEquals(2, source.asked.size)
        source.asked[1].second.complete(null)
        settle()
        assertEquals(Rating.Liked, source.ratings.value[song])
        assertEquals(mapOf(serverSong to Rating.Liked), saver.pending.value)
        source.asked[0].second.complete(null)
        settle()
        assertEquals(emptyMap<MediaId, Rating>(), saver.pending.value)
    }

    // Ratings of the song go through the outbox of [identity], kept in [blobs].
    // As the app starts it: the outboxes of the accounts there now are read, any other let go.
    private fun CoroutineScope.saver(source: Slow, blobs: MapBlobs, identity: () -> Identity? = { ID }): RatingSaver {
        val outboxes = Outboxes(blobs, "ratings", Rating.serializer())
        outboxes.keepOnly(setOfNotNull(identity())) { true }
        // Its own job on the test's thread: the saver listens to its outboxes for as long as it lives, which a test need not wait for.
        val life = CoroutineScope(coroutineContext + Job())
        return RatingSaver(source, life, holdMs = 200, settleMs = 0, outboxes = outboxes, identityOf = { identity() }, io = Dispatchers.Unconfined)
    }

    @Test
    fun aTapPausedOnTheDiskNeverTakesTheNumberOfALaterTap() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        val io = HeldDispatcher()
        val life = CoroutineScope(coroutineContext + Job())
        val saver = RatingSaver(
            source, life, holdMs = 200, settleMs = 0,
            outboxes = Outboxes(blobs, "ratings", Rating.serializer()), identityOf = { ID }, io = io,
        )
        // The first tap stops on the disk; the second is kept and goes, ending its tap.
        saver.set(song, Rating.Liked)
        saver.set(song, Rating.Disliked)
        while (io.queue.size > 1) {
            io.run(1)
            settle()
        }
        assertEquals(listOf(Rating.Disliked), source.asked.map { it.first })
        // A third tap, then the first wakes: it is not the latest, so it is never kept.
        saver.set(song, Rating.Neutral)
        while (io.queue.isNotEmpty()) {
            io.run(0)
            settle()
        }
        assertEquals(listOf(song.encoded to Rating.Neutral), waiting(blobs))
        assertEquals(Rating.Neutral, saver.pending.value[song])
        life.cancel()
    }

    private fun waiting(blobs: MapBlobs, identity: Identity = ID) = Outboxes(blobs, "ratings", Rating.serializer()).of(identity).waiting().map { it.target to it.value }

    @Test
    fun aRatingOfflineWaitsOnThePhoneStillShownAndIsSentOnceWhenBack() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        val saver = saver(source, blobs)
        var told: SourceTrouble? = null
        saver.set(song, Rating.Liked) { told = it }
        source.asked.single().second.complete(SourceTrouble.Offline)
        settle()
        // Not undone, and not reported as lost: it waits, and the line says it will go.
        assertEquals(Rating.Liked, saver.shown(song, source.ratings.value))
        assertEquals(waitingLine(SourceTrouble.Offline), saver.notice.value?.line)
        assertNull(told)
        assertEquals(listOf(song.encoded to Rating.Liked), waiting(blobs))

        // The app closed and opened again: it still shows, and goes when back.
        val again = saver(source, blobs)
        settle()
        assertEquals(Rating.Liked, again.shown(song, source.ratings.value))
        again.sendWaiting()
        settle()
        assertEquals(2, source.asked.size)
        assertEquals(Rating.Liked, source.asked[1].first)
        source.asked[1].second.complete(null)
        settle()
        assertEquals(emptyList<Pair<String, Rating>>(), waiting(blobs))
        assertEquals(emptyMap<MediaId, Rating>(), again.pending.value)
        // Sent once: nothing is left to send again.
        again.sendWaiting()
        settle()
        assertEquals(2, source.asked.size)
    }

    @Test
    fun aRatingWaitingIsLetGoWhenTheServerTurnsItDownOnceBack() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        val saver = saver(source, blobs)
        saver.set(song, Rating.Liked)
        source.asked.single().second.complete(SourceTrouble.Unreachable)
        settle()
        saver.sendWaiting()
        settle()
        source.asked[1].second.complete(SourceTrouble.SignedOut)
        settle()
        assertEquals(Rating.Neutral, saver.shown(song, source.ratings.value))
        assertEquals(notSavedLine(SourceTrouble.SignedOut), saver.notice.value?.line)
        assertEquals(emptyList<Pair<String, Rating>>(), waiting(blobs))
    }

    @Test
    fun aNewerRatingSetWhileOneWaitsReplacesIt() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        val saver = saver(source, blobs)
        saver.set(song, Rating.Liked)
        source.asked.single().second.complete(SourceTrouble.Offline)
        settle()
        saver.set(song, Rating.Disliked)
        settle()
        assertEquals(Rating.Disliked, source.asked[1].first)
        source.asked[1].second.complete(null)
        settle()
        // The newer one saved: the older one waiting is gone and is never sent.
        assertEquals(emptyList<Pair<String, Rating>>(), waiting(blobs))
        saver.sendWaiting()
        settle()
        assertEquals(2, source.asked.size)
    }

    @Test
    fun aReplayNeverSendsAnOlderRatingAfterANewerOneWasSaved() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        val saver = saver(source, blobs)
        saver.set(song, Rating.Liked)
        source.asked.single().second.complete(SourceTrouble.Offline)
        settle()
        // The network comes back: a replay starts, and the owner taps a newer rating meanwhile.
        saver.sendWaiting()
        settle()
        assertEquals(Rating.Liked, source.asked[1].first)
        saver.set(song, Rating.Disliked)
        settle()
        // The replay's rating lands first; the newer one follows it and stands.
        source.asked[1].second.complete(null)
        settle()
        assertEquals(listOf(Rating.Liked, Rating.Liked, Rating.Disliked), source.asked.map { it.first })
        source.asked[2].second.complete(null)
        settle()
        saver.sendWaiting()
        settle()
        assertEquals(3, source.asked.size)
        assertEquals(Rating.Disliked, source.ratings.value[song])
        assertEquals(emptyMap<MediaId, Rating>(), saver.pending.value)
    }

    @Test
    fun aRatingWaitingIsNeverSentAsAnotherServerOrUser() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        var who: Identity? = ID
        val saver = saver(source, blobs) { who }
        saver.set(song, Rating.Liked)
        source.asked.single().second.complete(SourceTrouble.Offline)
        settle()
        assertEquals(Rating.Liked, saver.shown(song, source.ratings.value))
        // The same account signed in to another server: another identity, whose outbox holds nothing.
        who = Identity("https://elsewhere.example/", "someone", "local")
        val after = saver(source, blobs) { who }
        after.sendWaiting()
        settle()
        assertEquals(1, source.asked.size)
        assertEquals(emptyList<Pair<String, Rating>>(), waiting(blobs))
        assertEquals(Rating.Neutral, after.shown(song, source.ratings.value))
    }

    @Test
    fun anAccountSignedInAsSomeoneElseDuringARoundSendsNothingMoreOfIt() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        var who: Identity? = ID
        val saver = saver(source, blobs) { who }
        val other = MediaId("local", MediaId.Kind.Track, "2")
        saver.set(song, Rating.Liked)
        source.asked[0].second.complete(SourceTrouble.Offline)
        settle()
        saver.set(other, Rating.Liked)
        settle()
        // The second waits behind the first, which is still offline.
        assertEquals(2, source.asked.size)
        source.asked[1].second.complete(SourceTrouble.Offline)
        settle()
        assertEquals(2, source.asked.size)
        // Back: a round starts, and while its first rating is on its way the account is signed in again as another user.
        saver.sendWaiting()
        settle()
        assertEquals(3, source.asked.size)
        who = Identity("https://music.example/", "someone", "local")
        source.asked[2].second.complete(null)
        settle()
        // The one behind it never goes as the new user.
        assertEquals(3, source.asked.size)
    }

    @Test
    fun aTapSettlingWhileItsAccountIsSignedInAsSomeoneElseIsNeverSaved() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        var who: Identity? = ID
        val outboxes = Outboxes(blobs, "ratings", Rating.serializer())
        val life = CoroutineScope(coroutineContext + Job())
        val saver = RatingSaver(source, life, holdMs = 200, settleMs = 50, outboxes = outboxes, identityOf = { who }, io = Dispatchers.Unconfined)
        saver.set(song, Rating.Liked)
        val someone = Identity("https://music.example/", "someone", "local")
        who = someone
        delay(100)
        settle()
        assertEquals(0, source.asked.size)
        assertEquals(emptyList<Pair<String, Rating>>(), waiting(blobs, someone))
        assertEquals(Rating.Neutral, saver.shown(song, source.ratings.value))
        life.coroutineContext[Job]!!.cancel()
    }

    @Test
    fun aTapWhoseAccountIsSignedInAsSomeoneElseWhileItsOutboxLoadsIsNeverPut() = runBlocking {
        val source = Slow()
        val blobs = MapBlobs()
        var who: Identity? = ID
        val io = HeldDispatcher()
        val outboxes = Outboxes(blobs, "ratings", Rating.serializer())
        val life = CoroutineScope(coroutineContext + Job())
        val saver = RatingSaver(source, life, holdMs = 200, settleMs = 0, outboxes = outboxes, identityOf = { who }, io = io)
        saver.set(song, Rating.Liked)
        settle()
        // The outbox is still loading when the account is signed in as someone else and its
        // outbox let go.
        val someone = Identity("https://music.example/", "someone", "local")
        who = someone
        outboxes.drop(ID)
        while (io.queue.isNotEmpty()) {
            io.run(0)
            settle()
        }
        assertEquals(emptyList<Pair<String, Rating>>(), waiting(blobs, ID))
        assertEquals(emptyList<Pair<String, Rating>>(), waiting(blobs, someone))
        assertEquals(0, source.asked.size)
        assertEquals(null, saver.pending.value[song])
        assertNull(saver.notice.value)
        life.coroutineContext[Job]!!.cancel()
    }

    @Test
    fun aRatingIsWrittenDownAndSentOffTheCallersThread() = runBlocking {
        val blobs = MapBlobs()
        val outboxes = Outboxes(blobs, "ratings", Rating.serializer())
        val disk = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "disk") }
        val io = disk.asCoroutineDispatcher()
        var sentOn: String? = null
        val source = object : MediaSource by Slow() {
            override suspend fun rate(id: MediaId, rating: Rating): SourceTrouble? {
                sentOn = Thread.currentThread().name
                return null
            }

            override suspend fun rate(id: MediaId, rating: Rating, sentAs: Identity): SourceTrouble? = rate(id, rating)
        }
        val life = CoroutineScope(coroutineContext + Job())
        val saver = RatingSaver(source, life, holdMs = 200, settleMs = 0, outboxes = outboxes, identityOf = { ID }, io = io)
        saver.set(song, Rating.Liked)
        kotlinx.coroutines.withTimeout(5_000) { while (sentOn == null) delay(10) }
        assertTrue("$sentOn", sentOn!!.startsWith("disk"))
        // A round started for what waits runs there too.
        sentOn = null
        outboxes.of(ID).put(song.encoded, Rating.Disliked, coalesce = true)
        saver.sendWaiting()
        kotlinx.coroutines.withTimeout(5_000) { while (sentOn == null) delay(10) }
        assertTrue("$sentOn", sentOn!!.startsWith("disk"))
        life.coroutineContext[Job]!!.cancel()
        disk.shutdown()
    }

    @Test
    fun aTapIsNeverKeptWaitingWhileAnEarlierOneIsWrittenDown() = runBlocking {
        val inner = MapBlobs()
        val writing = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val slowDisk = object : io.github.xerootg.gemstone.sources.feeds.Blobs by inner {
            override fun write(name: String, text: String?) {
                writing.countDown()
                release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                inner.write(name, text)
            }
        }
        val outboxes = Outboxes(slowDisk, "ratings", Rating.serializer())
        val life = CoroutineScope(coroutineContext + Job())
        val saver = RatingSaver(Slow(), life, holdMs = 200, settleMs = 0, outboxes = outboxes, identityOf = { ID }, io = Dispatchers.IO)
        saver.set(song, Rating.Liked)
        withTimeout(5_000) { while (writing.count > 0) delay(10) }
        // The first tap is on the disk; the next one, made on the caller's thread, does not wait for it.
        val began = System.nanoTime()
        saver.set(song, Rating.Disliked)
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_000)
        assertEquals(Rating.Disliked, saver.pending.value[song])
        release.countDown()
        withTimeout(5_000) { while (waiting(inner) != listOf(song.encoded to Rating.Disliked)) delay(20) }
        life.coroutineContext[Job]!!.cancel()
    }

    @Test
    fun aRatingThePhoneCannotKeepIsNotSentAheadOfOneStillWaiting() = runBlocking {
        val source = Slow()
        var full = false
        val inner = MapBlobs()
        val blobs = object : io.github.xerootg.gemstone.sources.feeds.Blobs by inner {
            override fun write(name: String, text: String?) = if (full) throw java.io.IOException("full") else inner.write(name, text)
        }
        val outboxes = Outboxes(blobs, "ratings", Rating.serializer())
        val life = CoroutineScope(coroutineContext + Job())
        val saver = RatingSaver(source, life, holdMs = 200, settleMs = 0, outboxes = outboxes, identityOf = { ID }, io = Dispatchers.Unconfined)
        saver.set(song, Rating.Liked)
        source.asked.single().second.complete(SourceTrouble.Offline)
        settle()
        full = true
        var told: SourceTrouble? = null
        saver.set(song, Rating.Disliked) { told = it }
        settle()
        // Not sent around the outbox: the like still waiting there would land after it.
        assertEquals(1, source.asked.size)
        assertEquals("not saved: this phone could not keep it", saver.notice.value?.line)
        assertEquals(SourceTrouble.Failed, told)
        assertEquals(Rating.Liked, saver.shown(song, source.ratings.value))
        life.coroutineContext[Job]!!.cancel()
    }

    private companion object {
        val ID = Identity("https://music.example/", "owner", "local")
    }
}
