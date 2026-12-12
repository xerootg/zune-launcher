package io.github.xerootg.gemstone.music

import io.github.xerootg.gemstone.media.Playable
import io.github.xerootg.gemstone.media.RepeatMode
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Unratable
import io.github.xerootg.gemstone.net.reachWords
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sign

// The small decisions behind the music screens, kept free of Android so they can be tested.

/** Minutes and seconds, with hours only when there are any: 3:07, 1:02:45. */
fun formatTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val h = seconds / 3600
    val m = seconds / 60 % 60
    val s = seconds % 60
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(Locale.ROOT, "%d:%02d", m, s)
}

/** Time left in the track, as a negative: -2:41. */
fun formatRemaining(positionMs: Long, durationMs: Long): String =
    "-" + formatTime((durationMs - positionMs).coerceAtLeast(0))

/** How far through the track the progress line is filled, 0..1. */
fun progressOf(positionMs: Long, durationMs: Long): Float =
    if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

/** Where a drag along the progress line asks to seek to. */
fun seekTarget(fraction: Float, durationMs: Long): Long = (fraction.coerceIn(0f, 1f) * durationMs.coerceAtLeast(0)).toLong()

/** What is playing, in one short line: artist and title. */
fun nowPlayingLine(item: Playable): String =
    listOf(item.subtitle, item.title).filter { it.isNotBlank() }.joinToString(" – ")

/** The line over the song list: which track of how many. */
fun positionLine(index: Int, size: Int): String = if (size == 0 || index < 0) "" else "${index + 1} of $size"

/** What a press on the repeat button changes to: off, then all, then one, then off again. */
fun nextRepeat(mode: RepeatMode): RepeatMode = when (mode) {
    RepeatMode.Off -> RepeatMode.All
    RepeatMode.All -> RepeatMode.One
    RepeatMode.One -> RepeatMode.Off
}

// The rating lines stand in the narrow room above the heart, so each is kept short enough
// for one line there.

/** The one short line a rating that was not saved leaves on screen. */
fun notSavedLine(trouble: SourceTrouble): String = "not saved: " + when (trouble) {
    SourceTrouble.SignedOut -> "signed out"
    SourceTrouble.WrongSignIn -> "sign-in turned down"
    SourceTrouble.Offline, SourceTrouble.Unreachable -> reachWords(trouble)
    SourceTrouble.Untrusted -> "certificate not trusted"
    SourceTrouble.Failed -> "server error"
}

/** The one short line a rating kept on the phone to be sent later leaves on screen. */
fun waitingLine(trouble: SourceTrouble): String = reachWords(trouble) + ": sent once back"

/**
 * Why a song's rating stays greyed, and what would let it be rated where anything can. The
 * library keeps on the phone what a source does not, so [Unratable.KeepsNone] only shows where
 * a song is asked of its source alone.
 */
fun unratableLine(why: Unratable): String = when (why) {
    Unratable.NotASong -> "only songs take a rating"
    Unratable.KeepsNone -> "its source keeps no ratings"
    Unratable.SignedOut -> "signed out: sign in again in settings"
}

/** [text] with the name of its source after it, when there is one to show. */
fun withLabel(text: String, label: String?): String = if (label == null) text else "$text · $label"

/** "1 song", "12 songs". */
fun countOf(count: Int, one: String, many: String): String = "$count ${if (count == 1) one else many}"

/**
 * Which way the art strip travels when the song changes from queue place [from] to [to] in a
 * queue of [size]: 1 toward next, -1 toward previous. Stepping off either end onto the other
 * (repeat all, or a swipe past the end) counts as one step, not a run across the whole queue.
 */
fun stripDirection(from: Int, to: Int, size: Int): Int = when {
    size > 2 && from == size - 1 && to == 0 -> 1
    size > 2 && from == 0 && to == size - 1 -> -1
    else -> (to - from).sign
}

/**
 * The item the art strip shows at queue place [k]. Past either end it shows the other end only
 * when the whole queue repeats, because that is where a swipe would lead.
 */
fun <T> stripItem(queue: List<T>, k: Int, repeat: RepeatMode): T? = when {
    k in queue.indices -> queue[k]
    repeat == RepeatMode.All && queue.size > 1 -> queue[(k % queue.size + queue.size) % queue.size]
    else -> null
}

/**
 * The queue item that swiping the art toward [direction] (1 next, -1 previous) leads to, or
 * null when it leads nowhere. Past either end it wraps round only when the whole queue repeats.
 */
fun skipTarget(direction: Int, index: Int, size: Int, repeat: RepeatMode): Int? {
    if (direction == 0 || index !in 0 until size) return null
    val target = index + direction.sign
    val wrapped = when {
        target in 0 until size -> target
        repeat == RepeatMode.All -> (target + size) % size
        else -> return null
    }
    return wrapped.takeIf { it != index }
}

/**
 * How now playing shares out the height a tall screen has beyond its canvas. [top] opens above
 * the artist's name and moves the text, cover and title down together; [bottom] opens between
 * the up-next lines and the controls, which so end up at the foot of the screen. Two fifths
 * above and three below leaves the block a little above the middle of the room, where the eye
 * expects the middle to be, without a gap under the back button that reads as a hole.
 */
data class SpareShare(val top: Float, val bottom: Float)

fun shareSpareHeight(spare: Float): SpareShare {
    val room = spare.coerceAtLeast(0f)
    val top = room * 2f / 5f
    return SpareShare(top, room - top)
}

/**
 * The middles of now playing's three columns, in units: shuffle, repeat and rating stand on them,
 * and so do previous, play and next on the always-shown row above, as a toolbar's buttons do.
 */
val ControlColumns = listOf(36f, 136f, 236f)

