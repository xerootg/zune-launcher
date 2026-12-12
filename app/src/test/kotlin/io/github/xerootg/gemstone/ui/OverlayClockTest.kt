package io.github.xerootg.gemstone.ui

import androidx.compose.runtime.MonotonicFrameClock
import io.github.xerootg.gemstone.motion.Accel
import io.github.xerootg.gemstone.motion.Settle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The overlay clock's phases and timing, the curves each kind leaves by, and the overlay state's one-at-a-time rule. */
class OverlayClockTest {
    /** Frames a sixtieth of a second apart, counted, with [seen] told the clock's state after each. */
    private class Frames(private val seen: () -> Unit = {}) : MonotonicFrameClock {
        var count = 0
        private var time = 0L

        override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R {
            count++
            time += 16_666_667L
            return onFrame(time).also { seen() }
        }
    }

    // An animation takes its first frame to start, so a run of n frames ends on the n + 1st.
    private fun assertFrames(expected: Int, frames: Frames) = assertTrue("${frames.count} frames", frames.count in expected..expected + 2)

    @Test
    fun eachKindOpensAndClosesInItsOwnFrames() {
        for ((kind, open, close) in listOf(Triple(OverlayKind.Menu, 15, 14), Triple(OverlayKind.Picker, 15, 12), Triple(OverlayKind.Sheet, 30, 19))) {
            val clock = OverlayClock(kind)
            val opening = Frames()
            runBlocking(opening) { clock.open() }
            assertFrames(open, opening)
            assertEquals(OverlayPhase.Open, clock.phase)
            assertEquals(1f, clock.shown(Settle.Standard), 0f)
            val closing = Frames()
            runBlocking(closing) { clock.close() }
            assertFrames(close, closing)
            assertEquals(OverlayPhase.Closing, clock.phase)
            assertEquals(0f, clock.shown(Settle.Standard), 0f)
        }
    }

    @Test
    fun closingHoldsTheArrivalAndRunsTheDepartureForward() {
        val clock = OverlayClock(OverlayKind.Menu)
        runBlocking(Frames()) { clock.open() }
        val departures = ArrayList<Float>()
        val arrivals = ArrayList<Float>()
        runBlocking(Frames { departures += clock.departure(); arrivals += clock.arrival() }) { clock.close() }
        assertTrue(arrivals.all { it == 1f })
        assertEquals(departures.sorted(), departures)
        assertEquals(1f, departures.last(), 0f)
    }

    @Test
    fun aCloseBegunMidOpeningLeavesFromWhereItGot() {
        // Half way in, the part stands where the opening curve had it, and the close starts there.
        assertEquals(Settle.Standard.transform(0.5f), shownAt(0.5f, 0f, Settle.Standard), 0f)
        val clock = OverlayClock(OverlayKind.Menu)
        var frame = 0
        // The opening is cut off after eight frames, as a close arriving then would cut it.
        runBlocking(Frames { if (++frame == 8) throw CancellationException() }) { runCatching { clock.open() } }
        val stood = clock.shown(Settle.Standard)
        assertTrue("$stood", stood in 0.1f..0.99f)
        var first = Float.NaN
        runBlocking(Frames { if (first.isNaN()) first = clock.shown(Settle.Standard) }) { clock.close() }
        assertTrue("jumped from $stood to $first", first <= stood && stood - first < 0.2f)
    }

    @Test
    fun theMenuLeavesAsItCameAndThePickerScrimHoldsOnBeforeItLifts() {
        // A menu's close is its opening in reverse: halfway out it stands as far as halfway in left it short.
        assertEquals(1f - Settle.Standard.transform(0.5f), shownAt(1f, 0.5f, Settle.Standard), 1e-6f)
        // The picker's dark lifts slowly at first: a quarter of the way out it has lost little.
        val scrim = shownAt(1f, 0.25f, Settle.Hard, Accel.Hard)
        assertTrue("$scrim", scrim > 0.9f)
    }

    @Test
    fun thePickerGridRisesInAfterAPauseAndOnUpAsItLeaves() {
        // Below its place, unseen, for the first three of its fifteen frames.
        assertEquals(PickerRise, pickerGridOffset(0f, 0f), 0f)
        assertEquals(PickerRise, pickerGridOffset(3f / 15f, 0f), 1e-4f)
        assertEquals(0f, pickerGridAlpha(3f / 15f, 0f), 1e-6f)
        // In place and whole once open.
        assertEquals(0f, pickerGridOffset(1f, 0f), 0f)
        assertEquals(1f, pickerGridAlpha(1f, 0f), 0f)
        // Leaving, it keeps rising, never coming back down, and is gone a full rise above its place.
        val offsets = (0..12).map { pickerGridOffset(1f, it / 12f) }
        assertEquals(offsets.sortedDescending(), offsets)
        assertEquals(-PickerRise, offsets.last(), 0f)
        assertEquals(0f, pickerGridAlpha(1f, 1f), 0f)
    }

    @Test
    fun closeRunsItsActionOnceAndOnlyWhenSomethingWasOpen() {
        val state = OverlayState()
        var ran = 0
        assertFalse(state.close { ran++ })
        assertEquals(0, ran)
        state.show("menu", listOf(MenuAction("entry") {}))
        assertTrue(state.close { ran++ })
        // A second tap landing before the close shows does nothing more.
        assertFalse(state.close { ran++ })
        assertEquals(1, ran)
    }

    @Test
    fun oneOverlayAtATime() {
        val state = OverlayState()
        val jump = LetterJump(setOf("A")) {}
        state.show("menu", listOf(MenuAction("entry") {}))
        state.pick(jump)
        assertEquals(null, state.actions)
        assertEquals(jump, state.picking)
        state.ask(Question("sure?", "yes") {})
        assertEquals(null, state.picking)
        state.show("menu", listOf(MenuAction("entry") {}))
        assertEquals(null, state.question)
        assertTrue(state.isOpen)
        state.close()
        assertFalse(state.isOpen)
    }

    @Test
    fun aMenuEntryOpeningAnotherMenuLeavesThatOneOpen() {
        val state = OverlayState()
        state.show("first", listOf(MenuAction("entry") {}))
        val before = state.opened
        state.close { state.show("second", listOf(MenuAction("other") {})) }
        assertEquals("second", state.title)
        assertTrue(state.opened > before)
        assertTrue(state.isOpen)
    }
}
