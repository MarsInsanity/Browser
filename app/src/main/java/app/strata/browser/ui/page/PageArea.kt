package app.strata.browser.ui.page

import androidx.compose.material.icons.rounded.NoEncryption
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.TableRows
import androidx.compose.material.icons.rounded.ViewColumn
import app.strata.browser.model.arrangement
import app.strata.browser.model.DockSide
import app.strata.browser.model.PaneRect
import app.strata.browser.model.SplitTree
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
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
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
import app.strata.browser.ui.components.disclosure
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
    // Under the lock screen (LockedOverlay) the page isn't attached: a focused page would still
    // take typing, Enter, Space and Tab from a hardware keyboard.
    val locked = c.app.isLocked(space, state)
    Box(modifier) {
        when {
            locked -> {}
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
                            c.pageAttached(tabId)
                            if (steal) steal = false
                        }
                    },
                    onRelease = { frame -> c.engine.detach(tabId, frame) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        session.error?.let {
            ErrorOverlay(it, onRetry = { c.engine.reload(tabId) }, onBack = { c.leaveNotice(tabId) }, onContinue = { c.engine.continueBlocked(tabId) })
        }
        SwipeIndicator(session.swipeProgress)
        PullIndicator(session.pullProgress, session.pullRefreshing)
        LinkStatus(session.hoverUrl.takeIf { settings.linkStatus }, Modifier.align(Alignment.BottomStart))
        AnimatedVisibility(
            focused && c.findOpen, Modifier.align(Alignment.TopCenter),
            enter = slideInVertically(spring(dampingRatio = 0.85f, stiffness = 600f)) { -it } + fadeIn(),
            exit = slideOutVertically(tween(160)) { -it } + fadeOut(tween(140)),
        ) { FindBar(c, tabId, Modifier) }
        // A dialog from the split's other page too: until it's answered, no page of the Space goes on.
        session.prompt?.let { if (focused || it is app.strata.browser.engine.PagePrompt.JsDialog) PagePromptDialog(it) }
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
 * Split View: two to four pages, side by side or stacked, nested in any arrangement
 * ([SplitGroup.arrangement]). Every divider drags to resize. A pane's grip (the strip on top) drags
 * it: onto another pane's edge to sit beside, above or below it, onto its middle or grip to swap.
 * The focused pane's strip has the layout presets (side by side, stacked, grid).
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
        val strip = with(density) { SPLIT_GRIP.toPx() }
        val saved = group.arrangement
        // Sizes follow the finger while a divider is dragged, and are saved when it lets go.
        val treeState = remember(group.id, saved) { mutableStateOf(saved) }
        val arranged = SplitTree.arrange(treeState.value, PaneRect(0f, 0f, width, height), gap)
        val latestGroup by androidx.compose.runtime.rememberUpdatedState(group)
        val latestArranged by androidx.compose.runtime.rememberUpdatedState(arranged)
        // A grip's gesture outlives an arrangement (a preset, a divider moved), and this state with it.
        val latestTree by androidx.compose.runtime.rememberUpdatedState(treeState)
        // Dragging a pane by its grip: which one, and where the pointer is (split coordinates). The pane
        // stays put, dimmed; a card with its title follows the pointer, so the drop zone stays in view.
        val draggedState = remember(group.id) { mutableStateOf<String?>(null) }
        val pointerState = remember(group.id) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
        val dragged = draggedState.value
        val drop = dragged?.let { splitDrop(it, pointerState.value, arranged, strip) }
        var layoutMenu by remember(group.id) { mutableStateOf(false) }
        for ((id, r) in arranged.panes) {
            key(id) {
                val isFocused = id == focused
                val isDragged = id == dragged
                Column(
                    Modifier
                        .offset { androidx.compose.ui.unit.IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                        .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
                        .graphicsLayer { alpha = if (isDragged) 0.45f else 1f },
                ) {
                    // The pane's grip: a slim strip above the page, so it covers none of it.
                    Box(Modifier.fillMaxWidth().height(SPLIT_GRIP)) {
                        Box(
                            Modifier
                                .matchParentSize()
                                .pointerHoverIcon(PointerIcon(android.view.PointerIcon.TYPE_GRAB))
                                .semantics { contentDescription = "Move pane" }
                                .pointerInput(group.id, id, draggedState, pointerState) {
                                    // The grip sits at the pane's top left and doesn't move while dragged.
                                    fun inSplit(local: androidx.compose.ui.geometry.Offset): androidx.compose.ui.geometry.Offset {
                                        val pane = latestArranged.panes[id] ?: return local
                                        return androidx.compose.ui.geometry.Offset(pane.left + local.x, pane.top + local.y)
                                    }
                                    detectDragGestures(
                                        onDragStart = { at ->
                                            pointerState.value = inSplit(at)
                                            draggedState.value = id
                                        },
                                        onDragEnd = {
                                            val d = splitDrop(id, pointerState.value, latestArranged, strip)
                                            if (d != null) {
                                                val tree = if (d.side == null) SplitTree.swap(latestTree.value, id, d.target)
                                                else SplitTree.dock(latestTree.value, id, d.target, d.side)
                                                latestTree.value = tree
                                                c.store.setSplitTree(latestGroup.id, tree)
                                            }
                                            draggedState.value = null
                                        },
                                        onDragCancel = { draggedState.value = null },
                                    ) { change, _ ->
                                        change.consume()
                                        pointerState.value = inSplit(change.position)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.width(32.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(colors.content.copy(alpha = if (isDragged || isFocused) 0.55f else 0.3f)))
                        }
                        if (isFocused && !isDragged) {
                            // The arrangement presets, right where the panes are.
                            Box(Modifier.align(Alignment.CenterEnd).padding(end = 4.dp)) {
                                Box(
                                    Modifier.size(SPLIT_GRIP).clip(RoundedCornerShape(5.dp))
                                        .browserClickable({ layoutMenu = true }, label = "Split layout"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(splitLayoutIcon(SplitTree.kind(treeState.value)), null, Modifier.size(14.dp), tint = colors.content.copy(alpha = 0.7f))
                                }
                                SplitLayoutMenu(c, group, layoutMenu) { layoutMenu = false }
                            }
                        }
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            // A press anywhere on an unfocused card focuses it. Watched on the way down and
                            // never consumed, so the page still gets it (and its scrolls, hovers and clicks).
                            // Ahead of the focus border, so gaining focus doesn't restart it.
                            .pointerInput(c, group.id, id) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val e = awaitPointerEvent(PointerEventPass.Initial)
                                        if (e.type == PointerEventType.Press && c.focusedTabId() != id) c.focusSplitTab(group.id, id)
                                    }
                                }
                            }
                            .clip(RoundedCornerShape(10.dp))
                            .then(if (isFocused) Modifier.border(2.dp, colors.accent.copy(alpha = 0.9f), RoundedCornerShape(10.dp)) else Modifier),
                    ) {
                        PageSlot(c, id, focused = isFocused, Modifier.fillMaxSize())
                        if (!isFocused) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.04f)))
                    }
                }
            }
        }
        // Where the dragged pane will go: the target's whole page (swap) or the half it docks into.
        // Drawn above the dragged pane, which would otherwise hide it.
        drop?.let { d ->
            arranged.panes[d.target]?.let { r ->
                val top = r.top + strip
                val zone = when (d.side) {
                    null -> PaneRect(r.left, top, r.right, r.bottom)
                    DockSide.LEFT -> PaneRect(r.left, top, r.left + r.width / 2f, r.bottom)
                    DockSide.RIGHT -> PaneRect(r.right - r.width / 2f, top, r.right, r.bottom)
                    DockSide.TOP -> PaneRect(r.left, top, r.right, top + (r.bottom - top) / 2f)
                    DockSide.BOTTOM -> PaneRect(r.left, r.bottom - (r.bottom - top) / 2f, r.right, r.bottom)
                }
                Box(
                    Modifier
                        .offset { androidx.compose.ui.unit.IntOffset(zone.left.roundToInt(), zone.top.roundToInt()) }
                        .size(with(density) { zone.width.toDp() }, with(density) { zone.height.toDp() })
                        .zIndex(2f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.accent.copy(alpha = 0.24f))
                        .border(2.dp, colors.accent, RoundedCornerShape(10.dp))
                        .semantics { contentDescription = if (d.side == null) "Swap panes here" else "Dock pane ${d.side.name.lowercase()}" },
                )
            }
        }
        dragged?.let { id ->
            val tab = c.store.current.tab(id)
            val p = pointerState.value
            Row(
                Modifier
                    .offset { androidx.compose.ui.unit.IntOffset(p.x.roundToInt() - with(density) { 90.dp.roundToPx() }, p.y.roundToInt() - with(density) { 22.dp.roundToPx() }) }
                    .zIndex(3f)
                    .width(180.dp)
                    .height(44.dp)
                    .shadow(10.dp, RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Favicon(tab?.url.orEmpty(), c.engine.peekSession(id)?.favicon, 18.dp, colors.accent)
                androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
                Text(tab?.displayTitle.orEmpty(), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
            }
        }
        for (d in arranged.dividers) {
            key(d.path, d.index) {
                SplitDivider(
                    androidx.compose.ui.geometry.Rect(d.area.left, d.area.top, d.area.right, d.area.bottom),
                    vertical = !d.stacked,
                    label = if (d.stacked) "Resize rows" else "Resize columns",
                    onDrag = { px -> treeState.value = SplitTree.resize(treeState.value, d.path, d.index, px / d.length.coerceAtLeast(1f)) },
                    onEnd = { c.store.setSplitTree(latestGroup.id, treeState.value) },
                )
            }
        }
    }
}

