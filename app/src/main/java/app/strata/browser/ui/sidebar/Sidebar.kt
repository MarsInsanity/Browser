package app.strata.browser.ui.sidebar

import app.strata.browser.model.arrangement
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.data.AddressStyle
import app.strata.browser.data.PinLayout
import app.strata.browser.data.SelectedTabStyle
import app.strata.browser.data.SidebarEdge
import app.strata.browser.data.SpaceIconStyle
import app.strata.browser.model.Folder
import app.strata.browser.model.SessionState
import app.strata.browser.model.Space
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.MenuTarget
import app.strata.browser.ui.SidebarItem
import app.strata.browser.ui.Utility
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ChromeButton
import app.strata.browser.ui.components.ConfirmDialog
import app.strata.browser.ui.components.PickerDialog
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.SpaceIcon
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.components.isMousePress
import app.strata.browser.ui.components.disclosure
import app.strata.browser.ui.components.hostOverflow
import app.strata.browser.ui.components.rememberHover
import app.strata.browser.ui.panels.UtilityPanel
import app.strata.browser.ui.overlays.downloadTarget
import app.strata.browser.ui.theme.Ink
import app.strata.browser.ui.theme.LocalAppSettings
import app.strata.browser.ui.theme.LocalMetrics
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.ui.theme.paintedBackground
import app.strata.browser.util.Urls
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.compositeOver
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.roundToInt
import androidx.compose.ui.zIndex
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.composed
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.key
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.graphics.graphicsLayer

/** Spaces visible in this window: private browsing shows only the private Space. */
fun visibleSpaces(c: WindowController, s: SessionState): List<Space> {
    val current = c.currentSpace(s)
    return if (current.isPrivate) listOf(current) else s.orderedSpaces().filter { !it.isPrivate }
}

@Composable
fun Sidebar(c: WindowController, modifier: Modifier = Modifier, showNav: Boolean = true) {
    val state by c.store.state.collectAsState()
    val colors = LocalSpaceColors.current
    CompositionLocalProvider(LocalContentColor provides colors.content) {
        Column(modifier.fillMaxHeight()) {
            if (showNav) {
                NavStrip(c)
                AddressField(c, Modifier.padding(horizontal = 8.dp).padding(bottom = 4.dp))
            }
            // Same inset as the address field and the pins, so their edges line up.
            SpaceSwitcher(c, state, Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
            Box(Modifier.weight(1f)) {
                AnimatedContent(targetState = c.utility, transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) }, label = "utility") { utility ->
                    androidx.compose.animation.AnimatedContent(
                        targetState = utility,
                        transitionSpec = {
                            (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)) +
                                androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(220)) { it / 12 }) togetherWith
                                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120))
                        },
                        label = "library",
                    ) { shown ->
                        if (shown != null) UtilityPanel(c, shown, Modifier.fillMaxSize())
                        else SpacePager(c, state, Modifier.fillMaxSize())
                    }
                }
            }
            NowPlaying(c, state)
            BottomChrome(c)
        }
    }
}

@Composable
private fun NavStrip(c: WindowController) {
    val s = app.strata.browser.ui.focusedSessionState(c)
    val state by c.store.state.collectAsState()
    var historyMenu by remember { mutableStateOf(false) }
    // The four buttons narrow (down to 28dp) before anything is squeezed out, and the blocked
    // count only takes the room left: at the narrowest sidebar widths, or at a large font size,
    // Page actions shrank to nothing.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val button = ((maxWidth - 20.dp) / 4).coerceIn(28.dp, 40.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box {
            ChromeButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", { c.back() }, enabled = s?.canGoBack == true || c.returnsToOpener(s?.tabId, state), onLongPress = { historyMenu = true }, size = button)
            HistoryMenu(c, historyMenu) { historyMenu = false }
        }
        ChromeButton(Icons.AutoMirrored.Rounded.ArrowForward, "Forward", { c.forward() }, enabled = s?.canGoForward == true, size = button)
        if (s?.loading == true) ChromeButton(Icons.Rounded.Close, "Stop", { c.stop() }, size = button)
        else ChromeButton(Icons.Rounded.Refresh, "Reload", { c.reload() }, enabled = s != null, size = button)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (s != null && s.blocked > 0) {
                Row(
                    Modifier.clip(RoundedCornerShape(12.dp)).browserClickable({ c.siteControls = true }, label = "Site controls", state = "${s.blocked} ads and trackers blocked")
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Shield, null, Modifier.size(15.dp), tint = LocalSpaceColors.current.accent)
                    Spacer(Modifier.width(4.dp))
                    Text("${s.blocked}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Box {
            ChromeButton(Icons.Rounded.MoreHoriz, "Page actions", { c.siteControls = true }, enabled = s != null, size = button)
            app.strata.browser.ui.site.PageActionsBadge(s, Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp))
        }
    }
    }
}

/** Composed while a menu or dialog of the sidebar is open: a sidebar revealed by hovering waits for it. */
@Composable
internal fun KeepSidebar(c: WindowController) {
    androidx.compose.runtime.DisposableEffect(c) {
        c.sidebarHolds++
        onDispose { c.sidebarHolds-- }
    }
}

/**
 * For a sidebar that comes and goes (the compact tab viewer, the floating card): once it has gone, so has
 * the list open in it. It then showed in place of the tabs the next time.
 */
@Composable
internal fun ForgetListWhenGone(c: WindowController) {
    androidx.compose.runtime.DisposableEffect(c) { onDispose { if (!c.sidebarShown) c.utility = null } }
}

@Composable
fun HistoryMenu(c: WindowController, expanded: Boolean, onDismiss: () -> Unit) {
    val id = app.strata.browser.ui.focusedSessionState(c)?.tabId
    if (expanded && id != null) KeepSidebar(c)
    DropdownMenu(expanded = expanded && id != null, onDismissRequest = onDismiss) {
        val entries = remember(expanded) { id?.let { c.engine.history(it) } ?: emptyList() }
        entries.withIndex().reversed().take(15).forEach { (i, e) ->
            DropdownMenuItem(text = { Text(e.first, maxLines = 1, overflow = TextOverflow.Ellipsis) }, onClick = {
                onDismiss(); id?.let { c.engine.goToHistoryIndex(it, i) }
            })
        }
    }
}

@Composable
fun AddressField(c: WindowController, modifier: Modifier = Modifier) {
    val colors = LocalSpaceColors.current
    val settings = LocalAppSettings.current
    val m = LocalMetrics.current
    val s = app.strata.browser.ui.focusedSessionState(c)
    val url = s?.url.orEmpty()
    // Sweeps along as the page loads and goes when it has, without sweeping back.
    val progress by animateFloatAsState(if (s?.loading == true) (s.progress / 100f).coerceAtLeast(0.04f) else 0f, if (s?.loading == true) tween(180) else snap(), label = "progress")
    val (hover, hovered) = rememberHover()
    val shape = RoundedCornerShape(m.rowCorner)
    var menu by remember { mutableStateOf(false) }
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(shape)
            .background(colors.content.copy(alpha = if (hovered) 0.13f else 0.09f))
            .background(colors.accent.copy(alpha = settings.addressFill * 0.4f))
            .hoverable(hover)
            .browserClickable({ c.editAddress() }, onContextMenu = { menu = true }, label = "Address"),
    ) {
        if (progress > 0f) {
            // In a box of its own: matchParentSize leaves the width no smaller choice.
            Box(Modifier.matchParentSize()) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(colors.accent.copy(alpha = colors.loadingFill)))
            }
        }
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            val secure = Urls.isSecure(url)
            Icon(
                if (url.isEmpty() || url == Urls.NEW_TAB) Icons.Rounded.Search else if (secure) Icons.Rounded.Lock else Icons.Rounded.Info,
                null, Modifier.size(15.dp), tint = colors.contentSecondary,
            )
            Spacer(Modifier.width(8.dp))
            if (url.isEmpty() || url == Urls.NEW_TAB) {
                Text("Search or enter address", color = colors.contentSecondary, fontSize = 14.sp, maxLines = 1)
            } else {
                val host = Urls.displayHost(url)
                val path = runCatching { android.net.Uri.parse(url).let { (it.path ?: "") + (it.query?.let { q -> "?$q" } ?: "") } }.getOrDefault("")
                    .takeIf { it.length > 1 }
                Column(Modifier.weight(1f)) {
                    Row {
                        // The host takes its room first; a path gets what is left.
                        Text(host, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = hostOverflow(url))
                        if (settings.addressStyle == AddressStyle.ONE_LINE && path != null) {
                            Text(path, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (settings.addressStyle == AddressStyle.TWO_LINES && path != null) {
                        Text(path, fontSize = 12.sp, color = colors.contentSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                // Appearance › Copy URL button: copies the address this field shows (a tap on it
                // stays with the button, not the field behind it).
                if (settings.copyUrlButton && s != null) {
                    ChromeButton(
                        Icons.Rounded.ContentCopy, "Copy URL", { c.copyLink(tabId = s.tabId) },
                        Modifier.padding(start = 4.dp).offset(x = 6.dp), tint = colors.contentSecondary, size = 30.dp, iconSize = 16.dp,
                    )
                }
            }
        }
        if (menu) KeepSidebar(c)
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text("Copy Link") }, onClick = { menu = false; c.copyLink() }, leadingIcon = { Icon(Icons.Rounded.Link, null) })
            DropdownMenuItem(text = { Text("Copy as Markdown") }, onClick = { menu = false; c.copyLink(markdown = true) }, leadingIcon = { Icon(Icons.Rounded.Code, null) })
            DropdownMenuItem(text = { Text("Share…") }, onClick = { menu = false; c.share() }, leadingIcon = { Icon(Icons.Rounded.Share, null) })
            DropdownMenuItem(text = { Text("Paste and Go") }, onClick = {
                menu = false
                val clip = c.app.getSystemService(android.content.ClipboardManager::class.java).primaryClip
                clip?.getItemAt(0)?.coerceToText(c.app)?.toString()?.takeIf { it.isNotBlank() }?.let { c.open(it) }
            }, leadingIcon = { Icon(Icons.Rounded.ContentPaste, null) })
        }
    }
}

