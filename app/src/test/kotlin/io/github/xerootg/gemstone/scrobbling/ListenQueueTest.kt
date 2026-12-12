package io.github.xerootg.gemstone.scrobbling

import io.github.xerootg.gemstone.sources.feeds.Blobs
import io.github.xerootg.gemstone.sources.feeds.MemoryBlobs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException

class ListenQueueTest {
    @Test
    fun keepsOrderAndSurvivesARestart() {
        val blobs = MemoryBlobs()
        val queue = listenQueue(blobs)
        (1..5).forEach { queue.add(listen(it)) }
        assertEquals((1..3).map(::listen), queue.oldest(3))
        val again = listenQueue(blobs)
        again.load()
        assertEquals(5, again.count.value)
        assertEquals((1..5).map(::listen), again.oldest(10))
    }

    @Test
    fun fullDropsTheOldest() {
        val queue = listenQueue(MemoryBlobs(), cap = 3)
        (1..5).forEach { queue.add(listen(it)) }
        assertEquals((3..5).map(::listen), queue.oldest(10))
    }

    @Test
    fun settlingTakesOutWhatWasSentWhereverItIsNow() {
        val queue = listenQueue(MemoryBlobs(), cap = 3)
        (1..3).forEach { queue.add(listen(it)) }
        assertEquals(listOf(listen(1), listen(2)), queue.out(2, listener))
        // While those were out, a new listen pushed the oldest off.
        queue.add(listen(4))
        queue.settle(gone = true)
        assertEquals(listOf(listen(3), listen(4)), queue.oldest(10))
    }

    @Test
    fun whatDidNotGoStaysInOrder() {
        val queue = listenQueue(MemoryBlobs())
        (1..3).forEach { queue.add(listen(it)) }
        queue.out(2, listener)
        queue.settle(gone = false)
        assertEquals((1..3).map(::listen), queue.out(10, listener))
    }

