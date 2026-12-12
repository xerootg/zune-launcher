package io.github.xerootg.gemstone.offline

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Book
import io.github.xerootg.gemstone.media.Episode
import io.github.xerootg.gemstone.media.LocalLibrary
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.Playable
import io.github.xerootg.gemstone.media.Podcast
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.media.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * A source whose lists, while it cannot be reached (the phone offline, or the server down), show
 * what is kept of it rather than nothing: its kept songs, albums and playlists, books, podcasts
 * and episodes, under their own ids, so they open and play as the source's own do. Whenever the
 * source answers, its own answer is what shows. Everything else is the source's.
 */
internal class KeptFallback(private val inner: MediaSource, private val book: StateFlow<KeptBook>, private val online: StateFlow<Boolean>) : MediaSource by inner, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _revision = MutableStateFlow(0)

    /** The source's own changes, and what is kept or the connection changing, which can change the fallback. */
    override val revision: StateFlow<Int> = _revision

    init {
        // What is kept, without why a download last failed: a large album failing item by item
        // would otherwise reload every list on show from the network each time.
        val listed = book.map { kept -> kept.groups to kept.items.mapValues { it.value.copy(failure = null) } }.distinctUntilChanged()
        scope.launch { combine(inner.revision, listed, online) { _, _, _ -> }.collect { _revision.value += 1 } }
    }

    override fun close() = scope.cancel()

    // Only when the source cannot be reached: one that turned the sign-in down shows why, as before.
    private fun cut() = !online.value || inner.access.value.trouble.let { it == SourceTrouble.Unreachable || it == SourceTrouble.Offline }

    private fun mine(): List<KeptItem> = book.value.items.values.filter { it.mediaId?.source == inner.name }

    private inline fun <reified T : Playable> keptOf(): List<T> = mine().mapNotNull { it.playable() as? T }

    private fun groupsOf(kind: MediaId.Kind): List<Pair<MediaId, KeptGroup>> =
        book.value.groups.values.mapNotNull { g -> MediaId.decode(g.key)?.takeIf { it.source == inner.name && it.kind == kind }?.let { it to g } }

    private fun membersOf(key: String): List<Playable> {
        val kept = book.value
        return kept.groups[key]?.members.orEmpty().mapNotNull { kept.items[it]?.playable() }
    }

    private suspend fun <T> or(own: suspend () -> List<T>, kept: () -> List<T>): List<T> {
        val answer = own()
        return if (answer.isEmpty() && cut()) kept() else answer
    }

    private fun <T> List<T>.page(from: Int, count: Int) = drop(from).take(count)

    override suspend fun artists() = or({ inner.artists() }) {
        keptOf<Track>().filter { it.artistId != null }.groupBy { it.artistId!! }
            .map { (id, songs) -> Artist(id, songs.first().artist, songs.mapNotNull { it.albumId }.distinct().size, songs.size) }
            .sortedBy { LocalLibrary.sortKey(it.name) }
    }

    override suspend fun albumPage(from: Int, count: Int) = or({ inner.albumPage(from, count) }) {
        groupsOf(MediaId.Kind.Album).map { (id, g) -> Album(id, g.title, g.subtitle, null, g.members.size, g.artwork) }
            .sortedBy { LocalLibrary.sortKey(it.title) }.page(from, count)
    }

    override suspend fun albums(within: MediaId, limit: Int) = or({ inner.albums(within, limit) }) {
        val held = keptOf<Track>().filter { it.artistId == within }.mapNotNull { it.albumId }.toSet()
        groupsOf(MediaId.Kind.Album).filter { it.first in held }.map { (id, g) -> Album(id, g.title, g.subtitle, null, g.members.size, g.artwork) }.take(limit)
    }

    override suspend fun tracks(within: MediaId) = or({ inner.tracks(within) }) {
        if (book.value.groups.containsKey(within.encoded)) membersOf(within.encoded).filterIsInstance<Track>()
        else keptOf<Track>().filter { it.artistId == within || it.albumId == within }
    }

    override suspend fun trackPage(from: Int, count: Int) = or({ inner.trackPage(from, count) }) {
        keptOf<Track>().sortedBy { LocalLibrary.sortKey(it.title) }.page(from, count)
    }

    override suspend fun bookPage(from: Int, count: Int) = or({ inner.bookPage(from, count) }) {
        keptOf<Book>().sortedBy { LocalLibrary.sortKey(it.sortName) }.page(from, count)
    }

    override suspend fun book(id: MediaId): Book? = inner.book(id) ?: if (cut()) keptOf<Book>().firstOrNull { it.id == id } else null

    override suspend fun podcastPage(from: Int, count: Int) = or({ inner.podcastPage(from, count) }) {
        groupsOf(MediaId.Kind.Podcast).map { (id, g) -> Podcast(id, g.title, g.subtitle, g.members.size, g.artwork) }
            .sortedBy { LocalLibrary.sortKey(it.sortName) }.page(from, count)
    }

    override suspend fun episodes(podcast: MediaId) = or({ inner.episodes(podcast) }) { membersOf(podcast.encoded).filterIsInstance<Episode>() }
}
