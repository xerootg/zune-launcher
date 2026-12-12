package io.github.xerootg.gemstone.media

import io.github.xerootg.gemstone.net.OFFLINE
import io.github.xerootg.gemstone.net.UNREACHABLE_WORD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A catalogue the marketplace shows: a place to discover music and apps. Each provider has an
 * [id], unique among providers, and the [name] the owner knows it by, which heads its part of
 * every shelf. What it can do is a set of capabilities, each of which may be absent; within one,
 * any call it does not answer says [MarketTrouble.NotOffered], which is the default.
 *
 * Every call is a suspending call that stops when its caller is cancelled (a page left, a row
 * scrolled away) and never throws for ordinary trouble: it answers with what it found or with
 * the one reason it could not. Long lists are asked for a [PageAsk] at a time.
 *
 * Anything that can be played resolves to a [Playable], the type the player and now playing
 * take songs from the library as. It carries no credentials: where its address needs a sign-in
 * it is a [LateAddress], made real by its source only as it loads.
 * Pictures are artwork strings as anywhere else, read through the artwork loader.
 */
interface MarketProvider {
    val id: String
    val name: String

    val music: MusicShelves? get() = null
    val details: MusicDetails? get() = null
    val search: MusicSearch? get() = null
    val apps: AppShelves? get() = null
    val artistLookup: ArtistLookup? get() = null
    val library: MusicLibrary? get() = null
    val mixes: MusicMixes? get() = null
}

/**
 * Mixes: the endless queue a catalogue builds from one song or one artist, a page at a time.
 * Each answer carries a token for more while the catalogue has more to give. A song from the
 * catalogue itself is named by its key; a song from anywhere else, and an artist, are found by
 * name under the same rule artist pages use ([ArtistNames]), and the answer is null when nothing
 * matches surely enough. Asking tells the catalogue what is being played from, so it is asked
 * only on the owner's tap and, once a mix plays, for more of it.
 */
interface MusicMixes {
    suspend fun songMix(key: String): MarketResult<MarketMix>
    suspend fun matchedSongMix(title: String, artist: String): MarketResult<MarketMix?>
    suspend fun artistMix(name: String): MarketResult<MarketMix?>
    suspend fun moreMix(token: String): MarketResult<MarketMix>
}

/** Some of a mix, ready to queue, and the token for more of it when there is more. */
data class MarketMix(val songs: List<Playable>, val more: String?)

/**
 * The owner's own library on a catalogue they can sign in to: their liked songs, their
 * playlists, the albums they saved and the artists they follow. [offered] says whether it can be
 * shown now (signed in), and [revision] goes up whenever the sign-in changes, so shelves made for
 * one account, or for none, are read again. Its playlists open through [MusicDetails.album].
 */
interface MusicLibrary {
    val offered: StateFlow<Boolean>
    val revision: StateFlow<Int>

