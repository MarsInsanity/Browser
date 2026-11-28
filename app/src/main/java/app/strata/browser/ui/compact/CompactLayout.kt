package app.strata.browser.ui.compact

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CropSquare
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ChromeButton
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.page.PageArea
import app.strata.browser.ui.sidebar.NewMenu
import app.strata.browser.ui.sidebar.Sidebar
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.ui.theme.backgroundBrush
import app.strata.browser.util.Urls
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun CompactLayout(c: WindowController) {
    AnimatedContent(
        targetState = c.tabViewer,
        transitionSpec = { (fadeIn(tween(200)) + scaleIn(initialScale = 0.96f)) togetherWith fadeOut(tween(140)) },
        label = "compact",
    ) { viewer ->
        if (viewer) TabViewer(c) else PageView(c)
    }
}

@Composable
private fun TabViewer(c: WindowController) {
    val colors = LocalSpaceColors.current
    val (top, bottom) = app.strata.browser.ui.theme.windowChromeInsets(c.floatingWindow)
    Box(Modifier.fillMaxSize().background(colors.backgroundBrush()).padding(top = top + 10.dp, bottom = bottom + 6.dp, start = 6.dp, end = 6.dp)) {
        Sidebar(c, Modifier.fillMaxSize(), showNav = false)
    }
}

@Composable
private fun PageView(c: WindowController) {
    val colors = LocalSpaceColors.current
    val (top, bottom) = app.strata.browser.ui.theme.windowChromeInsets(c.floatingWindow)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val swipe = remember { TabSwipe(scope) }
    Column(Modifier.fillMaxSize().background(colors.backgroundBrush()).imePadding()) {
        // The status bar, a window caption, or a floating window's handle sit in this strip, not on the page.
        Spacer(Modifier.fillMaxWidth().height(top))
        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds()
                .onSizeChanged { swipe.pageWidth = it.width.toFloat().coerceAtLeast(1f) },
        ) {
            PageArea(c, Modifier.fillMaxSize().graphicsLayer { translationX = swipe.offset.value })
            swipe.target?.let { next ->
                NeighbourPage(
                    c, next,
                    Modifier.fillMaxSize().graphicsLayer {
                        val off = swipe.offset.value
                        translationX = if (off < 0) off + swipe.pageWidth else off - swipe.pageWidth
                    },
                )
            }
            swipe.handoff?.let { SnapshotImage(it, Modifier.fillMaxSize().graphicsLayer { alpha = swipe.handoffAlpha.value }) }
        }
        Column(Modifier.padding(bottom = bottom)) {
            SplitCards(c)
            CompactToolbar(c, swipe)
        }
    }
}

/** On narrow screens a Split View shows one card at a time; these chips switch between cards. */
@Composable
private fun SplitCards(c: WindowController) {
    val state by c.store.state.collectAsState()
    val colors = LocalSpaceColors.current
    val selected = state.tab(c.selectedTabId(c.currentSpace(state).id, state)) ?: return
    val group = state.split(selected.splitGroupId) ?: return
    val focused = c.focusedTabId(state)
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
        for (id in group.tabIds) {
            val tab = state.tab(id) ?: continue
            val active = id == focused
            Row(
                Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(16.dp))
                    .background(if (active) colors.content.copy(alpha = 0.22f) else colors.content.copy(alpha = 0.08f))
                    .browserClickable({ c.store.focusInSplit(group.id, id) }, label = tab.displayTitle)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                app.strata.browser.ui.components.Favicon(tab.url, c.engine.peekSession(id)?.favicon, 14.dp, colors.accent)
                Spacer(Modifier.width(6.dp))
                Text(tab.displayTitle, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.content)
            }
        }
    }
}

