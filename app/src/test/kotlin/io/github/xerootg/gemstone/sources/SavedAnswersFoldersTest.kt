package io.github.xerootg.gemstone.sources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedAnswersFoldersTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val owner = Account("subsonic-1", "subsonic", "https://music.example/", "owner", "music")
    private val someone = Account("subsonic-1", "subsonic", "https://music.example/", "someone", "music")

    @Test
    fun anAccountSignedInAsSomeoneElseKeepsItsAnswersInAnotherFolder() {
        assertNotEquals(Sources.answersFolder(owner), Sources.answersFolder(someone))
        assertEquals(Sources.answersFolder(owner), Sources.answersFolder(owner.copy(label = "renamed")))
    }

    @Test
    fun foldersNoAccountKeepsAsItIsNowGo() {
        val dir = folder.newFolder("answers")
        listOf(Sources.answersFolder(owner), Sources.answersFolder(someone), "subsonic-1", "jellyfin-2-abc").forEach { dir.resolve(it).mkdirs() }
        // Restored settings name the same account, now as someone else.
        Sources.sweepAnswers(dir, listOf(someone))
        assertEquals(setOf(Sources.answersFolder(someone)), dir.listFiles()!!.map { it.name }.toSet())
    }
}
