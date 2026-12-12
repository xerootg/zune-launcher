package io.github.xerootg.gemstone.scrobbling

import io.github.xerootg.gemstone.sources.feeds.MemoryBlobs
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrobbleSignInTest {
    private val server = MockWebServer().apply { start() }
    private val choices = MapValues()
    private val signIns = MapValues()
    private val settings = ScrobbleSettings(choices, signIns, FakeBox())
    private val scrobbling = Scrobbling(settings, listenQueue(MemoryBlobs()), testHttp, testClient)

    @After
    fun stop() = server.shutdown()

    @Test
    fun aGoodTokenIsSavedSealedWithItsUser() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"code":200,"message":"Token valid.","valid":true,"user_name":"listener"}"""))
        assertNull(scrobbling.signIn(server.url("/1/validate-token").toString(), " the-token "))
        val request = server.takeRequest()
        assertEquals("/1/validate-token", request.path)
        assertEquals("Token the-token", request.getHeader("Authorization"))
        assertEquals(ScrobbleAccount(server.url("/").toString(), "listener"), settings.signedIn.value)
        assertEquals("the-token", settings.token())
        assertTrue((signIns.map.values + choices.map.values).none { it.contains("the-token") })
        // Read back as the app starts again.
        assertEquals(ScrobbleAccount(server.url("/").toString(), "listener"), ScrobbleSettings(choices, signIns, FakeBox()).signedIn.value)
    }

    @Test
    fun aRefusedTokenSaysWhyAndKeepsNothing() = runBlocking {
        // Some servers answer 200 with valid false (here with a stray trailing comma), others 401.
        server.enqueue(MockResponse().setBody("""{"code":200,"message":"Token invalid.","valid":false,}"""))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":401,"error":"Invalid authorization token."}"""))
        assertEquals(Scrobbling.REFUSED, scrobbling.signIn(server.url("/").toString(), "bad"))
        assertEquals(Scrobbling.REFUSED, scrobbling.signIn(server.url("/").toString(), "bad"))
        assertNull(settings.signedIn.value)
        assertTrue(signIns.map.isEmpty())
    }

    @Test
    fun aTokenWithACharacterNoHeaderCanCarryIsTurnedDownUnsent() = runBlocking {
        // A pasted zero-width space, and a curly quote.
        assertEquals(Scrobbling.NOT_A_TOKEN, scrobbling.signIn(server.url("/").toString(), "tok\u200b"))
        assertEquals(Scrobbling.NOT_A_TOKEN, scrobbling.signIn(server.url("/").toString(), "\u201ctok"))
        assertEquals(0, server.requestCount)
        assertNull(settings.signedIn.value)
        assertTrue(signIns.map.isEmpty())
    }

    @Test
    fun theClientTurnsDownSuchATokenRatherThanFailing() = runBlocking {
        assertEquals(TokenCheck.Invalid, scrobbling.clientFor(server.url("/")).validate("tok\u200b"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aRedirectedTokenCheckIsNotFollowed() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(301).setHeader("Location", "/elsewhere/"))
        assertEquals("the server answered with an error, or does not speak the listenbrainz api", scrobbling.signIn(server.url("/").toString(), "t"))
        assertEquals(1, server.requestCount)
        assertNull(settings.signedIn.value)
    }

    @Test
    fun somethingThatIsNotTheApiSaysSo() = runBlocking {
        server.enqueue(MockResponse().setBody("<html>hello</html>"))
        assertEquals("the server answered with an error, or does not speak the listenbrainz api", scrobbling.signIn(server.url("/").toString(), "t"))
    }

    @Test
    fun addresses() {
        assertEquals("https://api.listenbrainz.org/", Scrobbling.addressOf("").toString())
        assertEquals("https://api.listenbrainz.org/", Scrobbling.addressOf("api.listenbrainz.org/1/").toString())
        assertEquals("https://music.example.org/apis/listenbrainz", Scrobbling.addressOf("https://music.example.org/apis/listenbrainz/1/submit-listens").toString())
        assertNull(Scrobbling.addressOf("not an address"))
    }

    @Test
    fun choicesDefaultAndPersist() {
        assertTrue(settings.on.value)
        assertTrue(settings.isOn(ScrobbleSettings.musicKey("local")))
        assertFalse(settings.isOn(ScrobbleSettings.PODCASTS))
        assertFalse(settings.isOn(ScrobbleSettings.AUDIOBOOKS))
        settings.choose(ScrobbleSettings.musicKey("subsonic-1"), false)
        settings.choose(ScrobbleSettings.AUDIOBOOKS, true)
        settings.chooseOn(false)
        val again = ScrobbleSettings(choices, signIns, FakeBox())
        assertFalse(again.on.value)
        assertFalse(again.isOn(ScrobbleSettings.musicKey("subsonic-1")))
        assertTrue(again.isOn(ScrobbleSettings.AUDIOBOOKS))
    }

    @Test
    fun forgettingClearsTheAccountAndWhatWaits() = runBlocking {
        settings.save("https://api.listenbrainz.org/", "listener", "t")
        scrobbling.queue.add(listen(1))
        scrobbling.forget()
        assertNull(settings.signedIn.value)
        assertNull(settings.token())
        assertEquals(0, scrobbling.queue.count.value)
    }

    @Test
    fun thePageListsEverySourceInOrder() {
        val sources = scrobbleSources("local", listOf("subsonic-1" to "navidrome"), listOf("ytmusic" to "YouTube Music"))
        assertEquals(listOf("music on this phone", "navidrome", "YouTube Music", "podcasts", "audiobooks"), sources.map { it.label })
        assertEquals(listOf(false, true, false, false, false), sources.map { it.server })
        assertEquals(ScrobbleSettings.keyOf("ytmusic", Reported.Music), sources[2].key)
        assertEquals(ScrobbleSettings.keyOf("feeds", Reported.Podcast), sources[3].key)
    }
}
