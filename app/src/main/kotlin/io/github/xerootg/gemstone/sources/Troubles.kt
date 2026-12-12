package io.github.xerootg.gemstone.sources

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.OFFLINE
import io.github.xerootg.gemstone.net.UNREACHABLE
import io.github.xerootg.gemstone.net.keptLine

/**
 * The one line a screen shows for [trouble] while its lists show answers kept on the phone, the
 * oldest saved at [keptAt]: "offline · showing what was saved 2 h ago". Without any kept answers
 * ([keptAt] null) it is the line for [trouble] alone. Screens use [io.github.xerootg.gemstone.ui.troubleLineNow],
 * which keeps [now] current.
 */
fun troubleLine(trouble: SourceTrouble, keptAt: Long?, now: Long): String =
    if (keptAt == null) troubleLine(trouble) else keptLine(if (trouble == SourceTrouble.Offline) OFFLINE else UNREACHABLE, keptAt, now)

/** The one line a screen shows for [trouble]. */
fun troubleLine(trouble: SourceTrouble): String = when (trouble) {
    SourceTrouble.SignedOut -> "signed out: sign in again in settings, under media sources"
    SourceTrouble.WrongSignIn -> "the server turned down the user name, password or key"
    SourceTrouble.Offline -> "offline: the phone's network does not reach it now"
    SourceTrouble.Unreachable -> "server unreachable: check its address, and that it is up"
    SourceTrouble.Untrusted -> "the server's certificate is not trusted by this phone"
    SourceTrouble.Failed -> "the server answered with an error, or is not a media server"
}
