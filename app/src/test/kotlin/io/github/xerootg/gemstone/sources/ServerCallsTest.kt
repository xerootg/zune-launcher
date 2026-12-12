package io.github.xerootg.gemstone.sources

import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.data.HashedFiles
import io.github.xerootg.gemstone.net.SavedAnswers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ServerCallsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun aRefreshBegunBeforeAChangeKeepsNothingItBrings() = runTest {
        val owedOn = StandardTestDispatcher(testScheduler)
        val kept = SavedAnswers(HashedFiles(folder.newFolder("answers"), SavedAnswers.LIMIT_BYTES), owedOn) { now }
        val keeping = ServerCalls(true, SourceAccess(audio = true, video = false), { now }, keeps = true, owedOn = owedOn)
        assertEquals("before", keeping.call("progress") { kept.through("progress", { "before" }) { it } })
        now += ServerCalls.RECENT_MS
        // Shown from what was saved at once; the refresh owed for it is still on its way when the
        // server is told of a change.
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        assertEquals("before", keeping.call("progress") {
            kept.through("progress", { started.complete(Unit); release.await(); "stale" }) { it }
        })
        runCurrent()
        assertTrue(started.isCompleted)
        now += 1
        keeping.changed()
        val revision = keeping.revision.value
        release.complete(Unit)
        advanceUntilIdle()
        // Nothing it brought is saved, kept in memory, or told to the screens.
        assertEquals("before", kept.read("progress")!!.text)
        assertEquals(revision, keeping.revision.value)
        // Asked again, the server's answer is fetched, not the stale one nor the one from before.
        assertEquals("after", keeping.call("progress") { kept.through("progress", { "after" }) { it } })
    }

    @Test
    fun aRefusedSignInIsNamedAsSuchNotAsAServerOutOfReachShowingWhatWasKept() = runBlocking {
        val keeping = ServerCalls(true, SourceAccess(audio = true, video = false), { now }, keeps = true)
        assertEquals("albums", keeping.call("albums") { failFast(); asked++; "albums" })
        // A list stood in for from what was kept, the server out of reach.
        keeping.call("artists") {
            currentCoroutineContext()[KeptWatch]!!.served(now - 60_000, SourceTrouble.Unreachable)
            "saved artists"
        }
        assertEquals(now - 60_000, keeping.access.value.keptAt)
        now += ServerCalls.FAIL_FAST_MS
        val refused = ServerException(SourceTrouble.WrongSignIn, aboutServer = true, "401")
        try {
            keeping.call("playlists") { throw refused }
            fail("it was answered")
        } catch (e: ServerException) {
            assertEquals(refused, e)
        }
        // The access says the sign-in was refused, not that a saved list is shown.
        assertEquals(SourceTrouble.WrongSignIn, keeping.access.value.trouble)
        assertNull(keeping.access.value.keptAt)
        // And a list kept in memory from before is not given without asking.
        try {
            keeping.call("albums") { failFast(); asked++; "albums" }
            fail("a list from before was given")
        } catch (e: ServerException) {
            assertEquals(SourceTrouble.WrongSignIn, e.trouble)
        }
        assertEquals(1, asked)
    }

    @Test
    fun aCallBegunBeforeAChangeThatFailsAfterANewerOneAnsweredChangesNothing() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = async(kotlinx.coroutines.Dispatchers.Default) {
            try {
                calls.call("artists") {
                    started.complete(Unit)
                    release.await()
                    throw ServerException(SourceTrouble.WrongSignIn, aboutServer = true, "401")
                }
            } catch (e: ServerException) {
                null
            }
        }
        started.await()
        calls.changed()
        assertEquals("answer to artists", ask("artists"))
        release.complete(Unit)
        old.await()
        // The old call's failure does not put the source in trouble nor drop the newer answer.
        assertNull(calls.access.value.trouble)
        assertEquals("answer to artists", ask("artists"))
        assertEquals(1, asked)
    }

    @Test
    fun aListJustSettledIsAskedAgainAfterARefusedSignInAndARetry() = runTest {
        val owedOn = StandardTestDispatcher(testScheduler)
        val kept = SavedAnswers(HashedFiles(folder.newFolder("settled"), SavedAnswers.LIMIT_BYTES), owedOn) { now }
        val keeping = ServerCalls(true, SourceAccess(audio = true, video = false), { now }, keeps = true, owedOn = owedOn)
        var fetched = 0
        suspend fun albums() = keeping.call("albums") { kept.through("albums", { fetched++; "albums" }) { it } }
        albums()
        now += ServerCalls.RECENT_MS
        // Shown from what was saved, then settled by its refresh.
        albums()
        advanceUntilIdle()
        assertEquals(2, fetched)
        now += 1
        try {
            keeping.call("artists") { throw ServerException(SourceTrouble.WrongSignIn, aboutServer = true, "401") }
        } catch (e: ServerException) {
        }
        keeping.retry()
        // Asked again after the retry, the list goes back to the server rather than counting as settled.
        albums()
        advanceUntilIdle()
        assertEquals(3, fetched)
    }

    @Test
    fun aRefreshBegunBeforeAChangeThatFailsAfterwardsUndoesNothingNewer() = runTest {
        val owedOn = StandardTestDispatcher(testScheduler)
        val kept = SavedAnswers(HashedFiles(folder.newFolder("stale"), SavedAnswers.LIMIT_BYTES), owedOn) { now }
        val keeping = ServerCalls(true, SourceAccess(audio = true, video = false), { now }, keeps = true, owedOn = owedOn)
        keeping.call("progress") { kept.through("progress", { "before" }) { it } }
        now += ServerCalls.RECENT_MS
        val release = CompletableDeferred<Unit>()
        keeping.call("progress") {
            kept.through("progress", { release.await(); throw ServerException(SourceTrouble.WrongSignIn, aboutServer = true, "401") }) { it }
        }
        runCurrent()
        now += 1
        keeping.changed()
        // A newer read after the change answers.
        assertEquals("after", keeping.call("progress") { kept.through("progress", { "after" }) { it } })
        release.complete(Unit)
        advanceUntilIdle()
        // The old refresh failing later neither puts the source in trouble nor drops the newer answer.
        assertNull(keeping.access.value.trouble)
        var askedAgain = false
        assertEquals("after", keeping.call("progress") { askedAgain = true; "again" })
        assertTrue(!askedAgain)
    }

    private var now = 1_000_000L
    private val calls = ServerCalls(true, SourceAccess(audio = true, video = false), { now })
    private var asked = 0

    private val down = ServerException(SourceTrouble.Unreachable, aboutServer = true, "no answer")

    private suspend fun ask(key: String, side: Boolean = false, fails: Boolean = false, market: Boolean = false): String? = try {
        calls.call(key, side, market) {
            asked++
            if (fails) throw down
            "answer to $key"
        }
    } catch (e: ServerException) {
        null
    }

    @Test
    fun aSideAnswerToTheCallThatFailedEndsTheTrouble() = runBlocking {
        ask("getArtists", fails = true)
        assertEquals(SourceTrouble.Unreachable, calls.access.value.trouble)
        val revision = calls.revision.value
        now += ServerCalls.FAIL_FAST_MS
        assertEquals("answer to getArtists", ask("getArtists", side = true))
        assertNull(calls.access.value.trouble)
        assertEquals(revision + 1, calls.revision.value)
    }

    @Test
    fun aSideAnswerToAnotherCallLeavesTheTroubleStanding() = runBlocking {
        ask("getArtists", fails = true)
        now += ServerCalls.FAIL_FAST_MS
        val revision = calls.revision.value
        assertEquals("answer to getSong", ask("getSong", side = true))
        assertEquals(SourceTrouble.Unreachable, calls.access.value.trouble)
        assertEquals(revision, calls.revision.value)
    }

    @Test
    fun aFailedSideCallFailsAtOnceForAWhileAndLeavesNoTrouble() = runBlocking {
        assertNull(ask("getArtistInfo2", side = true, fails = true))
        assertNull(calls.access.value.trouble)
        assertNull(ask("getArtistInfo2", side = true))
        assertEquals(1, asked)
        // Another call, or the lists, are not held up by it.
        assertEquals("answer to getSong", ask("getSong", side = true))
        now += ServerCalls.SIDE_FAIL_MS
        assertEquals("answer to getArtistInfo2", ask("getArtistInfo2", side = true))
        assertEquals(3, asked)
    }

    @Test
    fun aRetryLetsAFailedSideCallGoOutAgain() = runBlocking {
        ask("getArtistInfo2", side = true, fails = true)
        calls.retry()
        assertEquals("answer to getArtistInfo2", ask("getArtistInfo2", side = true))
        assertEquals(2, asked)
    }

    @Test
    fun sideAnswersDoNotPushOutTheListsAnswers() = runBlocking {
        val lists = (1..ServerCalls.RECENT).map { "list-$it" }
        for (key in lists) ask(key)
        for (n in 1..ServerCalls.SIDE_RECENT * 2) ask("side-$n", side = true)
        val before = asked
        for (key in lists) ask(key)
        assertEquals(before, asked)
    }

    @Test
    fun marketAnswersDoNotPushOutTheListsAnswers() = runBlocking {
        val lists = (1..ServerCalls.RECENT).map { "list-$it" }
        for (key in lists) ask(key)
        for (n in 1..ServerCalls.MARKET_RECENT * 2) ask("shelf-$n", market = true)
        val before = asked
        for (key in lists) ask(key)
        assertEquals(before, asked)
        // A market answer still serves the same call from the lists.
        ask("getAlbum?id=7", market = true)
        assertEquals("answer to getAlbum?id=7", ask("getAlbum?id=7"))
        assertEquals(before + 1, asked)
    }

    @Test
    fun aListServedFromASideAnswerAsksNothing() = runBlocking {
        ask("getArtists", side = true)
        assertEquals("answer to getArtists", ask("getArtists"))
        assertEquals(1, asked)
    }

    @Test
    fun anAnswerRunOutInOneStoreDoesNotHideAFreshOneInAnother() = runBlocking {
        ask("getAlbum?id=7")
        now += ServerCalls.RECENT_MS
        // The lists' answer has run out; the marketplace asks afresh and keeps its own.
        ask("getAlbum?id=7", market = true)
        assertEquals(2, asked)
        assertEquals("answer to getAlbum?id=7", ask("getAlbum?id=7", market = true))
        assertEquals(2, asked)
    }
}
