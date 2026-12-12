package io.github.xerootg.gemstone.motion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A screen on the back stack, and the tapped word it was opened from. [hero] is only read when a
 * transition starts, and goes once the word's place is no longer where it was (see
 * [GemNavigator.forgetPlaces]).
 */
class NavEntry<S>(val id: Int, val screen: S, hero: HeroOrigin?) {
    var hero: HeroOrigin? = hero
        internal set
}

/**
 * How long transitions into and out of a screen run. Between two screens the longer one wins,
 * and a screen that [flips] makes every transition into or out of it a page flip. [leave] is
 * how long going forward from this screen takes, when that differs from arriving at it. A
 * screen that [fadesUpOnReturn] comes back as home does: hidden while the leaving screen goes,
 * then fading up. Arriving at a screen with a [settle], the leaving screen and the header word
 * are done after [forward] as usual, and the arriving screen's own part runs that much longer,
 * for a part that comes in late.
 */
class NavTiming(
    val forward: Int,
    val back: Int,
    val flips: Boolean = false,
    val leave: Int = forward,
    val fadesUpOnReturn: Boolean = false,
    val settle: Int = 0,
) {
    companion object {
        val Page = NavTiming(GemMotion.Forward, GemMotion.Back)

        /** The messaging page: a slow arrival, but going deeper from it is an ordinary page's. */
        val Social = NavTiming(GemMotion.SocialForward, GemMotion.Back, leave = GemMotion.Forward)
        val NowPlaying = NavTiming(GemMotion.NowPlayingForward, GemMotion.NowPlayingBack)
        val FadeUpOnReturn = NavTiming(GemMotion.Forward, GemMotion.Back, fadesUpOnReturn = true)
        val Flip = NavTiming(GemMotion.frames(PageFlip.Frames), GemMotion.frames(PageFlip.Frames), flips = true)
    }
}

/**
 * A back stack whose transitions are driven by one 0..1 clock. Both screens stay composed while
 * the clock runs, and each element decides its own motion through [LocalTransition], following
 * the [ScreenMotion] its screen declares through [motion].
 */
class GemNavigator<S>(
    private val scope: CoroutineScope,
    root: S,
    val motion: (S) -> ScreenMotion = { ScreenMotion.LibraryList },
) {
    private var nextId = 1
    val stack = mutableStateListOf(NavEntry(0, root, null))

    class Running<S>(
        val from: NavEntry<S>,
        val to: NavEntry<S>,
        val forward: Boolean,
        /** Going back to the root, or to another screen that fades up once the leaving one has gone. */
        fadeUp: Boolean,
        millis: Int,
        /** The pages turn over as wholes; their parts stay still. */
        val flip: Boolean = false,
        /** Going forward, how much longer the arriving screen's own part runs than the leaving one's. */
        settle: Int = 0,
        /**
         * The tapped word the header flies from or back to. Going forward it is the arriving
         * screen's; going back it is the leaving screen's, or none where the word is not on the
         * screen being landed on (see [pop]).
         */
        val hero: HeroOrigin? = if (forward) to.hero else from.hero,
    ) {
        /** Share of the clock the leaving screen uses, and the point where the arriving one starts. */
        val leaveEnd: Float
        val arriveStart: Float
        val totalMillis: Int

        init {
            if (!forward && fadeUp && !flip) {
                // Home stays dark until the header word has flown back, then fades up.
                totalMillis = millis + GemMotion.HomeFadeIn
                leaveEnd = millis.toFloat() / totalMillis
                arriveStart = leaveEnd
            } else if (forward && settle > 0 && !flip) {
                totalMillis = millis + settle
                leaveEnd = millis.toFloat() / totalMillis
                arriveStart = 0f
            } else {
                totalMillis = millis
                leaveEnd = 1f
                arriveStart = 0f
            }
        }
    }

    var running by mutableStateOf<Running<S>?>(null)
        private set
    internal val clock = Animatable(1f)
    private var job: Job? = null

    val top: NavEntry<S> get() = stack.last()
    val atRoot: Boolean get() = stack.size == 1

    fun push(screen: S, hero: HeroOrigin? = null) {
        // Something asked twice while the first is still arriving: open it once.
        if (running != null && top.screen == screen) return
        val from = top
        val to = NavEntry(nextId++, screen, hero)
        stack.add(to)
        start(Running(from, to, forward = true, fadeUp = false, millis = millis(from, to, forward = true), flip = flips(from, to), settle = timing(screen).settle))
    }

    fun pop(): Boolean = pop(1)

    /**
     * Goes back [levels] screens at once (no further than the root), as one move from the top to
     * the screen it lands on: a flow of pages that is finished returns to where it began. The
     * header only shrinks back into the word that was tapped when that word is on the screen
     * landed on, which is the one directly beneath; from further up it shrinks to the default
     * place, and nothing on the screen landed on is hidden for it.
     */
    fun pop(levels: Int): Boolean = back(levels, toTapped = true)

    /**
     * Goes back [levels] screens once a flow on the top one is done (a sign-in that succeeded).
     * The page beneath has changed with it, so the word tapped to start the flow may be gone or
     * somewhere else: the header shrinks to the default place rather than to where it was.
     */
    fun finish(levels: Int = 1): Boolean = back(levels, toTapped = false)

    /**
     * Forgets where every tapped word on the stack was. Their places were taken on a screen of
     * another size (the phone turned, or the window was resized), so a header returning to one
     * would fly to a spot where nothing is: it goes to the default place instead, and nothing
     * beneath is hidden for it. A transition already running keeps its word.
     */
    fun forgetPlaces() {
        for (entry in stack) entry.hero = null
    }

    fun popToRoot() {
        if (stack.size <= 1) return
        back(stack.size - 1, toTapped = true)
    }

    private fun back(levels: Int, toTapped: Boolean): Boolean {
        if (stack.size <= 1 || levels < 1) return false
        val from = stack.removeAt(stack.lastIndex)
        var skipped = false
        repeat(levels - 1) {
            if (stack.size > 1) {
                stack.removeAt(stack.lastIndex)
                skipped = true
            }
        }
        val to = top
        val hero = if (toTapped && !skipped) from.hero else null
        start(Running(from, to, forward = false, fadeUp = fadesUp(to), millis = millis(from, to, forward = false), flip = flips(from, to), hero = hero))
        return true
    }

    private fun timing(screen: S): NavTiming = motion(screen).timing

    private fun millis(from: NavEntry<S>, to: NavEntry<S>, forward: Boolean): Int {
        val a = timing(from.screen)
        val b = timing(to.screen)
        return if (forward) maxOf(a.leave, b.forward) else maxOf(a.back, b.back)
    }

    private fun fadesUp(to: NavEntry<S>) = stack.size == 1 || timing(to.screen).fadesUpOnReturn

    private fun flips(from: NavEntry<S>, to: NavEntry<S>) = timing(from.screen).flips || timing(to.screen).flips

    private fun start(next: Running<S>) {
        job?.cancel()
        running = next
        job = scope.launch {
            clock.snapTo(0f)
            // Let the arriving screen compose and draw once before the clock runs, so the cost
            // of building it is not taken out of the animation.
            repeat(2) { withFrameNanos { } }
            clock.animateTo(1f, tween(next.totalMillis, easing = LinearEasing))
            running = null
        }
    }
}

