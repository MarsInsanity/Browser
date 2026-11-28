package app.strata.browser.ui.page

import android.widget.FrameLayout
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
fun PageArea(c: WindowController, modifier: Modifier = Modifier) {
    val state by c.store.state.collectAsState()
    val space = c.currentSpace(state)
    val tab = state.tab(c.selectedTabId(space.id, state))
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
    val host = c.activity ?: return
    val elsewhere = session.hostWindowId != null && session.hostWindowId != c.windowId
    var steal by remember(tabId) { mutableStateOf(false) }
    Box(modifier.background(Color.White)) {
        val isStart = tab != null && tab.url == Urls.NEW_TAB && !session.loaded
        when {
            isStart -> StartPage(c, Modifier.fillMaxSize())
            elsewhere && !steal -> ElsewherePlaceholder { steal = true }
            else -> key(tabId) {
                AndroidView(
                    factory = { ctx -> FrameLayout(ctx) },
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
        session.error?.let { ErrorOverlay(it, onRetry = { c.engine.reload(tabId) }) }
        SwipeIndicator(session.swipeProgress)
        LinkStatus(session.hoverUrl, Modifier.align(Alignment.BottomStart))
        if (focused && c.findOpen) FindBar(c, tabId, Modifier.align(Alignment.TopCenter))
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

@Composable
fun SplitView(c: WindowController, group: SplitGroup, modifier: Modifier = Modifier) {
    val colors = LocalSpaceColors.current
    val focused = c.focusedTabId()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val total = constraints.maxWidth.toFloat()
        var weights by remember(group.id, group.tabIds) { mutableStateOf(group.weights.ifEmpty { List(group.tabIds.size) { 1f } }) }
        Row(Modifier.fillMaxSize()) {
            group.tabIds.forEachIndexed { i, id ->
                val isFocused = id == focused
                Box(
                    Modifier
                        .weight(weights.getOrElse(i) { 1f }.coerceAtLeast(0.15f))
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .then(if (isFocused && group.tabIds.size > 1) Modifier.border(2.dp, colors.accent.copy(alpha = 0.9f), RoundedCornerShape(10.dp)) else Modifier),
                ) {
                    PageSlot(c, id, focused = isFocused, Modifier.fillMaxSize())
                    if (!isFocused) {
                        // A tap anywhere on an unfocused card focuses it.
                        Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.04f)).browserClickable({ c.store.focusInSplit(group.id, id) }))
                    }
                }
                if (i < group.tabIds.lastIndex) {
                    val (hover, hovered) = rememberHover()
                    Box(
                        Modifier
                            .width(8.dp)
                            .fillMaxHeight()
                            .hoverable(hover)
                            .pointerHoverIcon(PointerIcon(android.view.PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW))
                            .pointerInput(group.id, i) {
                                detectHorizontalDragGestures(onDragEnd = { c.store.setSplitWeights(group.id, weights) }) { change, dx ->
                                    change.consume()
                                    val sum = weights.sum()
                                    val delta = dx / total * sum
                                    val a = (weights[i] + delta).coerceAtLeast(0.15f * sum / weights.size)
                                    val b = (weights[i + 1] - delta).coerceAtLeast(0.15f * sum / weights.size)
                                    if (a + b <= weights[i] + weights[i + 1] + 0.001f) weights = weights.toMutableList().also { w -> w[i] = a; w[i + 1] = b }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.width(2.dp).height(46.dp).clip(RoundedCornerShape(1.dp)).background(colors.content.copy(alpha = if (hovered) 0.5f else 0.28f)))
                    }
                }
            }
        }
        @Suppress("UNUSED_EXPRESSION") density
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
private fun ErrorOverlay(error: PageError, onRetry: () -> Unit) {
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
            is PageError.Blocked -> Triple(Icons.Rounded.Shield, "Blocked", "Strata blocked ${Urls.displayHost(error.url)}.")
        }
        Icon(icon, null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(14.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onRetry) { Text("Reload") }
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

/** Empty tab: the Space's banner with a search field and frequently visited sites. */
@Composable
fun StartPage(c: WindowController, modifier: Modifier = Modifier) {
    val colors = LocalSpaceColors.current
    val space = c.currentSpace()
    val top by produceState(emptyList<app.strata.browser.data.HistoryItem>(), space.storageId) {
        value = withContext(Dispatchers.IO) {
            runCatching { c.app.history.recent(space.storageId, 200) }.getOrDefault(emptyList())
                .groupBy { Urls.host(it.url) }.mapNotNull { (_, v) -> v.maxByOrNull { it.visits } }
                .sortedByDescending { it.visits }.take(8)
        }
    }
    Box(modifier.background(colors.base.copy(alpha = 0.06f)).background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 820.dp).fillMaxWidth().padding(horizontal = 40.dp, vertical = 64.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(space.icon.ifBlank { "✦" }, fontSize = 40.sp)
            Spacer(Modifier.height(16.dp))
            Text(if (space.isPrivate) "Private Browsing" else space.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (space.isPrivate) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Strata doesn't save this session. Website data stays in memory only.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(28.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .shadow(4.dp, RoundedCornerShape(20.dp))
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .browserClickable({ c.paletteText = ""; c.palette = PaletteMode.NEW_TAB })
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Text("Search or enter address", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
            }
            if (!c.app.settings.current.gettingStartedShown && !space.isPrivate) {
                Spacer(Modifier.height(24.dp))
                TipsCard { c.app.settings.update { it.copy(gettingStartedShown = true) } }
            }
            if (top.isNotEmpty() && !space.isPrivate) {
                Spacer(Modifier.height(32.dp))
                LazyVerticalGrid(GridCells.Adaptive(96.dp), Modifier.heightIn(max = 280.dp), userScrollEnabled = false) {
                    items(top, key = { it.id }) { item ->
                        Column(
                            Modifier.padding(6.dp).clip(RoundedCornerShape(14.dp)).browserClickable({ c.openFromNewTab(item.url, app.strata.browser.ui.OpenIn.CURRENT) }).padding(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
                                Favicon(item.url, null, 28.dp, colors.accent)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(Urls.displayHost(item.url), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TipsCard(onDismiss: () -> Unit) {
    val tips = listOf(
        Icons.Rounded.TouchApp to "Hold a link to Peek at it. Hold a tab for its menu, or hold and drag to move it, file it in a folder, pin it, or drop it on the page for Split View.",
        Icons.Rounded.Swipe to "Swipe two fingers sideways on a trackpad to go back and forward. Right-click works everywhere.",
        Icons.Rounded.Keyboard to "Ctrl+T searches and opens, Ctrl+S hides the sidebar, Alt+1…9 switches Spaces. Press Meta+/ for every shortcut.",
        Icons.Rounded.Layers to "Spaces keep their own sign-ins and history. Pinned and saved tabs stay above the line; open tabs below it are archived when idle.",
    )
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Getting started", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("Got it") }
            }
            for ((icon, text) in tips) {
                Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.Top) {
                    Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text(text, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
