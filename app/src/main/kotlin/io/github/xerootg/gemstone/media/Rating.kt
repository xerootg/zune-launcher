package io.github.xerootg.gemstone.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/** What the owner thinks of a song: nothing yet, liked, or disliked. */
@Serializable
enum class Rating {
    Neutral,
    Liked,
    Disliked,
    ;

    /** What one tap on the heart changes it to: neutral, then liked, then disliked, then neutral again. */
    fun next(): Rating = when (this) {
        Neutral -> Liked
        Liked -> Disliked
        Disliked -> Neutral
    }
}

/** Why an item's rating cannot be changed now; each is one plain line on screen. */
enum class Unratable {
    /** Only songs take a rating: a video, say, never does. */
    NotASong,

    /**
     * The source the song comes from keeps no ratings of its own. Its own answer only: the
     * library then keeps the rating on the phone instead ([ratingKeeper]).
     */
    KeepsNone,

    /** The song's server is signed out, or its account was removed; signing in again brings ratings back. */
    SignedOut,
}

/** Where a song's rating is kept. */
enum class RatingKeeper {
    /** Its own source, which keeps ratings (a music server, say). */
    Source,

    /** The phone, for a song whose source keeps none of its own (a catalogue's, say). */
    Phone,

    /** Nowhere: only songs take a rating. */
    None,
}

/**
 * Who keeps the rating of [id], given what its own source answers to [MediaSource.unratable]:
 * any song can be liked or disliked, so one whose source keeps no ratings has them kept on the
 * phone, as the phone's own music does. A source that keeps ratings but cannot take one now
 * (signed out) still keeps them, and says so.
 */
fun ratingKeeper(id: MediaId, own: Unratable?): RatingKeeper = when {
    id.kind != MediaId.Kind.Track -> RatingKeeper.None
    own == Unratable.KeepsNone -> RatingKeeper.Phone
    else -> RatingKeeper.Source
}

/**
 * Every track's rating as one source last knew it. Looking one up is a hash lookup, so a screen
 * may ask for each row it draws however many songs are rated. A new value stands for any change.
 */
fun interface Ratings {
    operator fun get(id: MediaId): Rating

    companion object {
        val None = Ratings { Rating.Neutral }
    }
}

/** The ratings of a source that keeps none: every track neutral, for good. */
val NoRatings: StateFlow<Ratings> = MutableStateFlow(Ratings.None).asStateFlow()
