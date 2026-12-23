package app.strata.browser.ui.compact

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import app.strata.browser.ui.WindowController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * The compact tab viewer as a sheet over the page: [progress] 0 = closed (below the window),
 * 1 = open. It follows the finger both ways (dragged up from the toolbar, down from the sheet)
 * and springs open or closed on release; the Tabs button, Back and picking a tab animate it.
 */
@Stable
class TabSheet(private val scope: CoroutineScope, open: Boolean) {
    val progress = Animatable(if (open) 1f else 0f)
    /** Height of the window area the sheet travels, in px. */
    var height = 1f
    /** The list is being scrolled with a mouse wheel, which leaves the sheet alone (watchWheel). */
    var wheel = false
    var dragging by mutableStateOf(false)
        private set
    private var startedOpen = open
    /** Where it's heading; animations toward the same place aren't restarted. */
    private var target = open

    fun beginDrag() {
        if (dragging) return
        dragging = true
        startedOpen = progress.value > 0.5f
    }

    /** [dy]: how far the finger moved down (negative: up), in px. */
    fun dragBy(dy: Float) {
        if (!dragging) beginDrag()
        val next = (progress.value - dy / height).coerceIn(0f, 1f)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { progress.snapTo(next) }
    }

    /** Lets go with [velocityY] (px/s, positive downward): a fling decides, otherwise how far it got. */
    fun release(c: WindowController, velocityY: Float) {
        if (!dragging) return
        dragging = false
        val open = when {
            velocityY < -FLING -> true
            velocityY > FLING -> false
            // From closed it opens once a quarter up; from open it closes once a quarter down.
            startedOpen -> progress.value > 0.75f
            else -> progress.value > 0.25f
        }
        c.tabViewer = open
        animateTo(open, velocityY)
    }

    fun animateTo(open: Boolean, velocityY: Float = 0f) {
        target = open
        scope.launch {
            progress.animateTo(
                if (open) 1f else 0f,
                spring(dampingRatio = 0.9f, stiffness = 420f),
                initialVelocity = -velocityY / height,
            )
        }
    }

    /** Follows [WindowController.tabViewer] when it changes without a drag (button, Back, a tab picked). */
    fun sync(open: Boolean) {
        if (!dragging && open != target) animateTo(open)
    }

    /**
     * Inside the sheet: pulling the list down past its top drags the sheet down; scrolling back up
     * lifts it again before the list scrolls; letting go settles it.
     */
    fun nestedScroll(c: WindowController) = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && dragging && available.y < 0 && progress.value < 1f) {
                dragBy(available.y)
                return Offset(0f, available.y)
            }
            return Offset.Zero
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && available.y > 0 && !wheel) {
                dragBy(available.y)
                return Offset(0f, available.y)
            }
            return Offset.Zero
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            if (!dragging) return Velocity.Zero
            release(c, available.y)
            return available
        }
    }

    companion object {
        private const val FLING = 1100f
    }
}
