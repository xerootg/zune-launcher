package io.github.xerootg.gemstone.sources.ytmusic

import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.Ratings
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.KeyValues
import io.github.xerootg.gemstone.sources.SecretBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The owner's optional sign-in to the YouTube Music catalogue, which lives as long as the app,
 * whether the catalogue is switched on or not, so it can always be signed out of.
 *
 * The session is a key to the owner's Google account. It is kept only sealed (in [values], under a
 * key [box] holds in the phone's key store), opened into memory off the main thread when first
 * needed, and goes only into the signed calls of this package's clients. Signing out, switching
 * the catalogue off, or the service no longer accepting it deletes it from the phone, clears what
 * the browser view keeps ([clearBrowser]), and drops every answer and rating that came from it.
 *
 * While signed in, the account keeps ratings itself: songs' likes and dislikes go to it and are
 * read back from its liked music playlist, always asked afresh, and from every signed answer that
 * shows a song's rating.
 */
class YtMusicAccount internal constructor(
    private val values: KeyValues,
    private val box: SecretBox,
    private val client: (YtSessionHolder) -> YtMusicClient,
    private val phoneRatings: suspend () -> Map<String, Rating>,
    private val clearBrowser: () -> Unit,
    private val scope: CoroutineScope,
    private val musicEnabled: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Where the sign-in stands, for the settings page. */
    sealed interface State {
        /** The sealed session is still being opened. */
        data object Opening : State

        /** Used anonymously; [line] says why when the service signed the session out. */
        data class SignedOut(val line: String? = null) : State
        data class SignedIn(val name: String) : State
    }

    /** The question asked once after signing in, when the phone holds ratings of this catalogue's songs. */
    data class RatingOffer(val count: Int, val sending: Boolean = false)

    /** What this package's clients find the session through. */
    internal val holder: YtSessionHolder = object : YtSessionHolder {
        override val generation: Int get() = _generation
        override suspend fun session() = this@YtMusicAccount.session()
        override fun rejected(session: YtSession) = this@YtMusicAccount.rejected(session)
        override fun heard(answer: JsonObject, generation: Int) = this@YtMusicAccount.heard(answer, generation)
    }

    private val calls = client(holder)
    private val opening = Mutex()

    // Written only under [this]; read anywhere.
    @Volatile private var session: YtSession? = null
    @Volatile private var opened = false
    @Volatile private var _generation = 0

    private val _state = MutableStateFlow<State>(State.Opening)
    val state: StateFlow<State> = _state

    private val _signedIn = MutableStateFlow(false)
    val signedIn: StateFlow<Boolean> = _signedIn

    // Goes up with every change of session, for shelves that read again when it does.
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision

    // The account's own ratings of songs, by video id, as last read or set.
    private var votes: Map<String, Rating> = emptyMap()
    private val _ratings = MutableStateFlow(Ratings.None)

    /** The account's ratings of this catalogue's songs; every song neutral while signed out. */
    val ratings: StateFlow<Ratings> = _ratings

    private val _offer = MutableStateFlow<RatingOffer?>(null)
    val offer: StateFlow<RatingOffer?> = _offer

    private val _offerLine = MutableStateFlow<String?>(null)

    /** How sending the phone's ratings went, once it has. */
    val offerLine: StateFlow<String?> = _offerLine

    private var offered: Map<String, Rating> = emptyMap()
    private val votesRead = AtomicBoolean(false)

    // The session generation whose liked songs are being read, and when the last read began; under [this].
    private var readingFor = -1
    private var readAt = 0L

    // Ratings set on the account, each with the count of ratings set when it was, kept until a read
    // of the liked songs that began after it has landed; under [this].
    private var ratingsSet = 0L
    private var setSince: Map<String, Pair<Long, Rating>> = emptyMap()

    private val forgetters = CopyOnWriteArrayList<() -> Unit>()
    private val raters = CopyOnWriteArrayList<() -> Unit>()

    init {
        scope.launch { session() }
    }

    internal suspend fun session(): YtSession? {
        if (opened) return session
        var first = false
        val now = opening.withLock {
            if (!opened) {
                val sealed = values.get(KEY)
                val found = sealed?.let { box.open(it) }?.let(YtSession::decode)
                // One that cannot be opened again (the key store was reset) is of no use: it goes.
                if (sealed != null && found == null) values.put(KEY, null)
                synchronized(this) {
                    if (!opened) {
                        session = found
                        opened = true
                        first = found != null
                        publish(if (found == null) State.SignedOut() else State.SignedIn(found.name))
                    }
                }
            }
            session
        }
        // Opened from storage for the first time this run: the account's likes are read now only
        // while YouTube Music itself is on, so YouTube videos alone never calls music.youtube.com.
        if (first && musicEnabled()) {
            loadVotes(again = false)
            if (values.get(OFFER_ANSWERED) == OFFER_PENDING) askOffer()
        }
        return now
    }

    /**
     * Finishes signing in with the browser view's [cookieHeader] for the service's page: keeps
     * only the cookies a signed call needs, proves them by asking the account's name, and only
     * then seals them. Null when it worked, otherwise the one line why not. The header is not
     * kept anywhere else; the caller clears the browser view's copy whatever happens.
     */
    suspend fun signIn(cookieHeader: String?): String? = withContext(Dispatchers.IO) { proveAndSeal(cookieHeader) }

    private suspend fun proveAndSeal(cookieHeader: String?): String? {
        val cookies = YtSession.cookiesOf(cookieHeader)
        if (cookies[YtMusicInterface.SIGNING_COOKIE].isNullOrEmpty()) return NEEDS_UPDATE
        val name = try {
            calls.accountName(YtSession(cookies, ""))
        } catch (e: YtMusicException) {
            return when (e.kind) {
                YtMusicException.Kind.Offline -> OFFLINE
                YtMusicException.Kind.Unreachable -> UNREACHABLE
                YtMusicException.Kind.Untrusted -> UNTRUSTED
                YtMusicException.Kind.SignedOut -> DID_NOT_TAKE
                YtMusicException.Kind.Refused -> REFUSED
                YtMusicException.Kind.Changed -> NEEDS_UPDATE
            }
        }
        val signed = YtSession(cookies, name)
        // The owner may have backed out while the name was asked: then nothing is kept. From here
        // on it finishes, so a sign-in is never half kept.
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            try {
                values.put(KEY, box.seal(YtSession.encode(signed)))
            } catch (e: Exception) {
                // The key store can refuse (locked, reset, or broken on some phones).
                return@withContext CANNOT_SAVE
            }
            synchronized(this@YtMusicAccount) {
                session = signed
                opened = true
                changed(State.SignedIn(name))
            }
            if (musicEnabled()) {
                askOffer()
                loadVotes(again = true)
            }
            null
        }
    }

    /** Signs out: deletes the session from the phone and the browser view, and goes back to anonymous use. */
    fun signOut() {
        synchronized(this) {
            values.put(KEY, null)
            // The offer belongs to the account signed out of: the next one signed in is asked afresh.
            values.put(OFFER_ANSWERED, null)
            session = null
            opened = true
            changed(State.SignedOut())
        }
        clearBrowser()
    }

    /** Called when YouTube Music is switched on while already signed in, to load likes and offer phone ratings. */
    fun onMusicEnabled() {
        if (!musicEnabled()) return
        scope.launch {
            if (session() == null) return@launch
            loadVotes(again = false)
            askOffer()
        }
    }

    /** Signs out only where there is something to sign out of: the catalogue was switched off. */
    fun signOutIfSignedIn() {
        if (session != null || values.get(KEY) != null) signOut()
    }

    private fun rejected(session: YtSession) {
        synchronized(this) {
            // Once only: a second call turned down with the same session finds it already gone.
            if (this.session !== session) return
            values.put(KEY, null)
            this.session = null
            changed(State.SignedOut(DROPPED))
        }
    }

    private fun heard(answer: JsonObject, generation: Int) {
        val found = YtMusicParser.votes(answer)
        if (found.isEmpty()) return
        synchronized(this) {
            if (generation != _generation) return
            // An answer asked before a rating was set may land after it and show the old one: the
            // rating set stands until a read of the liked songs begun after it has landed.
            votes = votes + found.filterKeys { it !in setSince }
            publishRatings()
        }
    }

    /**
     * Reads the account's liked songs afresh from the service, for the ratings: the first time
     * always, after that only [again], and then at most once every few minutes, since a large
     * library is many signed calls and pages are opened often. A read that fails leaves the
     * ratings as they were and is not tried again by itself.
     */
    fun loadVotes(again: Boolean) {
        val (generation, from) = synchronized(this) {
            if (session == null || readingFor == _generation) return
            if (votesRead.get() && (!again || clock() - readAt < READ_AGAIN_AFTER)) return
            readingFor = _generation
            readAt = clock()
            _generation to ratingsSet
        }
        scope.launch {
            try {
                val liked = likedSongs()
                synchronized(this@YtMusicAccount) {
                    if (generation != _generation) return@launch
                    // The list is the truth about likes; dislikes are known only as they are seen
                    // or set. A rating set after the read began may be missing from the list, so it
                    // stands over it until a later read; the earlier ones the list already shows.
                    setSince = setSince.filterValues { (at, _) -> at > from }
                    votes = votes.filterValues { it == Rating.Disliked } + liked.associateWith { Rating.Liked } + setSince.mapValues { it.value.second }
                    publishRatings()
                }
                votesRead.set(true)
            } catch (e: YtMusicException) {
                // Left as it was: the next page opening or pull asks again.
            } finally {
                synchronized(this@YtMusicAccount) { if (readingFor == generation) readingFor = -1 }
            }
        }
    }

    // Every liked song's id, from the liked music playlist, never from a kept answer: one read
    // before a rating was set would show the old rating.
    private suspend fun likedSongs(): List<String> =
        calls.wholeCollection(YtMusicInterface.LIKED_MUSIC, signed = true, fresh = true, limit = LIKED_LIMIT).songs.items.map { it.videoId }

    /**
     * Sets the account's rating of [videoId]. Null when it was saved; otherwise why not, and
     * [ratings] still shows what the account last said. Once begun it finishes even if the caller
     * goes away; it is never tried again by itself.
     */
    suspend fun rate(videoId: String, rating: Rating): SourceTrouble? = rate(videoId, rating, null)

    // [onlyFor] binds the rating to one session, for what the owner agreed to send to that account.
    private suspend fun rate(videoId: String, rating: Rating, onlyFor: Int?): SourceTrouble? = withContext(NonCancellable) {
        val generation = onlyFor ?: _generation
        try {
            calls.rate(videoId, rating, onlyFor)
            synchronized(this@YtMusicAccount) {
                if (generation == _generation) {
                    votes = if (rating == Rating.Neutral) votes - videoId else votes + (videoId to rating)
                    setSince = setSince + (videoId to (++ratingsSet to rating))
                    publishRatings()
                }
            }
            // Every kept signed answer may show the old rating, the liked songs shelf above all.
            calls.forgetSigned()
            raters.forEach { it() }
            null
        } catch (e: YtMusicException) {
            when (e.kind) {
                YtMusicException.Kind.Offline -> SourceTrouble.Offline
                YtMusicException.Kind.Unreachable -> SourceTrouble.Unreachable
                YtMusicException.Kind.Untrusted -> SourceTrouble.Untrusted
                YtMusicException.Kind.SignedOut -> SourceTrouble.SignedOut
                else -> SourceTrouble.Failed
            }
        }
    }

    /** Asks the account's rating of the song [videoId] as it starts to play, while signed in. */
    fun check(videoId: String) {
        if (session == null) return
        scope.launch {
            try {
                calls.next(videoId, signed = true)
            } catch (e: YtMusicException) {
                // The heart keeps what was known.
            }
        }
    }

    /** The owner's answer to the offer to send the phone's ratings to the account. */
    enum class OfferAnswer { Yes, No, NotNow }

    /**
     * Answers [offer]. Only [OfferAnswer.Yes] sends anything, each rating once, and how that went
     * is [offerLine]. No, and a yes whose ratings all went, are remembered, so the question is
     * never asked again; "not now", or a yes that could not send them all, asks again at the next
     * sign-in. An offer the app stopped before it was answered is asked again when it starts.
     */
    fun answer(answer: OfferAnswer) {
        val waiting = _offer.value ?: return
        if (waiting.sending) return
        when (answer) {
            OfferAnswer.NotNow -> {
                values.put(OFFER_ANSWERED, null)
                _offer.value = null
            }
            OfferAnswer.No -> {
                values.put(OFFER_ANSWERED, OFFER_NO)
                _offer.value = null
            }
            OfferAnswer.Yes -> {
                _offer.value = waiting.copy(sending = true)
                val sending = offered
                val generation = _generation
                scope.launch {
                    // Each to the account the owner said yes for, and none once it is signed out of.
                    var sent = 0
                    for ((videoId, rating) in sending) {
                        if (generation != _generation) break
                        if (rate(videoId, rating, generation) == null) sent++
                    }
                    synchronized(this@YtMusicAccount) {
                        // Signed out meanwhile: the line and the answer belong to a session that is gone.
                        if (generation != _generation) return@launch
                        values.put(OFFER_ANSWERED, if (sent == sending.size) OFFER_YES else null)
                        _offer.value = null
                        _offerLine.value = if (sent == sending.size) "sent ${countOf(sent)} to your account" else "sent $sent of ${countOf(sending.size)}; the rest could not be sent"
                    }
                }
            }
        }
    }

    // While signed in: the phone's ratings of this catalogue's songs, offered unless answered before.
    // It is marked as waiting until answered, so an app stopped meanwhile asks again when it starts.
    private suspend fun askOffer() {
        if (values.get(OFFER_ANSWERED).let { it == OFFER_YES || it == OFFER_NO }) return
        val held = phoneRatings().filterValues { it != Rating.Neutral }
        synchronized(this) {
            if (held.isEmpty() || session == null) return
            values.put(OFFER_ANSWERED, OFFER_PENDING)
            offered = held
            _offer.value = RatingOffer(held.size)
        }
    }

    /** Calls [forget] whenever the session comes or goes, until the returned call stops it. */
    internal fun onChange(forget: () -> Unit): () -> Unit {
        forgetters += forget
        return { forgetters -= forget }
    }

    /** Calls [rated] whenever a rating was set on the account, until the returned call stops it. */
    internal fun onRated(rated: () -> Unit): () -> Unit {
        raters += rated
        return { raters -= rated }
    }

    // Called under [this]: a new session or none. Nothing answered for the old one is used again.
    private fun changed(next: State) {
        _generation++
        votes = emptyMap()
        setSince = emptyMap()
        votesRead.set(false)
        offered = emptyMap()
        _offer.value = null
        _offerLine.value = null
        calls.forget()
        forgetters.forEach { it() }
        publish(next)
        _revision.value++
    }

    private fun publish(next: State) {
        _state.value = next
        _signedIn.value = next is State.SignedIn
        // After the state, so a screen reading which songs can be rated sees the new answer.
        publishRatings()
    }

    // Always a new value, so whoever combines ratings asks again who keeps each song's.
    private fun publishRatings() {
        val now = votes
        _ratings.value = Ratings { id -> if (id.source == YtMusicSource.NAME && id.kind == MediaId.Kind.Track) now[id.key] ?: Rating.Neutral else Rating.Neutral }
    }

    private fun countOf(n: Int) = if (n == 1) "1 rating" else "$n ratings"

    companion object {
        /** The sealed session. */
        internal const val KEY = "ytmusic:session"
        private const val OFFER_ANSWERED = "ytmusic:offer"
        private const val OFFER_PENDING = "pending"
        private const val OFFER_YES = "yes"
        private const val OFFER_NO = "no"
        private const val LIKED_LIMIT = 5_000
        private const val READ_AGAIN_AFTER = 5 * 60_000L

        const val DROPPED = "signed out by the service: sign in again"
        const val NEEDS_UPDATE = "this provider needs an update"
        const val OFFLINE = "offline: the phone does not reach the internet now; sign in again once it does"
        const val UNREACHABLE = "cannot reach the service: check that the phone is online, then sign in again"
        const val UNTRUSTED = "the service's certificate is not trusted by this phone: check the network the phone is on, then sign in again"
        const val DID_NOT_TAKE = "the sign-in did not finish: sign in again"
        const val REFUSED = "the service answered with an error: sign in again later"
        const val CANNOT_SAVE = "the sign-in worked, but this phone could not store it safely: try again"
    }
}
