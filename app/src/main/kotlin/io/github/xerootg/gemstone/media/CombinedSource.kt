package io.github.xerootg.gemstone.media

import io.github.xerootg.gemstone.net.Identity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One source as the combined library knows it, with the name the owner sees for it and, for a
 * saved account's source, who that account was when the source was made ([identity]).
 */
class LabelledSource(val source: MediaSource, val label: String, val identity: Identity? = null)

/**
 * A source that cannot give its content now: the name the owner knows it by, why, and what it
 * lists. [source] is its [MediaSource.name], so a page about one item can find its source's trouble.
 */
data class SourceProblem(val label: String, val trouble: SourceTrouble, val shelves: Set<Shelf>, val source: String, val keptAt: Long? = null)

/**
 * Every source at once, as one [MediaSource]: the phone's own music and every signed-in
 * server. Lists of everything are merged in name order; anything asked about one item goes to
 * the source named in its id, so screens and the player never need to know where an item
 * came from.
 *
 * It is a source itself so that screens that worked with the phone's library alone work
 * unchanged with all of them.
 *
 * A song's rating goes to its own source when that keeps ratings, and otherwise to [phone],
 * which keeps them on the phone by the song's id ([ratingKeeper]); without one such a song
 * cannot be rated.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CombinedSource(private val entries: StateFlow<List<LabelledSource>>, private val phone: MediaSource? = null) : MediaSource {
    override val name = "all"

    private val _shelves = MutableStateFlow<Set<Shelf>>(emptySet())

    /** Every kind of thing some source lists; follows sources being added and removed. */
    val offered: StateFlow<Set<Shelf>> = _shelves

    /** Like [offered], but read from the sources as they are this moment rather than once it has caught up. */
    override val shelves: Set<Shelf> get() = entries.value.flatMapTo(HashSet()) { it.source.shelves }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The names of the sources there are now; follows sources being added and removed. */
    val names: StateFlow<Set<String>> = entries.map(::namesOf).stateIn(scope, SharingStarted.Eagerly, namesOf(entries.value))

    private val _revision = MutableStateFlow(0)
    override val revision: StateFlow<Int> = _revision

    private val _access = MutableStateFlow(SourceAccess(audio = false, video = false))

    /** Music can be read when any source has it; [SourceAccess.trouble] is left to [troubles]. */
    override val access: StateFlow<SourceAccess> = _access

    private val _troubles = MutableStateFlow<List<SourceProblem>>(emptyList())

    /** Each source that cannot give its content now; a screen shows those that list what it shows. */
    val troubles: StateFlow<List<SourceProblem>> = _troubles

    private val _withMusic = MutableStateFlow<Set<String>>(emptySet())

    /** The names of the sources that have any music; see [labelOf]. */
    val withMusic: StateFlow<Set<String>> = _withMusic

    private val _anyMusic = MutableStateFlow<Boolean?>(null)

    /** Whether any source has music, from the same question as [withMusic]; null until first answered. */
    val anyMusic: StateFlow<Boolean?> = _anyMusic

    private val _musicReadable = MutableStateFlow<Boolean?>(null)

    /**
     * Whether any source that lists music can be read right now: the phone's with access granted,
     * or a music server in no trouble. Without one, an empty library says nothing about the music
     * there is. Null until the sources have said.
     */
    val musicReadable: StateFlow<Boolean?> = _musicReadable

    private val _musicTrouble = MutableStateFlow(false)

    /** Whether any source that lists music is in trouble, such as a music server that is down. */
    val musicTrouble: StateFlow<Boolean> = _musicTrouble

    private val _ratings = MutableStateFlow(Ratings.None)

    /** Every source's ratings at once, each track looked up in the source named in its id. */
    override val ratings: StateFlow<Ratings> = _ratings

    @Volatile
    private var albumPages = MergedPages<Album>(emptyList(), Album::title)

    @Volatile
    private var trackPages = MergedPages<Track>(emptyList(), Track::title)

    @Volatile
    private var videoPages = emptyMap<Shelf, MergedPages<Video>>()

    @Volatile
    private var showPages = MergedPages<Series>(emptyList(), Series::sortName)

    @Volatile
    private var bookPages = MergedPages<Book>(emptyList(), Book::sortName)

    @Volatile
    private var podcastPages = MergedPages<Podcast>(emptyList(), Podcast::sortName)

    init {
        scope.launch {
            // Any source's content changing starts the merged lists over. Which sources have
            // music is asked again each time; a newer change drops an older question unanswered,
            // so answers cannot land out of order.
            var asking: Job? = null
            entries.flatMapLatest { list ->
                if (list.isEmpty()) flowOf(list) else combine(list.map { it.source.revision }) { list }
            }.collect { list ->
                albumPages = MergedPages(list.map { e -> { from: Int, count: Int -> e.source.albumPage(from, count) } }, Album::title)
                trackPages = MergedPages(list.map { e -> { from: Int, count: Int -> e.source.trackPage(from, count) } }, Track::title)
                videoPages = VIDEO_SHELVES.associateWith { shelf ->
                    MergedPages(list.map { e -> { from: Int, count: Int -> e.source.videoPage(shelf, from, count) } }, Video::sortName)
                }
                showPages = MergedPages(list.map { e -> { from: Int, count: Int -> e.source.showPage(from, count) } }, Series::sortName)
                bookPages = MergedPages(list.map { e -> { from: Int, count: Int -> e.source.bookPage(from, count) } }, Book::sortName)
                podcastPages = MergedPages(list.map { e -> { from: Int, count: Int -> e.source.podcastPage(from, count) } }, Podcast::sortName)
                _revision.value += 1
                asking?.cancel()
                asking = launch {
                    val found = list.filter { it.source.trackPage(0, 1).isNotEmpty() }.mapTo(HashSet()) { it.source.name }
                    _withMusic.value = found
                    _anyMusic.value = found.isNotEmpty()
                }
            }
        }
        scope.launch {
            entries.collect { _shelves.value = shelves }
        }
        scope.launch {
            entries.flatMapLatest { list ->
                if (list.isEmpty()) flowOf(emptyList()) else combine(list.map { e -> e.source.access.map { e to it } }) { it.toList() }
            }.collect { states ->
                _access.value = SourceAccess(
                    audio = states.any { it.second.audio },
                    video = states.any { it.second.video },
                    videoLimited = states.any { it.second.videoLimited },
                )
                _musicReadable.value = states.any { (entry, access) -> Shelf.Music in entry.source.shelves && access.audio && access.trouble == null }
                _musicTrouble.value = states.any { (entry, access) -> Shelf.Music in entry.source.shelves && access.trouble != null }
                _troubles.value = states.mapNotNull { (entry, access) ->
                    access.trouble?.let { SourceProblem(entry.label, it, entry.source.shelves, entry.source.name, access.keptAt) }
                }
            }
        }
        scope.launch {
            // A new list of sources is also a new answer to [unratable], so it always gives a
            // new value. Each source reads its ratings as it joins, so a server signed in to
            // later has them without waiting for a screen to ask; one already read is not asked.
            entries.flatMapLatest { list ->
                val keepers = (list.map { it.source } + listOfNotNull(phone)).distinct()
                keepers.forEach { it.loadRatings(again = false) }
                if (keepers.isEmpty()) flowOf(Unit) else combine(keepers.map { it.ratings }) { }
            }.collect { _ratings.update { ratingsNow() } }
        }
    }

    // Built from each source's latest ratings, so it can be brought up to date at once after a
    // rating as well as whenever a source's ratings change. Set through update, which builds again
    // when another thread set it meanwhile, so an older build never lands last.
    private fun ratingsNow(): Ratings {
        val bySource = entries.value.associate { it.source.name to (it.source to it.source.ratings.value) }
        val onPhone = phone?.ratings?.value
        return Ratings { id ->
            val (own, held) = bySource[id.source] ?: return@Ratings Rating.Neutral
            // Asked on every lookup, so a source's unratable must stay a cheap check of the id
            // and its own state: a song row reads this for every row it draws.
            when (ratingKeeper(id, own.unratable(id))) {
                RatingKeeper.Source -> held[id]
                RatingKeeper.Phone -> onPhone?.get(id) ?: Rating.Neutral
                RatingKeeper.None -> Rating.Neutral
            }
        }
    }

    // Where the rating of [id] from [own] is kept, or null where it cannot be.
    private fun keeperOf(id: MediaId, own: MediaSource): MediaSource? = when (ratingKeeper(id, own.unratable(id))) {
        RatingKeeper.Source -> own
        RatingKeeper.Phone -> phone
        RatingKeeper.None -> null
    }

    /**
     * What to call the source of [id] beside the item, or null when there is no need: only
     * once two or more sources have music is there anything to tell apart.
     */
    fun labelOf(id: MediaId, withMusic: Set<String> = _withMusic.value): String? =
        if (withMusic.size < 2) null else entries.value.firstOrNull { it.source.name == id.source }?.label

    private fun namesOf(list: List<LabelledSource>): Set<String> = list.mapTo(HashSet()) { it.source.name }

    private fun sourceOf(name: String): MediaSource? = entries.value.firstOrNull { it.source.name == name }?.source

    /**
     * Who the account the source named [name] was made for is, as the library lists it now: the
     * same list [rate] sends through, so what is sent as an identity goes through the source made
     * for it. Null for a source that is no account's, or not listed.
     */
    fun identityOf(name: String): Identity? = entries.value.firstOrNull { it.source.name == name }?.identity

    private suspend fun <T> fromAll(ask: suspend MediaSource.() -> List<T>): List<T> = coroutineScope {
        entries.value.map { async { it.source.ask() } }.awaitAll().flatten()
    }

    override suspend fun artists() = fromAll { artists() }.sortedBy { LocalLibrary.sortKey(it.name) }

    override suspend fun albums(within: MediaId, limit: Int) = sourceOf(within.source)?.albums(within, limit).orEmpty()

    override suspend fun albumPage(from: Int, count: Int) = albumPages.get(from, count)

    override suspend fun tracks(within: MediaId) = sourceOf(within.source)?.tracks(within).orEmpty()

    override suspend fun trackPage(from: Int, count: Int) = trackPages.get(from, count)

    override suspend fun genres() = fromAll { genres() }.sortedBy { LocalLibrary.sortKey(it.name) }

    override suspend fun videoPage(shelf: Shelf, from: Int, count: Int) = videoPages[shelf]?.get(from, count).orEmpty()

    override suspend fun showPage(from: Int, count: Int) = showPages.get(from, count)

    override suspend fun seasons(show: MediaId) = sourceOf(show.source)?.seasons(show).orEmpty()

    override suspend fun videos(within: MediaId) = sourceOf(within.source)?.videos(within).orEmpty()

    override suspend fun video(id: MediaId) = sourceOf(id.source)?.video(id)

    override suspend fun bookPage(from: Int, count: Int) = bookPages.get(from, count)

    override suspend fun podcastPage(from: Int, count: Int) = podcastPages.get(from, count)

    override suspend fun book(id: MediaId) = sourceOf(id.source)?.book(id)

    override suspend fun episodes(podcast: MediaId) = sourceOf(podcast.source)?.episodes(podcast).orEmpty()

    override suspend fun chapters(item: MediaId) = sourceOf(item.source)?.chapters(item).orEmpty()

    override suspend fun stream(id: MediaId) = sourceOf(id.source)?.stream(id)

    override fun passesOver(id: MediaId) = sourceOf(id.source)?.passesOver(id) == true

    override fun forgetStream(id: MediaId) = sourceOf(id.source)?.forgetStream(id) == true

    override suspend fun cover(artwork: String, sizePx: Int) =
        LateAddress.artSourceOf(artwork)?.let(::sourceOf)?.cover(artwork, sizePx)

    override fun knowsArtists(id: MediaId) = sourceOf(id.source)?.knowsArtists(id) == true

    override suspend fun artistInfo(id: MediaId) = sourceOf(id.source)?.artistInfo(id)

    override suspend fun resumeMs(id: MediaId) = sourceOf(id.source)?.resumeMs(id)

    override fun freshen(shelf: Shelf, force: Boolean) {
        entries.value.forEach { it.source.freshen(shelf, force) }
    }

    override suspend fun played(id: MediaId) {
        sourceOf(id.source)?.played(id)
    }

    override suspend fun report(id: MediaId, report: PlayReport) {
        sourceOf(id.source)?.report(id, report)
    }

    /** A song whose account has been removed since it was listed counts as signed out. */
    override fun unratable(id: MediaId): Unratable? {
        if (id.kind != MediaId.Kind.Track) return Unratable.NotASong
        val source = sourceOf(id.source) ?: return Unratable.SignedOut
        val keeper = keeperOf(id, source) ?: return source.unratable(id)
        return keeper.unratable(id)
    }

    /** A track whose source has since been signed out of goes nowhere, and says so. */
    override suspend fun rate(id: MediaId, rating: Rating): SourceTrouble? {
        val keeper = sourceOf(id.source)?.let { keeperOf(id, it) } ?: return SourceTrouble.SignedOut
        return keeper.rate(id, rating).also { _ratings.update { ratingsNow() } }
    }

    /**
     * Rates [id] through the source listed for it, read once with who it was made for, so a
     * rating is never sent through a source built for anyone but [sentAs]; one listed with no
     * identity (the phone's, a catalogue) rates as [rate] does.
     */
    override suspend fun rate(id: MediaId, rating: Rating, sentAs: Identity): SourceTrouble? {
        val entry = entries.value.firstOrNull { it.source.name == id.source } ?: return SourceTrouble.SignedOut
        if (entry.identity != null && entry.identity != sentAs) return SourceTrouble.SignedOut
        val keeper = keeperOf(id, entry.source) ?: return SourceTrouble.SignedOut
        return keeper.rate(id, rating).also { _ratings.update { ratingsNow() } }
    }

    override fun loadRatings(again: Boolean) {
        (entries.value.map { it.source } + listOfNotNull(phone)).distinct().forEach { it.loadRatings(again) }
    }

    private companion object {
        // The shelves listed as plain videos; television is listed as shows.
        val VIDEO_SHELVES = listOf(Shelf.Films, Shelf.Clips)
    }
}
