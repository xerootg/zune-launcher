package io.github.xerootg.gemstone.sources.ytmusic

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.NoRatings
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.Ratings
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.Stream
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Track
import io.github.xerootg.gemstone.media.Unratable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The catalogue's songs as the player sees them. It lists nothing in the library; it only turns a
 * queued song into a playable address, inside the player and at the moment it loads, as server
 * sources do, so no stream address ever sits in a queued item. Covers come through it too, so a
 * song still queued after the catalogue is switched off asks the service for nothing.
 *
 * A found address is kept in memory until shortly before it runs out, so the player asking twice
 * as it starts a song (what kind of stream, then the stream) finds it once. A song that cannot be
 * resolved is remembered as such for a minute, so the player asking again (and again, as it does
 * when a load fails) is answered at once rather than with another lookup; one song holds the
 * queue for at most one lookup before it is passed over and the queue moves on; see [passesOver].
 *
 * Ratings: while the owner is signed in to [account], it keeps its songs' ratings itself, set on
 * and read back from the account, and each song starting to play asks the account's rating of it.
 * Signed out, it keeps none, and the library keeps them on the phone as for any such source.
 */
internal class YtMusicSource(
    private val streams: AudioStreams,
    private val account: YtMusicAccount? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : MediaSource {
    override val name = NAME
    override val shelves: Set<Shelf> = emptySet()
    override val access: StateFlow<SourceAccess> = MutableStateFlow(SourceAccess(audio = false, video = false))
    override val revision: StateFlow<Int> = MutableStateFlow(0)

    private class Kept(val offer: AudioOffer, val until: Long)

    // Least used dropped first. Guarded by itself, as is [failed].
    private val kept = object : LinkedHashMap<String, Kept>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Kept>) = size > KEPT
    }

    // Songs whose lookup just failed, and until when that answer stands.
    private val failed = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) = size > KEPT
    }

    // Lookups under way, by song. Guarded by [kept].
    private val lookingUp = HashMap<String, Deferred<AudioOffer?>>()

    // Lookups run here rather than in the caller, so giving up on one returns at once even while
    // the extractor is still stuck in a read; it is interrupted and left to end on its own. Only a
    // few run at once: each is several requests, and skipping quickly through many songs would
    // otherwise send them all together and invite the service's limit on requests.
    private val lookups = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(LOOKUPS_AT_ONCE))

    override suspend fun artists(): List<Artist> = emptyList()
    override suspend fun albums(within: MediaId, limit: Int): List<Album> = emptyList()
    override suspend fun albumPage(from: Int, count: Int): List<Album> = emptyList()
    override suspend fun tracks(within: MediaId): List<Track> = emptyList()
    override suspend fun trackPage(from: Int, count: Int): List<Track> = emptyList()
    override suspend fun genres(): List<Genre> = emptyList()

    override suspend fun stream(id: MediaId): Stream? {
        if (id.source != NAME || id.kind != MediaId.Kind.Track) return null
        account?.check(id.key)
        val pending = synchronized(kept) {
            kept[id.key]?.takeIf { it.until > clock() }?.let { return Stream(it.offer.url, it.offer.headers, revision = it.offer.revision) }
            if ((failed[id.key] ?: 0) > clock()) return null
            lookingUp.getOrPut(id.key) { lookUp(id.key) }
        }
        val offer = try {
            withTimeoutOrNull(RESOLVE_MS) { pending.await() }.also { found ->
                // Given up on: the song counts as failed now, so asking again does not wait again.
                if (found == null && pending.isActive) synchronized(kept) {
                    lookingUp.remove(id.key, pending)
                    failed[id.key] = clock() + FAILED_MS
                }
            }
        } catch (e: CancellationException) {
            // The caller giving up goes on up; the lookup alone being stopped (the catalogue was
            // switched off) is only a song that cannot be played.
            currentCoroutineContext().ensureActive()
            null
        }
        return offer?.let { Stream(it.url, it.headers, revision = it.revision) }
    }

    // Starts the lookup of [videoId]'s best stream, which records its own answer, so every ask for
    // the song while it runs shares it. Null when there is none or the lookup fails in any way at
    // all: whatever the extractor throws, errors included (a library method missing on an older
    // phone, its script engine running out of stack), the song simply cannot be played now.
    private fun lookUp(videoId: String): Deferred<AudioOffer?> = lookups.async {
        try {
            val offer = try {
                withTimeoutOrNull(RESOLVE_MS) { runInterruptible { AudioChoice.best(streams.offers(videoId)) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
            synchronized(kept) {
                if (offer == null) failed[videoId] = clock() + FAILED_MS else kept[videoId] = Kept(offer, untilOf(offer.url))
            }
            offer
        } finally {
            // Only itself: a caller that gave up on it may have let a newer lookup start meanwhile.
            val self = coroutineContext.job
            synchronized(kept) { if (lookingUp[videoId] === self) lookingUp.remove(videoId) }
        }
    }

    override suspend fun cover(artwork: String, sizePx: Int): Stream? {
        if (LateAddress.artSourceOf(artwork) != NAME) return null
        val url = LateAddress.artKeyOf(artwork)?.takeIf { it.startsWith("https://") } ?: return null
        // Its covers are on the service's own hosts, only ever on the internet.
        return Stream(sized(url, sizePx), needsInternet = true)
    }

    override fun passesOver(id: MediaId) = id.source == NAME

    // A cheap look at the sign-in, as the library asks for every row it draws.
    override fun unratable(id: MediaId): Unratable? = when {
        id.kind != MediaId.Kind.Track -> Unratable.NotASong
        account?.signedIn?.value == true -> null
        else -> Unratable.KeepsNone
    }

    override val ratings: StateFlow<Ratings> get() = account?.ratings ?: NoRatings

    // Null from the account is a rating saved, so it must not fall through to "signed out".
    override suspend fun rate(id: MediaId, rating: Rating): SourceTrouble? = if (account == null) SourceTrouble.SignedOut else account.rate(id.key, rating)

    override fun loadRatings(again: Boolean) {
        account?.loadVotes(again)
    }

    /** Stops every lookup under way and any to come: the catalogue was switched off. */
    fun close() = lookups.cancel()

    // Only a found address is let go: a failed lookup stands for its minute, so a failed song is
    // passed over at once instead of being looked up again.
    override fun forgetStream(id: MediaId): Boolean = synchronized(kept) { kept.remove(id.key) != null }

    // A stream address says when it runs out in its "expire" parameter, in seconds; it is let go a
    // little before. One that does not say is kept for a short while only.
    private fun untilOf(url: String): Long {
        val expires = Regex("[?&]expire=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()?.times(1000)
        return expires?.minus(EARLY_MS)?.coerceAtMost(clock() + LONGEST_MS) ?: (clock() + SHORT_MS)
    }

    companion object {
        /** The source part of every id the catalogue hands out. */
        const val NAME = "ytmusic"

        private const val KEPT = 32
        private const val RESOLVE_MS = 30_000L
        private const val LOOKUPS_AT_ONCE = 3
        private const val EARLY_MS = 5 * 60_000L
        private const val LONGEST_MS = 5 * 60 * 60_000L
        private const val SHORT_MS = 20 * 60_000L
        private const val FAILED_MS = 60_000L

        /** A picture's address asked at about [sizePx] across, where its address says its size ("=w60-h60" or "=s60"). */
        fun sized(url: String, sizePx: Int): String =
            url.replace(Regex("=w\\d+-h\\d+")) { "=w$sizePx-h$sizePx" }.replace(Regex("=s\\d+(?=-|$)")) { "=s$sizePx" }
    }
}