@Composable
fun SpaceSwitcher(c: WindowController, state: SessionState, modifier: Modifier = Modifier) {
    val colors = LocalSpaceColors.current
    val settings = LocalAppSettings.current
    val spaces = visibleSpaces(c, state)
    val current = c.currentSpace(state)
    val darkSidebar = colors.lightContent
    val m = LocalMetrics.current
    // Matches the address field above it: same fill, height and corner radius; the segments
    // inside follow the corner, 3dp in.
    val segmentShape = RoundedCornerShape((m.rowCorner - 3.dp).coerceAtLeast(4.dp))
    Row(
        modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(m.rowCorner))
            .background(colors.content.copy(alpha = 0.09f))
            .padding(3.dp)
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // Dragging a Space (touch: hold, then move; mouse or trackpad: press and move) reorders them.
        val segWidth = if (settings.spaceIconStyle == SpaceIconStyle.DOTS) 26.dp else 52.dp
        val slot = with(LocalDensity.current) { (segWidth + 2.dp).toPx() }
        var draggingId by remember { mutableStateOf<String?>(null) }
        var dragX by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
        // Shown until the store catches up, so a dropped Space doesn't flick back for a frame.
        var dropped by remember { mutableStateOf<List<String>?>(null) }
        val shown = dropped?.takeIf { it.toSet() == spaces.map { s -> s.id }.toSet() }
            ?.let { order -> spaces.sortedBy { order.indexOf(it.id) } } ?: spaces
        LaunchedEffect(spaces) { if (dropped == spaces.map { it.id }) dropped = null }
        val latest by androidx.compose.runtime.rememberUpdatedState(shown)
        fun targetOf(id: String): Pair<Int, Int> {
            val from = latest.indexOfFirst { it.id == id }
            return from to (from + (dragX / slot).roundToInt()).coerceIn(0, latest.lastIndex)
        }
        val (dragFrom, dragTo) = draggingId?.let { targetOf(it) } ?: (-1 to -1)
        val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
        var lastTo by remember { androidx.compose.runtime.mutableIntStateOf(-1) }
        LaunchedEffect(dragTo) {
            // A tick each time the landing spot changes (the hold itself already gave one).
            if (dragTo >= 0 && lastTo >= 0 && dragTo != lastTo) haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
            lastTo = dragTo
        }
        for ((i, space) in shown.withIndex()) {
            val selected = space.id == current.id
            var menu by remember { mutableStateOf(false) }
            val bg by animateColorAsState(
                if (selected) (if (darkSidebar) colors.content.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.85f)) else Color.Transparent,
                tween(200), label = "seg",
            )
            val dragged = space.id == draggingId
            // The others make room for the dragged Space where it would land.
            val shift by animateFloatAsState(
                when {
                    dragFrom < 0 || dragged -> 0f
                    i in (dragFrom + 1)..dragTo -> -slot
                    i in dragTo until dragFrom -> slot
                    else -> 0f
                },
                tween(160), label = "make-room",
            )
            val handler = remember(space.id) {
                object : app.strata.browser.ui.components.DragHandler {
                    override fun onStart(position: androidx.compose.ui.geometry.Offset) { draggingId = space.id; dragX = 0f }
                    override fun onMove(delta: androidx.compose.ui.geometry.Offset) { dragX += delta.x }
                    override fun onEnd(cancelled: Boolean) {
                        val (from, to) = targetOf(space.id)
                        if (!cancelled && from >= 0 && to != from) {
                            val ids = latest.map { it.id }.toMutableList().apply { add(to, removeAt(from)) }
                            dropped = ids
                            c.store.setSpaceOrder(ids)
                        }
                        draggingId = null
                        dragX = 0f
                    }
                }
            }
            Box(
                Modifier
                    .zIndex(if (dragged) 1f else 0f)
                    .graphicsLayer {
                        translationX = when {
                            dragged -> dragX
                            draggingId != null -> shift
                            else -> 0f
                        }
                        val lift = if (dragged) 1.08f else 1f
                        scaleX = lift
                        scaleY = lift
                    }
                    .height(38.dp)
                    .width(segWidth)
                    .clip(segmentShape)
                    .background(if (dragged) colors.content.copy(alpha = 0.22f) else bg)
                    .browserClickable({ c.switchSpace(space.id) }, onContextMenu = { menu = true }, label = space.name, onDrag = handler, onMenuDismiss = { menu = false }, selected = selected),
                contentAlignment = Alignment.Center,
            ) {
                if (settings.spaceIconStyle == SpaceIconStyle.DOTS) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(colors.content.copy(alpha = if (selected) 1f else 0.3f)))
                } else {
                    SpaceIcon(space.icon, space.name, 24.dp, if (selected && !darkSidebar) Ink.ink else colors.content, Modifier.alpha(if (selected) 1f else 0.75f))
                }
                SpaceMenu(c, space, menu) { menu = false }
            }
        }
        if (!current.isPrivate) {
            Box(
                Modifier.height(38.dp).width(44.dp).clip(segmentShape).browserClickable({ c.newSpaceDialog = true }, label = "New Space"),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Add, null, Modifier.size(20.dp), tint = colors.contentSecondary) }
        }
    }
}

@Composable
private fun SpacePager(c: WindowController, state: SessionState, modifier: Modifier) {
    val spaces = visibleSpaces(c, state)
    val current = c.currentSpace(state)
    val index = spaces.indexOfFirst { it.id == current.id }.coerceAtLeast(0)
    // Past the last Space is one more page: swiping onto it creates a new Space (not in private windows).
    val creatable = !current.isPrivate
    val pager = rememberPagerState(initialPage = index) { spaces.size + if (creatable) 1 else 0 }
    val animate = LocalAppSettings.current.animateSpacePages
    LaunchedEffect(index, spaces.size) {
        if (pager.currentPage != index && index < spaces.size) {
            if (animate) pager.animateScrollToPage(index) else pager.scrollToPage(index)
        }
    }
    // Only a page the pager settles on switches the Space. When the list of Spaces changes (one made,
    // deleted or leaving private browsing), the page it still rests on says nothing: following it
    // undid the switch that came with the change.
    val latest by rememberUpdatedState(spaces)
    val canCreate by rememberUpdatedState(creatable)
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { p ->
            if (canCreate && p == latest.size) {
                c.newSpaceDialog = true
                return@collect
            }
            val target = latest.getOrNull(p) ?: return@collect
            if (target.id != c.currentSpace().id) c.switchSpace(target.id)
        }
    }
    // Cancelled: slide back to the Space this window is on.
    val creating = c.newSpaceDialog
    LaunchedEffect(creating) {
        if (!creating && pager.currentPage >= spaces.size && spaces.isNotEmpty()) {
            if (animate) pager.animateScrollToPage(index) else pager.scrollToPage(index)
        }
    }
    // The extra page's key includes the count: a created Space takes its place instead of the pager
    // following the extra page (and reopening the dialog) when it moves along by one.
    HorizontalPager(pager, modifier, key = { spaces.getOrNull(it)?.id ?: "$NEW_SPACE_PAGE-${spaces.size}" }, beyondViewportPageCount = 0) { page ->
        val space = spaces.getOrNull(page)
        if (space == null) {
            if (creatable) NewSpacePage(c)
            return@HorizontalPager
        }
        // A locked Space shows only its name, even while swiping past it.
        if (c.app.isLocked(space, state)) LockedSpacePage(c, space) else SpaceList(c, state, space)
    }
}

private fun unlockTitle(space: Space) = if (space.isPrivate) "Unlock Private Browsing" else "Unlock ${space.name}"

