package io.github.xerootg.gemstone.music

import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MixSeed
import io.github.xerootg.gemstone.media.MixStart
import io.github.xerootg.gemstone.media.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When a mix entry or button is greyed, and what a mix that did not start says. */
class MixLinesTest {
    private fun track(source: String, artist: String, kind: MediaId.Kind = MediaId.Kind.Track) =
        MixSeed.Song(Track(MediaId(source, kind, "1"), "Sexy Boy", artist, null, "", null, null, null, 0, null, "late:1"))

    @Test
    fun switchedOffEveryEntryIsGreyedSayingWhereToSwitchItOn() {
        assertEquals(MixesOff, mixBlocked(track("phone", "Air"), mixer = null))
        assertEquals(MixesOff, mixBlocked(MixSeed.Artist("Air"), mixer = null))
        assertEquals("switch on youtube music in settings", MixesOff)
    }

    @Test
    fun switchedOnSongsAndNamedArtistsCanBeMixed() {
        assertNull(mixBlocked(track("phone", "Air"), mixer = "youtube"))
        assertNull(mixBlocked(MixSeed.Artist("Air"), mixer = "youtube"))
        // The catalogue's own song needs no name to be matched by.
        assertNull(mixBlocked(track("youtube", "unknown"), mixer = "youtube"))
    }

    @Test
    fun untaggedAndSpokenWordAreGreyedWithoutAsking() {
        assertEquals("its artist is not tagged, so nothing can be matched to mix from", mixBlocked(track("phone", "[Unknown Artist]"), mixer = "youtube"))
        assertEquals("this artist is not tagged, so nothing can be matched to mix from", mixBlocked(MixSeed.Artist("Various Artists"), mixer = "youtube"))
        assertEquals("only songs start a mix", mixBlocked(track("feeds", "Someone", MediaId.Kind.Episode), mixer = "youtube"))
    }

    @Test
    fun aMixThatDidNotStartSaysWhyInOneLine() {
        val song = track("phone", "Air")
        val artist = MixSeed.Artist("Air")
        assertEquals("YouTube Music: no sure match for this song", mixLine(MixStart.NoMatch("YouTube Music"), song))
        assertEquals("YouTube Music: no mix of this artist", mixLine(MixStart.Empty("YouTube Music"), artist))
        assertEquals("YouTube Music: unreachable", mixLine(MixStart.Refused("YouTube Music", MarketTrouble.Unreachable), song))
        assertEquals("YouTube Music: this provider needs an update", mixLine(MixStart.Refused("YouTube Music", MarketTrouble.NeedsUpdate), song))
        assertEquals("YouTube Music: no mix of this artist", mixLine(MixStart.Refused("YouTube Music", MarketTrouble.NotOffered), artist))
    }
}
