package app.strata.browser.ui.compact

import app.strata.browser.ui.overlays.downloadTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.gestures.draggable
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.drawBehind
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.defaultMinSize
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
import app.strata.browser.ui.components.watchWheel
import app.strata.browser.ui.components.hostOverflow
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
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val sheet = remember { TabSheet(scope, c.tabViewer) }
    LaunchedEffect(c.tabViewer) { sheet.sync(c.tabViewer) }
    Box(Modifier.fillMaxSize().onSizeChanged { sheet.height = it.height.toFloat().coerceAtLeast(1f) }) {
        PageView(c, sheet)
        // The tab viewer slides over the page (composed only while any of it shows).
        val showing by remember { androidx.compose.runtime.derivedStateOf { sheet.progress.value > 0.001f } }
        if (showing || c.tabViewer) {
            Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black.copy(alpha = 0.35f * sheet.progress.value)) })
            TabViewer(c, sheet)
        }
    }
}

@Composable
private fun TabViewer(c: WindowController, sheet: TabSheet) {
    val colors = LocalSpaceColors.current
    val (top, bottom, keyboard) = app.strata.browser.ui.theme.windowChromeInsets(c.floatingWindow)
    val density = LocalDensity.current
    val scrolling = remember(sheet) { sheet.nestedScroll(c) }
    val drag = androidx.compose.foundation.gestures.rememberDraggableState { dy -> sheet.dragBy(dy) }
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                val p = sheet.progress.value
                translationY = (1f - p) * size.height
                // Rounded top corners while it travels; square once it fills the window.
                val r = with(density) { 28.dp.toPx() } * (1f - p * p)
                shape = RoundedCornerShape(topStart = r, topEnd = r)
                clip = true
            }
            .testTag("tab-sheet")
            .background(colors.backgroundBrush())
            // Lists scroll; pulled down past their top (or dragged anywhere else), the sheet follows.
            .watchWheel { sheet.wheel = it }
            .nestedScroll(scrolling)
            .draggable(drag, androidx.compose.foundation.gestures.Orientation.Vertical, onDragStarted = { sheet.beginDrag() }, onDragStopped = { v -> sheet.release(c, v) })
            .padding(top = top + 10.dp, bottom = bottom + keyboard + 6.dp, start = 6.dp, end = 6.dp),
    ) {
        Column(Modifier.fillMaxSize()) {
            // Grab handle.
            Box(Modifier.fillMaxWidth().height(14.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.width(36.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(colors.content.copy(alpha = 0.35f)))
            }
            Sidebar(c, Modifier.weight(1f).fillMaxWidth(), showNav = false)
            app.strata.browser.ui.sidebar.ForgetListWhenGone(c)
        }
    }
}