@Composable
private fun CompactToolbar(c: WindowController, swipe: TabSwipe) {
    val colors = LocalSpaceColors.current
    val state by c.store.state.collectAsState()
    val s = c.focusedSession()
    val density = LocalDensity.current
    var capsuleWidth by remember { mutableFloatStateOf(1f) }
    CompositionLocalProvider(LocalContentColor provides colors.content) {
        Row(Modifier.fillMaxWidth().height(70.dp).padding(start = 14.dp, end = 14.dp, top = 9.dp, bottom = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.clip(RoundedCornerShape(24.dp)).background(colors.content.copy(alpha = 0.10f)).padding(2.dp)) {
                ChromeButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", { c.back() }, enabled = s?.canGoBack == true, size = 44.dp)
                if (s?.canGoForward == true) ChromeButton(Icons.AutoMirrored.Rounded.ArrowForward, "Forward", { c.forward() }, size = 44.dp)
            }
            Spacer(Modifier.width(10.dp))
            val progress = if (s?.loading == true) (s.progress / 100f).coerceAtLeast(0.04f) else 0f
            Box(
                Modifier
                    .weight(1f)
                    .height(50.dp)
                    .graphicsLayer { translationX = swipe.shake.value * density.density }
                    .clip(RoundedCornerShape(24.dp))
                    .background(colors.content.copy(alpha = 0.12f))
                    .onSizeChanged { capsuleWidth = it.width.toFloat().coerceAtLeast(1f) }
                    .pointerInput(Unit) {
                        // Sideways: swipe between tabs (page and address follow the finger). Up: tab viewer.
                        val tracker = androidx.compose.ui.input.pointer.util.VelocityTracker()
                        var total = androidx.compose.ui.geometry.Offset.Zero
                        var axis = 0 // 0 undecided, 1 sideways, 2 vertical
                        detectDragGestures(
                            onDragStart = { total = androidx.compose.ui.geometry.Offset.Zero; axis = 0; tracker.resetTracking() },
                            onDragEnd = {
                                when (axis) {
                                    1 -> swipe.release(c, tracker.calculateVelocity().x)
                                    2 -> if (-total.y > 64.dp.toPx() && abs(total.y) > abs(total.x) * 1.2f) c.tabViewer = true
                                }
                            },
                            onDragCancel = { if (axis == 1) swipe.release(c, 0f) },
                        ) { change, amount ->
                            change.consume()
                            total += amount
                            tracker.addPosition(change.uptimeMillis, change.position)
                            if (axis == 0 && total.getDistance() > 12.dp.toPx()) axis = if (abs(total.x) > abs(total.y) * 1.35f) 1 else 2
                            if (axis == 1) swipe.drag(c, total.x)
                        }
                    }
                    .browserClickable({ c.editAddress() }, onContextMenu = { c.newTab() }),
            ) {
                if (progress > 0f) Box(Modifier.fillMaxSize().fillMaxWidth(progress).background(colors.accent.copy(alpha = 0.55f)))
                // The neighbouring tab's address slides in alongside, as the page does.
                swipe.target?.let { next ->
                    Row(
                        Modifier.fillMaxSize().padding(horizontal = 52.dp).graphicsLayer {
                            val p = swipe.offset.value / swipe.pageWidth
                            translationX = (p + if (p < 0) 1f else -1f) * capsuleWidth
                        },
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (Urls.isSecure(next.url)) Icon(Icons.Rounded.Lock, null, Modifier.size(12.dp), tint = colors.contentSecondary)
                        Spacer(Modifier.width(4.dp))
                        Text(
                            if (next.url == Urls.NEW_TAB) "Search or enter address" else Urls.displayHost(next.url),
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    Modifier.fillMaxSize().padding(horizontal = 8.dp)
                        .graphicsLayer { translationX = swipe.offset.value / swipe.pageWidth * capsuleWidth },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        ChromeButton(Icons.Rounded.MoreHoriz, "Page actions", { c.siteControls = true }, size = 36.dp, iconSize = 18.dp, enabled = s != null)
                        app.strata.browser.ui.site.PageActionsBadge(s, Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 4.dp))
                    }
                    val url = s?.url.orEmpty()
                    if (url.isEmpty() || url == Urls.NEW_TAB) {
                        Icon(Icons.Rounded.Search, null, Modifier.size(15.dp), tint = colors.contentSecondary)
                        Spacer(Modifier.width(6.dp))
                        Text("Search or enter address", fontSize = 15.sp, color = colors.contentSecondary, modifier = Modifier.weight(1f), maxLines = 1)
                    } else {
                        Row(Modifier.weight(1f), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                            if (Urls.isSecure(url)) Icon(Icons.Rounded.Lock, null, Modifier.size(12.dp), tint = colors.contentSecondary)
                            Spacer(Modifier.width(4.dp))
                            Text(Urls.displayHost(url), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (s?.loading == true) ChromeButton(Icons.Rounded.Close, "Stop", { c.stop() }, size = 36.dp, iconSize = 18.dp)
                    else ChromeButton(Icons.Rounded.Refresh, "Reload", { c.reload() }, size = 36.dp, iconSize = 18.dp, enabled = s != null)
                }
            }
            Spacer(Modifier.width(10.dp))
            val count = state.tabsIn(c.currentSpace(state).id).count { it.kind == app.strata.browser.model.TabKind.TEMP }
            var newMenu by remember { mutableStateOf(false) }
            Box(Modifier.clip(RoundedCornerShape(24.dp)).background(colors.content.copy(alpha = 0.10f)).padding(2.dp)) {
                Box(
                    Modifier.size(44.dp).browserClickable({ c.tabViewer = true }, onContextMenu = { newMenu = true }, label = "Tabs"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.CropSquare, null, Modifier.size(22.dp))
                    Text(if (count > 99) ":D" else "$count", fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.offset(1.dp, (-1).dp))
                }
                NewMenu(c, newMenu) { newMenu = false }
            }
        }
    }
}