@Composable
private fun LockedSpacePage(c: WindowController, space: Space) {
    val colors = LocalSpaceColors.current
    Column(
        Modifier.fillMaxSize().padding(horizontal = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Rounded.Lock, null, Modifier.size(28.dp), tint = colors.content)
        Spacer(Modifier.height(10.dp))
        Text(if (space.isPrivate) "Private Browsing" else space.name, color = colors.content, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        Text(if (space.isPrivate) "Locked" else "Space Locked", color = colors.contentSecondary, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        Text(
            "Unlock", color = colors.content, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(colors.content.copy(alpha = 0.10f))
                .browserClickable({ c.activity?.authenticate(unlockTitle(space)) { c.app.unlock(space) } }, label = unlockTitle(space))
                .padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

private const val NEW_SPACE_PAGE = "+new-space"

/** The page past the last Space: what swiping there does, and a button for when the dialog was dismissed. */
@Composable
private fun NewSpacePage(c: WindowController) {
    val colors = LocalSpaceColors.current
    Column(
        Modifier.fillMaxSize().padding(horizontal = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.size(56.dp).clip(CircleShape).background(colors.content.copy(alpha = 0.10f))
                .browserClickable({ c.newSpaceDialog = true }, label = "Create a Space"),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Rounded.Add, null, Modifier.size(28.dp), tint = colors.content) }
        Spacer(Modifier.height(12.dp))
        Text("New Space", color = colors.content, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(
            "Another set of tabs and pins, with its own look",
            color = colors.contentSecondary, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@Composable
fun SpaceList(c: WindowController, state: SessionState, space: Space) {
    val collapsed = c.savedCollapsed[space.id] == true
    val items = remember(state, collapsed, space.id) { c.sidebarItems(space.id, state, collapsed) }
    val pins = remember(state, space.id) { c.pins(space.id, state) }
    val selected = c.selectedTabId(space.id, state)
    val focused = c.focusedTabId(state)
    // Whether Clear has anything to archive: current tabs besides the open one and its split
    // (read from the collected state, so the button follows every change; Custom Tab pages don't count).
    val canClear = remember(state, space.id, selected) {
        val keep = selected?.let { sel -> setOf(sel) + state.split(state.tab(sel)?.splitGroupId)?.tabIds.orEmpty() }.orEmpty()
        state.tabsIn(space.id).any { it.kind == TabKind.TEMP && it.id !in keep }
    }
    // Tidy, from six loose open tabs (Settings > Tabs > Tidy).
    val tidyOn = c.app.settings.state.collectAsState().value.tidy
    val canTidy = remember(state, space.id, tidyOn) { c.canTidy(space.id, state) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val splitPx = with(LocalDensity.current) { 140.dp.toPx() }
    val dragState = remember(space.id) { SidebarDragState(c, listState, splitPx) }
    dragState.items = items
    val dragging = dragState.drag?.item?.key
    // While the selected tab's row is scrolled out of view it waits at that edge of the list as its
    // icon and an arrow; a tap brings the row back (list rows start after the pins and the header).
    val selectedRow = remember(items, selected) {
        items.indexOfFirst { (it is SidebarItem.TabRow && it.tab.id == selected) || (it is SidebarItem.SplitRow && it.tabs.any { t -> t.id == selected }) }
            .let { if (it < 0) -1 else it + 2 }
    }
    val edge by remember(listState, selectedRow) { androidx.compose.runtime.derivedStateOf { offscreenEdge(listState.layoutInfo, selectedRow) } }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // Next/Previous Tab and Ctrl+1–9 keep the picked tab's row (or the pins) in view: once this list
    // shows the selection, an offscreen row is scrolled just far enough to show it at that edge.
    val rowPx = with(LocalDensity.current) { (LocalMetrics.current.rowHeight + LocalMetrics.current.rowGap).roundToPx() }
    val endPadPx = with(LocalDensity.current) { 12.dp.roundToPx() }
    val reveal = c.revealTab
    LaunchedEffect(reveal, selected, selectedRow) {
        if (reveal == null || reveal != selected) return@LaunchedEffect
        val index = if (selectedRow >= 0) selectedRow else if (pins.any { it.id == reveal }) 0 else -1
        val side = if (index >= 0) offscreenEdge(listState.layoutInfo, index) else 0
        // The scroll runs in the list's scope: clearing the request restarts this effect.
        if (side < 0) scope.launch { listState.animateScrollToItem(index) }
        if (side > 0) scope.launch { listState.animateScrollToItem(index, -(listState.layoutInfo.viewportSize.height - endPadPx - rowPx).coerceAtLeast(0)) }
        c.revealTab = null
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().onGloballyPositioned { dragState.listTop = it.positionInWindow().y },
            state = listState, contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            item(key = "pins") {
                // Kept composed while a pin is dragged far down the list (its gesture lives in its tile).
                val pinnable = androidx.compose.ui.layout.LocalPinnableContainer.current
                if (pins.isNotEmpty()) PinsGrid(c, pins, selected, dragState, pinnable, dragging)
                else if (dragging != null) PinsDropHint()
            }
            item(key = "header") { SpaceHeader(c, space, collapsed) }
            items(items, key = { it.key }) { item ->
                val pinnable = androidx.compose.ui.layout.LocalPinnableContainer.current
                val dragHandler = remember(dragState, item) { dragState.handler(item, pinnable) }
                Box(
                    Modifier
                        .animateItem(
                            fadeInSpec = androidx.compose.animation.core.tween(180),
                            placementSpec = androidx.compose.animation.core.spring(dampingRatio = 0.85f, stiffness = 500f, visibilityThreshold = androidx.compose.ui.unit.IntOffset(1, 1)),
                            fadeOutSpec = androidx.compose.animation.core.tween(140),
                        )
                        .alpha(if (item.key == dragging) 0.42f else 1f),
                ) {
                    when (item) {
                        is SidebarItem.TabRow -> TabRowItem(c, item.tab, item.depth, item.tab.id == selected, drag = dragHandler)
                        is SidebarItem.FolderRow -> FolderRowItem(c, item.folder, item.depth, item.count, drag = dragHandler)
                        is SidebarItem.SplitRow -> SplitRowItem(c, item, selected, focused)
                        SidebarItem.Divider -> DividerRow(c, space, canClear, canTidy)
                        SidebarItem.NewTab -> NewTabRow(c)
                    }
                }
            }
        }
        val selectedTab = selected?.let { state.tab(it) }
        val back: () -> Unit = {
            // Land the row a third of the way in from the edge it comes back from, not flush with it.
            val third = listState.layoutInfo.viewportSize.height / 3
            scope.launch { listState.animateScrollToItem(selectedRow, if (edge < 0) -third else -2 * third) }
        }
        for (side in intArrayOf(-1, 1)) {
            androidx.compose.animation.AnimatedVisibility(
                visible = edge == side && dragging == null && selectedTab != null,
                modifier = Modifier.align(if (side < 0) Alignment.TopStart else Alignment.BottomStart),
                enter = fadeIn(tween(160)) + androidx.compose.animation.scaleIn(tween(160), initialScale = 0.8f),
                exit = fadeOut(tween(120)) + androidx.compose.animation.scaleOut(tween(120), targetScale = 0.8f),
            ) {
                val tab = app.strata.browser.ui.components.rememberLast(selectedTab) ?: return@AnimatedVisibility
                SelectedTabPill(c, tab, up = side < 0, onClick = back)
            }
        }
        DragOverlay(dragState, c)
    }
}

/**
 * Where the list's row [index] lies: -1 above the viewport, 1 below it, 0 in view (at least half of
 * it showing) or no such row.
 */
internal fun offscreenEdge(info: androidx.compose.foundation.lazy.LazyListLayoutInfo, index: Int): Int {
    val visible = info.visibleItemsInfo
    if (index < 0 || index >= info.totalItemsCount || visible.isEmpty()) return 0
    val item = visible.firstOrNull { it.index == index } ?: return if (index < visible.first().index) -1 else 1
    val shown = minOf(item.offset + item.size, info.viewportEndOffset) - maxOf(item.offset, info.viewportStartOffset)
    return when {
        shown * 2 >= item.size -> 0
        item.offset < info.viewportStartOffset -> -1
        else -> 1
    }
}

/** The selected tab waiting at the edge of the sidebar: a small chip with its icon and an arrow. */
@Composable
private fun SelectedTabPill(c: WindowController, tab: Tab, up: Boolean, onClick: () -> Unit) {
    val colors = LocalSpaceColors.current
    val settings = LocalAppSettings.current
    val session = c.engine.session(tab.id)
    val paper = settings.selectedTabStyle == SelectedTabStyle.WHITE
    val ink = if (paper) Ink.ink else colors.content
    val behind = colors.paintedBackground.let { it[it.size / 2] }
    val fill = rowBackground(selected = true, hovered = false).compositeOver(behind)
    val shape = RoundedCornerShape(50)
    val (hover, hovered) = rememberHover()
    Row(
        Modifier
            // The margin around the chip takes touches too (44 dp tall in all).
            .hoverable(hover)
            .browserClickable(onClick, label = "Scroll to ${tab.displayTitle}")
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .shadow(6.dp, shape)
            .clip(shape)
            .background(if (hovered) ink.copy(alpha = 0.06f).compositeOver(fill) else fill)
            .then(if (settings.accentOutlineSelected) Modifier.border(1.dp, colors.accent, shape) else Modifier)
            .height(32.dp)
            .padding(start = 10.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Favicon(tab.url, session.favicon, 16.dp, colors.accent, fetch = !c.currentSpace().isPrivate)
        Icon(if (up) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null, Modifier.size(20.dp), tint = ink)
    }
}

@Composable
private fun PinsDropHint() {
    val colors = LocalSpaceColors.current
    Box(
        Modifier.padding(horizontal = 8.dp, vertical = 10.dp).fillMaxWidth().height(47.dp)
            .border(1.5.dp, colors.content.copy(alpha = 0.3f), RoundedCornerShape(LocalMetrics.current.rowCorner)),
        contentAlignment = Alignment.Center,
    ) { Text("Drop here to pin", fontSize = 12.sp, color = colors.contentSecondary) }
}

@Composable
private fun PinsGrid(
    c: WindowController, pins: List<Tab>, selected: String?, dragState: SidebarDragState? = null,
    pinnable: androidx.compose.ui.layout.PinnableContainer? = null, dragging: String? = null,
) {
    val settings = LocalAppSettings.current
    val m = LocalMetrics.current
    val maxCols = if (settings.pinLayout == PinLayout.LIST) 1 else (4f / settings.tabScale).roundToInt().coerceIn(1, 6)
    val rows = ceil(pins.size / maxCols.toFloat()).toInt().coerceAtLeast(1)
    val base = pins.size / rows
    val extra = pins.size % rows
    Column(Modifier.padding(horizontal = 8.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp * settings.spacing)) {
        var i = 0
        for (r in 0 until rows) {
            val count = base + if (r < extra) 1 else 0
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp * settings.spacing)) {
                for (k in 0 until count) {
                    val tab = pins[i++]
                    PinTile(c, tab, tab.id == selected, Modifier.weight(1f).alpha(if (dragging == "t:${tab.id}") 0.42f else 1f), dragState, pinnable)
                }
                // Balanced rows keep one tile width; only "stretch" lets a short row fill the width.
                val slots = base + if (extra > 0) 1 else 0
                if (!settings.stretchPins && rows > 1) repeat(slots - count) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
    @Suppress("UNUSED_EXPRESSION") m
}

@Composable
private fun PinTile(
    c: WindowController, tab: Tab, selected: Boolean, modifier: Modifier,
    dragState: SidebarDragState? = null, pinnable: androidx.compose.ui.layout.PinnableContainer? = null,
) {
    val colors = LocalSpaceColors.current
    // Drag a pin into the tab list to unpin it there.
    val top = remember { floatArrayOf(0f) }
    val drag = remember(dragState, tab) { dragState?.handler(SidebarItem.TabRow(tab, 0), pinnable, pinTopInWindow = { top[0] }) }
    val settings = LocalAppSettings.current
    val m = LocalMetrics.current
    val session = c.engine.session(tab.id)
    val (hover, hovered) = rememberHover()
    var menu by remember { mutableStateOf(false) }
    @Suppress("UNUSED_VARIABLE") val iconVersion = c.app.favicons.version.intValue
    val siteColor = if (settings.websiteColorsForPins) c.app.favicons.accentAsync(tab.url)?.let { Color(it) } else null
    val tint = siteColor ?: colors.accent
    val shape = RoundedCornerShape(m.rowCorner)
    // Selected, a pin looks like a selected tab row (same fill, opacity and optional outline); the
    // website's color only tints its icon.
    val paper = selected && settings.selectedTabStyle == SelectedTabStyle.WHITE
    Box(
        modifier
            .height(m.pinHeight)
            .clip(shape)
            .background(
                when {
                    selected -> rowBackground(selected = true, hovered = false)
                    hovered -> colors.content.copy(alpha = 0.16f)
                    else -> colors.content.copy(alpha = if (colors.lightContent) 0.10f else 0.07f)
                },
            )
            .then(if (selected && settings.accentOutlineSelected) Modifier.border(1.dp, colors.accent, shape) else Modifier)
            .hoverable(hover)
            .then(if (tab.id in c.multiSelection) Modifier.background(colors.accent.copy(alpha = 0.22f)).border(1.5.dp, colors.accent, shape) else Modifier)
            .onGloballyPositioned { top[0] = it.positionInWindow().y }
            .browserClickable(
                { c.select(tab.id) },
                onContextMenu = { if (tab.id !in c.multiSelection) c.clearMultiSelection(); menu = true },
                onMiddleClick = { c.close(tab.id) },
                label = tab.displayTitle,
                onModifiedClick = { mods -> c.modifiedClick(tab.id, mods) },
                onDrag = drag,
                onMenuDismiss = if (drag != null) ({ menu = false }) else null,
                selected = selected,
            )
            .alpha(if (!selected && settings.dimUnloadedTabs && !session.loaded) 0.6f else 1f),
        contentAlignment = Alignment.Center,
    ) {
        Favicon(tab.url, session.favicon, 22.dp, tint, fetch = !c.currentSpace().isPrivate)
        if (session.media.playing) {
            Icon(Icons.Rounded.VolumeUp, "Playing audio", Modifier.align(Alignment.TopEnd).padding(4.dp).size(12.dp), tint = if (paper) Ink.ink else colors.content)
        }
        TabMenu(c, tab, menu) { menu = false }
    }
}

@Composable
private fun SpaceHeader(c: WindowController, space: Space, collapsed: Boolean) {
    val colors = LocalSpaceColors.current
    val m = LocalMetrics.current
    var menu by remember { mutableStateOf(false) }
    val (hover, hovered) = rememberHover()
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .height(m.rowHeight)
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered) colors.content.copy(alpha = 0.06f) else Color.Transparent)
            .hoverable(hover)
            .browserClickable({ c.savedCollapsed[space.id] = !collapsed }, onContextMenu = { menu = true }, label = space.name)
            .disclosure(!collapsed) { c.savedCollapsed[space.id] = !collapsed }
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hovered || collapsed) {
            Icon(if (collapsed) Icons.Rounded.ChevronRight else Icons.Rounded.ExpandMore, null, Modifier.size(22.dp), tint = colors.contentSecondary)
        } else {
            SpaceIcon(space.icon, space.name, 22.dp, colors.content)
        }
        Spacer(Modifier.width(8.dp))
        Text(space.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (c.app.lockRequired(space)) Icon(Icons.Rounded.Lock, null, Modifier.size(14.dp), tint = colors.contentSecondary)
        Box {
            ChromeButton(Icons.Rounded.MoreHoriz, "Space actions", { menu = true }, size = 44.dp, iconSize = 18.dp)
            SpaceMenu(c, space, menu) { menu = false }
        }
    }
}

@Composable
private fun rowBackground(selected: Boolean, hovered: Boolean): Color {
    val colors = LocalSpaceColors.current
    val settings = LocalAppSettings.current
    return when {
        selected && settings.selectedTabStyle == SelectedTabStyle.WHITE -> Ink.paper.copy(alpha = settings.selectedTabOpacity)
        selected -> Color.White.copy(alpha = if (colors.lightContent) 0.14f else 0.55f)
        hovered -> colors.content.copy(alpha = 0.08f)
        else -> Color.Transparent
    }
}

@Composable
fun TabRowItem(c: WindowController, tab: Tab, depth: Int, selected: Boolean, inSplit: Boolean = false, focusedInSplit: Boolean = false, drag: app.strata.browser.ui.components.DragHandler? = null) {
    val colors = LocalSpaceColors.current
    val settings = LocalAppSettings.current
    val m = LocalMetrics.current
    val session = c.engine.session(tab.id)
    val (hover, hovered) = rememberHover()
    var menu by remember { mutableStateOf(false) }
    var menuX by remember { mutableStateOf(0f) }
    val density = LocalDensity.current
    val paper = selected && settings.selectedTabStyle == SelectedTabStyle.WHITE
    val picked = tab.id in c.multiSelection
    val ink = if (paper) Ink.ink else colors.content
    val dim = !selected && settings.dimUnloadedTabs && !session.loaded && tab.kind != TabKind.TEMP
    val shape = RoundedCornerShape(if (depth == 0 && !inSplit) m.rowCorner else m.nestedCorner)
    Box(Modifier.padding(start = 8.dp + (depth * 12).dp, end = 8.dp, top = m.rowGap / 2, bottom = m.rowGap / 2)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(m.rowHeight)
                .clip(shape)
                .background(rowBackground(selected, hovered))
                // Picked with Ctrl/Shift-click for a multi-tab action.
                .then(if (picked) Modifier.background(colors.accent.copy(alpha = if (selected) 0.16f else 0.24f)).border(1.5.dp, colors.accent, shape) else Modifier)
                .then(if (selected && settings.accentOutlineSelected) Modifier.border(1.dp, colors.accent, shape) else Modifier)
                .then(if (focusedInSplit) Modifier.border(2.dp, colors.accent.copy(alpha = 0.9f), shape) else Modifier)
                .hoverable(hover)
                .browserClickable(
                    onClick = { c.select(tab.id) },
                    onContextMenu = { o -> if (tab.id !in c.multiSelection) c.clearMultiSelection(); menuX = o.x; menu = true },
                    onModifiedClick = { mods -> c.modifiedClick(tab.id, mods) },
                    onMiddleClick = { c.close(tab.id) },
                    label = tab.displayTitle,
                    onDrag = drag,
                    onMenuDismiss = { menu = false },
                    selected = selected,
                )
                .padding(start = 12.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                Favicon(tab.url, session.favicon, 18.dp, colors.accent, Modifier.alpha(if (dim) 0.5f else 1f), fetch = tab.kind != TabKind.TEMP && !c.currentSpace().isPrivate)
                if (session.media.playing || session.audioMuted) {
                    Box(
                        Modifier.align(Alignment.BottomEnd).offset(4.dp, 4.dp).size(13.dp).clip(CircleShape).background(colors.accent)
                            .muteBadgeClick(if (session.audioMuted) "Unmute tab" else "Mute tab") { c.engine.setMuted(tab.id, !c.engine.session(tab.id).audioMuted) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(if (session.audioMuted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp, null, Modifier.size(9.dp), tint = colors.onAccent)
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            val away = tab.kind != TabKind.TEMP && tab.homeUrl != null && Urls.host(tab.homeUrl) != null && session.url.isNotEmpty() && session.url != tab.homeUrl
            if (away) {
                Text("/", color = ink.copy(alpha = 0.45f), fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(end = 4.dp).browserClickable({ c.select(tab.id) }, onDoubleClick = {
                        tab.homeUrl?.let { c.engine.load(tab.id, it, c.activity) }
                    // A shortcut for the row and for Return to Saved URL in its menu: not a second stop.
                    }).semantics { hideFromAccessibility() })
            }
            val title = tab.customTitle?.takeIf { it.isNotBlank() } ?: session.title.ifBlank { tab.displayTitle }.ifBlank { "New Tab" }
            Text(
                if (tab.url == Urls.NEW_TAB && title == Urls.NEW_TAB) "New Tab" else title,
                color = ink.copy(alpha = if (dim) 0.5f else 1f), fontSize = (15 * m.textScale).sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (tab.keepLoaded) Icon(Icons.Rounded.PushPin, null, Modifier.size(12.dp), tint = ink.copy(alpha = 0.45f))
            // Unloading turns – into delete: delete waits 600 ms, so a double tap on – never deletes.
            var holdOff by remember(tab.id) { mutableStateOf(false) }
            LaunchedEffect(holdOff) { if (holdOff) { kotlinx.coroutines.delay(600); holdOff = false } }
            // On touch there is no hover: the button is always there (dimmed unless selected).
            if (hovered || selected || !c.pointerInUse) {
                val (icon, label) = when {
                    tab.kind == TabKind.TEMP -> Icons.Rounded.Close to "Close tab"
                    session.loaded || holdOff -> Icons.Rounded.Remove to "Unload tab"
                    else -> Icons.Rounded.DeleteOutline to "Delete tab"
                }
                ChromeButton(icon, label, {
                    when {
                        tab.kind == TabKind.TEMP -> c.close(tab.id)
                        holdOff -> {}
                        session.loaded -> { holdOff = true; c.close(tab.id) }
                        else -> c.delete(tab.id)
                    }
                }, size = 44.dp, iconSize = 14.dp, tint = ink.copy(alpha = if (selected) 1f else 0.65f))
            } else {
                Spacer(Modifier.width(44.dp))
            }
        }
        Box(Modifier.offset(x = with(density) { menuX.toDp() })) { TabMenu(c, tab, menu) { menu = false } }
        HoverPreview(hovered && !menu, tab, session)
    }
}

/**
 * The speaker badge on a playing tab's favicon: a mouse or trackpad click or an accessibility action
 * toggles mute. Touch is left to the row: Compose widens a 13dp touch target to 48dp, so it took taps
 * on the favicon and the start of the title (Mute Tab stays in the row's menu). A trackpad's target is
 * widened too: only a click on the badge itself counts.
 */
private fun Modifier.muteBadgeClick(label: String, toggle: () -> Unit): Modifier = composed {
    val onToggle by androidx.compose.runtime.rememberUpdatedState(toggle)
    pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Hand)
        .semantics(mergeDescendants = true) {
            role = androidx.compose.ui.semantics.Role.Button
            contentDescription = label
            onClick { onToggle(); true }
        }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                if (!currentEvent.isMousePress(down) || !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                if (down.position.x !in 0f..size.width.toFloat() || down.position.y !in 0f..size.height.toFloat()) return@awaitEachGesture
                down.consume()
                val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                up.consume()
                onToggle()
            }
        }
}

/** Pointer hover card with the full title and address (Crest's tab hover preview). */
@Composable
private fun HoverPreview(hovered: Boolean, tab: Tab, session: app.strata.browser.engine.TabSession) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(hovered) {
        if (hovered) { kotlinx.coroutines.delay(700); show = true } else show = false
    }
    if (!show) return
    val width = LocalMetrics.current.sidebarWidth
    androidx.compose.ui.window.Popup(
        alignment = Alignment.TopStart,
        offset = with(LocalDensity.current) { androidx.compose.ui.unit.IntOffset((width - 8.dp).roundToPx(), 0) },
        properties = androidx.compose.ui.window.PopupProperties(focusable = false),
    ) {
        androidx.compose.material3.Surface(
            shape = RoundedCornerShape(14.dp), shadowElevation = 8.dp, color = androidx.compose.material3.MaterialTheme.colorScheme.surface,
            modifier = Modifier.width(300.dp),
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(session.title.ifBlank { tab.displayTitle }, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(session.url.ifBlank { tab.url }, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant)
                val status = buildList {
                    add(if (session.loaded) "Loaded" else "Unloaded")
                    if (tab.keepLoaded) add("Keep Loaded")
                    if (session.media.playing) add("Playing audio")
                    if (session.blocked > 0) add("${session.blocked} blocked")
                    if (tab.kind != TabKind.TEMP && tab.homeUrl != null) add("Home: ${Urls.displayHost(tab.homeUrl)}")
                }
                Text(status.joinToString(" · "), fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp),
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun FolderRowItem(c: WindowController, folder: Folder, depth: Int, count: Int, drag: app.strata.browser.ui.components.DragHandler? = null) {
    val colors = LocalSpaceColors.current
    val m = LocalMetrics.current
    val settings = LocalAppSettings.current
    val (hover, hovered) = rememberHover()
    var menu by remember { mutableStateOf(false) }
    val folderColor = folder.color?.let { Color(it) } ?: colors.content.copy(alpha = 0.8f)
    Box(Modifier.padding(start = 8.dp + (depth * 12).dp, end = 8.dp, top = m.rowGap / 2, bottom = m.rowGap / 2)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(m.rowHeight)
                .clip(RoundedCornerShape(if (depth == 0) m.rowCorner else m.nestedCorner))
                .background(if (hovered) colors.content.copy(alpha = 0.08f) else Color.Transparent)
                .hoverable(hover)
                .browserClickable({ c.store.toggleFolder(folder.id) }, onContextMenu = { menu = true }, label = folder.name, onDrag = drag, onMenuDismiss = { menu = false })
                .disclosure(folder.expanded) { c.store.toggleFolder(folder.id) }
                .padding(start = 12.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val icon = app.strata.browser.ui.components.Symbols.vector(folder.icon ?: "")
            Icon(icon ?: if (folder.expanded) Icons.Rounded.FolderOpen else Icons.Rounded.Folder, null, Modifier.size(19.dp), tint = folderColor)
            Spacer(Modifier.width(8.dp))
            Text(folder.name, fontSize = (15 * m.textScale).sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (settings.showFolderCounts && count > 0) Text("$count", fontSize = 12.sp, color = colors.contentSecondary, modifier = Modifier.padding(end = 6.dp))
            Icon(if (folder.expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = colors.contentSecondary)
            Spacer(Modifier.width(10.dp))
        }
        FolderMenu(c, folder, menu) { menu = false }
    }
}

@Composable
private fun SplitRowItem(c: WindowController, item: SidebarItem.SplitRow, selected: String?, focused: String?) {
    val colors = LocalSpaceColors.current
    val m = LocalMetrics.current
    val groupSelected = item.tabs.any { it.id == selected }
    Column(
        Modifier
            .padding(start = 8.dp + (item.depth * 12).dp, end = 8.dp, top = 2.dp, bottom = 2.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(m.rowCorner))
            .background(colors.content.copy(alpha = if (groupSelected) 0.10f else 0.05f))
            .padding(vertical = 4.dp),
    ) {
        Row(Modifier.padding(horizontal = 12.dp).heightIn(min = 26.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.VerticalSplit, null, Modifier.size(14.dp), tint = colors.contentSecondary)
            Spacer(Modifier.width(6.dp))
            Text("Split View", fontSize = 12.sp, color = colors.contentSecondary, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            // Presets: side by side, stacked, or a grid (three or four tabs). Any other arrangement
            // comes from dragging a pane's grip onto another pane's edge.
            val group = c.store.current.split(item.groupId)
            var layoutMenu by remember { mutableStateOf(false) }
            if (group != null) Box {
                Box(
                    Modifier.size(24.dp).clip(RoundedCornerShape(8.dp)).browserClickable({ layoutMenu = true }, label = "Split layout"),
                    contentAlignment = Alignment.Center,
                ) { Icon(app.strata.browser.ui.page.splitLayoutIcon(app.strata.browser.model.SplitTree.kind(group.arrangement)), null, Modifier.size(15.dp), tint = colors.contentSecondary) }
                app.strata.browser.ui.page.SplitLayoutMenu(c, group, layoutMenu) { layoutMenu = false }
            }
            Spacer(Modifier.width(4.dp))
            Text("Separate", fontSize = 12.sp, color = colors.contentSecondary,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).browserClickable({ c.store.dissolveSplit(item.groupId) }).padding(horizontal = 6.dp, vertical = 2.dp))
        }
        // Drag a tab up or down within the group to rearrange its panes (as in Zen).
        val rowPx = with(LocalDensity.current) { (m.rowHeight + m.rowGap).toPx() }
        val draggingState = remember(item.groupId) { mutableStateOf<String?>(null) }
        val dragYState = remember(item.groupId) { androidx.compose.runtime.mutableFloatStateOf(0f) }
        var dragging by draggingState
        var dragY by dragYState
        val latestTabs by androidx.compose.runtime.rememberUpdatedState(item.tabs)
        fun targetOf(id: String): Pair<Int, Int> {
            val from = latestTabs.indexOfFirst { it.id == id }
            return from to (from + (dragY / rowPx).roundToInt()).coerceIn(0, latestTabs.lastIndex)
        }
        val (dragFrom, dragTo) = dragging?.let { targetOf(it) } ?: (-1 to -1)
        for ((i, tab) in item.tabs.withIndex()) key(tab.id) {
            val handler = remember(tab.id, item.groupId) {
                object : app.strata.browser.ui.components.DragHandler {
                    override fun onStart(position: androidx.compose.ui.geometry.Offset) { dragging = tab.id; dragY = 0f }
                    override fun onMove(delta: androidx.compose.ui.geometry.Offset) { dragY += delta.y }
                    override fun onEnd(cancelled: Boolean) {
                        val (from, to) = targetOf(tab.id)
                        if (!cancelled && from >= 0 && to != from) {
                            c.store.setSplitOrder(item.groupId, latestTabs.map { it.id }.toMutableList().apply { add(to, removeAt(from)) })
                        }
                        dragging = null
                        dragY = 0f
                    }
                }
            }
            val isDragged = tab.id == dragging
            val shift by animateFloatAsState(
                when {
                    dragFrom < 0 || isDragged -> 0f
                    i in (dragFrom + 1)..dragTo -> -rowPx
                    i in dragTo until dragFrom -> rowPx
                    else -> 0f
                },
                tween(160), label = "split-row-room",
            )
            Box(
                Modifier
                    .zIndex(if (isDragged) 1f else 0f)
                    .graphicsLayer { translationY = if (isDragged) dragY else if (dragging != null) shift else 0f },
            ) {
                TabRowItem(c, tab, 0, tab.id == selected || (groupSelected && tab.id == focused), inSplit = true, focusedInSplit = false, drag = handler)
            }
        }
    }
}

@Composable
private fun DividerRow(c: WindowController, space: Space, canClear: Boolean, canTidy: Boolean = false) {
    val colors = LocalSpaceColors.current
    // 44 dp tall, so Tidy and Clear are full-size touch targets.
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = colors.content.copy(alpha = 0.16f))
        if (canTidy) {
            Spacer(Modifier.width(8.dp))
            Row(
                Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
                    .browserClickable({ c.tidy(space.id) }, label = "Tidy", state = if (c.tidying) "Working" else null)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.AutoAwesomeMosaic, null, Modifier.size(14.dp), tint = colors.contentSecondary)
                Spacer(Modifier.width(4.dp))
                Text(if (c.tidying) "Tidying…" else "Tidy", fontSize = 12.sp, color = colors.contentSecondary, fontWeight = FontWeight.SemiBold)
            }
        }
        if (canClear) {
            Spacer(Modifier.width(8.dp))
            Row(
                Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp)).browserClickable({ c.clearOtherTabs(space.id) }, label = "Clear").padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.ClearAll, null, Modifier.size(14.dp), tint = colors.contentSecondary)
                Spacer(Modifier.width(4.dp))
                Text("Clear", fontSize = 12.sp, color = colors.contentSecondary, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun NewTabRow(c: WindowController) {
    val colors = LocalSpaceColors.current
    val m = LocalMetrics.current
    val (hover, hovered) = rememberHover()
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier
            .padding(horizontal = 8.dp)
            .fillMaxWidth()
            .height(m.rowHeight)
            .clip(RoundedCornerShape(m.rowCorner))
            .background(if (hovered) colors.content.copy(alpha = 0.08f) else Color.Transparent)
            .hoverable(hover)
            .browserClickable({ c.newTab() }, onContextMenu = { menu = true }, label = "New Tab")
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp), tint = colors.contentSecondary)
        Spacer(Modifier.width(10.dp))
        Text("New Tab", fontSize = (15 * m.textScale).sp, color = colors.contentSecondary)
        NewMenu(c, menu) { menu = false }
    }
}

@Composable
private fun NowPlaying(c: WindowController, state: SessionState) {
    if (!LocalAppSettings.current.showNowPlaying) return
    val colors = LocalSpaceColors.current
    // The tabs that played with sound, newest first; each stays until its tab is closed or its bar
    // is dismissed.
    val ids = c.engine.nowPlaying
    val tabs = ids.mapNotNull { id -> state.tab(id)?.takeIf { !it.hidden } }
    val gone = ids.filter { state.tab(it) == null }
    if (gone.isNotEmpty()) {
        // Removed some other way (deleted with its Space, removed by sync, ...).
        LaunchedEffect(gone) { gone.forEach { id -> if (c.store.current.tab(id) == null) c.engine.forgetNowPlaying(id) } }
    }
    if (tabs.isEmpty()) return
    // One bar at a time (vertical room is short, above all in compact layouts): swipe sideways
    // between the tabs that played, newest first.
    val pager = rememberPagerState { tabs.size }
    val newest = tabs.first().id
    // A tab that starts playing comes to the front: show it.
    LaunchedEffect(newest) { if (pager.currentPage != 0) pager.animateScrollToPage(0) }
    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp).fillMaxWidth()) {
        HorizontalPager(
            pager,
            Modifier.fillMaxWidth().testTag("media-bars"),
            pageSpacing = 8.dp,
            key = { tabs.getOrNull(it)?.id ?: "gone-$it" },
        ) { page -> tabs.getOrNull(page)?.let { MediaBar(c, it, state) } }
        if (tabs.size > 1) {
            val current = pager.currentPage.coerceIn(0, tabs.size - 1)
            val label = "Media ${current + 1} of ${tabs.size}"
            Row(
                Modifier.align(Alignment.CenterHorizontally).padding(top = 5.dp).height(8.dp)
                    .semantics { contentDescription = label },
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (tabs.size <= MAX_MEDIA_DOTS) {
                    repeat(tabs.size) { i ->
                        val on = i == current
                        Box(Modifier.size(if (on) 7.dp else 5.dp).clip(CircleShape).background(colors.content.copy(alpha = if (on) 0.75f else 0.25f)))
                    }
                } else {
                    Text("${current + 1} / ${tabs.size}", fontSize = 10.sp, color = colors.contentSecondary)
                }
            }
        }
    }
}

private const val MAX_MEDIA_DOTS = 8

@Composable
private fun MediaBar(c: WindowController, tab: Tab, state: SessionState) {
    val colors = LocalSpaceColors.current
    val session = c.engine.session(tab.id)
    // The bar and its controls stay for what can be heard, without saying what it is.
    val space = state.space(tab.spaceId)
    val hidden = when {
        !c.hidesPagesOf(space, state) -> null
        space?.isPrivate == true -> "Private tab"
        else -> "Locked tab"
    }
    Row(
        Modifier
            .fillMaxWidth()
            // Same fill and corners as the address field and the other sidebar controls.
            .clip(RoundedCornerShape(LocalMetrics.current.rowCorner))
            .background(colors.content.copy(alpha = 0.09f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val show = Modifier.browserClickable({
            if (tab.spaceId != c.currentSpace().id) c.switchSpace(tab.spaceId)
            c.select(tab.id)
        }, label = "Show ${hidden ?: tab.displayTitle}")
        if (hidden == null) Favicon(tab.url, session.favicon, 22.dp, colors.accent, show)
        else Icon(if (space?.isPrivate == true) Icons.Rounded.VisibilityOff else Icons.Rounded.Lock, null, show.size(22.dp), tint = colors.contentSecondary)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(hidden ?: session.media.title.ifBlank { session.title.ifBlank { tab.displayTitle } }, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (hidden != null) space?.name.orEmpty() else Urls.displayHost(session.url.ifEmpty { tab.url }), fontSize = 11.sp, color = colors.contentSecondary, maxLines = 1)
        }
        ChromeButton(if (session.media.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (session.media.playing) "Pause" else "Play", { c.engine.mediaCommand(tab.id, "toggle") }, size = 34.dp)
        ChromeButton(if (session.audioMuted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp, if (session.audioMuted) "Unmute" else "Mute", { c.engine.setMuted(tab.id, !session.audioMuted) }, size = 34.dp)
        ChromeButton(Icons.Rounded.Close, "Close media bar", { c.engine.dismissNowPlaying(tab.id) }, size = 34.dp, iconSize = 18.dp)
    }
}

@Composable
private fun BottomChrome(c: WindowController) {
    val colors = LocalSpaceColors.current
    val settings = LocalAppSettings.current
    val m = LocalMetrics.current
    // Same fill and corner radius as the address field and the Space switcher.
    val capsule = Modifier.clip(RoundedCornerShape(m.rowCorner)).background(colors.content.copy(alpha = 0.09f)).padding(2.dp)
    // Buttons narrow from 40dp to 28dp with the sidebar (the spec's narrowing), so all of them, Settings
    // included, still fit at its narrowest width: Settings used to be squeezed to nothing below 184dp.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val button = ((maxWidth - 24.dp) / (if (c.compact) 3 else 4)).coerceIn(28.dp, 40.dp)
    Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        // New tabs (and, held, new windows) come from the list's "+ New Tab" row.
        if (!c.compact) Row(capsule) {
            ChromeButton(Icons.AutoMirrored.Rounded.ViewSidebar, if (c.window().sidebarVisible) "Hide Sidebar" else "Dock Sidebar", { c.toggleSidebar(hint = true) }, size = button)
        }
        Spacer(Modifier.weight(1f))
        // On (private browsing, the Archive open): a filled accent pill, not an accent-tinted icon,
        // which faded into some backgrounds (1.6:1 on the private gradient) and looked disabled.
        val on = Modifier.clip(RoundedCornerShape(button / 3)).background(colors.accent)
        Row(capsule) {
            ChromeButton(Icons.Rounded.VisibilityOff, if (c.isPrivate()) "Leave Private Browsing" else "Private Browsing", { c.togglePrivate() },
                if (c.isPrivate()) on else Modifier, tint = if (c.isPrivate()) colors.onAccent else LocalContentColor.current, size = button)
            // Downloads land here (DownloadFlights): it bumps, counts them on its badge, and opens on
            // Downloads until they have been seen.
            val fresh = c.newDownloads
            Box(contentAlignment = Alignment.TopEnd) {
                ChromeButton(
                    Icons.Rounded.Inventory2,
                    "Archive, History and Downloads" + if (fresh > 0) ", $fresh new ${if (fresh == 1) "download" else "downloads"}" else "",
                    { c.utility = if (c.utility == null) (if (fresh > 0) Utility.DOWNLOADS else Utility.ARCHIVE) else null },
                    (if (c.utility != null) on else Modifier).downloadTarget(c, "archive"),
                    tint = if (c.utility != null) colors.onAccent else LocalContentColor.current, size = button,
                )
                // Up to the capsule's edge, which clips.
                app.strata.browser.ui.overlays.DownloadBadge(fresh, Modifier.offset(x = 3.dp, y = (-2).dp))
            }
            ChromeButton(Icons.Rounded.Settings, "Settings", { c.activity?.openSettings() }, size = button)
        }
    }
    }
    @Suppress("UNUSED_EXPRESSION") settings
}

// ---- Menus ------------------------------------------------------------------------------

@Composable
fun MenuEntry(text: String, icon: ImageVector, danger: Boolean = false, onClick: () -> Unit) {
    DropdownMenuItem(
        // The theme's error red: Ink.danger is for light surfaces and read 2.3:1 on dark menus.
        text = { Text(text, color = if (danger) androidx.compose.material3.MaterialTheme.colorScheme.error else Color.Unspecified) },
        leadingIcon = { Icon(icon, null, tint = if (danger) androidx.compose.material3.MaterialTheme.colorScheme.error else LocalContentColor.current) },
        onClick = onClick,
    )
}

/** Actions for several tabs picked with Ctrl/Cmd- or Shift-click. */
@Composable
private fun PickedTabsMenu(c: WindowController, onDismiss: () -> Unit) {
    val n = c.multiSelection.size
    var picker by remember { mutableStateOf(false) }
    val state = c.store.current
    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        fun act(block: () -> Unit) = { onDismiss(); block() }
        DropdownMenuItem(text = { Text("$n tabs selected", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }, onClick = {}, enabled = false)
        if (n in 2..4) MenuEntry("Open in Split View", Icons.Rounded.VerticalSplit, onClick = act { c.splitPicked() })
        MenuEntry("Pin $n Tabs", Icons.Rounded.PushPin, onClick = act { c.pinPicked() })
        if (state.spaces.count { !it.isPrivate } > 1) MenuEntry("Move $n Tabs to Space…", Icons.Rounded.SwapHoriz, onClick = { picker = true })
        MenuEntry("Clear Selection", Icons.Rounded.Deselect, onClick = act { c.clearMultiSelection() })
        HorizontalDivider()
        MenuEntry("Close $n Tabs", Icons.Rounded.Close, onClick = act { c.closePicked() })
        MenuEntry("Delete $n Tabs", Icons.Rounded.Delete, danger = true, onClick = act { c.deletePicked() })
    }
    if (picker) {
        PickerDialog(
            "Move to Space",
            state.orderedSpaces().filter { !it.isPrivate && it.id != c.currentSpace().id }.map { it.id to "${it.icon} ${it.name}".trim() },
            onDismiss = { picker = false; onDismiss() },
        ) { id -> c.movePickedToSpace(id) }
    }
}

@Composable
fun TabMenu(c: WindowController, tab: Tab, expanded: Boolean, onDismiss: () -> Unit) {
    if (!expanded) return
    KeepSidebar(c)
    if (c.multiSelection.size > 1 && tab.id in c.multiSelection) {
        PickedTabsMenu(c, onDismiss)
        return
    }
    val state = c.store.current
    val session = c.engine.session(tab.id)
    var picker by remember { mutableStateOf<String?>(null) }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, offset = DpOffset(0.dp, 0.dp)) {
        fun act(block: () -> Unit) = { onDismiss(); block() }
        // An unloaded tab keeps the address it was last on in the store, not in its session.
        val currentUrl = session.url.ifEmpty { tab.url }
        val away = tab.homeUrl != null && currentUrl.isNotEmpty() && currentUrl != tab.homeUrl
        if (tab.kind == TabKind.PIN && tab.homeUrl != null) {
            // As in Zen: always offered on a pin. Goes back to the pinned address with fresh history.
            MenuEntry("Reset Pinned Tab", Icons.Rounded.RestartAlt, onClick = act { c.resetPinnedTab(tab.id) })
            if (away) MenuEntry("Replace Pinned URL with Current", Icons.Rounded.Update, onClick = act { c.store.setHomeUrl(tab.id, currentUrl) })
            MenuEntry("Edit Pinned URL…", Icons.Rounded.InsertLink, onClick = act { c.editUrlTabId = tab.id })
        } else if (tab.kind == TabKind.SAVED) {
            if (away) {
                MenuEntry("Return to Saved URL", Icons.Rounded.Home, onClick = act { tab.homeUrl?.let { c.engine.load(tab.id, it, c.activity) } })
                MenuEntry("Replace with Current URL", Icons.Rounded.Update, onClick = act { c.store.setHomeUrl(tab.id, currentUrl) })
            }
            MenuEntry("Edit Saved URL…", Icons.Rounded.InsertLink, onClick = act { c.editUrlTabId = tab.id })
        }
        if (session.audioMuted) MenuEntry("Unmute Tab", Icons.Rounded.VolumeUp, onClick = act { c.engine.setMuted(tab.id, false) })
        else MenuEntry("Mute Tab", Icons.Rounded.VolumeOff, onClick = act { c.engine.setMuted(tab.id, true) })
        MenuEntry("Copy Link", Icons.Rounded.Link, onClick = act { c.copy(session.url.ifEmpty { tab.url }, "Link copied") })
        MenuEntry("Rename Tab…", Icons.Rounded.Edit, onClick = act { c.renameTarget = MenuTarget.TabItem(tab.id) })
        if (tab.kind == TabKind.PIN) {
            MenuEntry("Unpin Tab", Icons.Rounded.PushPin, onClick = act { c.unpin(tab.id) })
            val pins = c.pins(tab.spaceId)
            val i = pins.indexOfFirst { it.id == tab.id }
            if (i > 0) MenuEntry("Move Left", Icons.Rounded.ChevronLeft, onClick = act { c.store.moveTab(tab.id, TabKind.PIN, null, beforeId = pins[i - 1].id) })
            if (i in 0 until pins.lastIndex) MenuEntry("Move Right", Icons.Rounded.ChevronRight, onClick = act {
                c.store.moveTab(tab.id, TabKind.PIN, null, beforeId = pins.getOrNull(i + 2)?.id)
            })
        }
        else MenuEntry("Pin Tab", Icons.Rounded.PushPin, onClick = act { c.pin(tab.id) })
        when (tab.kind) {
            TabKind.TEMP -> MenuEntry("Save Tab", Icons.Rounded.BookmarkAdd, onClick = act { c.save(tab.id) })
            TabKind.SAVED -> MenuEntry("Move to Current Tabs", Icons.Rounded.BookmarkRemove, onClick = act { c.unsave(tab.id) })
            TabKind.PIN -> {}
        }
        if (tab.kind != TabKind.PIN) MenuEntry("Move to Folder…", Icons.Rounded.DriveFileMove, onClick = { picker = "folder" })
        if (state.spaces.count { !it.isPrivate } > 1) MenuEntry("Move to Space…", Icons.Rounded.SwapHoriz, onClick = { picker = "space" })
        val sel = c.selectedTabId()
        if (tab.splitGroupId != null) {
            val cards = state.split(tab.splitGroupId)?.tabIds.orEmpty()
            if (cards.indexOf(tab.id) > 0) MenuEntry("Move Left", Icons.AutoMirrored.Rounded.ArrowBack, onClick = act { c.moveSplitCard(-1, tab.id) })
            if (cards.indexOf(tab.id) in 0 until cards.lastIndex) MenuEntry("Move Right", Icons.AutoMirrored.Rounded.ArrowForward, onClick = act { c.moveSplitCard(1, tab.id) })
            MenuEntry("Remove from Split", Icons.Rounded.VerticalSplit, onClick = act { c.store.removeFromSplit(tab.id) })
        } else if (sel != null && sel != tab.id) {
            MenuEntry("Split with Current Tab", Icons.Rounded.VerticalSplit, onClick = act { c.splitWith(sel, tab.id) })
        }
        MenuEntry(if (tab.keepLoaded) "Stop Keeping Loaded" else "Keep Loaded", Icons.Rounded.Memory, onClick = act { c.store.setKeepLoaded(tab.id, !tab.keepLoaded) })
        if (session.loaded && tab.kind == TabKind.TEMP) MenuEntry("Unload Tab", Icons.Rounded.CloudOff, onClick = act { c.unload(tab.id) })
        MenuEntry("Duplicate Tab", Icons.Rounded.ContentCopy, onClick = act { c.store.duplicateTab(tab.id)?.let { c.select(it.id) } })
        MenuEntry("Open in New Window", Icons.Rounded.OpenInNew, onClick = act { c.activity?.openWindow(tab.id) })
        HorizontalDivider()
        if (tab.kind == TabKind.TEMP) MenuEntry("Close Tab", Icons.Rounded.Close, onClick = act { c.close(tab.id) })
        else {
            if (session.loaded) MenuEntry("Close Tab", Icons.Rounded.Close, onClick = act { c.close(tab.id) })
            MenuEntry("Delete Tab", Icons.Rounded.Delete, danger = true, onClick = act { c.delete(tab.id) })
        }
    }
    when (picker) {
        "space" -> PickerDialog(
            "Move to Space",
            state.orderedSpaces().filter { !it.isPrivate && it.id != tab.spaceId }.map { it.id to "${it.icon} ${it.name}".trim() },
            onDismiss = { picker = null; onDismiss() },
        ) { id -> c.moveToSpace(tab.id, id) }
        "folder" -> PickerDialog(
            "Move to Folder",
            listOf("" to "No folder (${if (tab.kind == TabKind.SAVED) "Saved" else "Current"})") +
                state.folders.filter { it.spaceId == tab.spaceId }.map { it.id to (if (it.saved) "Saved · " else "Current · ") + it.name } +
                listOf("+saved" to "New Saved Folder…", "+current" to "New Current Folder…"),
            onDismiss = { picker = null; onDismiss() },
        ) { id ->
            when (id) {
                "" -> c.moveToFolder(tab.id, null)
                "+saved" -> c.newFolder(saved = true, withTab = tab.id)
                "+current" -> c.newFolder(saved = false, withTab = tab.id)
                else -> c.moveToFolder(tab.id, id)
            }
        }
    }
}

@Composable
fun FolderMenu(c: WindowController, folder: Folder, expanded: Boolean, onDismiss: () -> Unit) {
    if (!expanded) return
    KeepSidebar(c)
    var colorPicker by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        fun act(block: () -> Unit) = { onDismiss(); block() }
        MenuEntry("New Nested Folder", Icons.Rounded.CreateNewFolder, onClick = act { c.newFolder(folder.saved, folder.id) })
        MenuEntry("Rename Folder…", Icons.Rounded.Edit, onClick = act { c.renameTarget = MenuTarget.FolderItem(folder.id) })
        MenuEntry("Folder Color…", Icons.Rounded.Palette, onClick = { colorPicker = true })
        MenuEntry(if (folder.saved) "Move to Current Tabs" else "Move to Saved Tabs", Icons.Rounded.SwapVert, onClick = act {
            // To the top level of the other section: a nested folder's parent stays behind.
            c.store.placeFolder(folder.id, saved = !folder.saved, parentId = null, anchorId = null, after = false)
        })
        MenuEntry("Archive Tabs", Icons.Rounded.Archive, onClick = act { c.archiveFolder(folder.id) })
        HorizontalDivider()
        MenuEntry("Delete Folder…", Icons.Rounded.Delete, danger = true, onClick = { confirmDelete = true })
    }
    if (colorPicker) {
        PickerDialog("Folder Color", listOf("none" to "Default") + app.strata.browser.ui.theme.Palettes.folderColors.map { it.second.toString() to it.first },
            onDismiss = { colorPicker = false; onDismiss() }) { v ->
            c.store.updateFolder(folder.id) { it.copy(color = v.toLongOrNull()) }
        }
    }
    if (confirmDelete) {
        ConfirmDialog("Delete “${folder.name}”?", "Tabs inside move up a level. Choose Delete Everything to archive them too.",
            confirm = "Keep Tabs", secondary = "Delete Everything",
            onConfirm = { c.app.deleteFolder(folder.id) }, onSecondary = { c.app.deleteFolder(folder.id, deleteContents = true) },
            onDismiss = { confirmDelete = false; onDismiss() })
    }
}

/** Hold or right-click a New Tab or Tabs button: new tabs and windows. */
@Composable
fun NewMenu(c: WindowController, expanded: Boolean, onDismiss: () -> Unit) {
    if (!expanded) return
    KeepSidebar(c)
    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        fun act(block: () -> Unit) = { onDismiss(); block() }
        MenuEntry("New Tab", Icons.Rounded.Add, onClick = act { c.newTab() })
        MenuEntry("New Window", Icons.Rounded.OpenInNew, onClick = act { c.newWindow() })
        MenuEntry("New Private Window", Icons.Rounded.VisibilityOff, onClick = act { c.newWindow(privateWindow = true) })
        MenuEntry("All Windows…", Icons.Rounded.FilterNone, onClick = act { c.windowsDialog = true })
    }
}

@Composable
fun SpaceMenu(c: WindowController, space: Space, expanded: Boolean, onDismiss: () -> Unit) {
    var enginePicker by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    if (expanded || confirmDelete || enginePicker) KeepSidebar(c)
    if (confirmDelete) {
        app.strata.browser.ui.components.DeleteSpaceDialog(
            c.app, space,
            onDeleted = { c.notice = app.strata.browser.ui.Notice("Deleted “${space.name}”") },
            onDismiss = { confirmDelete = false; onDismiss() },
        )
        return
    }
    if (enginePicker) {
        PickerDialog(
            "Search Engine for Private Browsing",
            app.strata.browser.data.SearchEngines.builtIn.map { it.id to it.name },
            onDismiss = { enginePicker = false; onDismiss() },
        ) { v -> c.app.settings.update { it.copy(privateSearchEngine = v) } }
        return
    }
    if (!expanded) return
    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        fun act(block: () -> Unit) = { onDismiss(); block() }
        // What reaches into a locked Space from another one (its look and lock, its tabs, deleting
        // it) asks for the device lock first.
        fun unlocked(block: () -> Unit) {
            if (!c.app.isLocked(space)) block() else c.activity?.authenticate("Unlock ${space.name}") { c.app.unlock(space); block() }
        }
        MenuEntry("New Tab", Icons.Rounded.Add, onClick = act { c.switchSpace(space.id); c.newTab() })
        MenuEntry("New Window", Icons.Rounded.OpenInNew, onClick = act { c.newWindow() })
        MenuEntry("All Windows…", Icons.Rounded.FilterNone, onClick = act { c.windowsDialog = true })
        MenuEntry("New Folder", Icons.Rounded.CreateNewFolder, onClick = act { c.switchSpace(space.id); c.newFolder(saved = true) })
        MenuEntry("Collapse All Folders", Icons.Rounded.UnfoldLess, onClick = act { c.collapseAllFolders() })
        MenuEntry("Show History", Icons.Rounded.History, onClick = act { c.utility = Utility.HISTORY })
        if (!space.isPrivate) MenuEntry("Edit Space…", Icons.Rounded.Palette, onClick = act { unlocked { c.studioSpaceId = space.id } })
        if (space.isPrivate) {
            MenuEntry("Search Engine: ${c.app.settings.searchEngineFor(space).name}…", Icons.Rounded.Search, onClick = { enginePicker = true })
            MenuEntry("Close Private Tabs", Icons.Rounded.Close, onClick = act { c.app.closePrivateTabs() })
        }
        HorizontalDivider()
        MenuEntry("Clear Other Tabs", Icons.Rounded.ClearAll, onClick = act { unlocked { c.clearOtherTabs(space.id) } })
        MenuEntry("Clear All Tabs", Icons.Rounded.DeleteSweep, onClick = act { unlocked { c.clearOtherTabs(space.id, all = true) } })
        if (!space.isPrivate) {
            val spaces = c.store.current.orderedSpaces().filter { !it.isPrivate }
            val idx = spaces.indexOfFirst { it.id == space.id }
            if (idx > 0) MenuEntry("Move Left", Icons.Rounded.ChevronLeft, onClick = act { c.store.moveSpace(space.id, idx - 1) })
            if (idx < spaces.lastIndex) MenuEntry("Move Right", Icons.Rounded.ChevronRight, onClick = act { c.store.moveSpace(space.id, idx + 1) })
        }
        if (c.app.canDeleteSpace(space.id)) {
            HorizontalDivider()
            // Asks first (DeleteSpaceDialog).
            MenuEntry("Delete Space…", Icons.Rounded.Delete, danger = true, onClick = {
                if (c.app.isLocked(space)) { onDismiss(); unlocked { confirmDelete = true } } else confirmDelete = true
            })
        }
    }
}

@Composable
fun SidebarSurface(c: WindowController, modifier: Modifier = Modifier, showNav: Boolean = true) {
    val settings = LocalAppSettings.current
    BoxWithConstraints(modifier) {
        Sidebar(c, Modifier.fillMaxSize(), showNav)
    }
    @Suppress("UNUSED_EXPRESSION") settings.sidebarEdge == SidebarEdge.LEFT
}

@Composable
fun ColumnScope.SectionLabel(text: String) {
    Text(text.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp,
        color = LocalSpaceColors.current.contentSecondary, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp))
}

@Suppress("unused")
private val unusedOffset = Offset.Zero
