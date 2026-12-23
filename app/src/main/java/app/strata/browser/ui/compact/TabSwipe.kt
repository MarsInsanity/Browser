package app.strata.browser.ui.compact

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.model.Tab
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.util.Urls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/**
 * Swiping sideways on the compact address bar, as in Safari: the page and the address follow the
 * finger and the neighbouring tab slides in beside them. Past half the width, or with a flick,
 * it settles on that tab; otherwise it springs back. Beyond the first or last tab it rubber-bands
 * and the bar shakes.
 */
@Stable
class TabSwipe(private val scope: CoroutineScope) {
    private companion object {
        const val SETTLE_TIMEOUT_MS = 600L
    }

    val offset = Animatable(0f)
    val shake = Animatable(0f)
    val handoffAlpha = Animatable(0f)
    var pageWidth by mutableFloatStateOf(1f)
    /** The tab being revealed (null at the ends). */
    var target by mutableStateOf<Tab?>(null)
        private set
    /** The revealed tab's picture, kept over the page for a moment while its WebView attaches. */
    var handoff by mutableStateOf<Bitmap?>(null)
        private set
    /**
     * The tab the page area and the address field show, as composed (reported from composition).
     * They hear of a selection a frame or more after it's made: until both show the new tab, a
     * committed swipe stays slid out, so the old page and address never snap back into view.
     */
    var pageShows by mutableStateOf<String?>(null)
    var addressShows by mutableStateOf<String?>(null)

    /** The swipe being settled, the tab it goes to until the page shows it, and what clears [handoff] after a catch-up. */
    private var settling: Job? = null
    private var landing: Tab? = null
    private var covering: Job? = null

    /**
     * The next swipe began before the last one had settled: its tab is selected now, and this swipe goes
     * on from there. Its picture covers the page until the page area has heard of it.
     */
    private fun catchUp(c: WindowController) {
        settling?.cancel()
        settling = null
        covering?.cancel()
        handoff = null
        val tab = landing ?: return
        landing = null
        if (c.selectedTabId() != tab.id) c.select(tab.id)
        handoff = c.engine.snapshot(tab.id)
        covering = scope.launch {
            handoffAlpha.snapTo(1f)
            withTimeoutOrNull(SETTLE_TIMEOUT_MS) { snapshotFlow { pageShows == tab.id }.first { it } }
            handoff = null
        }
    }

    fun drag(c: WindowController, dx: Float) {
        if (settling != null) catchUp(c)
        val next = c.neighbourTab(if (dx < 0) 1 else -1)
        target = next
        scope.launch { offset.snapTo(if (next != null) dx else dx * 0.25f) }
    }

    fun release(c: WindowController, velocity: Float) {
        val off = offset.value
        val dir = if (off < 0) 1 else -1
        val next = target
        val flick = abs(velocity) > 1000f && sign(velocity) == sign(off) && abs(off) > pageWidth * 0.06f
        val commit = next != null && (abs(off) > pageWidth * 0.5f || flick)
        landing = next.takeIf { commit }
        settling = scope.launch {
            if (commit && next != null) {
                offset.animateTo(-dir * pageWidth, tween(220, easing = FastOutSlowInEasing))
                covering?.cancel()
                handoff = c.engine.snapshot(next.id)
                handoffAlpha.snapTo(1f)
                c.select(next.id)
                withTimeoutOrNull(SETTLE_TIMEOUT_MS) { snapshotFlow { pageShows == next.id && addressShows == next.id }.first { it } }
                // One frame: the neighbour goes and the page and address (now the new tab's) come back.
                landing = null
                target = null
                offset.snapTo(0f)
                if (handoff != null) {
                    delay(120)
                    handoffAlpha.animateTo(0f, tween(180))
                }
                handoff = null
            } else {
                if (next == null && abs(off) > pageWidth * 0.04f) scope.launch {
                    shake.snapTo(0f)
                    shake.animateTo(0f, keyframes { durationMillis = 320; 14f at 50; -11f at 120; 7f at 190; -3f at 260 })
                }
                offset.animateTo(0f, spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow))
                target = null
            }
        }
    }
}

/** The neighbouring tab sliding in: its last picture, or its icon and title if it has none yet. */
@Composable
fun NeighbourPage(c: WindowController, tab: Tab, modifier: Modifier) {
    val snap = remember(tab.id) { c.engine.snapshot(tab.id) }
    val colors = LocalSpaceColors.current
    Box(modifier.background(if (snap != null) Color.White else MaterialTheme.colorScheme.surface)) {
        if (snap != null) {
            SnapshotImage(snap, Modifier.fillMaxSize())
        } else {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Favicon(tab.url, c.engine.peekSession(tab.id)?.favicon, 48.dp, colors.accent, fetch = !c.currentSpace().isPrivate)
                Spacer(Modifier.height(14.dp))
                Text(tab.displayTitle, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                Text(Urls.displayHost(tab.url), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

@Composable
fun SnapshotImage(bitmap: Bitmap, modifier: Modifier) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Image(image, null, modifier, contentScale = ContentScale.FillWidth, alignment = Alignment.TopCenter)
}
