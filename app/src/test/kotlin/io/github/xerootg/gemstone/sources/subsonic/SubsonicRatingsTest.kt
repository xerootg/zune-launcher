package io.github.xerootg.gemstone.sources.subsonic

import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Unratable
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class SubsonicRatingsTest {
    private lateinit var server: MockWebServer
    private val fake = PlaylistServer()
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val auth = SubsonicAuth.Token("owner", "abcdef", SubsonicAuth.tokenFor("hunter2", "abcdef"))
    private val warnings = ArrayList<String>()

    @Before
    fun start() {
        server = MockWebServer().apply {
            dispatcher = fake
            start()
        }
    }

    @After
    fun stop() = server.shutdown()

    private fun source(signIn: SubsonicAuth = auth) = SubsonicSource("subsonic-1", SubsonicClient(http, server.url("/"), signIn), warnings::add)

    private fun song(key: String) = MediaId("subsonic-1", MediaId.Kind.Track, key)

    private fun SubsonicSource.shown(key: String) = ratings.value[song(key)]

    @get:org.junit.Rule
    val folder = org.junit.rules.TemporaryFolder()

    @Test
    fun aRatingOfflineIsNeverTakenAsSavedOnTheStrengthOfListsSavedEarlier() = runBlocking {
        val network = io.github.xerootg.gemstone.net.FakeNetwork()
        val kept = io.github.xerootg.gemstone.net.SavedAnswers(io.github.xerootg.gemstone.data.HashedFiles(folder.newFolder("answers"), io.github.xerootg.gemstone.net.SavedAnswers.LIMIT_BYTES))
        val source = SubsonicSource("subsonic-1", SubsonicClient(io.github.xerootg.gemstone.net.gatedClient(network), server.url("/"), auth, kept), warnings::add)
        assertNull(source.rate(song("s-1"), Rating.Liked))
        // The lists are read for showing, and kept.
        source.loadRatings(again = true)
        kotlinx.coroutines.withTimeout(5_000) { while (source.shown("s-1") != Rating.Liked) kotlinx.coroutines.delay(10) }
        // Offline, a song the kept lists do not hold (liked elsewhere since, say) is set neutral:
        // that is not taken as already done, and the rating waits.
        network.reach.value = io.github.xerootg.gemstone.net.Reach.None
        assertEquals(SourceTrouble.Offline, source.rate(song("s-2"), Rating.Neutral))
    }

    @Test
    fun firstLikeMakesThePlaylistWithTheSongAndStarsIt() = runBlocking {
        val source = source()
        assertNull(source.rate(song("s-1"), Rating.Liked))
        val liked = fake.own("Liked").single()
        assertEquals(listOf("s-1"), liked.songs)
        assertTrue(fake.own("Disliked").isEmpty())
        assertTrue("s-1" in fake.starred)
        assertEquals(Rating.Liked, source.shown("s-1"))
        assertEquals(Rating.Neutral, source.shown("s-2"))
    }

    @Test
    fun anExistingOwnPlaylistIsUsedAndAnotherUsersIsLeftAlone() = runBlocking {
        val mine = fake.add("Liked", "owner", "s-9")
        val theirs = fake.add("Disliked", "someone", "s-5")
        // A name that only differs in case is not the same playlist.
        fake.add("liked", "owner")
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        source.rate(song("s-2"), Rating.Disliked)
        assertEquals(listOf("s-9", "s-1"), mine.songs)
        assertEquals(listOf("s-5"), theirs.songs)
        assertEquals(listOf("s-2"), fake.own("Disliked").single().songs)
        assertEquals(1, fake.own("Liked").size)
        assertEquals(1, fake.calls.count { it == "createPlaylist" })
    }

    @Test
    fun likingADislikedSongMovesItAndDislikingMovesItBack() = runBlocking {
        val source = source()
        source.rate(song("s-1"), Rating.Disliked)
        source.rate(song("s-1"), Rating.Liked)
        assertEquals(listOf("s-1"), fake.own("Liked").single().songs)
        assertEquals(emptyList<String>(), fake.own("Disliked").single().songs)
        assertEquals(Rating.Liked, source.shown("s-1"))
        source.rate(song("s-1"), Rating.Disliked)
        assertEquals(emptyList<String>(), fake.own("Liked").single().songs)
        assertEquals(listOf("s-1"), fake.own("Disliked").single().songs)
        assertEquals(Rating.Disliked, source.shown("s-1"))
        // Taking the like away clears the star.
        assertFalse("s-1" in fake.starred)
    }

    @Test
    fun neutralTakesTheSongOutOfBothEveryCopy() = runBlocking {
        // Another app added it twice and put it in both.
        val liked = fake.add("Liked", "owner", "s-1", "s-2", "s-1")
        val disliked = fake.add("Disliked", "owner", "s-1")
        fake.starred += "s-1"
        val source = source()
        assertNull(source.rate(song("s-1"), Rating.Neutral))
        assertEquals(listOf("s-2"), liked.songs)
        assertEquals(emptyList<String>(), disliked.songs)
        assertFalse("s-1" in fake.starred)
        assertEquals(Rating.Neutral, source.shown("s-1"))
        assertEquals(Rating.Liked, source.shown("s-2"))
    }

    @Test
    fun aSongIsNeverAddedTwice() = runBlocking {
        val liked = fake.add("Liked", "owner", "s-1")
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        source.rate(song("s-1"), Rating.Liked)
        assertEquals(listOf("s-1"), liked.songs)
        assertEquals(0, fake.calls.count { it == "updatePlaylist" })
    }

    @Test
    fun aPlaylistDeletedOnTheServerIsMadeAgain() = runBlocking {
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        fake.lists.clear()
        assertNull(source.rate(song("s-2"), Rating.Liked))
        assertEquals(listOf("s-2"), fake.own("Liked").single().songs)
        // What the server now holds is what shows.
        assertEquals(Rating.Neutral, source.shown("s-1"))
        assertEquals(Rating.Liked, source.shown("s-2"))
    }

    @Test
    fun aFailureSaysWhyAndLeavesTheShownRatingAsTheServerHadIt() = runBlocking {
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        fake.down = true
        assertEquals(SourceTrouble.Failed, source.rate(song("s-1"), Rating.Disliked))
        assertEquals(Rating.Liked, source.shown("s-1"))
        fake.down = false
        assertEquals(listOf("s-1"), fake.own("Liked").single().songs)
        assertTrue(fake.own("Disliked").isEmpty())
    }

    @Test
    fun anUnreachableServerIsNotSaved() = runBlocking {
        val source = source()
        server.shutdown()
        assertEquals(SourceTrouble.Unreachable, source.rate(song("s-1"), Rating.Liked))
        assertEquals(Rating.Neutral, source.shown("s-1"))
    }

    @Test
    fun ratingsAreReadFromThePlaylistsOnLoad() = runBlocking {
        fake.add("Liked", "owner", "s-1")
        fake.add("Disliked", "owner", "s-2")
        fake.add("Liked", "someone", "s-3")
        val ratings = SubsonicRatings("subsonic-1", SubsonicClient(http, server.url("/"), auth), warnings::add)
        ratings.load()
        assertTrue(ratings.loaded)
        assertEquals(Rating.Liked, ratings.ratings.value[song("s-1")])
        assertEquals(Rating.Disliked, ratings.ratings.value[song("s-2")])
        assertEquals(Rating.Neutral, ratings.ratings.value[song("s-3")])
        // Another source's track with the same key is not this one's.
        assertEquals(Rating.Neutral, ratings.ratings.value[MediaId("local", MediaId.Kind.Track, "s-1")])
    }

    @Test
    fun aPlaylistGoneBetweenListingAndReadingHoldsNoRatings() = runBlocking {
        val gone = fake.add("Liked", "owner", "s-1")
        fake.add("Disliked", "owner", "s-2")
        fake.vanished = setOf(gone.id)
        val ratings = SubsonicRatings("subsonic-1", SubsonicClient(http, server.url("/"), auth), warnings::add)
        ratings.load()
        assertTrue(ratings.loaded)
        assertEquals(Rating.Neutral, ratings.ratings.value[song("s-1")])
        assertEquals(Rating.Disliked, ratings.ratings.value[song("s-2")])
    }

    @Test
    fun aKeyIsAskedWhoItSignsInAs() = runBlocking {
        fake.keyUser = "owner"
        val mine = fake.add("Liked", "owner")
        val source = source(SubsonicAuth.ApiKey("key"))
        source.rate(song("s-1"), Rating.Liked)
        source.rate(song("s-2"), Rating.Liked)
        assertEquals(listOf("s-1", "s-2"), mine.songs)
        assertEquals(1, fake.calls.count { it == "tokenInfo" })
    }

    @Test
    fun aSignedOutSourceCannotRate() = runBlocking {
        val source = SubsonicSource("subsonic-1", SubsonicClient(http, server.url("/"), null), warnings::add)
        assertEquals(Unratable.SignedOut, source.unratable(song("s-1")))
        assertEquals(SourceTrouble.SignedOut, source.rate(song("s-1"), Rating.Liked))
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun aFailureAfterTakingALikeAwayLeavesNoStar() = runBlocking {
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        // Out of "Liked" it goes, then making "Disliked" fails.
        fake.refuse = { it == "createPlaylist" }
        assertEquals(SourceTrouble.Failed, source.rate(song("s-1"), Rating.Disliked))
        assertEquals(emptyList<String>(), fake.own("Liked").single().songs)
        assertFalse("s-1" in fake.starred)
        assertEquals(Rating.Neutral, source.shown("s-1"))
    }

    @Test
    fun playlistsWithoutAnOwnerAreTakenAsOurs() = runBlocking {
        val liked = fake.add("Liked", null, "s-1")
        val ratings = SubsonicRatings("subsonic-1", SubsonicClient(http, server.url("/"), auth), warnings::add)
        ratings.load()
        assertEquals(Rating.Liked, ratings.ratings.value[song("s-1")])
        // A later start finds it again instead of making another.
        val source = source()
        source.rate(song("s-2"), Rating.Liked)
        assertEquals(listOf("s-1", "s-2"), liked.songs)
        assertEquals(0, fake.calls.count { it == "createPlaylist" })
    }

    @Test
    fun anOwnedPlaylistWinsOverOneWithoutAnOwner() = runBlocking {
        val unowned = fake.add("Liked", null, "s-9")
        val mine = fake.add("Liked", "owner")
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        assertEquals(listOf("s-1"), mine.songs)
        assertEquals(listOf("s-9"), unowned.songs)
    }

    @Test
    fun oneWithoutAnOwnerIsNotTakenWhereAnotherOfThatNameNamesOne() = runBlocking {
        fake.add("Liked", "someone")
        val unowned = fake.add("Liked", null)
        val source = source()
        assertNull(source.rate(song("s-1"), Rating.Liked))
        assertEquals(emptyList<String>(), unowned.songs)
        assertEquals(1, fake.calls.count { it == "createPlaylist" })
    }

    @Test
    fun aDeletedPlaylistAnsweredWithoutAnErrorIsMadeAgain() = runBlocking {
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        fake.lists.clear()
        fake.quietMissing = true
        assertNull(source.rate(song("s-2"), Rating.Liked))
        assertEquals(listOf("s-2"), fake.own("Liked").single().songs)
        assertEquals(Rating.Liked, source.shown("s-2"))
    }

    @Test
    fun aDeletedPlaylistAnsweredWithAPlainNotFoundIsMadeAgain() = runBlocking {
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        fake.lists.clear()
        fake.plainMissing = true
        assertNull(source.rate(song("s-2"), Rating.Liked))
        assertEquals(listOf("s-2"), fake.own("Liked").single().songs)
        assertEquals(Rating.Liked, source.shown("s-2"))
    }

    @Test
    fun aServerErrorReadingAPlaylistFailsWithoutLookingAgain() = runBlocking {
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        fake.refuse = { it == "getPlaylist" }
        val before = fake.calls.size
        assertEquals(SourceTrouble.Failed, source.rate(song("s-2"), Rating.Liked))
        // One read refused and given up on: the list of playlists is not asked for again by name.
        assertEquals(1, fake.calls.drop(before).count { it == "getPlaylist" })
        assertTrue("getPlaylists" !in fake.calls.drop(before))
        assertEquals(listOf("s-1"), fake.own("Liked").single().songs)
    }

    @Test
    fun aPlaylistRenamedElsewhereIsLeftAndLikedMadeAgain() = runBlocking {
        val source = source()
        source.rate(song("s-1"), Rating.Liked)
        val renamed = fake.own("Liked").single().apply { name = "Faves" }
        assertNull(source.rate(song("s-2"), Rating.Liked))
        assertEquals(listOf("s-1"), renamed.songs)
        assertEquals(listOf("s-2"), fake.own("Liked").single().songs)
    }

    @Test
    fun aFailedRatingMakesTheNextFailFastUntilTriedAgain() = runBlocking {
        val source = source()
        fake.down = true
        assertEquals(SourceTrouble.Failed, source.rate(song("s-1"), Rating.Liked))
        val asked = fake.calls.size
        assertEquals(SourceTrouble.Failed, source.rate(song("s-1"), Rating.Liked))
        assertEquals(asked, fake.calls.size)
        fake.down = false
        source.retry()
        assertNull(source.rate(song("s-1"), Rating.Liked))
    }

    @Test
    fun aFailedRatingsReadLeavesTheListsAlone() = runBlocking {
        fake.refuse = { it == "getPlaylists" }
        val source = source()
        assertEquals(SourceTrouble.Failed, source.rate(song("s-1"), Rating.Liked))
        assertNull(source.access.value.trouble)
        val artists = source.artists()
        assertTrue("getArtists" in fake.calls)
        assertEquals(listOf("Air", "Björk"), artists.map { it.name })
        assertNull(source.access.value.trouble)
    }

    @Test
    fun aLikeSavedByAServerThatAnswersWithoutEntriesShowsLiked() = runBlocking {
        fake.bareCreate = true
        val source = source()
        assertNull(source.rate(song("s-1"), Rating.Liked))
        assertEquals(Rating.Liked, source.shown("s-1"))
    }

    @Test
    fun theListOfPlaylistsIsAskedForOncePerRating() = runBlocking {
        val source = source()
        assertNull(source.rate(song("s-1"), Rating.Neutral))
        assertEquals(1, fake.calls.count { it == "getPlaylists" })
    }
}
