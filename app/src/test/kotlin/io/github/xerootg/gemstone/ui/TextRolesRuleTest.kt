package io.github.xerootg.gemstone.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Keeps every screen on the text roles: lines that explain, name a group, stand in for missing
 * content or label a busy button go through [Heading], [Explain], [Status] and [busyLabel], and no
 * screen picks a type of its own for them again.
 */
class TextRolesRuleTest {
    private val root = File("src/main/kotlin/io/github/xerootg/gemstone")

    /** Every source file by its path under the package, with its text. */
    private val sources: Map<String, String> = root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }

    @Test
    fun theSourcesAreFound() {
        assertTrue(sources.size > 100)
        assertTrue("ui/TextRoles.kt" in sources)
    }

    @Test
    fun noScreenKeepsAHelperOfItsOwnForARole() {
        val helper = Regex("""fun (SettingHint|FormNote|StatusNote|Note|EmptyLine|LoadingLine|ListHeading|KindHeading|Heading|Explain|Status)\(""")
        val found = sources.filterKeys { it != "ui/TextRoles.kt" }.flatMap { (path, text) -> helper.findAll(text).map { "$path: ${it.value}" } }
        assertEquals(emptyList<String>(), found)
    }

    /**
     * The row, title and small types stay on rows, titles, their second lines and the few small
     * labels that are not sentences. A sentence of explanation or an empty list's line in them
     * reads as a stray caption; it is an [Explain] or a [Status] instead. Each place allowed is
     * one declaration, so a new line elsewhere in the same file is still caught.
     */
    @Test
    fun theDetailSecondAndNoteTypesStayOnRowsTitlesAndLabels() {
        val allowed = setOf(
            "calendar/CalendarScreen.kt#DateHeading", // a day's date under its name
            "market/MarketRows.kt#PictureSongRow", // a row's second line
            "market/MarketRows.kt#SongStandIn", // the name drawn in place of a missing picture
            "market/MarketRows.kt#NameRow", // a row's reason, as a row's second line
            "market/MarketItemPages.kt#MarketAlbumPage", // the artist under an album's title
            "market/MarketItemPages.kt#SongAlbum", // a song's album, as a title's second line
            "messaging/InboxRow.kt#InboxRow", // a row's second line
            "messaging/ConversationScreen.kt#WithLine", // who a conversation is with, under its title
            "messaging/ConversationScreen.kt#MessageBlock", // a message's sender beside its time
            "music/ArtistPage.kt#FromLine", // the catalogue a section came from
            "music/MusicRows.kt#SongRow", // a row's second line
            "music/MusicRows.kt#ArtistRow", // a row's label
            "music/MusicRows.kt#TileTitle", // a tile's name
            "pictures/ViewerControls.kt#ViewerControls", // the share strip's line, placed over the picture
            "ui/Components.kt#GemRow", // a row's second line
            "ui/ItemPage.kt#GemItemPage", // an item page's second title line
            "ui/TextRoles.kt#StatusType", // the status role's own type
        )
        val small = Regex("""GemType\.(Detail|Second|Note)\b""")
        val found = sources.flatMap { (path, text) ->
            small.findAll(text).map { "$path#${declarationAt(text, it.range.first)}" }.filter { it !in allowed }
        }.toSet()
        assertEquals(emptySet<String>(), found)
    }

    /** The explanation's type is [Explain]'s, apart from an information page's body and a note's own text. */
    @Test
    fun theExplanationTypeIsTheRolesOwn() {
        val bodies = setOf("ui/TextRoles.kt", "settings/AboutPage.kt", "calendar/KeepSection.kt")
        val found = sources.filter { (path, text) -> path !in bodies && "GemType.InfoBody" in text }.keys
        assertEquals(emptySet<String>(), found)
    }

    /** A heading is a [Heading], never an explanation marked as one. */
    @Test
    fun noExplanationIsMarkedAsAHeading() {
        val marked = Regex("""Explain\([^)]*heading\(\)""")
        val found = sources.filter { (_, text) -> marked.containsMatchIn(text) }.keys
        assertEquals(emptySet<String>(), found)
    }

    /** A busy button counts its dots through [busyLabel]; a still ellipsis in a label is gone. */
    @Test
    fun noButtonLabelEndsInAStillEllipsis() {
        val found = sources.flatMap { (path, text) -> calls(text, "GemWideButton").filter { "$Waiting\"" in it }.map { "$path: $it" } }
        assertEquals(emptyList<String>(), found)
    }

    /**
     * A line written with a trailing ellipsis straight into an explanation or a status is a wait
     * left still: it is marked with [waiting] where it is made, so its dots count and a screen
     * reader hears its words once.
     */
    @Test
    fun noRoleLineEndsInAStillEllipsis() {
        val found = sources.flatMap { (path, text) ->
            (calls(text, "Explain") + calls(text, "Status"))
                .filter { "$Waiting\"" in it && "waiting(" !in it }
                .map { "$path: $it" }
        }
        assertEquals(emptyList<String>(), found)
    }

    /** The pages that once named their groups in the explanation's type name them with headings. */
    @Test
    fun thePagesWithGroupsNameThemWithHeadings() {
        val pages = listOf(
            "settings/AutomationPage.kt",
            "settings/EarbudsPage.kt",
            "settings/HomeSectionsPage.kt",
            "settings/ScrobblingPage.kt",
            "settings/StoragePage.kt",
            "settings/TypefacePage.kt",
        )
        for (page in pages) assertTrue(page, Regex("""Heading\("[^"]+"|Heading\(\w""").containsMatchIn(sources.getValue(page)))
    }

    /** The name of the top-level function or value whose text holds [index] in [text]. */
    private fun declarationAt(text: String, index: Int): String? =
        Regex("""^(?:(?:private|internal|public|inline|const)\s+)*(?:fun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(\w+)\s*\(|val\s+(\w+)\b)""", RegexOption.MULTILINE)
            .findAll(text.substring(0, index)).lastOrNull()?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }

    /** The argument lists of every call to [name] in [text], parentheses balanced. */
    private fun calls(text: String, name: String): List<String> = Regex("""\b$name\(""").findAll(text).map { match ->
        var depth = 0
        var end = match.range.last
        while (end < text.length) {
            when (text[end]) {
                '(' -> depth++
                ')' -> if (--depth == 0) break
            }
            end++
        }
        text.substring(match.range.last + 1, end)
    }.toList()
}