    @Test
    fun whatIsStoredNamesTheAccountAndHoldsTheListensAsTheyWillBeSent() {
        val blobs = MemoryBlobs()
        val queue = listenQueue(blobs)
        queue.add(Listen("song", "artist", listenedAt = 1_700_000_000))
        val text = blobs.texts.values.single()
        assertTrue(text.contains(""""value":{"track":"song","artist":"artist","listenedAt":1700000000}"""))
        assertTrue(text.contains(""""user":"owner""""))
        // A file name never says whose it is.
        assertFalse(blobs.texts.keys.single().contains("owner"))
        queue.out(1, listener)
        // Written down as on its way before it goes.
        assertTrue(blobs.texts.values.single().contains(""""state":"Sending""""))
    }

    @Test
    fun listensWaitingForOneAccountAreNeverSentAsAnother() {
        val blobs = MemoryBlobs()
        var who: ScrobbleAccount? = listener
        val queue = listenQueue(blobs) { who }
        (1..3).forEach { queue.add(listen(it)) }
        // Signed in again as someone else: what waited for the account before is let go, unsent.
        who = ScrobbleAccount("https://listens.example/", "someone")
        assertEquals(emptyList<Listen>(), queue.out(10, listener))
        assertEquals(0, queue.count.value)
        who = listener
        assertEquals(emptyList<Listen>(), listenQueue(blobs) { who }.out(10, listener))
    }

    @Test
    fun listensKeptByAnEarlierVersionAreMovedInOnce() {
        val blobs = MemoryBlobs()
        blobs.write(ListenQueue.OLD_NAME, """{"listens":[{"track":"a","artist":"x","listenedAt":1},{"track":"b","artist":"x","listenedAt":2},{"track":"c","artist":"x","listenedAt":3}],"out":1}""")
        val queue = listenQueue(blobs)
        // The one out when that version stopped may have arrived: it is dropped, as it was then.
        assertEquals(listOf("b", "c"), queue.oldest(10).map { it.track })
        assertFalse(blobs.has(ListenQueue.OLD_NAME))
        // The settings export still sees them as one file.
        assertTrue(ListenQueue.asOneFile(blobs).read(ListenQueue.OLD_NAME)!!.contains(""""track":"b""""))
    }

    @Test
    fun listensAnEarlierVersionKeptThatStorageCannotTakeStayInItsFileUntilItCan() {
        val blobs = MemoryBlobs()
        val old = """{"listens":[{"track":"a","artist":"x","listenedAt":1},{"track":"b","artist":"x","listenedAt":2},{"track":"c","artist":"x","listenedAt":3}]}"""
        blobs.write(ListenQueue.OLD_NAME, old)
        // Storage takes one write to the outbox, then is full.
        var room = 1
        val filling = object : Blobs by blobs {
            override fun write(name: String, text: String?) {
                if (name != ListenQueue.OLD_NAME && room-- <= 0) throw IOException("no space")
                blobs.write(name, text)
            }
        }
        listenQueue(filling).load()
        // The listens not moved are still in the earlier version's file.
        val left = blobs.read(ListenQueue.OLD_NAME)!!
        assertFalse(left.contains(""""track":"a""""))
        assertTrue(left.contains(""""track":"b"""") && left.contains(""""track":"c""""))
        // With room again, the rest are moved, each once.
        assertEquals(listOf("a", "b", "c"), listenQueue(blobs).oldest(10).map { it.track })
        assertFalse(blobs.has(ListenQueue.OLD_NAME))
    }

    @Test
    fun anExportDuringAMoveStoppedPartWayHoldsEveryListenOnce() {
        val blobs = MemoryBlobs()
        blobs.write(ListenQueue.OLD_NAME, """{"listens":[{"track":"x","artist":"x","listenedAt":1},{"track":"a","artist":"x","listenedAt":2},{"track":"b","artist":"x","listenedAt":3},{"track":"c","artist":"x","listenedAt":4}],"out":1}""")
        var room = 1
        val filling = object : Blobs by blobs {
            override fun write(name: String, text: String?) {
                if (name != ListenQueue.OLD_NAME && room-- <= 0) throw IOException("no space")
                blobs.write(name, text)
            }
        }
        listenQueue(filling).load()
        // "a" is in the outbox, "b" and "c" still in the earlier file; the one out was dropped.
        val exported = ListenQueue.asOneFile(blobs).read(ListenQueue.OLD_NAME)!!
        assertEquals(listOf("a", "b", "c"), Regex(""""track":"(\w)"""").findAll(exported).map { it.groupValues[1] }.toList())
    }

    @Test
    fun aMoveFromAnEarlierVersionStoppedBeforeItsFileWentDoesNotKeepAnyListenTwice() {
        val blobs = MemoryBlobs()
        blobs.write(ListenQueue.OLD_NAME, """{"listens":[{"track":"a","artist":"x","listenedAt":1},{"track":"b","artist":"x","listenedAt":2}]}""")
        // Every listen is moved, but the process stops before the file is let go.
        val stuck = object : Blobs by blobs {
            override fun write(name: String, text: String?) {
                if (name == ListenQueue.OLD_NAME && text == null) throw IOException("killed")
                blobs.write(name, text)
            }
        }
        assertEquals(listOf("a", "b"), listenQueue(stuck).oldest(10).map { it.track })
        assertTrue(blobs.has(ListenQueue.OLD_NAME))
        // The next run finds the file again and moves nothing twice.
        assertEquals(listOf("a", "b"), listenQueue(blobs).oldest(10).map { it.track })
        assertFalse(blobs.has(ListenQueue.OLD_NAME))
    }

    @Test
    fun nothingGoesOutWhileAnEarlierVersionsFileCouldNotBeLetGo() {
        val blobs = MemoryBlobs()
        blobs.write(ListenQueue.OLD_NAME, """{"listens":[{"track":"a","artist":"x","listenedAt":1},{"track":"b","artist":"x","listenedAt":2}]}""")
        val stuck = object : Blobs by blobs {
            override fun write(name: String, text: String?) {
                if (name == ListenQueue.OLD_NAME && text == null) throw IOException("cannot delete")
                blobs.write(name, text)
            }
        }
        val queue = listenQueue(stuck)
        // Moved in, but the file is still there: sent now, they could be moved in and sent again.
        assertEquals(emptyList<Listen>(), queue.out(10, listener))
        assertEquals(listOf("a", "b"), queue.oldest(10).map { it.track })
        // Once the file can go, they go, once.
        assertEquals(listOf("a", "b"), listenQueue(blobs).out(10, listener).map { it.track })
        assertFalse(blobs.has(ListenQueue.OLD_NAME))
    }

    @Test
    fun anExportReadsTheListensWithoutWritingAnything() {
        val blobs = MemoryBlobs()
        val queue = listenQueue(blobs)
        (1..3).forEach { queue.add(listen(it)) }
        queue.out(2, listener)
        val before = HashMap(blobs.texts)
        val exported = ListenQueue.asOneFile(blobs).read(ListenQueue.OLD_NAME)!!
        assertTrue(exported.contains("song 3"))
        // The batch on its way is not rewritten as maybe arrived, nor is anything else touched.
        assertEquals(before, HashMap(blobs.texts))
    }

    @Test
    fun anImportReplacesEveryListenWaitingRatherThanAddingToThem() {
        val blobs = MemoryBlobs()
        val queue = listenQueue(blobs)
        (1..3).forEach { queue.add(listen(it)) }
        val exported = ListenQueue.asOneFile(blobs).read(ListenQueue.OLD_NAME)!!
        // An import at the next start: the listens are cleared, then written back from the file.
        ListenQueue.asOneFile(blobs).write(ListenQueue.OLD_NAME, null)
        ListenQueue.asOneFile(blobs).write(ListenQueue.OLD_NAME, exported)
        val again = listenQueue(blobs)
        again.load()
        assertEquals((1..3).map(::listen), again.oldest(10))
    }

    @Test
    fun aBatchLeftOutByAnEarlierRunIsDroppedNotSentAgain() {
        val blobs = MemoryBlobs()
        val queue = listenQueue(blobs)
        (1..5).forEach { queue.add(listen(it)) }
        queue.out(2, listener)
        // The process is killed before the answer: a new run reads the same file.
        val again = listenQueue(blobs)
        again.load()
        assertEquals(3, again.count.value)
        assertEquals((3..5).map(::listen), again.out(10, listener))
    }

    @Test
    fun nothingMoreGoesOutWhileABatchIsOnItsWay() {
        val queue = listenQueue(MemoryBlobs())
        (1..5).forEach { queue.add(listen(it)) }
        queue.out(2, listener)
        // Not settled yet: giving those again, or the next ones, would put a listen on its way twice.
        assertEquals(emptyList<Listen>(), queue.out(10, listener))
        queue.settle(gone = true)
        assertEquals((3..5).map(::listen), queue.out(10, listener))
    }

    @Test
    fun readingTheQueueWhileABatchIsOnItsWayKeepsIt() {
        val queue = listenQueue(MemoryBlobs())
        (1..60).forEach { queue.add(listen(it)) }
        assertEquals(50, queue.out(50, listener).size)
        // The scrobbling page opens, or a playback service starts, during the send.
        queue.load()
        assertEquals(60, queue.count.value)
        // The service said it did not take them.
        queue.settle(gone = false)
        assertEquals(60, queue.count.value)
        assertEquals((1..50).map(::listen), queue.out(50, listener))
    }

    @Test
    fun aBatchLeftOutIsDroppedFromTheFileAsSoonAsItIsRead() {
        val blobs = MemoryBlobs()
        val before = listenQueue(blobs)
        (1..60).forEach { before.add(listen(it)) }
        before.out(50, listener)
        val again = listenQueue(blobs)
        again.load()
        assertEquals(10, again.count.value)
        // Written back without them, so the file no longer says anything is out.
        assertEquals(10, listenQueue(blobs).also { it.load() }.count.value)
        assertFalse(blobs.texts.values.single().contains("\"out\""))
    }

    @Test
    fun aSentBatchTheFileCouldNotForgetIsNotSentAgainAfterARestart() {
        val blobs = MemoryBlobs()
        val before = listenQueue(blobs)
        (1..3).forEach { before.add(listen(it)) }
        var full = false
        val filling = object : Blobs by blobs {
            override fun write(name: String, text: String?) = if (full) throw IOException("no space") else blobs.write(name, text)
        }
        val queue = listenQueue(filling)
        queue.out(2, listener)
        full = true
        // The service took them, but storage filled up before the file could say so: they are
        // gone from memory all the same, and storage still says they were on their way.
        queue.settle(gone = true)
        assertEquals(listOf(listen(3)), queue.oldest(10))
        assertEquals(listOf(listen(3)), listenQueue(blobs).out(10, listener))
    }

    @Test
    fun aBatchThatCannotBeWrittenDownAsOutIsNotGiven() {
        val blobs = MemoryBlobs()
        listenQueue(blobs).add(listen(1))
        val full = object : Blobs by blobs {
            override fun write(name: String, text: String?) = throw IOException("no space")
        }
        val queue = listenQueue(full)
        assertEquals(emptyList<Listen>(), queue.out(10, listener))
        assertEquals(listOf(listen(1)), listenQueue(blobs).out(10, listener))
    }

    @Test
    fun aListenTheFileCouldNotTakeIsNotHeldForSending() {
        val blobs = MemoryBlobs()
        val queue = listenQueue(blobs)
        queue.add(listen(1))
        val full = object : Blobs by blobs {
            override fun write(name: String, text: String?) = throw IOException("no space")
        }
        val failing = listenQueue(full)
        failing.load()
        failing.add(listen(2))
        assertEquals(listOf(listen(1)), failing.oldest(10))
    }

    @Test
    fun clearingLetsGoTheFileOfAnEarlierVersionSoTheNextAccountNeverGetsItsListens() {
        val blobs = MemoryBlobs()
        blobs.write(ListenQueue.OLD_NAME, """{"listens":[{"track":"a","artist":"x","listenedAt":1}],"out":0}""")
        var who: ScrobbleAccount? = null
        val queue = listenQueue(blobs) { who }
        // Signed out before the file was ever moved in.
        queue.clear()
        assertFalse(blobs.has(ListenQueue.OLD_NAME))
        who = ScrobbleAccount("https://listens.example/", "next")
        queue.load()
        assertEquals(emptyList<Listen>(), queue.oldest(10))
    }

    @Test
    fun aTurnGivesOnlyTheListensOfTheAccountItBeganWith() = runBlocking {
        val blobs = MemoryBlobs()
        val first = listener
        val second = ScrobbleAccount("https://listens.example/", "someone")
        var who: ScrobbleAccount? = first
        val queue = listenQueue(blobs) { who }
        queue.add(listen(1))
        val given = queue.turn { account ->
            assertEquals(first, account)
            // The settings change to another account midway through the turn, which has listens of its own.
            who = second
            queue.add(listen(2))
            queue.out(10, account!!)
        }
        assertEquals(emptyList<Listen>(), given)
        assertEquals(listOf(listen(2)), queue.oldest(10))
    }
}
