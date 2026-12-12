package io.github.xerootg.gemstone.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Keeps every screen on the shared overlays: a list's letter markers open the one letter picker,
 * a yes-or-no question is asked in the confirm sheet rather than as a menu or inline rows, both
 * sheets stand on one panel and one button, and nothing removes an overlay without its close.
 */
class OverlayRuleTest {
    private val root = File("src/main/kotlin/io/github/xerootg/gemstone")

    private val sources: Map<String, String> = root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }

    @Test
    fun theSourcesAreFound() {
        assertTrue(sources.size > 100)
        assertTrue("ui/Overlay.kt" in sources)
    }

    /** A marker drawn anywhere else would head its group without opening the picker. */
    @Test
    fun everyListMarkerOpensThePicker() {
        // The picker's own tiles, the index's floating letter and the marker itself.
        val own = setOf("ui/JumpList.kt", "ui/AlphabetScrubber.kt", "ui/LetterMarker.kt")
        val found = sources.filter { (path, text) -> path !in own && "LetterMarker(" in text }.keys
        assertEquals(emptySet<String>(), found)
    }

    /** The screens whose lists are lettered reach the picker, through the shared list or its marker. */
    @Test
    fun theLetteredScreensReachThePicker() {
        val screens = listOf(
            "apps/AppsScreen.kt",
            "contacts/ContactsScreen.kt",
            "music/MusicScreen.kt",
            "messaging/AppPickerScreen.kt",
            "navigation/NavigationAppsScreen.kt",
            "podcasts/PodcastsScreen.kt",
            "videos/VideosScreen.kt",
        )
        for (screen in screens) {
            val text = sources.getValue(screen)
            assertTrue(screen, "LetteredList(" in text || "JumpMarker(" in text)
        }
        assertTrue("JumpMarker(" in sources.getValue("ui/Lettered.kt"))
    }

    /** A menu whose title is a question is a confirmation in the wrong shape. */
    @Test
    fun noQuestionIsAskedAsAMenu() {
        val asked = Regex("""\.show\("[^"]*\?"""")
        val found = sources.flatMap { (path, text) -> asked.findAll(text).map { "$path: ${it.value}" } }
        assertEquals(emptyList<String>(), found)
    }

    /** The destructive choices named on their pages ask first. */
    @Test
    fun destructiveChoicesAsk() {
        for (page in listOf("settings/YtMusicPage.kt", "settings/BackupScreens.kt", "settings/AccountScreen.kt", "settings/KeepPage.kt", "settings/NextcloudPage.kt", "settings/VikunjaPage.kt")) {
            assertTrue(page, "overlay.ask(Question(" in sources.getValue(page))
        }
    }

    @Test
    fun bothSheetsStandOnOnePanelAndOneButton() {
        val hold = sources.getValue("ui/HoldSheet.kt")
        val confirm = sources.getValue("ui/Sheet.kt")
        assertTrue("GemSheet(" in hold && "SheetButton(" in hold && "SheetButtonFace(" in hold)
        assertTrue("fun GemConfirmSheet(" in confirm && "SheetButton(confirm" in confirm)
        // No sheet keeps a panel or a button of its own.
        val found = sources.filter { (path, text) -> path != "ui/Sheet.kt" && Regex("""fun (GemSheet|SheetButton|SheetButtonFace)\(""").containsMatchIn(text) }.keys
        assertEquals(emptySet<String>(), found)
    }

    /** An overlay leaves by its close, never by being dropped. */
    @Test
    fun nothingDropsAnOverlay() {
        val dropped = Regex("""overlay\.dismiss\(|rememberArrival\(|GemMenuOverlay\(""")
        val found = sources.filter { (_, text) -> dropped.containsMatchIn(text) }.keys
        assertEquals(emptySet<String>(), found)
        assertTrue("GemOverlayHost(" in sources.getValue("automation/AutomationScreen.kt"))
        assertTrue("GemOverlays(overlay)" in sources.getValue("MainActivity.kt"))
    }
}
