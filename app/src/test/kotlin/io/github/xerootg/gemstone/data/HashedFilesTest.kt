package io.github.xerootg.gemstone.data

import io.github.xerootg.gemstone.net.SavedAnswers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HashedFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun whatIsKeptReadsBackUnderANameThatSaysNothing() {
        val files = HashedFiles(folder.root, 1_000)
        files.write("subsonic:al:42|https://music.example/secret", byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), files.read("subsonic:al:42|https://music.example/secret"))
        assertNull(files.read("something else"))
        val name = folder.root.listFiles()!!.single().name
        assertFalse(name.contains("secret") || name.contains("subsonic"))
    }

    @Test
    fun theLeastRecentlyReadGoFirstOnceOverTheLimit() {
        val files = HashedFiles(folder.root, 300)
        files.write("a", ByteArray(100))
        folder.root.listFiles()!!.single().setLastModified(1_000)
        files.write("b", ByteArray(100))
        files.write("c", ByteArray(100))
        files.write("d", ByteArray(100))
        files.trim()
        assertNull(files.read("a"))
        assertEquals(3, folder.root.listFiles()!!.size)
    }

    @Test
    fun aSavedAnswerKeepsWhenItCameAndNothingAskedBeforeAClearComesBack() {
        var now = 5L
        val saved = SavedAnswers(HashedFiles(folder.root, 1_000), clock = { now })
        val asked = saved.generation
        saved.write("late:subsonic:al-1", byteArrayOf(9))
        assertArrayEquals(byteArrayOf(9), saved.read("late:subsonic:al-1")!!.bytes)
        assertEquals(5L, saved.read("late:subsonic:al-1")!!.savedAt)
        assertNull(saved.read("late:subsonic:al-2"))
        // Everything let go while an answer was on its way: it never brings a file back.
        saved.clear()
        now = 6L
        saved.write("late:subsonic:al-1", byteArrayOf(7), asked)
        assertNull(saved.read("late:subsonic:al-1"))
        // Asked after the clear, it is kept.
        saved.write("late:subsonic:al-1", byteArrayOf(7))
        assertEquals(6L, saved.read("late:subsonic:al-1")!!.savedAt)
    }
}