/** Height of a split pane's grip strip. */
private val SPLIT_GRIP = 18.dp


/** Within this share of a pane's page from an edge, a dropped pane docks on that edge. */
private const val DOCK_EDGE = 0.3f

/** A pane dropped on [target]: beside it on [side], or (null) in its place, the two swapping. */
internal data class SplitDrop(val target: String, val side: DockSide?)

/** What dropping [dragged] at [point] (split coordinates) would do. */
internal fun splitDrop(dragged: String, point: androidx.compose.ui.geometry.Offset, arranged: SplitTree.Arranged, strip: Float): SplitDrop? {
    val (id, r) = arranged.panes.entries.firstOrNull { (id, r) -> id != dragged && r.contains(point.x, point.y) } ?: return null
    // Its grip strip and middle swap the two; its edges dock the dragged pane there.
    val top = r.top + strip
    if (point.y < top) return SplitDrop(id, null)
    val fx = (point.x - r.left) / r.width.coerceAtLeast(1f)
    val fy = (point.y - top) / (r.bottom - top).coerceAtLeast(1f)
    val (side, distance) = listOf(DockSide.LEFT to fx, DockSide.RIGHT to 1f - fx, DockSide.TOP to fy, DockSide.BOTTOM to 1f - fy).minBy { it.second }
    return SplitDrop(id, side.takeIf { distance < DOCK_EDGE })
}