@Composable
private fun PageView(c: WindowController, sheet: TabSheet) {
    val colors = LocalSpaceColors.current
    val (top, bottom, keyboard) = app.strata.browser.ui.theme.windowChromeInsets(c.floatingWindow)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val swipe = remember { TabSwipe(scope) }
    Column(Modifier.fillMaxSize().background(colors.backgroundBrush())) {
        // The status bar, a window caption, or a floating window's handle sit in this strip, not on the page.
        Spacer(Modifier.fillMaxWidth().height(top))
        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds()
                .onSizeChanged { swipe.pageWidth = it.width.toFloat().coerceAtLeast(1f) },
        ) {
            PageArea(c, Modifier.fillMaxSize().graphicsLayer { translationX = swipe.offset.value }, onShown = { swipe.pageShows = it })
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
        // The toolbar rides on top of the keyboard while it is open.
        Column(Modifier.padding(bottom = bottom + keyboard)) {
            SplitCards(c)
            CompactToolbar(c, swipe, sheet)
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
                Modifier.weight(1f).heightIn(min = 32.dp).clip(RoundedCornerShape(16.dp))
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
private fun CompactToolbar(c: WindowController, swipe: TabSwipe, sheet: TabSheet) {
    val colors = LocalSpaceColors.current
    val state by c.store.state.collectAsState()
    // From the state this composable has seen (not the newest store value), so the address changes
    // in the same frame as everything else drawn from it; the tab swipe waits for it (TabSwipe).
    val focusedId = c.focusedTabId(state)
    val s = focusedId?.let { c.engine.session(it) }
    androidx.compose.runtime.SideEffect { swipe.addressShows = focusedId }
    val density = LocalDensity.current
    var capsuleWidth by remember { mutableFloatStateOf(1f) }
    CompositionLocalProvider(LocalContentColor provides colors.content) {
        Row(Modifier.fillMaxWidth().height(70.dp).padding(start = 14.dp, end = 14.dp, top = 9.dp, bottom = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.clip(RoundedCornerShape(24.dp)).background(colors.content.copy(alpha = 0.10f)).padding(2.dp)) {
                ChromeButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", { c.back() }, enabled = s?.canGoBack == true || c.returnsToOpener(s?.tabId, state), size = 44.dp)
                if (s?.canGoForward == true) ChromeButton(Icons.AutoMirrored.Rounded.ArrowForward, "Forward", { c.forward() }, size = 44.dp)
            }
            Spacer(Modifier.width(10.dp))
            val progress by animateFloatAsState(if (s?.loading == true) (s.progress / 100f).coerceAtLeast(0.04f) else 0f, if (s?.loading == true) tween(180) else snap(), label = "progress")
            Box(
                Modifier
                    .weight(1f)
                    .height(50.dp)
                    .graphicsLayer { translationX = swipe.shake.value * density.density }
                    .clip(RoundedCornerShape(24.dp))
                    .background(colors.content.copy(alpha = 0.12f))
                    .onSizeChanged { capsuleWidth = it.width.toFloat().coerceAtLeast(1f) }
                    .pointerInput(Unit) {
                        // Sideways: swipe between tabs (page and address follow the finger). Up: the
                        // tab viewer slides up with the finger.
                        val tracker = androidx.compose.ui.input.pointer.util.VelocityTracker()
                        var total = androidx.compose.ui.geometry.Offset.Zero
                        var axis = 0 // 0 undecided, 1 sideways, 2 vertical
                        detectDragGestures(
                            onDragStart = { total = androidx.compose.ui.geometry.Offset.Zero; axis = 0; tracker.resetTracking() },
                            onDragEnd = {
                                when (axis) {
                                    1 -> swipe.release(c, tracker.calculateVelocity().x)
                                    2 -> sheet.release(c, tracker.calculateVelocity().y)
                                }
                            },
                            onDragCancel = {
                                if (axis == 1) swipe.release(c, 0f)
                                if (axis == 2) sheet.release(c, 0f)
                            },
                        ) { change, amount ->
                            change.consume()
                            total += amount
                            tracker.addPosition(change.uptimeMillis, change.position)
                            if (axis == 0 && total.getDistance() > 12.dp.toPx()) {
                                axis = if (abs(total.x) > abs(total.y) * 1.35f) 1 else 2
                                if (axis == 2) { sheet.beginDrag(); sheet.dragBy(total.y) }
                            } else if (axis == 2) sheet.dragBy(amount.y)
                            if (axis == 1) swipe.drag(c, total.x)
                        }
                    }
                    .browserClickable({ c.editAddress() }, onContextMenu = { c.newTab() }, menuLabel = "New Tab"),
            ) {
                if (progress > 0f) Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(colors.accent.copy(alpha = colors.loadingFill)))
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
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = hostOverflow(next.url),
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
                            Text(Urls.displayHost(url), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = hostOverflow(url))
                        }
                    }
                    if (s?.loading == true) ChromeButton(Icons.Rounded.Close, "Stop", { c.stop() }, size = 36.dp, iconSize = 18.dp)
                    else ChromeButton(Icons.Rounded.Refresh, "Reload", { c.reload() }, size = 36.dp, iconSize = 18.dp, enabled = s != null)
                }
            }
            Spacer(Modifier.width(10.dp))
            val count = state.tabsIn(c.currentSpace(state).id).count { it.kind == app.strata.browser.model.TabKind.TEMP }
            var newMenu by remember { mutableStateOf(false) }
            // Downloads land here when the tab viewer (which holds the Archive button) is closed.
            Box(Modifier.downloadTarget(c, "tabs").clip(RoundedCornerShape(24.dp)).background(colors.content.copy(alpha = 0.10f)).padding(2.dp)) {
                Box(
                    Modifier.size(44.dp).browserClickable(
                        { c.tabViewer = true }, onContextMenu = { newMenu = true }, label = "Tabs",
                        state = "$count open" + if (c.newDownloads > 0) ", new downloads in the Archive" else "",
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    // The square and its count are sized in dp, like the icon it replaces: sp digits grew
                    // with the font size and spilled over the outline (the button says the count).
                    val digits = with(density) { 9.dp.toSp() }
                    Box(
                        Modifier.defaultMinSize(14.5.dp, 14.5.dp).border(1.8.dp, LocalContentColor.current, RoundedCornerShape(2.5.dp)).padding(horizontal = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (count > 99) ":D" else "$count", maxLines = 1, softWrap = false,
                            style = androidx.compose.ui.text.TextStyle(
                                fontSize = digits, lineHeight = digits, fontWeight = FontWeight.Bold,
                                lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center, androidx.compose.ui.text.style.LineHeightStyle.Trim.Both),
                            ),
                        )
                    }
                }
                NewMenu(c, newMenu) { newMenu = false }
            }
        }
    }
}
