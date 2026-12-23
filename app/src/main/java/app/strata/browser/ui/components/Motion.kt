package app.strata.browser.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.TransformOrigin

/** The last non-null [value], so an overlay can keep its content while it animates away. */
@Composable
fun <T : Any> rememberLast(value: T?): T? {
    val last = remember { mutableStateOf(value) }
    if (value != null) last.value = value
    return last.value
}

/**
 * How browser overlays come and go: the backdrop fades (`scrim` goes 0 → 1, multiply it into the
 * backdrop's alpha) while the sheet slides up from the bottom in the compact layout, or springs
 * out of [origin] (where it was opened from) in the wide one.
 */
@Composable
fun OverlayTransition(
    visible: Boolean,
    compact: Boolean,
    origin: TransformOrigin = TransformOrigin.Center,
    fromBottom: Boolean = compact,
    content: @Composable (scrim: Float, sheet: Modifier) -> Unit,
) {
    AnimatedVisibility(visible, enter = EnterTransition.None, exit = ExitTransition.None) {
        val scrim by transition.animateFloat(
            transitionSpec = { tween(if (targetState == EnterExitState.Visible) 180 else 160) },
            label = "scrim",
        ) { if (it == EnterExitState.Visible) 1f else 0f }
        val sheet = if (fromBottom) {
            Modifier.animateEnterExit(
                enter = slideInVertically(spring(dampingRatio = 0.86f, stiffness = 520f)) { it },
                exit = slideOutVertically(tween(190, easing = FastOutLinearInEasing)) { it },
            )
        } else {
            Modifier.animateEnterExit(
                enter = scaleIn(spring(dampingRatio = 0.78f, stiffness = 620f), initialScale = 0.9f, transformOrigin = origin) + fadeIn(tween(120)),
                exit = scaleOut(tween(140), targetScale = 0.94f, transformOrigin = origin) + fadeOut(tween(130)),
            )
        }
        content(scrim, sheet)
    }
}

/**
 * Behind an overlay: a tap (or a swipe) on what shows around it closes the overlay, and nothing
 * underneath — the page included — sees the touch. Taps inside the overlay, which its own
 * controls handle, don't count.
 */
fun androidx.compose.ui.Modifier.dismissBackdrop(onDismiss: () -> Unit): androidx.compose.ui.Modifier = composed {
    val dismiss = androidx.compose.runtime.rememberUpdatedState(onDismiss)
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            // A child (the overlay itself) handled it: leave it alone.
            if (down.isConsumed) return@awaitEachGesture
            down.consume()
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                val handled = change.isConsumed
                change.consume()
                if (!change.pressed) {
                    if (!handled) dismiss.value()
                    return@awaitEachGesture
                }
            }
        }
    }
}

/**
 * Tells whether this element's latest scrolling comes from a mouse wheel. A wheel doesn't let go as a finger
 * does, so a sheet it pulled down past the top of its list stayed there, half open.
 */
fun Modifier.watchWheel(onWheel: (Boolean) -> Unit): Modifier = composed {
    val report = androidx.compose.runtime.rememberUpdatedState(onWheel)
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) when (awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial).type) {
                androidx.compose.ui.input.pointer.PointerEventType.Scroll -> report.value(true)
                androidx.compose.ui.input.pointer.PointerEventType.Press -> report.value(false)
            }
        }
    }
}

/**
 * A sheet that can be dragged down to close (compact overlays). [offset] is how far it has been
 * pulled down, in px; it follows the finger and either springs back or closes on release.
 */
@androidx.compose.runtime.Stable
class SheetDrag(private val scope: kotlinx.coroutines.CoroutineScope) {
    val offset = androidx.compose.animation.core.Animatable(0f)
    var height = 1f
    /** The list is being scrolled with a mouse wheel, which leaves the sheet alone ([watchWheel]). */
    var wheel = false

    fun dragBy(dy: Float) {
        val next = (offset.value + dy).coerceAtLeast(0f)
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { offset.snapTo(next) }
    }

    /** Back in place: the sheet opened again (also while its closing animation was still running). */
    fun reset() {
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { offset.snapTo(0f) }
    }

    /** [velocityY] in px/s, positive downward. Returns true when the sheet should close. */
    fun release(velocityY: Float, onClose: () -> Unit) {
        val close = velocityY > 1100f || (velocityY > -600f && offset.value > height * 0.3f)
        scope.launch {
            if (close) {
                offset.animateTo(height, androidx.compose.animation.core.tween(160), initialVelocity = velocityY)
                // It stays down there while the overlay's exit runs: snapping back to 0 here showed the
                // sheet again for a moment before it slid away. [reset] puts it back when it opens again.
                onClose()
            } else {
                offset.animateTo(0f, androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 500f), initialVelocity = velocityY)
            }
        }
    }

    /** Pulling a list inside the sheet down past its top drags the sheet; scrolling up lifts it back first. */
    fun nestedScroll(onClose: () -> Unit) = object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
        override fun onPreScroll(available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
            if (source == androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput && available.y < 0 && offset.value > 0f) {
                val used = maxOf(available.y, -offset.value)
                dragBy(used)
                return androidx.compose.ui.geometry.Offset(0f, used)
            }
            return androidx.compose.ui.geometry.Offset.Zero
        }

        override fun onPostScroll(consumed: androidx.compose.ui.geometry.Offset, available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
            if (source == androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput && available.y > 0 && !wheel) {
                dragBy(available.y)
                return androidx.compose.ui.geometry.Offset(0f, available.y)
            }
            return androidx.compose.ui.geometry.Offset.Zero
        }

        override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
            if (offset.value <= 0f) return androidx.compose.ui.unit.Velocity.Zero
            release(available.y, onClose)
            return available
        }
    }
}
