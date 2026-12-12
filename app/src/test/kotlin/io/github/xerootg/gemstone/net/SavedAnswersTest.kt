package io.github.xerootg.gemstone.net

import io.github.xerootg.gemstone.data.HashedFiles
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedAnswersTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun anAnswerIsSavedAsItStoodWhenAskedAndNotAtAllOnceItsCallerSaysNo() {
        val kept = SavedAnswers(io.github.xerootg.gemstone.data.HashedFiles(folder.newFolder("stamp"), SavedAnswers.LIMIT_BYTES)) { 5_000L }
        kept.write("a", "old".toByteArray(), at = 1_000L)
        assertEquals(1_000L, kept.read("a")!!.savedAt)
        kept.write("a", "stale".toByteArray(), still = { false })
        assertEquals("old", kept.read("a")!!.text)
        kept.remove("a")
        assertEquals(null, kept.read("a"))
    }

    @Test
    fun anAnswerAskedForBeforeAClearIsNeverSavedEvenWhenTheClearComesDuringTheFirstRead() = runBlocking {
        val io = HeldDispatcher()
        val saved = SavedAnswers(HashedFiles(folder.newFolder("answers"), SavedAnswers.LIMIT_BYTES), io) { 1L }
        val reading = async(start = CoroutineStart.UNDISPATCHED) {
            saved.cacheFirst("list", fetch = { "old account".toByteArray() }, parse = { it.toString(Charsets.UTF_8) })
        }
        // The read of what is saved has not run yet when the account is let go.
        assertEquals(1, io.queue.size)
        saved.clear()
        while (!reading.isCompleted) {
            while (io.queue.isNotEmpty()) io.run()
            yield()
        }
        assertEquals("old account", reading.await().value)
        assertNull(saved.read("list"))
    }
}
