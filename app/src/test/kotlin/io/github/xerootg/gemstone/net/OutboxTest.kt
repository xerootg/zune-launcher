package io.github.xerootg.gemstone.net

import io.github.xerootg.gemstone.backup.MapBlobs
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.feeds.Blobs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

class OutboxTest {
    private val blobs = MapBlobs()
    private val me = Identity("https://music.example/", "owner", "subsonic-1")
    private fun outboxes(on: Blobs = blobs) = Outboxes(on, "lane", String.serializer())

    @Test
    fun aChangeIsOnThePhoneBeforePutReturnsAndOutlivesTheApp() {
        val box = outboxes().of(me)
        val entry = box.put("song-1", "liked", coalesce = true)!!
        assertTrue(blobs.map.values.single().contains("liked"))
        // The app closed and opened again.
        val again = outboxes().of(me)
        assertEquals(listOf(entry.seq to "liked"), again.waiting().map { it.seq to it.value })
    }

    @Test
    fun aChangeReplacedAfterItWasReadIsNeverMarkedOrSentInsteadOfTheNewOne() = kotlinx.coroutines.runBlocking {
        val box = outboxes().of(me)
        val old = box.put("song-1", "liked", coalesce = true)!!
        // A newer change to the same song is put between reading the entry and marking it.
        box.put("song-1", "disliked", coalesce = true)
        assertFalse(box.sending(listOf(old)))
        assertEquals(listOf(EntryState.Queued), box.entries.value.map { it.state })
        // A round sends what is stored now, marked as on its way while it goes.
        val sent = ArrayList<String>()
        box.deliver({ entry ->
            assertEquals(listOf(EntryState.Sending), box.entries.value.map { it.state })
            sent += entry.value
            Outcome.Sent
        })
        assertEquals(listOf("disliked"), sent)
    }

    @Test
    fun storageRefusingKeepsNothingAndSaysSo() {
        val full = object : Blobs by blobs {
            override fun write(name: String, text: String?) = throw IOException("full")
        }
        val box = outboxes(full).of(me)
        assertNull(box.put("song-1", "liked", coalesce = true))
        assertTrue(box.waiting().isEmpty())
    }

    @Test
    fun theNewestChangeToATargetReplacesOneStillWaiting() {
        val box = outboxes().of(me)
        box.put("song-1", "liked", coalesce = true)
        box.put("song-2", "liked", coalesce = true)
        box.put("song-1", "disliked", coalesce = true)
        assertEquals(listOf("song-2" to "liked", "song-1" to "disliked"), box.waiting().map { it.target to it.value })
    }

    @Test
    fun createsAreNeverCoalescedAndKeepTheirOrder() {
        val box = outboxes().of(me)
        box.put("add", "milk", coalesce = false)
        box.put("add", "eggs", coalesce = false)
        assertEquals(listOf("milk", "eggs"), box.waiting().map { it.value })
    }

    @Test
    fun underConcurrencyTheLatestValueIsTheLastSentAndNothingOlderFollowsIt() = runBlocking(Dispatchers.Default) {
        val box = outboxes().of(me)
        val sent = java.util.Collections.synchronizedList(ArrayList<String>())
        // Many taps of one target from many threads, each followed by a round, as the screens do.
        val puts = java.util.concurrent.ConcurrentHashMap<Long, String>()
        val taps = (1..50).map { n ->
            async {
                box.put("song-1", "v$n", coalesce = true)?.let { puts[it.seq] = it.value }
                box.deliver({ entry ->
                    delay(1)
                    sent += entry.value
                    Outcome.Sent
                })
            }
        }
        taps.awaitAll()
        box.deliver({ entry -> sent += entry.value; Outcome.Sent })
        assertTrue(box.waiting().isEmpty())
        // Whatever went, the last one put went last: an older value never lands after it.
        assertEquals(puts.getValue(puts.keys.max()), sent.last())
        // And every value sent was put no earlier than the one sent before it.
        val order = puts.entries.associate { it.value to it.key }
        assertEquals(sent.map { order.getValue(it) }.sorted(), sent.map { order.getValue(it) })
    }

    @Test
    fun eachEntryIsReadAgainJustBeforeItGoesNeverFromAnOlderCopy() = runBlocking {
        val box = outboxes().of(me)
        box.put("song-1", "liked", coalesce = true)
        box.put("song-2", "liked", coalesce = true)
        val sent = ArrayList<String>()
        val firstSent = CompletableDeferred<Unit>()
        val going = CompletableDeferred<Unit>()
        val round = launch(Dispatchers.Default) {
            box.deliver({ entry ->
                if (entry.target == "song-1") {
                    firstSent.complete(Unit)
                    going.await()
                }
                sent += "${entry.target}=${entry.value}"
                Outcome.Sent
            })
        }
        firstSent.await()
        // Changed while the round was busy with another: the round sends the new value.
        box.put("song-2", "disliked", coalesce = true)
        going.complete(Unit)
        round.join()
        assertEquals(listOf("song-1=liked", "song-2=disliked"), sent)
    }