/**
 * Makes a page that must not act ignore every way in: touches are swallowed before the content
 * sees them, the page leaves the accessibility tree so a screen reader or switch cannot press
 * it, keyboard focus cannot move into it and lets go of anything on it that already held it,
 * and keys that would press something on it stop here (back still goes through, so it can cancel
 * the transition, and so do volume and media keys, which belong to the phone, not the page). The leaving screen gets this: touches fall through the arriving screen's empty
 * parts, and a second tap there would act twice. Both pages of a flip get it too, and so does
 * any part of a screen while it cannot be seen (see [gemMotion]).
 */
internal fun Modifier.ignoreInput(): Modifier = unreachable()
    .pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

/**
 * Every way in but touch closed: the part leaves the accessibility tree, keyboard focus cannot
 * move into it and lets go of anything on it that held it, and keys that would press something on
 * it stop here (back, volume and media keys still go through). Touches are left to the caller, to
 * swallow ([ignoreInput]) or let pass.
 */
internal fun Modifier.unreachable(): Modifier = composed {
    val focus = LocalFocusManager.current
    // Seen when the block arrives as well as on later changes, so focus already inside goes too.
    onFocusChanged { if (it.hasFocus) focus.clearFocus(force = true) }
        .focusProperties { onEnter = { cancelFocusChange() } }
        .focusGroup()
}
    .clearAndSetSemantics {}
    .onPreviewKeyEvent { pressesSomething(it.key) }

/** The keys that act on what has focus, which a page that must not act swallows. */
internal fun pressesSomething(key: Key): Boolean = key in ActivationKeys

private val ActivationKeys = setOf(Key.Enter, Key.NumPadEnter, Key.DirectionCenter, Key.Spacebar)

/**
 * How [entry] moves at this point of the running transition, if any: its phase, its clocks and
 * the tapped word its header flies from or hides for.
 */