internal fun splitLayoutIcon(kind: SplitLayout) = when (kind) {
    SplitLayout.COLUMNS -> Icons.Rounded.ViewColumn
    SplitLayout.ROWS -> Icons.Rounded.TableRows
    SplitLayout.GRID -> Icons.Rounded.GridView
}

/** The presets for a group: side by side, stacked, and (three or four tabs) a grid. */
@Composable
internal fun SplitLayoutMenu(c: WindowController, group: SplitGroup, expanded: Boolean, onDismiss: () -> Unit) {
    val current = SplitTree.kind(group.arrangement)
    if (expanded) app.strata.browser.ui.sidebar.KeepSidebar(c)
    androidx.compose.material3.DropdownMenu(expanded, onDismiss) {
        val options = listOf(SplitLayout.COLUMNS to "Side by Side", SplitLayout.ROWS to "Stacked") +
            if (group.tabIds.size >= 3) listOf(SplitLayout.GRID to "Grid") else emptyList()
        for ((l, label) in options) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(label) },
                leadingIcon = { Icon(splitLayoutIcon(l), null) },
                trailingIcon = { if (l == current) Icon(Icons.Rounded.Check, null) },
                onClick = { onDismiss(); c.store.setSplitLayout(group.id, l) },
            )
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
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Scrolls in a card too low for it (a Peek, a Split View pane), so its buttons stay in reach. Only there: a
        // scrolling notice keeps trackpad swipes and a mouse's side buttons from the page view under it, which navigates.
        val low = maxHeight < 480.dp * LocalDensity.current.fontScale
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
                .then(if (low) Modifier.verticalScroll(rememberScrollState()) else Modifier).padding(32.dp),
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
                is PageError.Insecure -> Triple(
                    Icons.Rounded.NoEncryption,
                    "This site doesn't support a secure connection",
                    "${Urls.displayHost(error.url)} couldn't be opened over HTTPS. You can open its http:// page instead, but it isn't " +
                        "encrypted: others on your network could see or change what you send and receive there.",
                )
            }
            Icon(icon, null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(14.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, modifier = Modifier.semantics { paneTitle = title; heading() })
            Spacer(Modifier.height(8.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 560.dp))
            Spacer(Modifier.height(20.dp))
            if (error is PageError.Blocked) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onContinue) { Text("Continue once") }
                    Button(onClick = onBack) { Text("Go back") }
                }
            } else if (error is PageError.Insecure) {
                // The safe choice is the prominent one; going on is remembered for the site.
                Button(onClick = onBack) { Text("Go back") }
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = onContinue) { Text("Continue to http://${Urls.displayHost(error.url)}") }
            } else {
                Button(onClick = onRetry) { Text("Reload") }
            }
        }
    }
}