    suspend fun likedSongs(page: PageAsk): MarketResult<MarketPage<MarketSong>> = NotOffered
    suspend fun savedPlaylists(page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
    suspend fun savedAlbums(page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
    suspend fun followedArtists(page: PageAsk): MarketResult<MarketPage<MarketArtist>> = NotOffered
}

/**
 * Looking one artist up by name, for the library's artist page to fill in what the owner's own
 * sources do not know. Asking tells the catalogue which artist is being looked at, so it is asked
 * only as an artist's page is opened, never for a list of artists.
 *
 * The answer is null when the catalogue does not know the artist: none of its artists has that
 * name, or several do, so that showing one could show someone else ([ArtistNames.pick]).
 */
interface ArtistLookup {
    suspend fun artist(name: String): MarketResult<MarketArtistDetails?>
}

/**
 * The music shelves: what is new, a few picks, playlists, the charts, and the genres with what is
 * in each. A playlist is listed as an album whose artist is who made it, and its page and songs
 * are asked for through [MusicDetails.album] like any album's; [offersPlaylists] says whether
 * this provider has a playlists shelf at all, so a page leaves the shelf out where none has.
 * [offersGenreSongs] says likewise whether a genre's songs can be listed, so the top songs page
 * does not offer genres that would only answer that they have none to list.
 */
interface MusicShelves {
    val offersPlaylists: Boolean get() = false
    val offersGenreSongs: Boolean get() = false

    suspend fun newReleases(page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
    suspend fun picks(page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
    suspend fun playlists(page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
    suspend fun topAlbums(page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
    suspend fun topSongs(page: PageAsk): MarketResult<MarketPage<MarketSong>> = NotOffered
    suspend fun genres(page: PageAsk): MarketResult<MarketPage<MarketGenre>> = NotOffered
    suspend fun genreAlbums(genre: MarketGenre, page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
    suspend fun genreSongs(genre: MarketGenre, page: PageAsk): MarketResult<MarketPage<MarketSong>> = NotOffered
}

/** One album (or playlist, listed as one) with its songs, and one song with what it links to. */
interface MusicDetails {
    suspend fun album(key: String): MarketResult<MarketAlbumDetails> = NotOffered
    suspend fun song(key: String): MarketResult<MarketSong> = NotOffered
}

/**
 * Search by words, in three kinds of result, and playlists where [searchesPlaylists] says so;
 * playlists found are listed as albums, as on [MusicShelves].
 */
interface MusicSearch {
    val searchesPlaylists: Boolean get() = false

    suspend fun albums(query: String, page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
    suspend fun artists(query: String, page: PageAsk): MarketResult<MarketPage<MarketArtist>> = NotOffered
    suspend fun songs(query: String, page: PageAsk): MarketResult<MarketPage<MarketSong>> = NotOffered
    suspend fun playlists(query: String, page: PageAsk): MarketResult<MarketPage<MarketAlbum>> = NotOffered
}

/**
 * Apps: the named lists the catalogue keeps (new, updated, and so on), its categories, the apps
 * on each, search, one app's details and screenshots, and installing it.
 *
 * A catalogue that keeps a copy of itself on the phone says how that copy is doing in [status]
 * (being read, or why the last read failed), counts [revision] up whenever the copy changes, so
 * pages read their lists again, and brings it up to date when asked to [freshen]. Until its first
 * copy is in, its lists answer [MarketTrouble.Preparing].
 *
 * [install] starts putting the app on the phone and answers once that is under way; how it goes
 * from there is [installing], which outlives the page it was started from. It always ends in the
 * phone's own installer, which asks the owner.
 *
 * [updates] lists the apps on the phone the catalogue has a newer version of, worked out from
 * its own copy without asking the network, and follows that copy and the apps on the phone; it is
 * null while they cannot be worked out yet (no copy, or one still to be read anew).
 * [updateAll] installs every one that can be updated from here, one at a time, each through the
 * phone's installer as [install] does, while [updatingAll] says it is going on. [repository] is
 * the GitHub repository the catalogue says an app on the phone is built from, where it says so.
 */
interface AppShelves {
    val status: StateFlow<CatalogueStatus?> get() = NoStatus
    val revision: StateFlow<Int> get() = NoRevision
    val updates: StateFlow<List<MarketUpdate>?> get() = NoUpdates
    val updatingAll: StateFlow<Boolean> get() = NotUpdatingAll

    fun updateAll() {}
    fun repository(packageName: String): String? = null

    /** Brings the catalogue's copy up to date: on [force] (a pull) always, otherwise only when it is old. */
    fun freshen(force: Boolean) {}

    suspend fun lists(): MarketResult<List<MarketAppList>> = NotOffered
    suspend fun categories(page: PageAsk): MarketResult<MarketPage<MarketAppList>> = NotOffered
    suspend fun apps(list: MarketAppList, page: PageAsk): MarketResult<MarketPage<MarketApp>> = NotOffered
    suspend fun search(query: String, page: PageAsk): MarketResult<MarketPage<MarketApp>> = NotOffered
    suspend fun app(key: String): MarketResult<MarketAppDetails> = NotOffered
    suspend fun screenshots(key: String, page: PageAsk): MarketResult<MarketPage<String>> = NotOffered
    suspend fun install(key: String): MarketResult<Unit> = NotOffered
    fun installing(key: String): StateFlow<InstallStep> = NotInstalling

    /**
     * Lets go of how the last install of [key] went, as its page is left, so the next visit does
     * not open on an old failure or an old prompt to confirm. One under way goes on, and an answer
     * the phone's installer gives later is still heard.
     */
    fun forget(key: String) {}
}

/** One line about a catalogue's own copy; [failed] when it is why the last read went wrong, which a tap can try again. */
data class CatalogueStatus(val line: String, val failed: Boolean = false)

private val NoStatus: StateFlow<CatalogueStatus?> = MutableStateFlow(null)
private val NoRevision: StateFlow<Int> = MutableStateFlow(0)
private val NotInstalling: StateFlow<InstallStep> = MutableStateFlow(InstallStep.Idle)
private val NoUpdates: StateFlow<List<MarketUpdate>?> = MutableStateFlow(emptyList())
private val NotUpdatingAll: StateFlow<Boolean> = MutableStateFlow(false)

/**
 * An app on the phone that its catalogue has a newer [version] of than the [installedVersion] on
 * the phone; [blocked] says why it cannot be updated from here, when it cannot.
 */
data class MarketUpdate(val app: MarketApp, val version: String, val installedVersion: String, val blocked: String? = null)

/** How many of [updates] can be updated from here, which is what a count of updates shows; none while not known. */
fun updatableCount(updates: List<MarketUpdate>?): Int = updates.orEmpty().count { it.blocked == null }

/** Where installing one app has got; each but [Idle] is one line on its page. */
sealed interface InstallStep {
    data object Idle : InstallStep

    /** Downloading, [percent] of the way. */
    data class Downloading(val percent: Int) : InstallStep
    data object Checking : InstallStep

    /** With the phone's installer, waiting for the owner to confirm. */
    data object Confirming : InstallStep
    data object Done : InstallStep
    /** It went wrong, or the owner said no in the installer ([cancelled]). */
    data class Failed(val line: String, val cancelled: Boolean = false) : InstallStep

    /**
     * Whether one is under way, so install is not started twice. Waiting on the owner is not:
     * should the installer's question never show, install can be tapped again.
     */
    val busy: Boolean get() = this is Downloading || this == Checking

    /**
     * Whether the install is over, one way or the other. [Idle] is not: a step let go of while
     * the installer still asks is set again by the installer's answer.
     */
    val ended: Boolean get() = this == Done || this is Failed
}

/** [count] items from place [from] of a long list. */
data class PageAsk(val from: Int = 0, val count: Int = PAGE) {
    companion object {
        /** How many a shelf asks for at a time. */
        const val PAGE = 40
    }
}

/**
 * One page of a list, and whether there is more after it. [next] is where the next page starts
 * in the provider's own count, for a provider that leaves out some of what it was given (so its
 * places run ahead of the items shown); null means right after the items given.
 */
data class MarketPage<out T>(val items: List<T>, val more: Boolean, val next: Int? = null)

/** What a call found, or the one reason it could not. */
sealed interface MarketResult<out T> {
    data class Found<T>(val value: T) : MarketResult<T>
    data class Refused(val trouble: MarketTrouble) : MarketResult<Nothing>
}

/** The answer of every call a provider does not offer. */
val NotOffered = MarketResult.Refused(MarketTrouble.NotOffered)

/** Why a provider could not answer; each is one plain line on screen, after the provider's name. */
enum class MarketTrouble(val line: String) {
    Offline("$OFFLINE; tap to try again"),
    Unreachable("$UNREACHABLE_WORD; tap to try again"),
    Untrusted("its certificate is not trusted by this phone"),
    SignedOut("not signed in: sign in again in settings, under media sources"),
    NotOffered("does not offer this"),
    Failed("answered with an error; tap to try again"),
    Preparing("is still being read; its apps show here once it is in"),

    /** The catalogue's answers no longer look as this app reads them: asking again will not help until the app is updated. */
    NeedsUpdate("this provider needs an update"),
}

/** How a provider can be asked again after [trouble]: anything but a call it does not offer. */
val MarketTrouble.retryable: Boolean get() = this == MarketTrouble.Offline || this == MarketTrouble.Unreachable || this == MarketTrouble.Failed

/**
 * An album in a catalogue. [key] names it to its provider. [year] and [songCount] are null and
 * zero when not known.
 */
data class MarketAlbum(
    val key: String,
    val title: String,
    val artist: String,
    val artwork: String?,
    val year: Int? = null,
    val songCount: Int = 0,
)

/**
 * A song in a catalogue. [track] is the song as the player takes it, null for one that cannot
 * be played from here; [albumKey] names its album to the provider; [artistLink] is its artist
 * in the owner's library, whose page can open, when known.
 */
data class MarketSong(
    val key: String,
    val title: String,
    val artist: String,
    val album: String,
    val artwork: String?,
    val albumKey: String? = null,
    val track: Playable? = null,
    val artistLink: Artist? = null,
)

/** An artist in a catalogue; [artist] is set when their page in the owner's library can open. */
data class MarketArtist(val key: String, val name: String, val picture: String?, val artist: Artist? = null)

data class MarketGenre(val key: String, val name: String)

/** One picture as the catalogue offers it, in each size it has, as artwork strings from smallest to largest. */
data class MarketPicture(val sizes: List<String>) {
    val largest: String get() = sizes.last()
}

/**
 * What a catalogue knows of an artist: [description] in plain text, empty when it has none; their
 * pictures, the best first; artists like them; and their albums and best-known songs there, in
 * the catalogue's order.
 */
data class MarketArtistDetails(
    val name: String,
    val description: String,
    val pictures: List<MarketPicture>,
    val related: List<MarketArtist>,
    val albums: List<MarketAlbum>,
    val songs: List<MarketSong>,
)

data class MarketAlbumDetails(val album: MarketAlbum, val songs: List<MarketSong>)

/** One of an app catalogue's named lists. */
data class MarketAppList(val key: String, val name: String)

/** An app in a list: its name, who publishes it, and its icon. */
data class MarketApp(val key: String, val name: String, val publisher: String, val icon: String?)

/**
 * One app in full. [summary] is a line about it; [size] the download in bytes and [licence] its
 * licence, when known. [access] names in plain words what it can reach on the phone, and
 * [warnings] what the catalogue warns of it, one line each. [packageName] is the app on the phone
 * once installed, at [installedVersion]; [update] says the catalogue has a newer version than
 * that. [blocked] says why it cannot be installed (or updated) here, when it cannot. [source] is
 * the GitHub repository it is built from, as a web address, where the catalogue says so.
 */
data class MarketAppDetails(
    val app: MarketApp,
    val version: String,
    val description: String,
    val copyright: String,
    val summary: String = "",
    val size: Long? = null,
    val licence: String? = null,
    val access: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val packageName: String? = null,
    val installedVersion: String? = null,
    val update: Boolean = false,
    val blocked: String? = null,
    val source: String? = null,
) {
    val installed: Boolean get() = installedVersion != null
}
