package io.github.xerootg.gemstone.net

import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.music.notSavedLine
import io.github.xerootg.gemstone.music.waitingLine
import org.junit.Assert.assertEquals
import org.junit.Test

class ReachLinesTest {
    private val now = 10_000_000_000L

    @Test
    fun howOldWhatIsShownIsSaidInOneShortLine() {
        assertEquals("offline · showing what was saved 2 h ago", keptLine(OFFLINE, now - 2 * 3_600_000L - 59_000, now))
        assertEquals("server unreachable · showing what was saved 5 min ago", keptLine(UNREACHABLE, now - 5 * 60_000L, now))
        assertEquals("offline · showing what was saved moments ago", keptLine(OFFLINE, now - 30_000L, now))
        assertEquals("offline · showing what was saved 3 days ago", keptLine(OFFLINE, now - 3 * 86_400_000L, now))
        assertEquals("offline", keptLine(OFFLINE, null, now))
    }

    @Test
    fun everyScreenNamesThePhoneOfflineAndTheServerUnreachableTheSameWay() {
        assertEquals("offline", reachWords(SourceTrouble.Offline, "vikunja"))
        assertEquals("vikunja unreachable", reachWords(SourceTrouble.Unreachable, "vikunja"))
        assertEquals(UNREACHABLE, reachWords(SourceTrouble.Unreachable))
        assertEquals("google keep unreachable", troubleWords(SourceTrouble.Unreachable, "google keep"))
        assertEquals("offline", troubleWords(SourceTrouble.Offline, "google keep"))
        assertEquals("vikunja unreachable: changes made here are sent once it answers", waitingWords(SourceTrouble.Unreachable, "vikunja"))
        assertEquals("offline: changes made here are sent once back online", waitingWords(SourceTrouble.Offline, "vikunja"))
        assertEquals("vikunja unreachable · showing what was saved 5 min ago", savedWords(SourceTrouble.Unreachable, "vikunja", now - 5 * 60_000L, now))
        // The rating lines, kept short for the room above the heart.
        assertEquals("server unreachable: sent once back", waitingLine(SourceTrouble.Unreachable))
        assertEquals("offline: sent once back", waitingLine(SourceTrouble.Offline))
        assertEquals("not saved: server unreachable", notSavedLine(SourceTrouble.Unreachable))
        assertEquals("not saved: offline", notSavedLine(SourceTrouble.Offline))
        // The catalogue lines, which follow the provider's name.
        assertEquals("offline", MarketTrouble.Offline.line.substringBefore(';'))
        assertEquals("unreachable", MarketTrouble.Unreachable.line.substringBefore(';'))
    }
}
