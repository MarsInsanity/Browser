package app.strata.browser.ui.page

import android.widget.FrameLayout
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import kotlin.math.roundToInt
import app.strata.browser.model.SplitLayout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.zIndex
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import app.strata.browser.ui.components.SpaceIcon
import app.strata.browser.ui.theme.backgroundBrush
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.strata.browser.engine.PageError
import app.strata.browser.model.SplitGroup
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ChromeButton
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.PagePromptDialog
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.components.rememberHover
import app.strata.browser.ui.theme.Ink
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.util.Urls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** The selected tab (or its Split View) for this window. */
@Composable
fun PageArea(c: WindowController, modifier: Modifier = Modifier, onShown: ((String?) -> Unit)? = null) {
    val state by c.store.state.collectAsState()
    val space = c.currentSpace(state)
    val tab = state.tab(c.selectedTabId(space.id, state))
    // The tab (or focused split card) drawn here, as composed: the compact tab swipe waits for it.
    if (onShown != null) {
        val shown = c.focusedTabId(state)
        androidx.compose.runtime.SideEffect { onShown(shown) }
    }
    Box(modifier) {
        when {
            tab == null -> StartPage(c, Modifier.fillMaxSize())
            else -> {
                val group = state.split(tab.splitGroupId)
                if (group != null && !c.compact) SplitView(c, group, Modifier.fillMaxSize())
                else PageSlot(c, group?.focusedTabId?.takeIf { group.tabIds.contains(it) } ?: tab.id, focused = true, Modifier.fillMaxSize())
            }
        }
        if (c.splitDropHint) {
            // Shown while a sidebar tab is dragged over the page.
            Box(
                Modifier.fillMaxSize().padding(8.dp).border(3.dp, LocalSpaceColors.current.accent, RoundedCornerShape(12.dp))
                    .background(LocalSpaceColors.current.accent.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 6.dp) {
                    Text("Drop to open in Split View", Modifier.padding(horizontal = 16.dp, vertical = 10.dp), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
fun PageSlot(c: WindowController, tabId: String, focused: Boolean, modifier: Modifier = Modifier) {
    val state by c.store.state.collectAsState()
    val tab = state.tab(tabId) ?: state.tab(c.peek?.session?.tabId)
    val session = c.engine.session(tabId)
    // Null only without a window to attach a WebView to (screenshot tests): the page card, start
    // page and overlays still draw.
    val host = c.activity
    val elsewhere = session.hostWindowId != null && session.hostWindowId != c.windowId
    var steal by remember(tabId) { mutableStateOf(false) }
    // Also what shows beside a page held at its earlier size while the area grows (PageContainer).
    val settings = app.strata.browser.ui.theme.LocalAppSettings.current
    val backdrop = if (settings.forceDarkPages && app.strata.browser.ui.theme.isDark(settings)) Color(0xFF202124) else Color.White
    Box(modifier.background(backdrop)) {
        val isStart = tab != null && tab.url == Urls.NEW_TAB && !session.loaded
        when {
            isStart -> StartPage(c, Modifier.fillMaxSize())
            elsewhere && !steal -> ElsewherePlaceholder { steal = true }
            host == null -> {}
            else -> key(tabId) {
                AndroidView(
                    // Holds the page's size while a drag or animation keeps resizing it (see PageContainer).
                    factory = { ctx -> PageContainer(ctx) },
                    update = { frame ->
                        // Re-runs when the host window or the crash state changes (both are read here).
                        val owner = session.hostWindowId
                        val crashed = session.error is PageError.Crashed
                        if (!crashed && (owner == null || owner == c.windowId || steal)) {
                            c.engine.attach(tabId, frame, host)
                            if (steal) steal = false
                        }
                    },
                    onRelease = { frame -> c.engine.detach(tabId, frame) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        session.error?.let {
            ErrorOverlay(it, onRetry = { c.engine.reload(tabId) }, onBack = { c.engine.leaveBlocked(tabId) }, onContinue = { c.engine.continueBlocked(tabId) })
        }
        SwipeIndicator(session.swipeProgress)
        PullIndicator(session.pullProgress, session.pullRefreshing)
        LinkStatus(session.hoverUrl, Modifier.align(Alignment.BottomStart))
        AnimatedVisibility(
            focused && c.findOpen, Modifier.align(Alignment.TopCenter),
            enter = slideInVertically(spring(dampingRatio = 0.85f, stiffness = 600f)) { -it } + fadeIn(),
            exit = slideOutVertically(tween(160)) { -it } + fadeOut(tween(140)),
        ) { FindBar(c, tabId, Modifier) }
        if (focused) session.prompt?.let { PagePromptDialog(it) }
        if (session.loading && c.compact) {
            Box(Modifier.align(Alignment.TopStart).fillMaxWidth(session.progress / 100f).height(2.dp).background(LocalSpaceColors.current.accent))
        }
    }
}

@Composable
private fun ElsewherePlaceholder(onShowHere: () -> Unit) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Rounded.OpenInNew, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Text("This tab is open in another window", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        Button(onClick = onShowHere) { Text("Show Here") }
    }
}

/**
 * Split View: two to four pages side by side, top to bottom, or in a grid (two on top and one or
 * two below). Every divider drags to resize; a pane's grip (the strip on top) drags it onto
 * another pane's place, as in Zen.
 */
@Composable
fun SplitView(c: WindowController, group: SplitGroup, modifier: Modifier = Modifier) {
    val colors = LocalSpaceColors.current
    val focused = c.focusedTabId()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val gap = with(density) { 8.dp.toPx() }
        val grip = with(density) { 14.dp.toPx() }
        val n = group.tabIds.size
        val layout = if (group.layout == SplitLayout.GRID && n < 3) SplitLayout.COLUMNS else group.layout
        // Sizes follow the finger while a divider is dragged, and are saved when it lets go.
        val weightsState = remember(group.id, group.tabIds, layout) { mutableStateOf(group.weights.takeIf { it.size == n } ?: List(n) { 1f }) }
        val rowSplitState = remember(group.id, group.tabIds, layout) { androidx.compose.runtime.mutableFloatStateOf(group.rowSplit) }
        val colSplitsState = remember(group.id, group.tabIds, layout) { mutableStateOf(group.colSplits.takeIf { it.size == 2 } ?: listOf(0.5f, 0.5f)) }
        val rects = splitRects(layout, n, width, height, gap, weightsState.value, rowSplitState.floatValue, colSplitsState.value)
        val latestGroup by androidx.compose.runtime.rememberUpdatedState(group)
        val latestRects by androidx.compose.runtime.rememberUpdatedState(rects)
        // Dragging a pane by its grip: where it is and which pane's place it would take.
        val dragFromState = remember(group.id) { androidx.compose.runtime.mutableIntStateOf(-1) }
        val dragOffsetState = remember(group.id) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
        fun dropTarget(from: Int, offset: androidx.compose.ui.geometry.Offset, all: List<androidx.compose.ui.geometry.Rect>): Int {
            val r = all.getOrNull(from) ?: return from
            val point = androidx.compose.ui.geometry.Offset(r.center.x, r.top + grip / 2) + offset
            return all.indexOfFirst { it.contains(point) }.takeIf { it >= 0 } ?: from
        }
        val dragFrom = dragFromState.intValue
        val target = if (dragFrom < 0) -1 else dropTarget(dragFrom, dragOffsetState.value, rects)
        group.tabIds.forEachIndexed { i, id ->
            // (No early return out of key {}: the Compose compiler turns it into an invalid method.)
            val r = rects.getOrNull(i)
            if (r != null) key(id) {
                val isFocused = id == focused
                val dragged = i == dragFrom
                Column(
                    Modifier
                        .offset { androidx.compose.ui.unit.IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                        .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
                        .zIndex(if (dragged) 1f else 0f)
                        .graphicsLayer {
                            if (dragged) {
                                translationX = dragOffsetState.value.x
                                translationY = dragOffsetState.value.y
                                scaleX = 0.96f; scaleY = 0.96f; alpha = 0.92f
                            }
                        },
                ) {
                    // The pane's grip: a slim strip above the page, so it covers none of it.
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .pointerHoverIcon(PointerIcon(android.view.PointerIcon.TYPE_GRAB))
                            .semantics { contentDescription = "Move pane" }
                            .pointerInput(group.id, i, dragFromState, dragOffsetState) {
                                detectDragGestures(
                                    onDragStart = { dragFromState.intValue = i; dragOffsetState.value = androidx.compose.ui.geometry.Offset.Zero },
                                    onDragEnd = {
                                        val g = latestGroup
                                        val from = dragFromState.intValue
                                        val to = dropTarget(from, dragOffsetState.value, latestRects)
                                        if (from >= 0 && to != from && to < g.tabIds.size) {
                                            val ids = g.tabIds.toMutableList()
                                            // In a grid the two panes swap places; in a row or column the pane moves there.
                                            if (g.layout == SplitLayout.GRID && g.tabIds.size >= 3) ids[from] = ids[to].also { ids[to] = ids[from] }
                                            else ids.add(to, ids.removeAt(from))
                                            c.store.setSplitOrder(g.id, ids)
                                        }
                                        dragFromState.intValue = -1
                                        dragOffsetState.value = androidx.compose.ui.geometry.Offset.Zero
                                    },
                                    onDragCancel = { dragFromState.intValue = -1; dragOffsetState.value = androidx.compose.ui.geometry.Offset.Zero },
                                ) { change, amount ->
                                    change.consume()
                                    dragOffsetState.value += amount
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.width(32.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(colors.content.copy(alpha = if (dragged || isFocused) 0.55f else 0.3f)))
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .then(if (isFocused) Modifier.border(2.dp, colors.accent.copy(alpha = 0.9f), RoundedCornerShape(10.dp)) else Modifier),
                    ) {
                        PageSlot(c, id, focused = isFocused, Modifier.fillMaxSize())
                        if (!isFocused) {
                            // A tap anywhere on an unfocused card focuses it.
                            Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.04f)).browserClickable({ c.store.focusInSplit(group.id, id) }))
                        }
                        if (i == target && !dragged) {
                            // Where the dragged pane will land.
                            Box(Modifier.matchParentSize().background(colors.accent.copy(alpha = 0.22f)).border(2.dp, colors.accent, RoundedCornerShape(10.dp)))
                        }
                    }
                }
            }
        }
        // Dividers.
        fun resizeWeights(i: Int, delta: Float, total: Float) {
            val w = weightsState.value
            val sum = w.sum()
            val d = delta / total * sum
            val min = 0.15f * sum / w.size
            val a = (w[i] + d).coerceAtLeast(min)
            val b = (w[i + 1] - d).coerceAtLeast(min)
            if (a + b <= w[i] + w[i + 1] + 0.001f) weightsState.value = w.toMutableList().also { it[i] = a; it[i + 1] = b }
        }
        when (layout) {
            SplitLayout.COLUMNS, SplitLayout.ROWS -> for (i in 0 until n - 1) {
                val a = rects[i]
                val b = rects.getOrNull(i + 1) ?: break
                val columns = layout == SplitLayout.COLUMNS
                val area = if (columns) androidx.compose.ui.geometry.Rect(a.right, 0f, b.left, height) else androidx.compose.ui.geometry.Rect(0f, a.bottom, width, b.top)
                SplitDivider(area, vertical = columns, label = "Resize panes",
                    onDrag = { d -> resizeWeights(i, d, if (columns) width else height) },
                    onEnd = { c.store.setSplitWeights(group.id, weightsState.value) })
            }
            SplitLayout.GRID -> {
                val save = { c.store.setSplitGrid(group.id, rowSplitState.floatValue, colSplitsState.value) }
                val topH = rects[0].bottom
                SplitDivider(androidx.compose.ui.geometry.Rect(0f, topH, width, rects[2].top), vertical = false, label = "Resize rows",
                    onDrag = { d -> rowSplitState.floatValue = (rowSplitState.floatValue + d / (height - gap)).coerceIn(0.15f, 0.85f) }, onEnd = save)
                for (row in 0..1) {
                    val left = if (row == 0) rects[0] else rects.getOrNull(2) ?: continue
                    val right = if (row == 0) rects[1] else rects.getOrNull(3) ?: continue
                    SplitDivider(androidx.compose.ui.geometry.Rect(left.right, left.top, right.left, left.bottom), vertical = true, label = "Resize columns",
                        onDrag = { d -> colSplitsState.value = colSplitsState.value.toMutableList().also { it[row] = (it[row] + d / (width - gap)).coerceIn(0.15f, 0.85f) } }, onEnd = save)
                }
            }
        }
    }
}

/** A draggable divider between Split View panes, filling [area] (px, in the split's coordinates). */
@Composable
private fun SplitDivider(area: androidx.compose.ui.geometry.Rect, vertical: Boolean, label: String, onDrag: (Float) -> Unit, onEnd: () -> Unit) {
    val colors = LocalSpaceColors.current
    val density = LocalDensity.current
    val (hover, hovered) = rememberHover()
    val drag by androidx.compose.runtime.rememberUpdatedState(onDrag)
    val end by androidx.compose.runtime.rememberUpdatedState(onEnd)
    Box(
        Modifier
            .offset { androidx.compose.ui.unit.IntOffset(area.left.roundToInt(), area.top.roundToInt()) }
            .size(with(density) { area.width.toDp() }, with(density) { area.height.toDp() })
            .hoverable(hover)
            .semantics { contentDescription = label }
            .pointerHoverIcon(PointerIcon(if (vertical) android.view.PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW else android.view.PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW))
            .pointerInput(vertical, label) {
                if (vertical) detectHorizontalDragGestures(onDragEnd = { end() }) { change, dx -> change.consume(); drag(dx) }
                else detectVerticalDragGestures(onDragEnd = { end() }) { change, dy -> change.consume(); drag(dy) }
            },
        contentAlignment = Alignment.Center,
    ) {
        val pill = colors.content.copy(alpha = if (hovered) 0.5f else 0.28f)
        if (vertical) Box(Modifier.width(2.dp).height(46.dp).clip(RoundedCornerShape(1.dp)).background(pill))
        else Box(Modifier.width(46.dp).height(2.dp).clip(RoundedCornerShape(1.dp)).background(pill))
    }
}

/** Where each pane goes, in reading order, for [layout] in a [width]×[height] area with [gap] between panes. */
internal fun splitRects(
    layout: SplitLayout, n: Int, width: Float, height: Float, gap: Float,
    weights: List<Float>, rowSplit: Float, colSplits: List<Float>,
): List<androidx.compose.ui.geometry.Rect> {
    fun along(total: Float, shares: List<Float>): List<Pair<Float, Float>> {
        val usable = (total - gap * (shares.size - 1)).coerceAtLeast(0f)
        val sum = shares.sum().takeIf { it > 0f } ?: 1f
        var start = 0f
        return shares.map { share -> val size = usable * share / sum; (start to size).also { start += size + gap } }
    }
    val w = weights.takeIf { it.size == n } ?: List(n) { 1f }
    return when {
        layout == SplitLayout.ROWS -> along(height, w).map { (y, h) -> androidx.compose.ui.geometry.Rect(0f, y, width, y + h) }
        layout == SplitLayout.GRID && n >= 3 -> {
            val topH = (height - gap) * rowSplit.coerceIn(0.15f, 0.85f)
            val bottomY = topH + gap
            val top = along(width, listOf(colSplits[0], 1f - colSplits[0])).map { (x, cw) -> androidx.compose.ui.geometry.Rect(x, 0f, x + cw, topH) }
            val bottom = if (n == 3) listOf(androidx.compose.ui.geometry.Rect(0f, bottomY, width, height))
            else along(width, listOf(colSplits[1], 1f - colSplits[1])).map { (x, cw) -> androidx.compose.ui.geometry.Rect(x, bottomY, x + cw, height) }
            top + bottom
        }
        else -> along(width, w).map { (x, cw) -> androidx.compose.ui.geometry.Rect(x, 0f, x + cw, height) }
    }
}

@Composable
private fun SwipeIndicator(progress: Float) {
    if (progress == 0f) return
    val back = progress > 0
    val amount = abs(progress).coerceAtMost(1f)
    val colors = LocalSpaceColors.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val x = if (back) (-40 + 72 * amount).dp else maxWidth - (32 + 72 * amount).dp
        Box(
            Modifier
                .offset(x = x, y = maxHeight / 2 - 24.dp)
                .size(48.dp)
                .shadow(6.dp, CircleShape)
                .clip(CircleShape)
                .background(if (amount >= 1f) colors.accent else MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (back) Icons.AutoMirrored.Rounded.ArrowBack else Icons.AutoMirrored.Rounded.ArrowForward, null,
                tint = if (amount >= 1f) colors.onAccent else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** Pull to refresh: a disc that follows the pull and turns accent once releasing will reload. */
@Composable
private fun PullIndicator(progress: Float, refreshing: Boolean) {
    if (progress == 0f && !refreshing) return
    val colors = LocalSpaceColors.current
    val amount = if (refreshing) 1f else progress.coerceAtMost(1.5f)
    val ready = refreshing || progress >= 1f
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(
            Modifier
                .offset(y = (-44 + 76 * amount.coerceAtMost(1f) + 16 * (amount - 1f).coerceAtLeast(0f)).dp)
                .size(44.dp)
                .shadow(6.dp, CircleShape)
                .clip(CircleShape)
                .background(if (ready) colors.accent else MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center,
        ) {
            if (refreshing) {
                androidx.compose.material3.CircularProgressIndicator(Modifier.size(22.dp), color = colors.onAccent, strokeWidth = 2.5.dp)
            } else {
                Icon(
                    Icons.Rounded.Refresh, "Pull to refresh",
                    Modifier.size(24.dp).graphicsLayer { rotationZ = 300f * amount; alpha = (0.4f + amount).coerceAtMost(1f) },
                    tint = if (ready) colors.onAccent else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun LinkStatus(url: String?, modifier: Modifier) {
    AnimatedVisibility(url != null, modifier, enter = fadeIn(), exit = fadeOut()) {
        Surface(
            Modifier.padding(6.dp).widthIn(max = 520.dp),
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
            shadowElevation = 2.dp,
        ) {
            Text(url.orEmpty(), Modifier.padding(horizontal = 10.dp, vertical = 4.dp), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun ErrorOverlay(error: PageError, onRetry: () -> Unit, onBack: () -> Unit = {}, onContinue: () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val (icon, title, body) = when (error) {
            is PageError.Network -> Triple(
                Icons.Rounded.CloudOff,
                "Can't open this page",
                "${Urls.displayHost(error.url)} couldn't be reached. ${error.description}".trim(),
            )
            is PageError.Crashed -> Triple(
                Icons.Rounded.ErrorOutline,
                if (error.outOfMemory) "This page was unloaded to save memory" else "This page crashed",
                "Reload to continue where you left off.",
            )
            is PageError.Blocked -> Triple(
                Icons.Rounded.Shield,
                "Blocked",
                "Strata blocked ${Urls.displayHost(error.url)}. Your filter lists have it as an ad, tracking, scam or malware site.",
            )
        }
        Icon(icon, null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(14.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        if (error is PageError.Blocked) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onContinue) { Text("Continue once") }
                Button(onClick = onBack) { Text("Go back") }
            }
        } else {
            Button(onClick = onRetry) { Text("Reload") }
        }
    }
}

@Composable
private fun FindBar(c: WindowController, tabId: String, modifier: Modifier) {
    val session = c.engine.session(tabId)
    var query by remember(tabId) { mutableStateOf(session.find?.query ?: "") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Surface(
        modifier.padding(12.dp).widthIn(max = 440.dp).fillMaxWidth(),
        shape = RoundedCornerShape(14.dp), shadowElevation = 6.dp, color = MaterialTheme.colorScheme.surface,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp).height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                query,
                { query = it; c.engine.find(tabId, it) },
                singleLine = true,
                textStyle = TextStyle(fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { c.engine.findNext(tabId, true) }),
                modifier = Modifier.weight(1f).focusRequester(focus),
                decorationBox = { inner -> if (query.isEmpty()) Text("Find in page", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp); inner() },
            )
            val f = session.find
            if (f != null && query.isNotEmpty()) Text(if (f.total == 0) "No matches" else "${f.active} of ${f.total}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChromeButton(Icons.Rounded.KeyboardArrowUp, "Previous", { c.engine.findNext(tabId, false) }, tint = MaterialTheme.colorScheme.onSurface)
            ChromeButton(Icons.Rounded.KeyboardArrowDown, "Next", { c.engine.findNext(tabId, true) }, tint = MaterialTheme.colorScheme.onSurface)
            ChromeButton(Icons.Rounded.Close, "Done", { c.closeFind() }, tint = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Empty tab: greeting, search and frequently visited sites, wearing the Space's colors. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun StartPage(c: WindowController, modifier: Modifier = Modifier) {
    val colors = LocalSpaceColors.current
    val space = c.currentSpace()
    val compact = c.compact
    val scheme = MaterialTheme.colorScheme
    val engine = c.app.settings.searchEngineFor(space).name
    val top by produceState(emptyList<app.strata.browser.data.HistoryItem>(), space.storageId) {
        value = withContext(Dispatchers.IO) {
            runCatching { c.app.history.recent(space.storageId, 300) }.getOrDefault(emptyList())
                .filter { Urls.isHttp(it.url) && !Urls.displayHost(it.url).startsWith("accounts.") }
                .groupBy { Urls.baseDomain(Urls.host(it.url)) }
                .mapNotNull { (_, v) -> v.maxByOrNull { it.visits }?.let { best -> best to v.sumOf { it.visits } } }
                .sortedByDescending { it.second }.map { it.first }.take(if (compact) 8 else 12)
        }
    }
    val greeting = remember {
        when (java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "Good morning"
            in 12..17 -> "Good afternoon"
            else -> "Good evening"
        }
    }
    Box(modifier.background(scheme.surface)) {
        // A soft wash of the Space's colors behind the header.
        Box(
            Modifier.fillMaxWidth().height(if (compact) 220.dp else 300.dp)
                .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(colors.base.copy(alpha = 0.28f), Color.Transparent))),
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = if (compact) 20.dp else 48.dp, vertical = if (compact) 32.dp else 64.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(if (compact) 60.dp else 72.dp).shadow(10.dp, RoundedCornerShape(22.dp))
                        .clip(RoundedCornerShape(22.dp)).background(colors.backgroundBrush()),
                    contentAlignment = Alignment.Center,
                ) { SpaceIcon(space.icon, space.name, if (compact) 36.dp else 44.dp, colors.content) }
                Spacer(Modifier.height(18.dp))
                Text(
                    if (space.isPrivate) "Private Browsing" else greeting,
                    color = scheme.onSurface, fontSize = if (compact) 26.sp else 32.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    if (space.isPrivate) "Strata doesn't save this session. Website data is deleted when you use Close Private Tabs or Strata restarts." else space.name,
                    color = scheme.onSurfaceVariant, fontSize = 15.sp, textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(if (compact) 24.dp else 32.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(if (compact) 54.dp else 60.dp)
                        .shadow(6.dp, RoundedCornerShape(30.dp))
                        .clip(RoundedCornerShape(30.dp))
                        .background(scheme.surfaceContainerHigh)
                        .border(1.dp, colors.accent.copy(alpha = 0.35f), RoundedCornerShape(30.dp))
                        .browserClickable({ c.paletteText = ""; c.palette = PaletteMode.NEW_TAB }, label = "Search or enter address")
                        .padding(start = 22.dp, end = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Search, null, tint = colors.accent.takeIf { colors.accent.luminanceSafe() > 0.2f } ?: scheme.primary)
                    Spacer(Modifier.width(14.dp))
                    Text(if (compact) "Search or enter address" else "Search with $engine or enter an address", color = scheme.onSurfaceVariant, fontSize = 16.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (!compact) {
                        Text("Ctrl T", fontSize = 12.sp, color = scheme.onSurfaceVariant,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(scheme.onSurface.copy(alpha = 0.07f)).padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
                if (top.isNotEmpty() && !space.isPrivate) {
                    Spacer(Modifier.height(if (compact) 28.dp else 40.dp))
                    Text("FREQUENTLY VISITED", fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = scheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 12.dp))
                    androidx.compose.foundation.layout.FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for (item in top) TopSiteTile(c, item, compact)
                    }
                }
                if (!c.app.settings.current.gettingStartedShown && !space.isPrivate) {
                    Spacer(Modifier.height(if (compact) 28.dp else 40.dp))
                    TipsCard { c.app.settings.update { it.copy(gettingStartedShown = true) } }
                }
            }
        }
    }
}

private fun Color.luminanceSafe(): Float = 0.2126f * red + 0.7152f * green + 0.0722f * blue

@Composable
private fun TopSiteTile(c: WindowController, item: app.strata.browser.data.HistoryItem, compact: Boolean) {
    val colors = LocalSpaceColors.current
    val scheme = MaterialTheme.colorScheme
    val (hover, hovered) = rememberHover()
    Column(
        Modifier
            .width(if (compact) 76.dp else 92.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (hovered) scheme.onSurface.copy(alpha = 0.06f) else Color.Transparent)
            .hoverable(hover)
            .browserClickable({ c.openFromNewTab(item.url, app.strata.browser.ui.OpenIn.CURRENT) }, label = Urls.displayHost(item.url))
            .padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(if (compact) 52.dp else 58.dp).clip(RoundedCornerShape(18.dp)).background(scheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) { Favicon(item.url, null, if (compact) 26.dp else 30.dp, colors.accent, fetch = true) }
        Spacer(Modifier.height(8.dp))
        Text(siteName(item), fontSize = 12.sp, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

/** "youtube.com" → "YouTube"-ish label: the registrable name, capitalised. */
private fun siteName(item: app.strata.browser.data.HistoryItem): String {
    val host = Urls.displayHost(item.url)
    val base = Urls.baseDomain(host) ?: host
    return base.substringBefore('.').replaceFirstChar { it.uppercase() }
}

@Composable
private fun TipsCard(onDismiss: () -> Unit) {
    val tips = listOf(
        Icons.Rounded.TouchApp to "Hold a link to Peek, or Alt-click it with a mouse. Hold a tab for its menu, or hold and drag it into a folder, the pins, or onto the page for Split View.",
        Icons.Rounded.Mouse to "Right-click or two-finger click anywhere for the page menu. Swipe two fingers sideways to go back and forward.",
        Icons.Rounded.Keyboard to "Ctrl+T searches and opens, Ctrl+S hides the sidebar, Alt+1…9 switches Spaces. Press Meta+/ for every shortcut.",
        Icons.Rounded.OpenInNew to "For another window, hold or right-click the + button (the Tabs button on a narrow window), use New Window in the … menu, or press Ctrl+N. All Windows in the same menus switches between them and reopens closed ones.",
        Icons.Rounded.Layers to "Spaces keep their own sign-ins and history. Pinned and saved tabs stay above the line; open tabs below it are archived when idle.",
    )
    var expanded by remember { mutableStateOf(true) }
    Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Getting started", fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).browserClickable({ expanded = !expanded }))
                TextButton(onClick = onDismiss) { Text("Got it") }
            }
            if (expanded) for ((icon, text) in tips) {
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.Top) {
                    Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(14.dp))
                    Text(text, fontSize = 14.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Suppress("unused")
private val unusedInk = Ink.ink

@Suppress("unused")
@Composable
private fun RetryButton(onClick: () -> Unit) = TextButton(onClick) { Text("Retry") }