@Composable
private fun FindBar(c: WindowController, tabId: String, modifier: Modifier) {
    val session = c.engine.session(tabId)
    var field by remember(tabId) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(session.find?.query ?: "")) }
    val query = field.text
    val focus = remember { FocusRequester() }
    LaunchedEffect(c.findRequest) {
        if (c.palette != null) return@LaunchedEffect // it has the keyboard, over the page
        field = field.copy(selection = androidx.compose.ui.text.TextRange(0, field.text.length))
        runCatching { focus.requestFocus() }
    }
    // The bar stays with the window's focused tab: one it leaves keeps no matches marked (no bar there could clear them).
    androidx.compose.runtime.DisposableEffect(tabId) {
        onDispose { if (c.focusedTabId() != tabId && c.engine.peekSession(tabId) != null) c.engine.find(tabId, null) }
    }
    Surface(
        modifier.padding(12.dp).widthIn(max = 440.dp).fillMaxWidth(),
        shape = RoundedCornerShape(14.dp), shadowElevation = 6.dp, color = MaterialTheme.colorScheme.surface,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp).height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                field,
                { if (it.text != field.text) c.engine.find(tabId, it.text); field = it },
                singleLine = true,
                textStyle = TextStyle(fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { c.engine.findNext(tabId, true) }),
                // Shift+Enter goes to the previous match (the Previous button isn't a keyboard stop).
                modifier = Modifier.weight(1f).focusRequester(focus).onPreviewKeyEvent { e ->
                    val enter = e.key == androidx.compose.ui.input.key.Key.Enter || e.key == androidx.compose.ui.input.key.Key.NumPadEnter
                    if (enter && e.isShiftPressed) {
                        if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) c.engine.findNext(tabId, false)
                        true
                    } else false
                },
                decorationBox = { inner -> if (query.isEmpty()) Text("Find in page", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp); inner() },
            )
            val f = session.find
            if (f != null && query.isNotEmpty()) Text(if (f.total == 0) "No matches" else "${f.active} of ${f.total}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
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
                    Icon(Icons.Rounded.Search, null, tint = colors.accentOn(scheme.surfaceContainerHigh, scheme.primary))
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
                    modifier = Modifier.weight(1f).browserClickable({ expanded = !expanded }).disclosure(expanded) { expanded = !expanded })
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