/** Where the always-shown row's first 100-unit cell starts, hanging off the left edge. */
const val TransportRowLeft = -14f

/**
 * Where the top of now playing hangs its lines, in units below the top of the block (the
 * artist's place, 88 down on the canvas): [artistBaselines] for each line the artist's name
 * takes, top first, and [albumBaseline] for the album's line.
 */
data class TopLines(val artistBaselines: List<Float>, val albumBaseline: Float)

// The album's line stays put, clear of the cover 72 units below the block's top; the artist's
// lines stand straight above it, one tight step apart, so a name that takes two lines grows up
// toward the back button rather than down onto the cover.
private const val AlbumBaseline = 62f
private const val ArtistToAlbum = 24f

/** The step between two lines of the artist's name, in units. */
const val ArtistLinePitch = 22.5f

/** The baselines for an artist's name of [artistLines] lines (one or more); see [TopLines]. */
fun topLines(artistLines: Int): TopLines {
    val last = AlbumBaseline - ArtistToAlbum
    val count = artistLines.coerceAtLeast(1)
    return TopLines(List(count) { i -> last - ArtistLinePitch * (count - 1 - i) }, AlbumBaseline)
}

/** Where now playing's block from the artist down starts, in units from the canvas top, before the spare height moves it. */
const val ArtistTop = 88f

// How far above its baseline the artist's tallest marks reach, accented capitals included: nine
// tenths of its 40-unit type.
private const val ArtistReach = 36f

// The least gap kept between the artist's marks and noise control's lit halo, in units.
private const val ToggleClearance = 2f

/**
 * Whether the first line of an artist's name of [artistLines] lines, with the block moved down
 * [blockShift], reaches up into noise control, whose lit halo ends [toggleBottom] units down. A
 * one-line name never does; a two-line name grows upward and does unless a taller screen has moved
 * the block far enough down. While it does, the first line wraps short of the control's column.
 */
fun artistMeetsToggle(artistLines: Int, blockShift: Float, toggleBottom: Float): Boolean =
    ArtistTop + blockShift + topLines(artistLines).artistBaselines.first() - ArtistReach < toggleBottom + ToggleClearance

/** Units the always-shown row of previous, play and next adds above shuffle and repeat. */
const val TransportRowHeight = 80f

/**
 * Units now playing's canvas is tall, from the back button down to shuffle and repeat. The row
 * makes the canvas taller rather than squeezing the parts above it, so a screen without the
 * room shrinks the whole canvas to fit instead of letting anything overlap.
 */
fun nowPlayingHeight(transportShown: Boolean): Float = 488f + if (transportShown) TransportRowHeight else 0f

/** Where shuffle and repeat stand on the canvas when nothing moves them. */
private const val ControlsTop = 424f

/**
 * Where now playing's movable parts stand, in units from the canvas top: [blockShift] is how far
 * the block from the artist to the up-next lines moves down, [transportTop] is the top of the
 * always-shown row (null in the on-touch mode) and [controlsTop] the top of shuffle and repeat.
 */
data class NowPlayingPlaces(val blockShift: Float, val transportTop: Float?, val controlsTop: Float)

/**
 * Lays out now playing for a canvas with [spare] units of height left over. The always-shown
 * row stands straight above shuffle and repeat, so the controls stay one group at the foot of
 * the screen, where a thumb reaches them, and the gap a tall screen opens falls between the
 * up-next lines and that group as it always has.
 */
fun nowPlayingPlaces(spare: Float, transportShown: Boolean): NowPlayingPlaces {
    val share = shareSpareHeight(spare)
    val row = if (transportShown) TransportRowHeight else 0f
    val foot = ControlsTop + share.top + share.bottom
    return NowPlayingPlaces(
        blockShift = share.top,
        transportTop = if (transportShown) foot else null,
        controlsTop = foot + row,
    )
}

/** Whether previous and next on the always-shown row lead anywhere, and so are lit. */
data class Skips(val previous: Boolean, val next: Boolean)

/**
 * Previous goes back a song when there is one before this, and otherwise to the start of this
 * one, so it leads nowhere only at the very start of the first song. Next leads somewhere when
 * a song is up next, which already counts shuffle and repeat. In [spoken] word they jump back
 * and on within the item, so next always leads somewhere and previous does once it has begun.
 */
fun skipsAvailable(hasPrevious: Boolean, positionMs: Long, upNextCount: Int, spoken: Boolean = false) =
    Skips(previous = positionMs > 0 || (hasPrevious && !spoken), next = spoken || upNextCount > 0)

/**
 * The listening speeds spoken word steps through, a tap at a time: normal, then faster in
 * quarter steps up to double, then a little slower than normal for hard listening, then back.
 */
val SpokenSpeeds = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 0.75f)

/** The speed after [speed] in [SpokenSpeeds]; one that is not among them goes back to normal. */
fun nextSpeed(speed: Float): Float {
    val at = SpokenSpeeds.indexOfFirst { abs(it - speed) < 0.01f }
    return if (at < 0) 1f else SpokenSpeeds[(at + 1) % SpokenSpeeds.size]
}

/** A speed as the button shows it: "1×", "1.25×", "0.75×". */
fun speedLabel(speed: Float): String =
    String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.') + "×"

/** How long the transport over now playing stays up after the last touch on it. */
const val TransportHideMs = 3_000L

/**
 * Whether the transport goes away by itself once [TransportHideMs] pass without a touch. Never
 * while a finger is on the screen, so a held button does not vanish from under it; playing or
 * paused makes no difference, since it only stands in the way of the page under it.
 */
fun transportHidesItself(open: Boolean, held: Boolean): Boolean = open && !held
