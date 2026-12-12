package io.github.xerootg.gemstone.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.filter

/** A row of an alphabetical list: the letter marker in front of a group, or one item. */
sealed interface LetterRow<out T> {
    /** Text, because lazy list keys have to survive being saved with the screen's state. */
    val key: String

    data class Header(val letter: String) : LetterRow<Nothing> {
        override val key get() = "letter:$letter"
    }

    data class Item<T>(val item: T, override val key: String) : LetterRow<T>
}

/**
 * An alphabetical list cut into letter groups, with the items in the order they are shown.
 * [complete] is false while a list read a page at a time has more to come, so letters not
 * seen yet may still be on their way.
 */
class Lettered<T>(val rows: List<LetterRow<T>>, val complete: Boolean = true) {
    val ordered: List<T> = rows.filterIsInstance<LetterRow.Item<T>>().map { it.item }
    val letters: Set<String> = rows.filterIsInstance<LetterRow.Header>().map { it.letter }.toSet()

    fun rowOf(letter: String): Int = rows.indexOfFirst { it is LetterRow.Header && it.letter == letter }
}

/**
 * Groups an alphabetical list under letter markers. Every letter appears once, in index order,
 * even where the sort scattered a letter's names (symbols sort on both sides of the letters);
 * within a group the given order is kept. Keys must be unique, as lazy lists require.
 */
fun <T> lettered(items: List<T>, name: (T) -> String, complete: Boolean = true, key: (T) -> String): Lettered<T> {
    val groups = items.groupBy { groupLetter(name(it)) }
    val order = groups.keys.sortedBy { IndexLetters.indexOf(it) }
    return Lettered(
        order.flatMap { letter ->
            listOf(LetterRow.Header(letter)) + groups.getValue(letter).map { LetterRow.Item(it, key(it)) }
        },
        complete,
    )
}

/**
 * An alphabetical list with letter markers between the groups and the index down the right
 * edge. A tap on a marker opens the letter picker, and a letter picked there or touched on the
 * index takes the list to its group. A list read a page at a time passes [onNearEnd], which is
 * called whenever the last rows come into view, to read the next page, and [onSeek], which is
 * asked to read on to a letter the list has not reached; see [rememberLetterJump]. [marker] is
 * the markers' shape, as tall as the list's rows; [topGap] is blank units above the first row.
 * After the last row the list runs on [RunOut] units, so it can scroll up clear of the edge.
 */
@Composable
fun <T> LetteredList(
    list: Lettered<T>,
    modifier: Modifier = Modifier,
    marker: MarkerShape = MarkerShape.Row,
    topGap: Float = 0f,
    onNearEnd: (() -> Unit)? = null,
    onSeek: (suspend (String) -> Seek)? = null,
    row: @Composable (item: T) -> Unit,
) {
    val state = rememberLazyListState()
    if (onNearEnd != null) NearEnd(state::lastVisibleIndex, list.rows.size, onNearEnd)
    val jump = rememberLetterJump(list, onSeek, state::requestScrollToItem)
    Box(modifier.fillMaxSize()) {
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize().padding(end = scrubberWidth()),
            contentPadding = PaddingValues(
                top = gemUnits(topGap),
                bottom = listFoot() + gemUnits(RunOut),
            ),
        ) {
            items(list.rows, key = { it.key }) { entry ->
                when (entry) {
                    is LetterRow.Header -> JumpMarker(entry.letter, marker, jump)
                    is LetterRow.Item -> row(entry.item)
                }
            }
        }
        LetterIndex(jump, Modifier.align(Alignment.CenterEnd).padding(bottom = listFoot()))
    }
}

/** The index down a list's edge for [jump]; nothing while the list offers no letters. */
@Composable
fun LetterIndex(jump: LetterJump, modifier: Modifier) {
    if (jump.present.isEmpty()) return
    AlphabetScrubber(jump.present, modifier, onLetter = jump.go)
}

/** What a seek for a letter the list has not reached yet came to. */
enum class Seek {
    /** Something filed under the letter is in. */
    Found,

    /** The list was read to its end and nothing is filed under the letter. */
    Absent,

    /** The seek stopped short of settling it; the letter may still be further on. */
    NotYet,
}

/**
 * Asks [seek] for [letter] again for as long as it stops short, so one touch reads on until the
 * letter turns up or the list ends, each read still bounded and cancellable between seeks.
 */
internal suspend fun seekUntilSettled(letter: String, seek: suspend (String) -> Seek): Seek {
    while (true) {
        val result = seek(letter)
        if (result != Seek.NotYet) return result
    }
}

/** Where a touch lands: on [letter], or nowhere when the list has nothing at all. */
@JvmInline
internal value class Landing(val letter: String?)

/**
 * Where a touch at [letter] lands in [list] as read so far, or null while that is still to be
 * waited for. It lands on its own letter once that is in. Until then it waits while the seek is
 * reading ([found] null) or has found the letter and the list has yet to show it; only once
 * nothing more can come for it (the list is complete, or the seek read to the end without
 * finding it) does it land on the nearest letter that has something.
 */
internal fun landing(letter: String, list: Lettered<*>, found: Seek?): Landing? = when {
    letter in list.letters -> Landing(letter)
    list.complete || found == Seek.Absent -> Landing(nearestLetter(letter, list.letters))
    else -> null
}

private fun LazyListState.lastVisibleIndex() = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0

/** How many rows from the end a paged list asks for more. */
private const val NearEndRows = 30

/**
 * Calls [onNearEnd] whenever the last visible row, read by [lastVisible], comes within a few
 * rows of the end of [count], and again each time more rows arrive while it still is.
 */
@Composable
fun NearEnd(lastVisible: () -> Int, count: Int, onNearEnd: () -> Unit) {
    val current by rememberUpdatedState(onNearEnd)
    LaunchedEffect(count) {
        snapshotFlow { lastVisible() >= count - NearEndRows }.filter { it }.collect { current() }
    }
}
