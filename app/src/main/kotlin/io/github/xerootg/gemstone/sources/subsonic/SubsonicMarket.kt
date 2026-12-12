package io.github.xerootg.gemstone.sources.subsonic

import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.LocalLibrary
import io.github.xerootg.gemstone.media.MarketAlbum
import io.github.xerootg.gemstone.media.MarketAlbumDetails
import io.github.xerootg.gemstone.media.MarketArtist
import io.github.xerootg.gemstone.media.MarketGenre
import io.github.xerootg.gemstone.media.MarketPage
import io.github.xerootg.gemstone.media.MarketProvider
import io.github.xerootg.gemstone.media.MarketResult
import io.github.xerootg.gemstone.media.MarketSong
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MusicDetails
import io.github.xerootg.gemstone.media.MusicSearch
import io.github.xerootg.gemstone.media.MusicShelves
import io.github.xerootg.gemstone.media.PageAsk
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.ServerException

/**
 * One Subsonic server as a marketplace provider, read through its [source], so answers are kept
 * and trouble is shared with the library's lists. The shelves are the server's own album lists:
 * newest added for new releases, a random handful for picks, most played for top albums, and its
 * genres. The API keeps no chart of songs across the whole library (its top songs are asked per
 * artist), so top songs are not offered; a genre's songs are. Search is the server's own.
 *
 * Every song is the library's own [track][MarketSong.track], with its late address, so playing
 * or queueing it is exactly playing it from the library. Videos and nameless artists are left
 * out after the server has counted them, so each page says where the server's next one starts.
 */
