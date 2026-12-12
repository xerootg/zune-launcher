package io.github.xerootg.gemstone.sources.subsonic

import io.github.xerootg.gemstone.sources.AskServer

import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.Ratings
import io.github.xerootg.gemstone.media.SourceTrouble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Ratings on a Subsonic server, kept as two of the owner's own playlists, "Liked" and
 * "Disliked": what they hold is the rating, so a change made on the server or in another app
 * shows here once they are read again. Each playlist is made the first time a song goes into
 * it, and one already there under exactly that name and owned by this user is used. Liking
 * also stars the song, and taking a like away unstars it, so apps that only know stars agree.
 *
 * A rating reads both playlists afresh before changing them: the API removes songs by their
 * place in a playlist, which only a fresh read gives, and a fresh read also shows whether the
 * song is already there (it is never added twice) and whether the playlist was deleted on the
 * server (then it is looked for by name again, and made again when needed). Songs are taken out
 * before they are put in, so a rating cut short by a failure leaves the song where it was or
 * nowhere, never in both. Nothing is retried behind the owner's back.
 *
 * What the playlists hold is kept as sets of song ids, so looking up a rating costs the same
 * however many songs are rated. Liked wins should a song be in both.
 */
internal class SubsonicRatings(
    private val source: String,
    private val client: SubsonicClient,
    private val warn: (String) -> Unit,
    /** Told how each load or rating went with the server: null when it answered, else the failure. */
    private val heard: (SubsonicException?) -> Unit = {},
) {
    /** One playlist as last read: its id (null while it does not exist) and its songs in order. */
    private class Held(val id: String?, val songs: List<String>) {
        val set: Set<String> = songs.toHashSet()
    }

    private val lock = Mutex()
    private var liked = Held(null, emptyList())
    private var disliked = Held(null, emptyList())
    private var user: String? = client.auth?.user

    private val _ratings = MutableStateFlow(Ratings.None)
    val ratings: StateFlow<Ratings> = _ratings

    @Volatile
    var loaded = false
        private set

    /** Reads both playlists. A failure keeps what was known and is only logged: nothing was asked of the owner. */
    suspend fun load() = withContext(Dispatchers.Default) {
        lock.withLock {
            try {
                val lists = ownLists()
                liked = listed(lists[LIKED], LIKED)
                disliked = listed(lists[DISLIKED], DISLIKED)
                loaded = true
                heard(null)
            } catch (e: SubsonicException) {
                warn("could not read ratings: ${e.message}")
                heard(e)
            } finally {
                publish()
            }
        }
    }

    /** Null when saved; otherwise why not, with [ratings] showing what the server last said. */
    // Every read it makes is asked of the server ([AskServer]): whether a write is needed is never
    // decided from a list saved earlier.
    suspend fun rate(song: String, rating: Rating): SourceTrouble? = withContext(Dispatchers.Default + NonCancellable + AskServer) {
        lock.withLock {
            try {
                apply(song, rating)
                loaded = true
                heard(null)
                null
            } catch (e: SubsonicException) {
                warn("could not save a rating: ${e.message}")
                heard(e)
                e.trouble
            } finally {
                publish()
            }
        }
    }

    // Called with the lock held. [liked] and [disliked] follow each step the server confirmed.
    private suspend fun apply(song: String, rating: Rating) {
        // The server's list of playlists is asked for at most once, and only for a playlist not
        // known or gone.
        var lists: Map<String, String>? = null
        val find: suspend (String) -> String? = { name -> (lists ?: ownLists().also { lists = it })[name] }
        liked = fresh(LIKED, liked.id, find)
        disliked = fresh(DISLIKED, disliked.id, find)
        // The star follows each confirmed step at once, so a later step failing cannot leave a
        // song starred that is no longer liked.
        if (rating != Rating.Liked && song in liked.set) {
            liked = remove(liked, song)
            star("unstar", song)
        }
        if (rating != Rating.Disliked) disliked = remove(disliked, song)
        when (rating) {
            Rating.Liked -> {
                liked = add(LIKED, liked, song)
                star("star", song)
            }
            Rating.Disliked -> disliked = add(DISLIKED, disliked, song)
            Rating.Neutral -> {}
        }
    }

    // The playlists are the record; a star that does not take is only logged, and set again
    // by the next like.
    private suspend fun star(call: String, song: String) {
        try {
            client.get(call, listOf("id" to song))
        } catch (e: SubsonicException) {
            warn("could not $call a song: ${e.message}")
        }
    }

    // The playlist called [name] as it is now on the server. One that has gone or been renamed
    // since it was last read is looked for by name again, in case it was made again elsewhere.
    // Some servers answer a deleted playlist with a bare HTTP not-found instead of the API's own
    // code; that too is looked for again by name. Any other failure is the server's trouble and
    // is not tried again.
    private suspend fun fresh(name: String, known: String?, find: suspend (String) -> String?): Held {
        val id = known ?: find(name) ?: return Held(null, emptyList())
        return try {
            read(id, name)
        } catch (e: SubsonicException) {
            val gone = e.code == NOT_FOUND || e.status == HTTP_NOT_FOUND
            if (!gone || known == null) throw e
            fresh(name, null, find)
        }
    }

    // A server that answers for a deleted playlist with no playlist rather than an error is
    // taken to mean the same: it is not found. So is one renamed since, which no longer holds
    // the rating its old name did.
    private suspend fun read(id: String?, name: String): Held {
        if (id == null) return Held(null, emptyList())
        val list = client.get("getPlaylist", listOf("id" to id)).playlist?.takeIf { it.name == name }
            ?: throw SubsonicException(SourceTrouble.Failed, NOT_FOUND)
        return Held(id, list.entry.map { it.id })
    }

    // A playlist listed a moment ago but gone (or renamed) by the time it is read holds no
    // ratings, the same as one never made, rather than failing the whole read.
    private suspend fun listed(id: String?, name: String): Held = try {
        read(id, name)
    } catch (e: SubsonicException) {
        if (e.code != NOT_FOUND) throw e
        Held(null, emptyList())
    }

    private suspend fun remove(list: Held, song: String): Held {
        if (list.id == null || song !in list.set) return list
        // Every copy, should another app have added it more than once. Places count from 0.
        val places = list.songs.indices.filter { list.songs[it] == song }.map { "songIndexToRemove" to "$it" }
        client.get("updatePlaylist", listOf("playlistId" to list.id) + places)
        return Held(list.id, list.songs.filter { it != song })
    }

    private suspend fun add(name: String, list: Held, song: String): Held {
        if (song in list.set) return list
        if (list.id != null) {
            client.get("updatePlaylist", listOf("playlistId" to list.id, "songIdToAdd" to song))
            return Held(list.id, list.songs + song)
        }
        // Servers from before API 1.14 answer without the new playlist; then it is found by name.
        val made = client.get("createPlaylist", listOf("name" to name, "songId" to song)).playlist
        val id = made?.id ?: ownLists()[name] ?: throw SubsonicException(SourceTrouble.Failed)
        // An answer with the playlist but none of its songs still holds the one just put in.
        return Held(id, made?.entry.orEmpty().map { it.id }.ifEmpty { listOf(song) })
    }

    /**
     * The ids of this user's own playlists with the two names, the first of each where there
     * are several. Another user's public playlist of the same name is listed too, but is not
     * ours to change. A server may leave out who owns a playlist; one without an owner is
     * taken as ours when no playlist of that name names an owner, or each start would make
     * another.
     */
    private suspend fun ownLists(): Map<String, String> {
        val me = me()
        return client.get("getPlaylists").playlists?.playlist.orEmpty()
            .filter { it.name in NAMES }
            .groupBy { it.name }
            .mapNotNull { (name, lists) ->
                val mine = lists.firstOrNull { it.owner.equals(me, ignoreCase = true) }
                    ?: lists.first().takeIf { lists.all { it.owner == null } }
                mine?.let { name to it.id }
            }.toMap()
    }

    // A password or token names the user; an API key is asked who it signs in as, once.
    private suspend fun me(): String = user ?: client.get("tokenInfo").tokenInfo?.username?.also { user = it }
        ?: throw SubsonicException(SourceTrouble.Failed)

    private fun publish() {
        val likedSet = liked.set
        val dislikedSet = disliked.set
        _ratings.value = Ratings { id ->
            when {
                id.source != source || id.kind != MediaId.Kind.Track -> Rating.Neutral
                id.key in likedSet -> Rating.Liked
                id.key in dislikedSet -> Rating.Disliked
                else -> Rating.Neutral
            }
        }
    }

    companion object {
        const val LIKED = "Liked"
        const val DISLIKED = "Disliked"
        private val NAMES = setOf(LIKED, DISLIKED)

        /** The API's "not found", which a deleted playlist answers with. */
        private const val NOT_FOUND = 70
        private const val HTTP_NOT_FOUND = 404
    }
}