    @Test
    fun notSentStaysQueuedAndEndsTheRound() = runBlocking {
        val box = outboxes().of(me)
        box.put("a", "1", coalesce = true)
        box.put("b", "2", coalesce = true)
        var tries = 0
        box.deliver({ tries++; Outcome.NotSent })
        assertEquals(1, tries)
        assertEquals(listOf(EntryState.Queued, EntryState.Queued), box.waiting().map { it.state })
    }

    @Test
    fun sentWithNoAnswerIsMarkedSoItsSenderChecksBeforeSendingAgain() = runBlocking {
        val box = outboxes().of(me)
        box.put("add-1", "milk", coalesce = false)
        box.deliver({ Outcome.Unknown })
        assertEquals(EntryState.Unknown, box.waiting().single().state)
        var seen: EntryState? = null
        box.deliver({ entry ->
            seen = entry.state
            Outcome.Sent
        })
        assertEquals(EntryState.Unknown, seen)
        assertTrue(box.waiting().isEmpty())
    }

    @Test
    fun anEntryOnItsWayWhenTheAppDiedIsFoundMaybeArrived() = runBlocking {
        val box = outboxes().of(me)
        box.put("add-1", "milk", coalesce = false)
        val started = CompletableDeferred<Unit>()
        val round = launch(Dispatchers.Default) {
            box.deliver({
                started.complete(Unit)
                CompletableDeferred<Outcome>().await()
            })
        }
        started.await()
        // The process dies here: only what is stored is left.
        val after = outboxes().of(me)
        assertEquals(EntryState.Unknown, after.waiting().single().state)
        round.cancel()
    }

    @Test
    fun aPermanentRefusalOfACreateWaitsForTheOwnerAndIsNotRetriedByItself() = runBlocking {
        val box = outboxes().of(me)
        box.put("add-1", "milk", coalesce = false)
        box.deliver({ Outcome.Refused("no project chosen", keep = true) })
        val entry = box.entries.value.single()
        assertEquals(EntryState.NeedsYou, entry.state)
        assertEquals("no project chosen", entry.line)
        var tries = 0
        box.deliver({ tries++; Outcome.Sent })
        assertEquals(0, tries)
        // The owner did what it needed: it goes.
        box.retryNeedsYou()
        box.deliver({ tries++; Outcome.Sent })
        assertEquals(1, tries)
        assertTrue(box.entries.value.isEmpty())
    }

    @Test
    fun aChangeThatMayHaveArrivedStaysMarkedThroughAnAttemptThatNeverLeft() = runBlocking {
        val box = outboxes().of(me)
        box.put("add-1", "milk", coalesce = false)
        box.deliver({ Outcome.Unknown })
        assertEquals(EntryState.Unknown, box.entries.value.single().state)
        // The next attempt is checking whether it arrived, and that check never leaves the phone.
        val seen = mutableListOf<Boolean>()
        box.deliver({ seen += it.maybeArrived; Outcome.NotSent })
        // The round after still knows to check first.
        box.deliver({ seen += it.maybeArrived; Outcome.NotSent })
        assertEquals(listOf(true, true), seen)
        assertEquals(EntryState.Unknown, box.entries.value.single().state)
        assertTrue(outboxes().of(me).entries.value.single().maybeArrived)
    }

    @Test
    fun aChangeThatMayHaveArrivedStaysMarkedThroughWaitingForTheOwner() = runBlocking {
        val box = outboxes().of(me)
        box.put("add-1", "milk", coalesce = false)
        box.deliver({ Outcome.Unknown })
        box.deliver({ Outcome.Refused("signed out", keep = true) })
        assertEquals(EntryState.NeedsYou, box.entries.value.single().state)
        box.retryNeedsYou()
        val entry = box.entries.value.single()
        assertEquals(EntryState.Unknown, entry.state)
        assertTrue(entry.maybeArrived)
    }

    @Test
    fun aChangeOnItsWayWhenTheAppDiedIsMarkedAndStaysMarked() = runBlocking {
        val box = outboxes().of(me)
        box.put("add-1", "milk", coalesce = false)
        box.turn { sending(waiting()) }
        val again = outboxes().of(me)
        assertTrue(again.entries.value.single().maybeArrived)
        again.deliver({ Outcome.NotSent })
        assertEquals(EntryState.Unknown, again.entries.value.single().state)
    }

