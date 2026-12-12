package io.github.xerootg.gemstone.sources.ytmusic

import io.github.xerootg.gemstone.media.MarketResult
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.PageAsk
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Unratable
import io.github.xerootg.gemstone.sources.KeyValues
import io.github.xerootg.gemstone.sources.SecretBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

private class Values : KeyValues {
    val map = Collections.synchronizedMap(HashMap<String, String>())
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

// Real sealing, as the phone's key store does it, with a key that lives only in this test.
private class TestBox : SecretBox {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    override fun seal(plain: String): String {
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce)) }
        return Base64.getEncoder().encodeToString(nonce + cipher.doFinal(plain.toByteArray()))
    }

    override fun open(sealed: String): String? = try {
        val bytes = Base64.getDecoder().decode(sealed)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12)) }
        String(cipher.doFinal(bytes, 12, bytes.size - 12))
    } catch (e: Exception) {
        null
    }
}

/**
 * The optional sign-in, against a mock server and a made-up session: how calls are signed, that
 * nothing signed-out carries the session, ratings sent to and read from the account, the offer to
 * send the phone's ratings, signing out and being signed out by the service.
 */
class YtSignInTest {
    private lateinit var server: MockWebServer
    // A failure every call meets before it goes, when set: the network as the test makes it.
    @Volatile
    private var failing: java.io.IOException? = null
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS)
        .addInterceptor { chain -> failing?.let { throw it } ?: chain.proceed(chain.request()) }
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val values = Values()
    private val box = TestBox()
    private var phone = mapOf<String, Rating>()
    private var browserCleared = 0
    private val now = 1_700_000_000_000L

    // The account's own clock, for how soon the liked songs may be read again.
    @Volatile private var clock = now

    // What the server answers, by endpoint and the page browsed; a key with no answer is a 404.
    private val answers = Collections.synchronizedMap(HashMap<String, (RecordedRequest) -> MockResponse>())

    // The songs the made-up account likes, as the server keeps them: rating calls change it.
    private val likedOnServer = Collections.synchronizedSet(LinkedHashSet(listOf("liked-1", "liked-2")))
    private val heard = Collections.synchronizedList(ArrayList<RecordedRequest>())

    @Before
    fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                heard += request
                return answers[keyOf(request)]?.invoke(request) ?: MockResponse().setResponseCode(404)
            }
        }
        server.start()
        answers["account/account_menu"] = { ok(YtSignedCanned.accountMenu) }
        answers["browse:FEmusic_home"] = { ok(YtCanned.home) }
        answers["browse:VLLM"] = { ok(YtSignedCanned.likedMusic(synchronized(likedOnServer) { likedOnServer.toList() })) }
        answers["browse:FEmusic_liked_videos"] = { ok(YtSignedCanned.librarySongs) }
        answers["browse:FEmusic_liked_playlists"] = { ok(YtSignedCanned.libraryPlaylists) }
        answers["next"] = { ok(YtSignedCanned.nextDisliked) }
        for (endpoint in listOf("like/like", "like/dislike", "like/removelike")) {
            answers[endpoint] = { request ->
                val videoId = Regex("\"videoId\":\"([^\"]+)\"").find(request.body.clone().readUtf8())!!.groupValues[1]
                if (endpoint == "like/like") likedOnServer += videoId else likedOnServer -= videoId
                ok(YtSignedCanned.liked)
            }
        }
    }

    @After
    fun stop() {
        scope.cancel()
        server.shutdown()
    }

    private fun ok(body: String) = MockResponse().setBody(body)

    // "browse:<id>" for a browse, otherwise the endpoint's path under the interface.
    private fun keyOf(request: RecordedRequest): String {
        val path = request.requestUrl!!.encodedPath.removePrefix("/youtubei/v1/")
        val body = request.body.clone().readUtf8()
        val browseId = Regex("\"browseId\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)
        return if (path == "browse" && browseId != null) "browse:$browseId" else path
    }

    // Every request since the last look, then forgotten.
    private fun taken(): List<RecordedRequest> = synchronized(heard) { heard.toList().also { heard.clear() } }

    // The mock server is plain http on this machine, so the tests let a session go to it; what the
    // app allows is tested on its own below.
    private fun client(holder: YtSessionHolder?) = YtMusicClient(http, server.url("/youtubei/v1/"), Locale.UK, holder = holder, signs = { true }) { now }

    private fun account() = YtMusicAccount(values, box, ::client, { phone }, { browserCleared++ }, scope) { clock }

    private suspend fun signedIn(account: YtMusicAccount = account()): YtMusicAccount {
        assertNull(account.signIn(YtSignedCanned.BROWSER_COOKIES))
        // Signing in goes on to read the liked songs; that read is let land before counting.
        eventually("liked songs read") { account.ratings.value[track("liked-1")] == Rating.Liked }
        taken()
        return account
    }

    private fun market(account: YtMusicAccount) = YtMusicMarket(client(account.holder), account) { now }

    private suspend fun eventually(what: String, check: () -> Boolean) {
        withTimeout(3_000) { while (!check()) delay(10) }
        assertTrue(what, check())
    }

    private fun RecordedRequest.carriesSession() =
        getHeader("Cookie") != null || getHeader("Authorization") != null || body.clone().readUtf8().contains(YtSignedCanned.SECRET_PART)

    @Test
    fun aCallIsSignedWithTheExpectedHeaderShape() {
        val session = YtSession(mapOf("SAPISID" to "abcDEF123/xyz", "SID" to "s"), "")
        // SAPISIDHASH, the time in seconds, then the SHA-1 in hex of "<time> <SAPISID> <origin>".
        assertEquals("SAPISIDHASH 1700000000_7a820926189d9e131105ba87b11f5e06d66ba358", session.authorization(1_700_000_000))
        assertEquals("SAPISID=abcDEF123/xyz; SID=s", session.cookieHeader)
        assertEquals("YtSession", session.toString())
    }

    @Test
    fun onlyTheSessionCookiesAreKeptFromTheBrowser() {
        val kept = YtSession.cookiesOf(YtSignedCanned.BROWSER_COOKIES)
        assertEquals(setOf("SID", "SAPISID", "__Secure-3PAPISID", "LOGIN_INFO"), kept.keys)
        assertEquals(YtSignedCanned.SECRET_PART, kept["SAPISID"])
    }

    @Test
    fun aSessionGoesOnlyToTheServicesOwnHostOverHttps() {
        assertTrue(YtMusicInterface.signable("https://music.youtube.com/youtubei/v1/browse".toHttpUrl()))
        assertFalse(YtMusicInterface.signable("http://music.youtube.com/youtubei/v1/browse".toHttpUrl()))
        assertFalse(YtMusicInterface.signable("https://www.youtube.com/youtubei/v1/browse".toHttpUrl()))
        assertFalse(YtMusicInterface.signable("https://music.youtube.com.example.org/".toHttpUrl()))
        // The real client never signs a call to the mock server, which is plain http.
        runBlocking {
            val account = YtMusicAccount(values, box, { YtMusicClient(http, server.url("/youtubei/v1/"), Locale.UK, holder = it) { now } }, { phone }, {}, scope)
            assertEquals(YtMusicAccount.DID_NOT_TAKE, account.signIn(YtSignedCanned.BROWSER_COOKIES))
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun signingInProvesTheSessionThenSealsIt() = runBlocking {
        val account = account()
        assertNull(account.signIn(YtSignedCanned.BROWSER_COOKIES))
        assertEquals(YtMusicAccount.State.SignedIn(YtSignedCanned.ACCOUNT_NAME), account.state.value)
        // Signing in goes on to read the liked songs in the background; that read is let land, and
        // the proof is then the one call to the account menu among those made.
        eventually("liked songs read") { account.ratings.value[track("liked-1")] == Rating.Liked }
        val menu = taken().single { it.requestUrl!!.encodedPath.endsWith("/account/account_menu") }
        assertEquals("/youtubei/v1/account/account_menu", menu.requestUrl!!.encodedPath)
        assertEquals("SID=made-up-sid; SAPISID=made-up-sapisid/Abc; __Secure-3PAPISID=made-up-3p; LOGIN_INFO=made-up-login", menu.getHeader("Cookie"))
        assertTrue(menu.getHeader("Authorization")!!.matches(Regex("SAPISIDHASH 1700000000_[0-9a-f]{40}")))
        // Kept sealed only: nothing of it reads back from storage in plain text.
        val stored = values.map.values.joinToString("\n")
        assertFalse(stored.contains(YtSignedCanned.SECRET_PART))
        assertFalse(stored.contains("made-up-sid"))
        assertFalse(stored.contains(YtSignedCanned.ACCOUNT_NAME))
        // And it opens again after the app starts afresh.
        val again = account()
        eventually("opened") { again.state.value is YtMusicAccount.State.SignedIn }
    }

    @Test
    fun aSignInTheServiceNoLongerReadsSaysItNeedsAnUpdateAndKeepsNothing() = runBlocking {
        answers["account/account_menu"] = { ok(YtSignedCanned.accountMenuChanged) }
        val account = account()
        assertEquals(YtMusicAccount.NEEDS_UPDATE, account.signIn(YtSignedCanned.BROWSER_COOKIES))
        assertEquals(YtMusicAccount.NEEDS_UPDATE, account.signIn("PREF=x; SID=y"))
        assertTrue(values.map.isEmpty())
        assertFalse(account.signedIn.value)
    }

    @Test
    fun signedOutCallsCarryNoSession() = runBlocking {
        val account = account()
        eventually("opened") { account.state.value is YtMusicAccount.State.SignedOut }
        val market = market(account)
        assertTrue(market.picks(PageAsk()) is MarketResult.Found)
        val request = taken().single()
        assertFalse(request.carriesSession())
        // Signed in, the same call carries it; signed out again, it does not, and is asked afresh.
        signedIn(account)
        market.picks(PageAsk())
        assertTrue(taken().single().carriesSession())
        account.signOut()
        market.picks(PageAsk())
        assertFalse(taken().single().carriesSession())
    }

    @Test
    fun anonymousShelvesNeverCarryTheSession() = runBlocking {
        val market = market(signedIn())
        answers["browse:FEmusic_new_releases_albums"] = { ok(YtCanned.newReleases) }
        answers["search"] = { ok(YtCanned.searchSongs) }
        market.newReleases(PageAsk())
        market.songs("air", PageAsk())
        val requests = taken()
        // New releases, then the search and the next page of it.
        assertEquals(listOf("browse:FEmusic_new_releases_albums", "search", "search"), requests.map { keyOf(it) })
        assertTrue(requests.none { it.carriesSession() })
    }

    @Test
    fun likeAndDislikeGoToTheAccount() = runBlocking {
        val account = signedIn()
        val song = MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "song-1")
        assertNull(account.rate("song-1", Rating.Liked))
        assertEquals(Rating.Liked, account.ratings.value[song])
        assertNull(account.rate("song-1", Rating.Disliked))
        assertEquals(Rating.Disliked, account.ratings.value[song])
        assertNull(account.rate("song-1", Rating.Neutral))
        assertEquals(Rating.Neutral, account.ratings.value[song])
        val requests = taken()
        assertEquals(listOf("/youtubei/v1/like/like", "/youtubei/v1/like/dislike", "/youtubei/v1/like/removelike"), requests.map { it.requestUrl!!.encodedPath })
        assertTrue(requests.all { it.carriesSession() && it.body.clone().readUtf8().contains("\"target\":{\"videoId\":\"song-1\"}") })
    }

    @Test
    fun aCertificateThePhoneDoesNotTrustIsNamedSoNotAsTheServiceOutOfReach() = runBlocking {
        val account = signedIn()
        failing = javax.net.ssl.SSLPeerUnverifiedException("not the service's certificate")
        // Not out of reach: a rating met with it is refused rather than left waiting to go again.
        assertEquals(SourceTrouble.Untrusted, account.rate("song-1", Rating.Liked))
        assertEquals(io.github.xerootg.gemstone.media.MarketResult.Refused(io.github.xerootg.gemstone.media.MarketTrouble.Untrusted), market(account).newReleases(io.github.xerootg.gemstone.media.PageAsk()))
        failing = null
    }

    @Test
    fun aRatingThatCannotBeSentLeavesWhatTheAccountLastSaid() = runBlocking {
        val account = signedIn()
        val song = MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "song-1")
        assertNull(account.rate("song-1", Rating.Liked))
        answers["like/dislike"] = { MockResponse().setResponseCode(500) }
        assertEquals(SourceTrouble.Failed, account.rate("song-1", Rating.Disliked))
        assertEquals(Rating.Liked, account.ratings.value[song])
        // Asked once: never tried again by itself.
        delay(200)
        assertEquals(1, taken().count { it.requestUrl!!.encodedPath.endsWith("like/dislike") })
    }

    @Test
    fun theAccountsRatingsAreReadBack() = runBlocking {
        val account = signedIn()
        val source = YtMusicSource({ emptyList() }, account) { now }
        // Signing in reads the liked songs.
        eventually("liked songs read") { account.ratings.value[MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "liked-2")] == Rating.Liked }
        assertEquals(Rating.Liked, source.ratings.value[MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "liked-1")])
        // A song starting to play asks its rating, which a signed answer shows.
        source.stream(MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "s-1"))
        eventually("rating of the playing song") { source.ratings.value[MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "s-1")] == Rating.Disliked }
    }

    @Test
    fun theSourceKeepsRatingsOnlyWhileSignedIn() = runBlocking {
        val account = account()
        eventually("opened") { account.state.value is YtMusicAccount.State.SignedOut }
        val source = YtMusicSource({ emptyList() }, account) { now }
        val song = MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "song-1")
        assertEquals(Unratable.KeepsNone, source.unratable(song))
        signedIn(account)
        assertNull(source.unratable(song))
        account.signOut()
        assertEquals(Unratable.KeepsNone, source.unratable(song))
    }

    @Test
    fun thePhonesRatingsAreOfferedButNeverSentWithoutAYes() = runBlocking {
        phone = mapOf("p-1" to Rating.Liked, "p-2" to Rating.Disliked)
        val account = signedIn()
        assertEquals(2, account.offer.value?.count)
        // Nothing goes until the owner answers, however long they take.
        delay(300)
        assertTrue(taken().none { it.requestUrl!!.encodedPath.contains("like/") })
        account.answer(YtMusicAccount.OfferAnswer.NotNow)
        assertNull(account.offer.value)
        delay(200)
        assertTrue(taken().none { it.requestUrl!!.encodedPath.contains("like/") })
        // Not now asks again at the next sign-in; yes sends each one once, and is not asked again.
        signedIn(account)
        assertEquals(2, account.offer.value?.count)
        account.answer(YtMusicAccount.OfferAnswer.Yes)
        eventually("sent") { account.offerLine.value != null }
        assertEquals("sent 2 ratings to your account", account.offerLine.value)
        val sent = taken().filter { it.requestUrl!!.encodedPath.contains("like/") }.map { it.requestUrl!!.encodedPath }.sorted()
        assertEquals(listOf("/youtubei/v1/like/dislike", "/youtubei/v1/like/like"), sent)
        signedIn(account)
        assertNull(account.offer.value)
    }

    @Test
    fun theLikesAreNotReadAgainWithinAFewMinutes() = runBlocking {
        val account = signedIn()
        account.loadVotes(again = true)
        clock += 60_000
        account.loadVotes(again = true)
        delay(300)
        assertTrue(taken().none { keyOf(it) == "browse:VLLM" })
        clock += 5 * 60_000
        account.loadVotes(again = true)
        eventually("liked songs asked again") { synchronized(heard) { heard.any { keyOf(it) == "browse:VLLM" } } }
    }

    @Test
    fun anAnswerAskedBeforeARatingDoesNotUndoIt() = runBlocking {
        val account = signedIn()
        val gate = CountDownLatch(1)
        // The song's answer is asked, then held back until the owner's rating has gone.
        answers["next"] = {
            gate.await(3, TimeUnit.SECONDS)
            ok(YtSignedCanned.nextDisliked)
        }
        account.check("s-1")
        eventually("song asked") { synchronized(heard) { heard.any { keyOf(it) == "next" } } }
        assertNull(account.rate("s-1", Rating.Liked))
        gate.countDown()
        delay(300)
        assertEquals(Rating.Liked, account.ratings.value[track("s-1")])
    }

    @Test
    fun signingOutLetsTheNextAccountBeOffered() = runBlocking {
        phone = mapOf("p-1" to Rating.Liked)
        val account = signedIn()
        account.answer(YtMusicAccount.OfferAnswer.No)
        account.signOut()
        signedIn(account)
        assertEquals(1, account.offer.value?.count)
    }

    @Test
    fun noForgetsTheOfferForGood() = runBlocking {
        phone = mapOf("p-1" to Rating.Liked)
        val account = signedIn()
        account.answer(YtMusicAccount.OfferAnswer.No)
        signedIn(account)
        assertNull(account.offer.value)
        delay(200)
        assertTrue(taken().none { it.requestUrl!!.encodedPath.contains("like/") })
    }

    @Test
    fun signingOutWipesTheSessionAndEverythingFromIt() = runBlocking {
        val account = signedIn()
        val catalogue = switchedCatalogue(AtomicBoolean(false), YtMusicSource({ emptyList() }, account), client(account.holder), account)
        val market = catalogue.provider as YtMusicMarket
        answers["browse:FEmusic_new_releases_albums"] = { ok(YtCanned.newReleases) }
        market.picks(PageAsk())
        market.newReleases(PageAsk())
        market.newReleases(PageAsk())
        account.rate("song-1", Rating.Liked)
        eventually("liked songs read") { account.ratings.value[MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "liked-1")] == Rating.Liked }
        // The second new releases came from memory.
        assertEquals(1, taken().count { keyOf(it) == "browse:FEmusic_new_releases_albums" })
        account.signOut()
        assertTrue(values.map.isEmpty())
        assertEquals(1, browserCleared)
        assertEquals(YtMusicAccount.State.SignedOut(), account.state.value)
        assertEquals(Rating.Neutral, account.ratings.value[MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "song-1")])
        assertEquals(Rating.Neutral, account.ratings.value[MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "liked-1")])
        // Every answer kept is gone, even anonymous ones: each page is asked for afresh, anonymously.
        market.picks(PageAsk())
        market.newReleases(PageAsk())
        val after = taken()
        assertEquals(listOf("browse:FEmusic_home", "browse:FEmusic_new_releases_albums"), after.map { keyOf(it) })
        assertTrue(after.none { it.carriesSession() })
        assertEquals(MarketResult.Refused(MarketTrouble.SignedOut), market.likedSongs(PageAsk()))
        assertEquals(SourceTrouble.SignedOut, account.rate("song-1", Rating.Liked))
        assertTrue(taken().isEmpty())
        catalogue.close()
    }

    @Test
    fun aRejectedSessionFallsBackToAnonymousOnce() = runBlocking {
        val account = signedIn()
        val market = market(account)
        answers["browse:FEmusic_home"] = { if (it.carriesSession()) MockResponse().setResponseCode(401) else ok(YtCanned.home) }
        assertTrue(market.picks(PageAsk()) is MarketResult.Found)
        val requests = taken()
        assertEquals(listOf(true, false), requests.map { it.carriesSession() })
        assertEquals(YtMusicAccount.State.SignedOut(YtMusicAccount.DROPPED), account.state.value)
        assertTrue(values.map.isEmpty())
        // From then on, anonymous only: the session is not tried again.
        market.playlists(PageAsk())
        account.rate("song-1", Rating.Liked)
        assertTrue(taken().none { it.carriesSession() })
    }

    @Test
    fun anAnswerMadeForNobodyDropsTheSessionToo() = runBlocking {
        val account = signedIn()
        val market = market(account)
        answers["browse:FEmusic_home"] = { if (it.carriesSession()) ok(YtSignedCanned.loggedOutHome) else ok(YtCanned.home) }
        assertTrue(market.picks(PageAsk()) is MarketResult.Found)
        assertEquals(listOf(true, false), taken().map { it.carriesSession() })
        assertEquals(YtMusicAccount.State.SignedOut(YtMusicAccount.DROPPED), account.state.value)
    }

    @Test
    fun aSignedCallFollowsNoRedirect() = runBlocking {
        val account = signedIn()
        val market = market(account)
        answers["browse:FEmusic_home"] = { MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere")) }
        assertEquals(MarketResult.Refused(MarketTrouble.Failed), market.picks(PageAsk()))
        assertEquals(listOf("/youtubei/v1/browse"), taken().map { it.requestUrl!!.encodedPath })
    }

    @Test
    fun theLibraryIsOfferedOnlyWhileSignedIn() = runBlocking {
        val account = account()
        eventually("opened") { account.state.value is YtMusicAccount.State.SignedOut }
        val market = market(account)
        assertFalse(market.offered.value)
        assertEquals(MarketResult.Refused(MarketTrouble.SignedOut), market.savedPlaylists(PageAsk()))
        assertTrue(taken().isEmpty())
        signedIn(account)
        assertTrue(market.offered.value)
        val playlists = (market.savedPlaylists(PageAsk()) as MarketResult.Found).value.items
        assertEquals(listOf("VLLM", "VLPL-mine"), playlists.map { it.key })
        val songs = (market.likedSongs(PageAsk()) as MarketResult.Found).value.items
        assertEquals(listOf("liked-1", "liked-2"), songs.map { it.key })
        assertTrue(taken().all { it.carriesSession() })
    }

    @Test
    fun aSessionThatCannotBeOpenedReadsAsSignedOut() = runBlocking {
        values.put("ytmusic:session", "not sealed by this phone")
        val account = account()
        eventually("opened") { account.state.value is YtMusicAccount.State.SignedOut }
        assertTrue(values.map.isEmpty())
    }

    @Test
    fun likesComeFromTheLikedMusicPlaylistNotTheLibrarySongs() = runBlocking {
        val account = account()
        assertNull(account.signIn(YtSignedCanned.BROWSER_COOKIES))
        eventually("liked songs read") { account.ratings.value[track("liked-2")] == Rating.Liked }
        assertEquals(Rating.Neutral, account.ratings.value[track("saved-only")])
        val asked = taken().map { keyOf(it) }
        assertTrue(asked.contains("browse:VLLM"))
        assertFalse(asked.contains("browse:FEmusic_liked_videos"))
    }

    @Test
    fun aRatingStandsWhenTheLikesAreReadAgainSoonAfter() = runBlocking {
        val account = signedIn()
        assertNull(account.rate("new-1", Rating.Liked))
        assertNull(account.rate("liked-1", Rating.Neutral))
        taken()
        // Well inside the time answers are kept for: the list is still asked of the service.
        clock += 6 * 60_000
        account.loadVotes(again = true)
        eventually("liked songs asked again") { synchronized(heard) { heard.any { keyOf(it) == "browse:VLLM" } } }
        delay(200)
        assertEquals(Rating.Liked, account.ratings.value[track("new-1")])
        assertEquals(Rating.Neutral, account.ratings.value[track("liked-1")])
        assertEquals(Rating.Liked, account.ratings.value[track("liked-2")])
    }

    @Test
    fun aRatingSetWhileTheLikesAreReadStandsOverTheList() = runBlocking {
        val account = signedIn()
        val gate = CountDownLatch(1)
        // The list is made as the read arrives, then held back until the rating has gone.
        answers["browse:VLLM"] = {
            val listed = YtSignedCanned.likedMusic(synchronized(likedOnServer) { likedOnServer.toList() })
            gate.await(3, TimeUnit.SECONDS)
            ok(listed)
        }
        clock += 6 * 60_000
        account.loadVotes(again = true)
        eventually("liked songs asked") { synchronized(heard) { heard.any { keyOf(it) == "browse:VLLM" } } }
        assertNull(account.rate("late-1", Rating.Liked))
        gate.countDown()
        delay(300)
        assertEquals(Rating.Liked, account.ratings.value[track("late-1")])
        // A read begun after it shows it from the account itself.
        answers["browse:VLLM"] = { ok(YtSignedCanned.likedMusic(synchronized(likedOnServer) { likedOnServer.toList() })) }
        clock += 6 * 60_000
        account.loadVotes(again = true)
        delay(300)
        assertEquals(Rating.Liked, account.ratings.value[track("late-1")])
    }

    @Test
    fun theLikedSongsShelfShowsARatingAtOnce() = runBlocking {
        val account = signedIn()
        val catalogue = switchedCatalogue(AtomicBoolean(false), YtMusicSource({ emptyList() }, account), client(account.holder), account)
        val market = catalogue.provider as YtMusicMarket
        assertEquals(listOf("liked-1", "liked-2"), (market.likedSongs(PageAsk()) as MarketResult.Found).value.items.map { it.key })
        assertNull(account.rate("new-1", Rating.Liked))
        assertEquals(listOf("liked-1", "liked-2", "new-1"), (market.likedSongs(PageAsk()) as MarketResult.Found).value.items.map { it.key })
        catalogue.close()
    }

    @Test
    fun aForbiddenAnswerDoesNotSignOut() = runBlocking {
        val account = signedIn()
        val market = market(account)
        answers["browse:FEmusic_home"] = { MockResponse().setResponseCode(403) }
        assertEquals(MarketResult.Refused(MarketTrouble.Failed), market.picks(PageAsk()))
        assertEquals(YtMusicAccount.State.SignedIn(YtSignedCanned.ACCOUNT_NAME), account.state.value)
        assertFalse(values.map.isEmpty())
    }

    @Test
    fun aSessionOpenedAtStartReadsTheLikesByItself() = runBlocking {
        signedIn()
        val again = account()
        eventually("liked songs read after a start") { again.ratings.value[track("liked-1")] == Rating.Liked }
    }

    @Test
    fun anUnansweredOfferIsAskedAgainAfterARestart() = runBlocking {
        phone = mapOf("p-1" to Rating.Liked, "p-2" to Rating.Disliked)
        assertEquals(2, signedIn().offer.value?.count)
        // The app stopped before the owner answered.
        val again = account()
        eventually("asked again") { again.offer.value?.count == 2 }
        assertTrue(taken().none { it.requestUrl!!.encodedPath.contains("like/") })
    }

    @Test
    fun aYesThatCouldNotSendThemAllIsOfferedAgain() = runBlocking {
        phone = mapOf("p-1" to Rating.Liked, "p-2" to Rating.Disliked)
        val account = signedIn()
        answers["like/dislike"] = { MockResponse().setResponseCode(500) }
        account.answer(YtMusicAccount.OfferAnswer.Yes)
        eventually("sent") { account.offerLine.value != null }
        assertEquals("sent 1 of 2 ratings; the rest could not be sent", account.offerLine.value)
        signedIn(account)
        assertEquals(2, account.offer.value?.count)
    }

    @Test
    fun aCookieThatCannotGoInAHeaderIsNotTaken() {
        assertEquals(mapOf("SID" to "s"), YtSession.cookiesOf("SAPISID=caf\u00e9; SID=s"))
    }

    @Test
    fun theSignInIsTakenOnlyOnTheServicesPageWithASession() {
        var read = 0
        val cookies = { header: String -> { read++; header } }
        assertEquals(YtSignInPages.Landing.NotYet, YtSignInPages.landing("https://accounts.google.com/ServiceLogin", cookies(YtSignedCanned.BROWSER_COOKIES)))
        assertEquals(YtSignInPages.Landing.NotYet, YtSignInPages.landing("http://music.youtube.com/", cookies(YtSignedCanned.BROWSER_COOKIES)))
        assertEquals(YtSignInPages.Landing.NotYet, YtSignInPages.landing(null, cookies(YtSignedCanned.BROWSER_COOKIES)))
        // Cookies are read only once the view is on the service's own page.
        assertEquals(0, read)
        assertEquals(YtSignInPages.Landing.Session, YtSignInPages.landing("https://music.youtube.com/", cookies(YtSignedCanned.BROWSER_COOKIES)))
        assertEquals(YtSignInPages.Landing.NeedsUpdate, YtSignInPages.landing("https://music.youtube.com/", cookies("PREF=x; SID=y")))
        assertEquals(YtSignInPages.Landing.NotYet, YtSignInPages.landing("https://music.youtube.com/", cookies("PREF=x")))
    }

    @Test
    fun aRatingSavedThroughTheSourceSaysSaved() = runBlocking {
        val source = YtMusicSource({ emptyList() }, signedIn()) { now }
        assertNull(source.rate(track("song-1"), Rating.Liked))
        assertEquals(SourceTrouble.SignedOut, YtMusicSource({ emptyList() }, null) { now }.rate(track("song-1"), Rating.Liked))
    }

    @Test
    fun ratingsAgreedToForOneAccountNeverGoToTheNext() = runBlocking {
        phone = linkedMapOf("p-1" to Rating.Liked, "p-2" to Rating.Disliked, "p-3" to Rating.Liked)
        val account = signedIn()
        val gate = CountDownLatch(1)
        answers["like/like"] = {
            gate.await(3, TimeUnit.SECONDS)
            ok(YtSignedCanned.liked)
        }
        account.answer(YtMusicAccount.OfferAnswer.Yes)
        eventually("first rating on its way") { synchronized(heard) { heard.any { keyOf(it) == "like/like" } } }
        // Signed out and in again while the first is still on its way.
        account.signOut()
        signedIn(account)
        gate.countDown()
        delay(300)
        assertTrue(taken().none { it.requestUrl!!.encodedPath.contains("like/") })
        // Nor does the old send say anything under the new session.
        assertNull(account.offerLine.value)
    }

    private fun track(videoId: String) = MediaId(YtMusicSource.NAME, MediaId.Kind.Track, videoId)
}
