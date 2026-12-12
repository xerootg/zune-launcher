package io.github.xerootg.gemstone.sources.ytmusic

import io.github.xerootg.gemstone.media.ArtistLookup
import io.github.xerootg.gemstone.media.ArtistNames
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.LocalLibrary
import io.github.xerootg.gemstone.media.MarketAlbum
import io.github.xerootg.gemstone.media.MarketAlbumDetails
import io.github.xerootg.gemstone.media.MarketArtist
import io.github.xerootg.gemstone.media.MarketArtistDetails
import io.github.xerootg.gemstone.media.MarketGenre
import io.github.xerootg.gemstone.media.MarketMix
import io.github.xerootg.gemstone.media.MarketPage
import io.github.xerootg.gemstone.media.MarketPicture
import io.github.xerootg.gemstone.media.MarketProvider
import io.github.xerootg.gemstone.media.MarketResult
import io.github.xerootg.gemstone.media.MarketSong
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.MusicDetails
import io.github.xerootg.gemstone.media.MusicLibrary
import io.github.xerootg.gemstone.media.MusicMixes
import io.github.xerootg.gemstone.media.MusicSearch
import io.github.xerootg.gemstone.media.MusicShelves
import io.github.xerootg.gemstone.media.PageAsk
import io.github.xerootg.gemstone.media.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * YouTube Music's public catalogue as a marketplace provider, used anonymously. New releases are
 * its new albums; picks are the albums and playlists of its home page's first shelf, its own pick,
 * and playlists the playlists on the shelves after it; top songs are its charts for the phone's
 * country. Its genres are its moods and genres, each of which
 * lists the albums and playlists on its page. It keeps no chart of albums, so top albums say they
 * are not offered, and a genre lists no songs of its own. Search finds songs, albums, artists and
 * playlists; an artist is never in the owner's library, so their row stays greyed.
 *
 * An artist is looked up by name for the library's artist page: searched for among its artists,
 * and only when exactly one has that name is their page read, for what is said of them, their
 * picture, their albums and singles, their best-known songs and artists like them.
 *
 * Every shelf is one answer from the service, cut into pages here; search reads on with the
 * tokens the service hands out. An answer that does not look as expected says the provider needs
 * an update, rather than that something went wrong.
 *
 * Signed in to [account], the home page and its shelves (the owner's own picks and mixes), album
 * and playlist pages, songs and mixes are asked for with the owner's session, and the owner's
 * library is offered: liked songs, playlists, saved albums and followed artists. Charts, new
 * releases, genres, search and artist lookups stay anonymous, so nothing kept from them belongs
 * to the account.
 *
 * A mix is the radio queue the service builds from a song or an artist, read on a piece at a time
 * with the token each piece hands out.
 */
internal class YtMusicMarket(
    private val client: YtMusicClient,
    private val account: YtMusicAccount? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : MarketProvider, MusicShelves, MusicDetails, MusicSearch, ArtistLookup, MusicLibrary, MusicMixes {
    override val id = YtMusicSource.NAME
    override val name = NAME
    override val music: MusicShelves get() = this
    override val details: MusicDetails get() = this
    override val search: MusicSearch get() = this
    override val artistLookup: ArtistLookup get() = this
    override val library: MusicLibrary? get() = if (account != null) this else null
    override val mixes: MusicMixes get() = this
    override val offersPlaylists = true
    override val searchesPlaylists = true

    override suspend fun newReleases(page: PageAsk) = asked {
        cut(YtMusicParser.newReleases(client.browse(YtMusicInterface.NEW_RELEASES)).map(::albumOf), page)
    }

    override suspend fun picks(page: PageAsk) = asked {
        cut(openable(home().firstOrNull { shelf -> openable(shelf).isNotEmpty() }.orEmpty()).map(::albumOf), page)
    }

    override suspend fun playlists(page: PageAsk) = asked {
        val shelves = home()
        val first = shelves.indexOfFirst { shelf -> openable(shelf).isNotEmpty() }
        val rest = shelves.filterIndexed { index, _ -> index != first }.flatten()
        cut(openable(rest).filter { it.kind == YtCollection.Kind.Playlist }.map(::albumOf), page)
    }

    override suspend fun topSongs(page: PageAsk) = asked {
        cut(YtMusicParser.charts(client.browse(YtMusicInterface.CHARTS)).map(::songOf), page)
    }

    override suspend fun genres(page: PageAsk) = asked {
        val all = YtMusicParser.genres(client.browse(YtMusicInterface.MOODS_AND_GENRES)).distinctBy { it.browseId to it.params }
        cut(all.map { MarketGenre(genreKey(it.browseId, it.params), it.name) }, page)
    }

    override suspend fun genreAlbums(genre: MarketGenre, page: PageAsk) = asked {
        val (browseId, params) = genreParts(genre.key)
        val found = YtMusicParser.shelfItems(client.browse(browseId, params)).filterIsInstance<YtCollection>()
        cut(found.filter { it.kind != YtCollection.Kind.Artist }.distinctBy { it.browseId }.map(::albumOf), page)
    }

    override suspend fun album(key: String) = asked {
        // Read on as far as one list inside a thing goes anywhere.
        val page = client.wholeCollection(key, signed = true)
        val listed = page.songs.items
        // An album's own rows carry no picture, so each of its songs takes the album's cover and
        // shows it wherever it is played. A playlist's songs have pictures of their own.
        val cover = page.collection.thumbnail.takeIf { page.collection.kind == YtCollection.Kind.Album }
        MarketAlbumDetails(albumOf(page.collection, listed.size), listed.map { songOf(it.copy(thumbnail = it.thumbnail ?: cover)) })
    }

    override suspend fun song(key: String) = asked { songOf(YtMusicParser.song(client.next(key, signed = true), key)) }

    override suspend fun albums(query: String, page: PageAsk) =
        searched(query, YtMusicInterface.SEARCH_ALBUMS, page) { (it as? YtCollection)?.takeIf { c -> c.kind == YtCollection.Kind.Album }?.let(::albumOf) }

    override suspend fun artists(query: String, page: PageAsk) =
        searched(query, YtMusicInterface.SEARCH_ARTISTS, page) { item ->
            (item as? YtCollection)?.takeIf { it.kind == YtCollection.Kind.Artist }?.let { MarketArtist(it.browseId, it.title, art(it.thumbnail)) }
        }

    override suspend fun songs(query: String, page: PageAsk) =
        searched(query, YtMusicInterface.SEARCH_SONGS, page) { (it as? YtSong)?.let(::songOf) }

    override suspend fun playlists(query: String, page: PageAsk) =
        searched(query, YtMusicInterface.SEARCH_PLAYLISTS, page) { (it as? YtCollection)?.takeIf { c -> c.kind == YtCollection.Kind.Playlist }?.let(::albumOf) }

    override suspend fun artist(name: String) = asked {
        val page = artistPage(name) ?: return@asked null
        MarketArtistDetails(
            name = page.name,
            description = page.description,
            pictures = page.pictures.mapNotNull(::art).takeIf { it.isNotEmpty() }?.let { listOf(MarketPicture(it)) }.orEmpty(),
            related = page.related.map { MarketArtist(it.browseId, it.title, art(it.thumbnail)) },
            // The artist's own shelves name no artist on their tiles.
            albums = page.albums.map { albumOf(it).let { album -> if (album.artist.isBlank()) album.copy(artist = page.name) else album } },
            songs = page.songs.map(::songOf),
        )
    }

    // The page of the one artist named [name], or null when none or several have that name.
    private suspend fun artistPage(name: String): YtArtistPage? {
        val first = client.search(name, YtMusicInterface.SEARCH_ARTISTS) { YtMusicParser.search(it, more = false) }
        var found = artistsIn(first.items)
        // Results come best match first, so a second artist of the same name sits near the top:
        // when this page has one and more follow, the next page is read too before choosing.
        if (first.more != null && found.any { ArtistNames.same(name, it.title) }) {
            found = found + artistsIn(client.searchMore(first.more) { YtMusicParser.search(it, more = true) }.items)
        }
        val match = ArtistNames.pick(name, found) { it.title } ?: return null
        val page = client.browse(match.browseId, YtMusicParser::artist)
        // The page must be the artist searched for, not one the search row merely led to.
        return page.takeIf { ArtistNames.same(name, it.name) }
    }

    // Mixes are asked for with the owner's session where there is one, so they are the owner's
    // own; without one they are anyone's. Finding what to seed them with stays anonymous, as
    // search and artist lookups do.

    override suspend fun songMix(key: String) = asked { mixOf(client.mix(key, YtMusicInterface.SONG_MIX_PREFIX + key, null, signed = true)) }

    /**
     * A song from elsewhere is searched for by its title and artist, and only a song of the same
     * title by the same artist under [ArtistNames] seeds the mix. Several such are versions of one
     * song by one artist, unlike two artists of one name, so the first, the service's best, is taken.
     */
    override suspend fun matchedSongMix(title: String, artist: String): MarketResult<MarketMix?> {
        // An untagged artist or song is no one in particular: nothing is asked.
        if (ArtistNames.placeholder(artist) || ArtistNames.normalise(title).isEmpty()) return MarketResult.Found(null)
        val found = asked {
            client.search("$title $artist", YtMusicInterface.SEARCH_SONGS) { YtMusicParser.search(it, more = false) }.items
                .filterIsInstance<YtSong>().firstOrNull { ArtistNames.same(title, it.title) && ArtistNames.same(artist, it.artist) }
        }
        val match = when (found) {
            is MarketResult.Refused -> return found
            is MarketResult.Found -> found.value ?: return MarketResult.Found(null)
        }
        return songMix(match.videoId)
    }

    override suspend fun artistMix(name: String): MarketResult<MarketMix?> {
        if (ArtistNames.placeholder(name)) return MarketResult.Found(null)
        val page = when (val found = asked { artistPage(name) }) {
            is MarketResult.Refused -> return found
            is MarketResult.Found -> found.value ?: return MarketResult.Found(null)
        }
        // Known, but their page offers no mix.
        val radio = page.radio ?: return MarketResult.Refused(MarketTrouble.NotOffered)
        return asked { mixOf(client.mix(radio.videoId, radio.playlistId, radio.params, signed = true)) }
    }

    override suspend fun moreMix(token: String) = asked { mixOf(client.mixMore(token, signed = true)) }

    // A piece of a mix, each song once, as the queue takes them.
    private fun mixOf(answer: JsonObject) = YtMusicParser.mix(answer).let { piece ->
        MarketMix(piece.items.distinctBy { it.videoId }.mapNotNull { songOf(it).track }, piece.more)
    }

    private fun artistsIn(items: List<YtItem>) = items.filterIsInstance<YtCollection>().filter { it.kind == YtCollection.Kind.Artist }

    private suspend fun home(): List<List<YtItem>> = YtMusicParser.shelves(client.browse(YtMusicInterface.HOME, signed = true))

    override val offered: StateFlow<Boolean> get() = account?.signedIn ?: NotSignedIn
    override val revision: StateFlow<Int> get() = account?.revision ?: NoRevision

    // The account's liked music playlist; the account drops the kept copy whenever a rating is set.
    override suspend fun likedSongs(page: PageAsk) = mine { cut(client.wholeCollection(YtMusicInterface.LIKED_MUSIC, signed = true).songs.items.map(::songOf), page) }

    override suspend fun savedPlaylists(page: PageAsk) = mine {
        cut(openable(libraryOf(YtMusicInterface.LIBRARY_PLAYLISTS)).filter { it.kind == YtCollection.Kind.Playlist }.map(::albumOf), page)
    }

    override suspend fun savedAlbums(page: PageAsk) = mine {
        cut(openable(libraryOf(YtMusicInterface.LIBRARY_ALBUMS)).filter { it.kind == YtCollection.Kind.Album }.map(::albumOf), page)
    }

    override suspend fun followedArtists(page: PageAsk) = mine {
        val found = libraryOf(YtMusicInterface.LIBRARY_ARTISTS).filterIsInstance<YtCollection>().filter { it.kind == YtCollection.Kind.Artist }.distinctBy { it.browseId }
        cut(found.map { MarketArtist(it.browseId, it.title, art(it.thumbnail)) }, page)
    }

    // One list of the owner's library, read on as far as one list inside a thing goes anywhere.
    private suspend fun libraryOf(browseId: String): List<YtItem> {
        var page = YtMusicParser.library(client.browse(browseId, signed = true))
        val items = page.items.toMutableList()
        var reads = 0
        while (items.size < MediaSource.WITHIN_LIMIT && reads++ < MORE_READS) {
            val token = page.more?.takeIf { page.items.isNotEmpty() } ?: break
            page = YtMusicParser.libraryMore(client.browseMore(token, signed = true))
            items += page.items
        }
        return items.take(MediaSource.WITHIN_LIMIT)
    }

    // The library answers only while signed in; signed out it says so, rather than show what anyone sees.
    private suspend fun <T> mine(block: suspend () -> T): MarketResult<T> =
        if (account?.signedIn?.value == true) asked(block) else MarketResult.Refused(MarketTrouble.SignedOut)

    /** Lets every search read so far go: the session came or went. */
    fun forget() = synchronized(searches) { searches.clear() }

    // The albums and playlists among [items], each once: what opens as an album page.
    private fun openable(items: List<YtItem>): List<YtCollection> =
        items.filterIsInstance<YtCollection>().filter { it.kind != YtCollection.Kind.Artist }.distinctBy { it.browseId }

    // What one search has read so far and the token for the rest, kept in memory only and for as
    // long as an answer is, so reading on asks for the next piece rather than starting again.
    private class Searched(val at: Long, val items: MutableList<YtItem>, var more: String?)

    // Least used dropped first. Guarded by itself; each search is read on under its own lock.
    private val searches = object : LinkedHashMap<String, Searched>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Searched>) = size > SEARCHES
    }

    // A search holds the lock its key falls on while it reads, so asks for the same search wait
    // for one another while the sections of one search page (songs, albums, ...) read side by side.
    private val searching = Array(SEARCHES) { Mutex() }

    // The items of one kind found for [query] from place [page.from], reading on from the service
    // as far as the page needs. Items of other kinds the service mixed in are dropped, so the
    // places are in the service's count and each page says where the next starts.
    private suspend fun <T> searched(query: String, params: String, page: PageAsk, shown: (YtItem) -> T?) = asked {
        val key = "$params\n$query"
        searching[Math.floorMod(key.hashCode(), SEARCHES)].withLock {
            val found = synchronized(searches) { searches[key]?.takeIf { clock() - it.at < YtMusicClient.KEEP_MS } }
                ?: YtMusicParser.search(client.search(query, params), more = false)
                    .let { Searched(clock(), it.items.toMutableList(), it.more) }.also { synchronized(searches) { searches[key] = it } }
            var reads = 0
            while (found.items.size < page.from + page.count && reads++ < MORE_READS) {
                val token = found.more ?: break
                val more = YtMusicParser.search(client.searchMore(token), more = true)
                found.items += more.items
                found.more = more.more.takeIf { more.items.isNotEmpty() }
            }
            val window = found.items.drop(page.from).take(page.count)
            MarketPage(window.mapNotNull(shown), more = found.items.size > page.from + page.count || found.more != null, next = page.from + window.size)
        }
    }

    private fun <T> cut(all: List<T>, page: PageAsk) = MarketPage(all.drop(page.from).take(page.count), more = all.size > page.from + page.count)

    private fun albumOf(item: YtCollection, songCount: Int = 0) = MarketAlbum(
        key = item.browseId,
        title = LocalLibrary.clean(item.title) ?: LocalLibrary.UNKNOWN,
        artist = LocalLibrary.clean(item.credit) ?: "",
        artwork = art(item.thumbnail),
        year = item.year,
        songCount = songCount,
    )

    private fun songOf(song: YtSong): MarketSong {
        val id = MediaId(YtMusicSource.NAME, MediaId.Kind.Track, song.videoId)
        val title = LocalLibrary.clean(song.title) ?: LocalLibrary.UNKNOWN
        val artist = LocalLibrary.clean(song.artist) ?: LocalLibrary.UNKNOWN
        val artwork = art(song.thumbnail)
        val track = Track(
            id = id,
            title = title,
            artist = artist,
            artistId = null,
            album = song.album,
            albumId = null,
            disc = null,
            trackNumber = null,
            durationMs = song.durationMs,
            artwork = artwork,
            uri = LateAddress.media(id),
        )
        return MarketSong(song.videoId, title, artist, song.album, artwork, albumKey = song.albumId, track = track)
    }

    // Pictures go through the source, so nothing is fetched from the service once it is switched off.
    private fun art(url: String?): String? = url?.let { LateAddress.art(YtMusicSource.NAME, it) }

    // Every call answers with what it found or the one line why not.
    private suspend fun <T> asked(block: suspend () -> T): MarketResult<T> = try {
        MarketResult.Found(block())
    } catch (e: YtMusicException) {
        MarketResult.Refused(
            when (e.kind) {
                YtMusicException.Kind.Offline -> MarketTrouble.Offline
                YtMusicException.Kind.Unreachable -> MarketTrouble.Unreachable
                YtMusicException.Kind.Untrusted -> MarketTrouble.Untrusted
                YtMusicException.Kind.Refused -> MarketTrouble.Failed
                YtMusicException.Kind.Changed -> MarketTrouble.NeedsUpdate
                YtMusicException.Kind.SignedOut -> MarketTrouble.SignedOut
            },
        )
    }

    companion object {
        const val NAME = "YouTube Music"

        private val NotSignedIn: StateFlow<Boolean> = MutableStateFlow(false)
        private val NoRevision: StateFlow<Int> = MutableStateFlow(0)

        private const val SEARCHES = 8
        private const val MORE_READS = 4

        // A genre is browsed by an id and its parameters; its key carries both. Neither holds a newline.
        fun genreKey(browseId: String, params: String?) = if (params == null) browseId else "$browseId\n$params"

        fun genreParts(key: String): Pair<String, String?> = key.substringBefore('\n') to key.substringAfter('\n', "").ifEmpty { null }
    }
}
