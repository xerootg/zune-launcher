package io.github.xerootg.gemstone.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeServersTest {
    @Test
    fun aServerSignedInToLaterByAnyPartIsHeldForAndLookedUpAtHome() = runTest(UnconfinedTestDispatcher()) {
        val home = HomeServers()
        val media = MutableStateFlow(emptyList<String>())
        val todo = MutableStateFlow<String?>(null)
        val files = MutableStateFlow<String?>(null)
        home.add(media) { it }
        home.add(todo) { listOf(it) }
        home.add(files) { listOf(it) }
        val held = ArrayList<Boolean>()
        val watching = launch { home.any.collect { held += it } }
        assertEquals(listOf(false), held)
        // Only the last part signs in, after the start: the hold is asked for all the same.
        files.value = "https://Files.example.org/"
        assertEquals(listOf(false, true), held)
        assertEquals(setOf("files.example.org"), home.hosts())
        files.value = null
        assertEquals(listOf(false, true, false), held)
        watching.cancel()
    }

    @Test
    fun aPartAddedAfterTheHoldIsWatchedIsWatchedToo() = runTest(UnconfinedTestDispatcher()) {
        val home = HomeServers()
        val held = ArrayList<Boolean>()
        val watching = launch { home.any.collect { held += it } }
        val late = MutableStateFlow<String?>(null)
        home.add(late) { listOf(it) }
        late.value = "https://nas.example.org/"
        assertEquals(listOf(false, true), held)
        watching.cancel()
    }
}
