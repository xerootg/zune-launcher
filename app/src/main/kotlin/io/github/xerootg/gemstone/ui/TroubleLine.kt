package io.github.xerootg.gemstone.ui

import androidx.compose.runtime.Composable
import io.github.xerootg.gemstone.calendar.rememberNow
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.troubleLine

/**
 * The line for [trouble] as a screen shows it. One saying how old the kept answers shown are
 * ([keptAt]) reads the clock again each minute while it is on screen, so a page left open does
 * not go on saying they were saved moments ago.
 */
@Composable
fun troubleLineNow(trouble: SourceTrouble, keptAt: Long?): String =
    if (keptAt == null) troubleLine(trouble) else troubleLine(trouble, keptAt, rememberNow())

/** The line for a list shown from answers kept because the source is in trouble ([access]); null while it is not. */
@Composable
fun keptLineNow(access: SourceAccess): String? {
    val trouble = access.trouble ?: return null
    val keptAt = access.keptAt ?: return null
    return troubleLineNow(trouble, keptAt)
}
