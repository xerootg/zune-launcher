package io.github.xerootg.gemstone

import io.github.xerootg.gemstone.home.HomePressAction
import io.github.xerootg.gemstone.home.HomeState
import io.github.xerootg.gemstone.home.Queued
import io.github.xerootg.gemstone.home.homePress
import io.github.xerootg.gemstone.motion.GemNavigator
import io.github.xerootg.gemstone.ui.OverlayState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One press of the phone's home button, and whether the launcher was in front when it came. */
internal class HomeKeyPress(val wasInFront: Boolean)

/**
 * Carries out one press of home on the launcher's stack; see [homePress] for what it does where.
 * A form kept on top keeps a menu open over it too, as the owner left it; every other press
 * closes the menu first. [scope] is the root's, as back's is: a second press restarts the
 * caller and would otherwise cut the quick list's close short with home left part way.
 */
internal fun applyHomePress(
    press: HomeKeyPress,
    navigator: GemNavigator<Screen>,
    overlay: OverlayState,
    home: HomeState,
    queued: Queued,
    scope: CoroutineScope,
) {
    val keepsForm = navigator.top.screen is Screen.Form
    val action = homePress(navigator.atRoot, home.quickListOpen, queued, press.wasInFront, keepsForm)
    if (action != HomePressAction.Stay || navigator.atRoot) overlay.close()
    when (action) {
        HomePressAction.PopToMenu -> navigator.popToRoot()
        HomePressAction.CloseQuickList -> scope.launch { home.close() }
        HomePressAction.OpenNowPlaying -> navigator.push(Screen.NowPlaying)
        HomePressAction.Stay -> Unit
    }
}