internal class SubsonicMarket(private val source: SubsonicSource, override val name: String) :
    MarketProvider, MusicShelves, MusicDetails, MusicSearch {
    override val id: String get() = source.name
    override val music: MusicShelves get() = this
    override val details: MusicDetails get() = this
    override val search: MusicSearch get() = this

    private val map get() = source.map

    override suspend fun newReleases(page: PageAsk) = albumList("newest", page)

    // A random list asked for again from an offset is another random list, so picks are one page.
    override suspend fun picks(page: PageAsk) = asked {
        val albums = if (page.from == 0) albumEntries("random", PageAsk(0, page.count)) else emptyList()
        MarketPage(albums, more = false)
    }

    override suspend fun topAlbums(page: PageAsk) = albumList("frequent", page)

    // The server sends every genre at once; the pages are cut from that, in name order.
    override suspend fun genres(page: PageAsk) = asked {
        val all = source.call("getGenres", market = true).genres?.genre.orEmpty()
            .mapNotNull(map::genre)
            .sortedBy { LocalLibrary.sortKey(it.name) }
            .map { MarketGenre(it.id.key, it.name) }
        MarketPage(all.drop(page.from).take(page.count), more = all.size > page.from + page.count)
    }

    override suspend fun genreAlbums(genre: MarketGenre, page: PageAsk) = albumList("byGenre", page, "genre" to genre.key)

    override val offersGenreSongs = true

    override suspend fun genreSongs(genre: MarketGenre, page: PageAsk) = asked {
        val size = size(page)
        val found = source.call("getSongsByGenre", "genre" to genre.key, "count" to "$size", "offset" to "${page.from}", market = true).songsByGenre?.song.orEmpty()
        MarketPage(found.filterNot { it.isVideo }.map(::songOf), more = found.size >= size, next = page.from + found.size)
    }

    override suspend fun album(key: String) = asked {
        val entry = source.call("getAlbum", "id" to key, market = true).album ?: throw notFound()
        val album = MarketAlbum(
            key = entry.id,
            title = LocalLibrary.clean(entry.name) ?: LocalLibrary.UNKNOWN,
            artist = LocalLibrary.clean(entry.artist) ?: LocalLibrary.UNKNOWN,
            artwork = map.art(entry.coverArt),
            year = entry.year?.takeIf { it > 0 },
            songCount = entry.songCount,
        )
        val songs = entry.song.filterNot { it.isVideo }
        val order = SubsonicMapping.albumOrder(songs.map(map::track)).map { it.id.key }
        val byId = songs.associateBy { it.id }
        MarketAlbumDetails(album, order.mapNotNull { byId[it] }.map(::songOf))
    }

    override suspend fun song(key: String) = asked {
        // A side call, as the library makes it: a song the server will not describe says
        // nothing about whether its lists can be read.
        songOf(source.call("getSong", "id" to key, side = true).song ?: throw notFound())
    }

    override suspend fun albums(query: String, page: PageAsk) = asked {
        val size = size(page)
        val found = search(query, "albumCount" to "$size", "albumOffset" to "${page.from}").album
        MarketPage(found.map(::albumOf), more = found.size >= size)
    }

    override suspend fun artists(query: String, page: PageAsk) = asked {
        val size = size(page)
        val found = search(query, "artistCount" to "$size", "artistOffset" to "${page.from}").artist
        val shown = found.filter { it.id.isNotBlank() }.map { MarketArtist(it.id, map.artist(it).name, map.art(it.coverArt), map.artist(it)) }
        MarketPage(shown, more = found.size >= size, next = page.from + found.size)
    }

    override suspend fun songs(query: String, page: PageAsk) = asked {
        val size = size(page)
        val found = search(query, "songCount" to "$size", "songOffset" to "${page.from}").song
        MarketPage(found.filterNot { it.isVideo }.map(::songOf), more = found.size >= size, next = page.from + found.size)
    }

    // One kind of result at a time: the counts not given are zero, so the server sends none of them.
    private suspend fun search(query: String, vararg counts: Pair<String, String>): SearchResult {
        val none = listOf("artistCount", "albumCount", "songCount").filter { kind -> counts.none { it.first == kind } }.map { it to "0" }
        return source.call("search3", "query" to query, *none.toTypedArray(), *counts, market = true).searchResult3 ?: SearchResult()
    }

    private suspend fun albumList(type: String, page: PageAsk, vararg extra: Pair<String, String>) = asked {
        val size = size(page)
        val found = albumEntries(type, PageAsk(page.from, size), *extra)
        MarketPage(found, more = found.size >= size)
    }

    private suspend fun albumEntries(type: String, page: PageAsk, vararg extra: Pair<String, String>): List<MarketAlbum> =
        source.call("getAlbumList2", "type" to type, "size" to "${page.count}", "offset" to "${page.from}", *extra, market = true)
            .albumList2?.album.orEmpty().map(::albumOf)

    private fun albumOf(entry: AlbumEntry): MarketAlbum {
        val album = map.album(entry)
        return MarketAlbum(entry.id, album.title, album.artist, album.artwork, album.year, album.trackCount)
    }

    private fun songOf(entry: SongEntry): MarketSong {
        val track = map.track(entry)
        val artistId = entry.artistId?.takeIf { it.isNotBlank() }
        return MarketSong(
            key = entry.id,
            title = track.title,
            artist = track.artist,
            album = track.album,
            artwork = track.artwork,
            albumKey = entry.albumId?.takeIf { it.isNotBlank() },
            track = track,
            artistLink = artistId?.let { Artist(map.id(MediaId.Kind.Artist, it), track.artist, 0, 0) },
        )
    }

    // The API answers at most this many at once.
    private fun size(page: PageAsk) = page.count.coerceIn(1, SubsonicSource.MAX_PAGE)

    private fun notFound() = SubsonicException(SourceTrouble.Failed, code = 70)

    // Every call answers with what it found or the one line why not; signed out it asks nothing.
    private suspend fun <T> asked(block: suspend () -> T): MarketResult<T> {
        if (!source.signedIn) return MarketResult.Refused(MarketTrouble.SignedOut)
        return try {
            MarketResult.Found(block())
        } catch (e: ServerException) {
            MarketResult.Refused(troubleOf(e.trouble))
        }
    }

    private fun troubleOf(trouble: SourceTrouble) = when (trouble) {
        SourceTrouble.SignedOut, SourceTrouble.WrongSignIn -> MarketTrouble.SignedOut
        SourceTrouble.Offline -> MarketTrouble.Offline
        SourceTrouble.Unreachable -> MarketTrouble.Unreachable
        SourceTrouble.Untrusted -> MarketTrouble.Untrusted
        SourceTrouble.Failed -> MarketTrouble.Failed
    }
}