internal fun <S> GemNavigator<S>.transitionScope(entry: NavEntry<S>, widthPx: Float, heightPx: Float): TransitionScope {
    val run = running
    return when {
        run == null -> TransitionScope(Phase.Idle, { 1f }, screenWidthPx = widthPx, screenHeightPx = heightPx)
        // A flip turns the page as a whole, so its parts hold still as if idle.
        run.flip -> TransitionScope(
            Phase.Idle,
            { 1f },
            screenWidthPx = widthPx,
            screenHeightPx = heightPx,
            departing = entry === run.from,
        )
        entry === run.from -> {
            val leaving = { (clock.value / run.leaveEnd).coerceIn(0f, 1f) }
            TransitionScope(
                phase = if (run.forward) Phase.ExitForward else Phase.ExitBack,
                progress = leaving,
                hero = if (run.forward) null else run.hero,
                hiddenHeroKey = if (run.forward) run.hero?.key else null,
                heroProgress = leaving,
                screenWidthPx = widthPx,
                screenHeightPx = heightPx,
                phaseMillis = (run.totalMillis * run.leaveEnd).toInt(),
                departing = true,
                runProgress = { clock.value },
                runMillis = run.totalMillis,
            )
        }
        else -> TransitionScope(
            phase = if (run.forward) Phase.EnterForward else Phase.EnterBack,
            progress = {
                ((clock.value - run.arriveStart) / (1f - run.arriveStart)).coerceIn(0f, 1f)
            },
            hero = if (run.forward) run.hero else null,
            hiddenHeroKey = if (run.forward) null else run.hero?.key,
            // The header keeps the leaving screen's time, so on a return that fades
            // up late it still comes back together with the leaving page.
            heroProgress = { (clock.value / run.leaveEnd).coerceIn(0f, 1f) },
            screenWidthPx = widthPx,
            screenHeightPx = heightPx,
            phaseMillis = (run.totalMillis * (1f - run.arriveStart)).toInt(),
            runProgress = { clock.value },
            runMillis = run.totalMillis,
            waiting = { clock.value < run.arriveStart },
        )
    }
}

val LocalBack = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Goes back once the page's work is done and has changed the page beneath (a save that adds,
 * moves or renames a row, a sign-out that removes one): the tapped word may be gone or have
 * moved, so the header shrinks to the default place. Cancelling stays on [LocalBack].
 */
val LocalFinish = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Whether the page reading it is still the top of the stack, asked when needed rather than
 * composed: work a page started can finish after a back pressed meanwhile already took the page
 * away, and must not then go back once more. See [BackWhenDone].
 */
val LocalInFront = staticCompositionLocalOf<() -> Boolean> { { true } }

@Composable
fun <S> GemNavHost(navigator: GemNavigator<S>, modifier: Modifier = Modifier, content: @Composable (S) -> Unit) {
    val holder = rememberSaveableStateHolder()
    val keeps = remember { HashMap<Int, EntryKeep>() }
    val run = navigator.running
    val visible = if (run != null) listOf(run.from, run.to) else listOf(navigator.top)
    // An entry's keep goes once the entry is off the stack and out of view: a page going back
    // keeps what it holds until it has finished leaving.
    SideEffect {
        val live = navigator.stack.mapTo(HashSet()) { it.id } + visible.map { it.id }
        keeps.keys.filter { it !in live }.forEach { keeps.remove(it)?.close() }
    }
    DisposableEffect(Unit) { onDispose { keeps.values.forEach(EntryKeep::close) } }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        // The size the words on the stack were placed on; not state, as nothing draws from it.
        val placedOn = remember { floatArrayOf(widthPx, heightPx) }
        SideEffect {
            if (placedOn[0] != widthPx || placedOn[1] != heightPx) {
                navigator.forgetPlaces()
                placedOn[0] = widthPx
                placedOn[1] = heightPx
            }
        }
        for (entry in visible) {
            key(entry.id) {
                val scope = navigator.transitionScope(entry, widthPx, heightPx)
                val leaving = run != null && entry === run.from
                val turn = if (run != null && run.flip) {
                    Modifier.flipping({ navigator.clock.value }, leaving, run.forward)
                } else {
                    Modifier
                }
                // Neither page of a flip takes touches: the arriving one is turned edge-on, or still
                // face down, for much of it, and a tap there would act on a page nobody can see yet.
                val deaf = leaving || run?.flip == true
                val inFront = remember(entry) { { navigator.top === entry } }
                CompositionLocalProvider(
                    LocalTransition provides scope,
                    LocalScreenMotion provides navigator.motion(entry.screen),
                    LocalEntryKeep provides keeps.getOrPut(entry.id, ::EntryKeep),
                    LocalInFront provides inFront,
                ) {
                    holder.SaveableStateProvider(entry.id) {
                        Box(Modifier.fillMaxSize().then(turn).then(if (deaf) Modifier.ignoreInput() else Modifier)) {
                            content(entry.screen)
                        }
                    }
                }
            }
        }
    }
}