    @Test
    fun retiringAnIdentityWaitsForTheChangeOnItsWayAndSendsNothingAfter() = runBlocking {
        val all = outboxes()
        val box = all.of(me)
        box.put("song-1", "liked", coalesce = true)
        box.put("song-2", "liked", coalesce = true)
        val answer = CompletableDeferred<Outcome>()
        val sent = mutableListOf<String>()
        val round = launch(Dispatchers.Default) { box.deliver({ sent += it.target; answer.await() }) }
        withTimeout(5_000) { while (sent.isEmpty()) delay(5) }
        val retiring = launch(Dispatchers.Default) { all.retire(me) }
        delay(50)
        // Still on its way: the identity is not let go under it.
        assertTrue(retiring.isActive)
        answer.complete(Outcome.Sent)
        withTimeout(5_000) { retiring.join(); round.join() }
        assertEquals(listOf("song-1"), sent)
        assertTrue(blobs.map.isEmpty())
        assertTrue(all.of(me).waiting().isEmpty())
    }

    @Test
    fun aRefusalThatIsNotKeptLetsTheChangeGo() = runBlocking {
        val box = outboxes().of(me)
        box.put("song-1", "liked", coalesce = true)
        box.deliver({ Outcome.Refused("signed out") })
        assertTrue(box.entries.value.isEmpty())
    }

    @Test
    fun aSendFinishingAfterADropNeverBringsAnEntryBack() = runBlocking {
        val all = outboxes()
        val box = all.of(me)
        box.put("song-1", "liked", coalesce = true)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val round = launch(Dispatchers.Default) {
            box.deliver({
                started.complete(Unit)
                finish.await()
                Outcome.NotSent
            })
        }
        started.await()
        all.drop(me)
        finish.complete(Unit)
        round.join()
        assertTrue(blobs.map.isEmpty())
        assertNull(box.put("song-2", "liked", coalesce = true))
        assertTrue(all.of(me).waiting().isEmpty())
    }

    @Test
    fun anotherServerOrUserIsAnotherOutboxAndKeepOnlyLetsTheOldOneGo() {
        val all = outboxes()
        all.of(me).put("song-1", "liked", coalesce = true)
        val elsewhere = me.copy(server = "https://elsewhere.example/")
        assertTrue(all.of(elsewhere).waiting().isEmpty())
        // On the next start, only the account as it is now is kept.
        val next = outboxes()
        next.keepOnly(setOf(elsewhere)) { true }
        assertTrue(next.of(me).waiting().isEmpty())
        assertTrue(blobs.map.keys.none { it.contains(me.fileKey) })
        // A file name never says whose it is.
        assertTrue(blobs.map.keys.none { it.contains("music.example") || it.contains("owner") })
    }

    @Test
    fun aTurnKeepsALiveWriteFromLandingBetweenAReplaysReadAndWrite() = runBlocking(Dispatchers.Default) {
        val box = outboxes().of(me)
        box.put("place", "old", coalesce = true)
        val server = java.util.Collections.synchronizedList(ArrayList<String>())
        val checking = CompletableDeferred<Unit>()
        val round = launch {
            box.deliver({ entry ->
                server += "read"
                checking.complete(Unit)
                delay(100)
                server += "write ${entry.value}"
                Outcome.Sent
            })
        }
        checking.await()
        // The live write takes its turn after the replay; it lands last, and lets any older place go.
        box.turn {
            server += "live new"
            forget("place")
        }
        round.join()
        assertEquals(listOf("read", "write old", "live new"), server)
        assertTrue(box.waiting().isEmpty())
    }

    @Test
    fun anAttemptIsNamedByHowItFailed() {
        val line = { trouble: SourceTrouble -> "not saved: $trouble" }
        assertEquals(Outcome.NotSent, outcomeOf(NoNetwork(), line))
        assertEquals(Outcome.NotSent, outcomeOf(Resting(), line))
        assertEquals(Outcome.NotSent, outcomeOf(ConnectException("refused"), line))
        assertEquals(Outcome.Unknown, outcomeOf(SocketTimeoutException("timeout"), line))
        assertEquals(Outcome.Refused("not saved: Failed"), outcomeOf(IllegalStateException("bad"), line))
    }

    @Test
    fun aLongRoundStillEnds() = runBlocking {
        val box = outboxes().of(me)
        repeat(20) { box.put("add", "task $it", coalesce = false) }
        withTimeout(5_000) { box.deliver({ Outcome.Sent }) }
        assertTrue(box.entries.value.isEmpty())
    }
}
