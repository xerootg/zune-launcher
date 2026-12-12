package io.github.xerootg.gemstone.net

import io.github.xerootg.gemstone.media.SourceTrouble

/** The one line every screen uses to say the phone has no network. */
const val OFFLINE = "offline"

/** The one word every screen puts after a service's name to say it did not answer. */
const val UNREACHABLE_WORD = "unreachable"

/** The one line every screen uses to say a server did not answer. */
const val UNREACHABLE = "server $UNREACHABLE_WORD"

/**
 * Which side is out of reach, in the one form every screen uses: [OFFLINE] for the phone, and
 * "<service> unreachable" for the server ([service] named as the owner knows it, or "server").
 */
fun reachWords(trouble: SourceTrouble, service: String = "server"): String =
    if (trouble == SourceTrouble.Offline) OFFLINE else "$service $UNREACHABLE_WORD"

/** How long ago [then] was, as the lines say it: "moments", "5 min", "2 h", "3 days". */
fun agoWords(then: Long, now: Long): String {
    val minutes = ((now - then).coerceAtLeast(0)) / 60_000
    return when {
        minutes < 1 -> "moments"
        minutes < 60 -> "$minutes min"
        minutes < 48 * 60 -> "${minutes / 60} h"
        else -> "${minutes / (24 * 60)} days"
    }
}

/**
 * The line for a list shown from what was kept because [why] (offline, server unreachable):
 * "offline · showing what was saved 2 h ago", or just [why] when nothing was kept, or when it is
 * not known when it was ([savedAt] null).
 */
fun keptLine(why: String, savedAt: Long?, now: Long): String =
    if (savedAt == null) why else "$why · showing what was saved ${agoWords(savedAt, now)} ago"

/**
 * The one short line every feature uses for a failure of [trouble] talking to [service] (named
 * as the owner knows it: "google keep", "vikunja"), so every screen names the same trouble the
 * same way: offline is the phone, unreachable is the server.
 */
fun troubleWords(trouble: SourceTrouble, service: String): String = when (trouble) {
    SourceTrouble.Offline, SourceTrouble.Unreachable -> reachWords(trouble, service)
    SourceTrouble.SignedOut -> "not signed in to $service"
    SourceTrouble.WrongSignIn -> "$service turned the sign-in down: sign in again"
    SourceTrouble.Untrusted -> "$service's certificate is not trusted by this phone"
    SourceTrouble.Failed -> "$service answered with an error"
}

/** The line for changes held on the phone because [service] could not be reached for [trouble]. */
fun waitingWords(trouble: SourceTrouble, service: String): String =
    reachWords(trouble, service) + if (trouble == SourceTrouble.Offline) ": changes made here are sent once back online" else ": changes made here are sent once it answers"

/** The line for a list shown from what was saved while [service] cannot be reached for [trouble]. */
fun savedWords(trouble: SourceTrouble, service: String, savedAt: Long?, now: Long): String =
    keptLine(reachWords(trouble, service), savedAt, now)
