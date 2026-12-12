package io.github.xerootg.gemstone.sources.audiobookshelf

import kotlinx.serialization.Serializable

// The parts of Audiobookshelf's JSON answers this app reads; anything else is ignored. Field
// names are the API's own. Times the API gives in seconds stay seconds here; the mapping turns
// them into milliseconds.

@Serializable
internal class StatusInfo(
    /** Newer servers name themselves; older ones answer with [isInit] alone. */
    val app: String? = null,
    val serverVersion: String? = null,
    val isInit: Boolean? = null,
)

/** The answer to signing in, to a token refresh and to "who am I". */
@Serializable
internal class LoginReply(val user: AbsUser? = null, val serverSettings: ServerSettings? = null)

@Serializable
internal class AbsUser(
    val id: String? = null,
    /** Who the server says the sign-in belongs to. */
    val username: String? = null,
    /** The old kind of token that never expires; still sent by servers that also send the two below. */
    val token: String? = null,
    /** A short-lived token, renewed with [refreshToken]; servers from version 2.26. */
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val mediaProgress: List<Progress> = emptyList(),
) {
    // Holds tokens; keep them out of anything that prints this object.
    override fun toString() = "AbsUser"
}

@Serializable
internal class ServerSettings(
    /** Whether the server sorts titles without a leading "the" or "a", as lists must be filed too. */
    val sortingIgnorePrefix: Boolean = false,
    val version: String? = null,
)

/** Where the owner is in a book or an episode. */
@Serializable
internal class Progress(
    val libraryItemId: String = "",
    val episodeId: String? = null,
    val currentTime: Double = 0.0,
    val duration: Double = 0.0,
    val isFinished: Boolean = false,
)

@Serializable
internal class LibraryList(val libraries: List<Library> = emptyList())

@Serializable
internal class Library(val id: String, val name: String = "", val mediaType: String = "") {
    companion object {
        const val BOOK = "book"
        const val PODCAST = "podcast"
    }
}

@Serializable
internal class ItemPage(val results: List<LibraryItem> = emptyList(), val total: Int = 0)

@Serializable
internal class LibraryItem(val id: String, val mediaType: String? = null, val media: Media? = null)

@Serializable
internal class Media(
    val metadata: Metadata? = null,
    /** Null when the item has no cover; what the path is does not matter here. */
    val coverPath: String? = null,
    val duration: Double? = null,
    /** How many audio files a book plays; zero for a book that is only an ebook. Older answers leave it out. */
    val numTracks: Int? = null,
    val numEpisodes: Int? = null,
    val chapters: List<AbsChapter> = emptyList(),
    val episodes: List<AbsEpisode> = emptyList(),
)

@Serializable
internal class Metadata(
    val title: String? = null,
    val titleIgnorePrefix: String? = null,
    /** A book's authors and narrators, joined into one line by the server. */
    val authorName: String? = null,
    val narratorName: String? = null,
    /** A podcast's author. */
    val author: String? = null,
)

@Serializable
internal class AbsChapter(val start: Double = 0.0, val end: Double = 0.0, val title: String? = null)

@Serializable
internal class AbsEpisode(
    val id: String,
    val title: String? = null,
    val publishedAt: Long? = null,
    val description: String? = null,
    /** In expanded answers; older ones carry the length only on [audioFile]. */
    val duration: Double? = null,
    val audioFile: AudioFile? = null,
)

@Serializable
internal class AudioFile(val duration: Double? = null)

/** A play the server opened: its id, and the files to hear one after another. */
@Serializable
internal class PlaySession(
    val id: String,
    val duration: Double = 0.0,
    /** Where the owner left the item, as the server knows it now; zero for one that was finished. */
    val currentTime: Double = 0.0,
    val audioTracks: List<AudioTrack> = emptyList(),
)

@Serializable
internal class AudioTrack(
    val startOffset: Double = 0.0,
    val duration: Double = 0.0,
    /** The file's address, a path on the server, or a full address. */
    val contentUrl: String = "",
    val mimeType: String? = null,
)
