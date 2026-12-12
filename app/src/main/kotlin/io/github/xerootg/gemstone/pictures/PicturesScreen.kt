package io.github.xerootg.gemstone.pictures

import io.github.xerootg.gemstone.ui.GemList
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.motion.HoldTiming
import io.github.xerootg.gemstone.motion.gemPress
import io.github.xerootg.gemstone.music.rememberPlace
import io.github.xerootg.gemstone.sources.Account
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.immich.ImmichSource
import io.github.xerootg.gemstone.sources.immich.PictureFolder
import io.github.xerootg.gemstone.sources.troubleLine
import io.github.xerootg.gemstone.ui.AllLines
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.MenuAction
import io.github.xerootg.gemstone.ui.GemPivot
import io.github.xerootg.gemstone.ui.GemRow
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.keptLineNow
import io.github.xerootg.gemstone.ui.Status
import kotlinx.coroutines.CancellationException

private val Sections = listOf("albums", "timeline")

/**
 * The pictures page: the owner's Immich library as a twist of two sections, its albums and its
 * timeline by month, newest first, each a grid of folder tiles (a picture, how many it holds,
 * its name). A tile opens the folder's own grid; holding it offers a slideshow of it. With no
 * Immich server the page holds one row that leads to adding one. While the server cannot be read,
 * a section says why in one line, and tapping the line asks again.
 */
@Composable
fun PicturesScreen(app: GemApp, open: (Screen, HeroOrigin?) -> Unit) {
    val account by app.pictures.account.collectAsState()
    val source by app.pictures.source.collectAsState()
    GemScreen("pictures", contentTop = 65f) {
        if (account == null) {
            GemList {
                item {
                    GemRow(
                        title = "add an immich server",
                        detail = "your albums and timeline from immich show here",
                        detailLines = AllLines,
                    ) { open(Screen.Account(null, Account.IMMICH), null) }
                }
            }
            return@GemScreen
        }
        HoldTiming {
            GemPivot(Sections) { page ->
                // The account's source is built off the main thread; until then the section is loading.
                FolderSection(app, source, albums = page == 0, open)
            }
        }
    }
}

/** What a section has read: nothing yet, its folders, or why it could not. */
private sealed interface Folders {
    data object Loading : Folders
    class Shown(val folders: List<PictureFolder>) : Folders
    class Failed(val trouble: SourceTrouble) : Folders
}

/** What [read] holds if it was read from [source], the one now in use; otherwise none. */
internal fun <S : Any, T> readFrom(read: Pair<S, T>?, source: S?): T? = read?.takeIf { source != null && it.first === source }?.second

/** One section's grid of folders: the albums, or the months of the timeline; loading while there is no [source] yet. */
@Composable
private fun FolderSection(app: GemApp, source: ImmichSource?, albums: Boolean, open: (Screen, HeroOrigin?) -> Unit) {
    val palette = LocalPalette.current
    val overlay = LocalOverlay.current
    val revision = source?.revision?.collectAsState()?.value
    val access = source?.access?.collectAsState()?.value
    var attempt by remember { mutableIntStateOf(0) }
    // Each read is kept with the source it came from: a refresh keeps the folders on screen, but
    // folders read from another source (or before the source went) are never shown for this one.
    val read by produceState<Pair<ImmichSource, Folders>?>(null, source, revision, attempt) {
        if (source == null) {
            value = null
            return@produceState
        }
        value = source to try {
            Folders.Shown(if (albums) source.albums() else source.months())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerException) {
            Folders.Failed(e.trouble)
        }
    }
    val folders = readFrom(read, source) ?: Folders.Loading
    val retry: () -> Unit = {
        app.sources.retry()
        attempt++
    }
    // One grid through every state, so the folders that end a wait fade in where its line stood.
    val list = (folders as? Folders.Shown)?.folders.orEmpty()
    // Shown from what was kept, the line says so and how old it is; a tap asks again.
    val kept = access?.let { keptLineNow(it) }
    val line: (@Composable () -> Unit)? = when (val now = folders) {
        Folders.Loading -> null
        is Folders.Failed -> { { Status(troubleLine(now.trouble), Modifier.gemPress(highlight = palette.text, onClick = retry)) } }
        is Folders.Shown -> when {
            kept != null -> { { Status(kept, Modifier.gemPress(highlight = palette.text, onClick = retry)) } }
            list.isNotEmpty() -> null
            albums -> { { Status("no albums on the server yet") } }
            else -> { { Status("no pictures on the server yet") } }
        }
    }
    PictureGrid(list.size, line, loading = folders == Folders.Loading) { index ->
        val folder = list[index]
        val name = rememberPlace()
        // Started afresh for each folder and cover, as a row may be reused for another
        // folder and a refresh may bring a new cover.
        var cover by remember(source, folder.key, folder.cover) { mutableStateOf(folder.cover) }
        LaunchedEffect(source, folder.key, folder.cover) {
            if (cover == null) cover = try {
                source?.coverOf(folder)
            } catch (e: ServerException) {
                null
            }
        }
        PictureTile(
            cover,
            description = "${folder.name}, ${folder.count} ${if (folder.count == 1) "picture" else "pictures"}",
            count = folder.count,
            name = folder.name,
            namePlace = name,
            onLongClick = {
                overlay.show(folder.name, listOf(MenuAction("slideshow") { open(Screen.PictureViewer(folder, 0, slideshow = true), null) }))
            },
        ) { open(Screen.PictureFolder(folder), HeroOrigin(folder.key, name.rect)) }
    }
}
