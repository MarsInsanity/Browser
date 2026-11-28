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
