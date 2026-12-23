package app.strata.browser.ui

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.strata.browser.data.SidebarEdge
import app.strata.browser.ui.command.CommandPalette
import app.strata.browser.ui.compact.CompactLayout
import app.strata.browser.ui.components.TextInputDialog
import app.strata.browser.util.Urls
import app.strata.browser.ui.components.absorbTaps
import app.strata.browser.ui.components.browserClickable
import androidx.compose.material.icons.rounded.Lock
import app.strata.browser.ui.overlays.PageContextMenu
import app.strata.browser.ui.overlays.PeekOverlay
import app.strata.browser.ui.overlays.ReaderOverlay
import app.strata.browser.ui.page.PageArea
import app.strata.browser.ui.sidebar.Sidebar
import app.strata.browser.ui.site.SiteControls
import app.strata.browser.ui.studio.NewSpaceDialog
import app.strata.browser.ui.studio.StudioOverlay
import app.strata.browser.ui.sync.SyncDialog
import app.strata.browser.ui.theme.LocalAppSettings
import app.strata.browser.ui.theme.LocalMetrics
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.ui.theme.Metrics
import app.strata.browser.ui.theme.SpaceThemes
import app.strata.browser.ui.theme.StrataTheme
import app.strata.browser.ui.theme.SystemBars
import app.strata.browser.ui.theme.backgroundBrush
import kotlinx.coroutines.delay

/**
 * In a private window the keyboard doesn't learn what is typed in the browser's own fields
 * (addresses, searches, find), as in Chrome's Incognito. Pages: [app.strata.browser.engine.BrowserWebView.incognito].
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun NoKeyboardLearningWhenPrivate(c: WindowController, content: @Composable () -> Unit) {
    androidx.compose.ui.platform.InterceptPlatformTextInput(
        interceptor = { request, next ->
            if (!c.isPrivate()) next.startInputMethod(request)
            else next.startInputMethod(object : androidx.compose.ui.platform.PlatformTextInputMethodRequest by request {
                override fun createInputConnection(outAttributes: android.view.inputmethod.EditorInfo) =
                    request.createInputConnection(outAttributes).also {
                        outAttributes.imeOptions = outAttributes.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    }
            })
        },
        content = content,
    )
}

@Composable
fun BrowserScreen(c: WindowController) {
    val settings by c.app.settings.state.collectAsState()
    val state by c.store.state.collectAsState()
    val space = c.currentSpace(state)
    val dark = app.strata.browser.ui.theme.isDark(settings)
    // A Material You Space follows the device's colors (and the app's dark mode) as they change.
    val tones = app.strata.browser.ui.theme.SystemPalette.tones
    val target = remember(space.theme, settings.followSpaceAccent, settings.customAccent, dark, tones) {
        SpaceThemes.resolve(space.theme, if (!settings.followSpaceAccent) settings.customAccent else null, dark)
    }
    val colors = app.strata.browser.ui.theme.animateSpaceColors(target)
    StrataTheme(settings, dynamic = space.theme.paletteId == app.strata.browser.ui.theme.Palettes.MATERIAL_ID) {
        // The window is laid out and dragged in screen coordinates (the sidebar's edge is a setting, not the
        // start), and its text is English: mirrored for a right-to-left language, drags ran backwards. A Custom
        // Tab has none of those; its side sheet is placed by the system at the language's own start or end.
        val direction = if (c.customTab != null) androidx.compose.ui.platform.LocalLayoutDirection.current else androidx.compose.ui.unit.LayoutDirection.Ltr
        CompositionLocalProvider(
            LocalSpaceColors provides colors, LocalMetrics provides Metrics.from(settings),
            androidx.compose.ui.platform.LocalLayoutDirection provides direction,
        ) {
            SystemBars(lightIcons = colors.lightContent)
            // A Custom Tab sheet draws its own rounded card over the calling app: no window backdrop.
            val sheet = c.customTab?.partial == true && !c.customTabExpanded
            BoxWithConstraints(Modifier.fillMaxSize().then(if (sheet) Modifier else Modifier.background(colors.backgroundBrush()))) {
                // In picture-in-picture the window is tiny but still the same window: keep its layout,
                // or the playing page is re-attached into the compact layout and reloads as a mobile site.
                val layout = remember { BooleanArray(2) }
                val phoneSized = if (c.inPictureInPicture) layout[1] else (maxWidth < 600.dp).also { layout[1] = it }
                val compact = if (c.inPictureInPicture) layout[0] else (settings.compactLayout || phoneSized).also { layout[0] = it }
                SideEffect { c.compact = compact; c.phoneSized = phoneSized }
                // Resized between phone and wide sizes (e.g. floating window ↔ full screen): once it
                // settles, pages switch between mobile and desktop sites. The compact layout setting
                // alone doesn't change what sites get.
                var lastPhoneSized by remember { androidx.compose.runtime.mutableStateOf<Boolean?>(null) }
                LaunchedEffect(phoneSized) {
                    val previous = lastPhoneSized
                    lastPhoneSized = phoneSized
                    if (previous != null && previous != phoneSized) {
                        delay(700)
                        c.activity?.let { c.engine.refreshDesktopModes(it) }
                    }
                }
                when {
                    c.customTab != null -> app.strata.browser.ui.customtab.CustomTabLayout(c)
                    compact -> CompactLayout(c)
                    else -> WideLayout(c, maxWidth)
                }
                PageContextMenu(c)
                PeekOverlay(c)
                CommandPalette(c)
                SiteControls(c)
                StudioOverlay(c)
                NewSpaceDialog(c)
                ReaderOverlay(c)
                SyncDialog(c)
                app.strata.browser.ui.overlays.WindowsDialog(c)
                RenameDialog(c)
                TabUrlDialog(c)
                LockedOverlay(c)
                // Downloads started from this window's pages fly to its Archive button.
                LaunchedEffect(c) { c.app.downloads.started.collect { c.onDownloadStarted(it) } }
                app.strata.browser.ui.overlays.DownloadFlights(c)
                NoticeBar(c, Modifier.align(Alignment.BottomCenter))
                FullscreenLayer(c)
            }
        }
    }
}

@Composable
private fun WideLayout(c: WindowController, width: Dp) {
    val settings = LocalAppSettings.current
    val metrics = LocalMetrics.current
    val state by c.store.state.collectAsState()
    val window = state.window(c.windowId)
    val sidebarWidth = metrics.sidebarWidth
    val fits = width - sidebarWidth >= 320.dp
    val docked = window?.sidebarVisible != false && fits
    val left = settings.sidebarEdge == SidebarEdge.LEFT
    val b = metrics.border
    val (topInset, bottomInset, keyboard) = app.strata.browser.ui.theme.windowChromeInsets(c.floatingWindow)
    // The pointer has left the revealed sidebar during a drag or with one of its menus open: it goes once that is over.
    val leftCard = remember { BooleanArray(1) }
    Box(
        Modifier.fillMaxSize().padding(top = topInset, bottom = bottomInset).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Final)
                        if (!leftCard[0]) continue
                        if (!c.floatingSidebar) leftCard[0] = false
                        else if (!e.buttons.areAnyPressed && c.sidebarHolds == 0) { leftCard[0] = false; c.hideFloatingSidebar() }
                    }
                }
            },
    ) {
        val startPad by androidx.compose.animation.core.animateDpAsState(if (docked && left) 0.dp else b, tween(240), label = "start")
        val endPad by androidx.compose.animation.core.animateDpAsState(if (docked && !left) 0.dp else b, tween(240), label = "end")
        Row(Modifier.fillMaxSize()) {
            if (left) DockedSidebar(c, docked, sidebarWidth, left = true)
            val pageShape = RoundedCornerShape(if (b > 0.dp) metrics.pageCorner else 0.dp)
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    // Only the page makes room for the keyboard; the sidebar stays put.
                    .padding(bottom = keyboard)
                    .padding(top = b, bottom = b, start = startPad, end = endPad)
                    .then(if (b > 0.dp) Modifier.shadow(7.dp, pageShape, ambientColor = Color.Black.copy(alpha = 0.11f), spotColor = Color.Black.copy(alpha = 0.11f)) else Modifier)
                    .clip(pageShape),
            ) {
                PageArea(c, Modifier.fillMaxSize())
            }
            if (!left) DockedSidebar(c, docked, sidebarWidth, left = false)
        }
        // Too narrow to dock a shown sidebar: it floats over the page until a tab is picked or it's tapped away.
        val overlays = window?.sidebarVisible != false && !fits
        SideEffect { c.sidebarOverlaysPage = overlays }
        LaunchedEffect(fits) { if (fits) c.overlayDismissed = false }
        if (!docked) {
            val edge = if (left) Alignment.CenterStart else Alignment.CenterEnd
            val floatingShown = c.floatingSidebar || (overlays && !c.overlayDismissed)
            // Hover the window edge with a pointer to reveal the sidebar as a floating card.
            Box(
                Modifier
                    .align(edge)
                    .width(10.dp)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val e = awaitPointerEvent()
                                if (e.type == PointerEventType.Enter && !c.floatingSidebar) c.showFloatingSidebar(sticky = false)
                            }
                        }
                    },
            )
            // Touch has no hover: a handle on the edge reveals it with a tap or an inward swipe.
            // Appears once the sidebar has finished sliding away.
            AnimatedVisibility(!floatingShown, Modifier.align(edge), enter = fadeIn(tween(200, delayMillis = 220)), exit = fadeOut(tween(100))) {
                SidebarRevealHandle(c, left, Modifier)
            }
            // Opened on purpose (or floating over a narrow window): a tap anywhere outside the card closes it.
            if ((c.floatingSidebar && c.floatingSticky) || (floatingShown && !c.floatingSidebar)) {
                Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { c.hideFloatingSidebar() } })
            }
            AnimatedVisibility(
                floatingShown,
                Modifier.align(if (left) Alignment.CenterStart else Alignment.CenterEnd),
                enter = slideInHorizontally(tween(210)) { if (left) -it else it } + fadeIn(),
                exit = slideOutHorizontally(tween(220)) { if (left) -it else it } + fadeOut(),
            ) {
                val colors = LocalSpaceColors.current
                Box(
                    Modifier
                        .padding(8.dp)
                        .width(sidebarWidth)
                        .fillMaxHeight()
                        .shadow(28.dp, RoundedCornerShape(18.dp))
                        .clip(RoundedCornerShape(18.dp))
                        .background(colors.backgroundBrush())
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val e = awaitPointerEvent()
                                    val hidden = c.store.current.window(c.windowId)?.sidebarVisible == false || c.overlayDismissed
                                    if (e.type == PointerEventType.Enter) leftCard[0] = false
                                    if (e.type == PointerEventType.Exit && hidden && !c.floatingSticky) {
                                        // A tab dragged out onto the page, or the pointer on its way to a menu
                                        // (a window of its own), still needs the sidebar.
                                        if (e.buttons.areAnyPressed || c.sidebarHolds > 0) leftCard[0] = true else c.hideFloatingSidebar()
                                    }
                                }
                            }
                        },
                ) {
                    Sidebar(c, Modifier.fillMaxSize())
                    app.strata.browser.ui.sidebar.ForgetListWhenGone(c)
                }
            }
        }
    }
}

/**
 * The hidden sidebar's edge handle: a slim pill in a 28x132 dp target that opens the floating
 * sidebar on a tap or an inward swipe. Excluded from the system back gesture so the swipe isn't
 * taken for Back.
 */
@Composable
private fun SidebarRevealHandle(c: WindowController, left: Boolean, modifier: Modifier) {
    val colors = LocalSpaceColors.current
    Box(
        modifier
            .width(28.dp)
            .height(132.dp)
            .systemGestureExclusion()
            .pointerInput(left) {
                val reveal = 24.dp.toPx()
                var total = 0f
                detectHorizontalDragGestures(onDragStart = { total = 0f }) { change, dx ->
                    change.consume()
                    total += dx
                    if ((if (left) total else -total) > reveal && !c.floatingSidebar) c.showFloatingSidebar(sticky = true)
                }
            }
            .browserClickable({ c.showFloatingSidebar(sticky = true) }, label = "Show Sidebar"),
        contentAlignment = if (left) Alignment.CenterStart else Alignment.CenterEnd,
    ) {
        Box(
            Modifier
                .padding(horizontal = 1.dp)
                .width(6.dp)
                .height(64.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(colors.content.copy(alpha = 0.85f))
                .border(1.dp, colors.base.copy(alpha = 0.5f), RoundedCornerShape(3.dp)),
        )
    }
}

/**
 * The docked sidebar. Hiding it slides it away (narrowing to nothing, fading) while the page
 * widens; docking slides it back. Done by hand rather than with AnimatedVisibility, which sends
 * every size change of its content through a size animation: dragging the resize handle then
 * lagged further and further behind the pointer, and the page only caught up after the drag.
 */
@Composable
private fun DockedSidebar(c: WindowController, visible: Boolean, width: Dp, left: Boolean) {
    val shown by androidx.compose.animation.core.animateFloatAsState(
        if (visible) 1f else 0f,
        tween(if (visible) 260 else 240, easing = androidx.compose.animation.core.FastOutSlowInEasing),
        label = "dock",
    )
    if (!visible && shown == 0f) return
    Box(
        Modifier
            .fillMaxHeight()
            .clipToBounds()
            .layout { measurable, constraints ->
                // Full width while shown, so a resize reaches the layout in the same frame.
                val placeable = measurable.measure(constraints.copy(minWidth = 0))
                val w = (placeable.width * shown).roundToInt()
                layout(w, placeable.height) { placeable.placeRelative(if (left) w - placeable.width else 0, 0) }
            }
            .graphicsLayer { alpha = shown.coerceIn(0f, 1f) },
    ) { SidebarWithHandle(c, width, left) }
}

@Composable
private fun SidebarWithHandle(c: WindowController, width: Dp, left: Boolean) {
    val density = LocalDensity.current
    // A new state each time the saved width changes (after every resize), so the gesture below is
    // keyed on it: a detector holding the previous one moved nothing on screen until the drag
    // ended, then jumped to the end size.
    val widthState = remember(width) { mutableFloatStateOf(width.value) }
    var dragWidth by widthState
    Box(Modifier.width(dragWidth.dp).fillMaxHeight()) {
        Sidebar(c, Modifier.fillMaxSize())
        Box(
            Modifier
                .align(if (left) Alignment.CenterEnd else Alignment.CenterStart)
                .width(10.dp)
                .fillMaxHeight()
                .pointerHoverIcon(PointerIcon(android.view.PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW))
                .pointerInput(left, widthState, density) {
                    detectHorizontalDragGestures(
                        onDragEnd = { c.app.settings.update { it.copy(sidebarWidthDp = dragWidth.toInt().coerceIn(164, 380)) } },
                    ) { change, dx ->
                        change.consume()
                        val d = with(density) { dx.toDp().value }
                        dragWidth = (dragWidth + if (left) d else -d).coerceIn(164f, 380f)
                    }
                },
        )
    }
}

@Composable
private fun NoticeBar(c: WindowController, modifier: Modifier) {
    val notice = c.notice
    val a11y = androidx.compose.ui.platform.LocalAccessibilityManager.current
    // Kept while the pointer rests on it or its button has keyboard focus; the time starts over after.
    val (hover, hovered) = app.strata.browser.ui.components.rememberHover()
    val button = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val buttonFocused by button.collectIsFocusedAsState()
    LaunchedEffect(notice?.id, hovered || buttonFocused) {
        if (notice != null && !hovered && !buttonFocused) {
            // Longer when the user asked for more time to act on messages (Accessibility settings).
            val base = if (notice.action != null) 5000L else 2200L
            delay(a11y?.calculateRecommendedTimeoutMillis(base, containsIcons = false, containsText = true, containsControls = notice.action != null) ?: base)
            if (c.notice?.id == notice.id) c.notice = null
        }
    }
    AnimatedVisibility(notice != null, modifier.navigationBarsPadding().padding(bottom = if (c.compact) 72.dp else 20.dp),
        enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
        val n = app.strata.browser.ui.components.rememberLast(notice) ?: return@AnimatedVisibility
        // Spoken when it appears (TalkBack would otherwise never learn that Undo is offered).
        Surface(shape = RoundedCornerShape(16.dp), shadowElevation = 10.dp, color = Color(0xFF28251F), modifier = Modifier.widthIn(max = 460.dp).padding(horizontal = 16.dp)
            .hoverable(hover).semantics { liveRegion = LiveRegionMode.Polite; dismiss { c.notice = null; true } }) {
            Row(Modifier.padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(n.text, color = Color(0xFFFFFDF7), modifier = Modifier.padding(vertical = 12.dp).weight(1f, fill = false))
                if (n.action != null && n.actionLabel != null) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { c.notice = null; n.action.invoke() }, interactionSource = button) { Text(n.actionLabel, color = Color(0xFFF2C14E)) }
                } else Spacer(Modifier.width(10.dp))
            }
        }
    }
}

@Composable
private fun RenameDialog(c: WindowController) {
    val target = c.renameTarget ?: return
    val s = c.store.current
    when (target) {
        is MenuTarget.TabItem -> {
            val tab = s.tab(target.id) ?: return
            TextInputDialog("Rename Tab", tab.customTitle ?: tab.title, label = "Title", onDismiss = { c.renameTarget = null }) { c.store.renameTab(tab.id, it) }
        }
        is MenuTarget.FolderItem -> {
            val folder = s.folder(target.id) ?: return
            TextInputDialog("Rename Folder", folder.name, onDismiss = { c.renameTarget = null }) { v -> c.store.updateFolder(folder.id) { it.copy(name = v.ifBlank { "Folder" }) } }
        }
        is MenuTarget.SpaceItem -> {
            val space = s.space(target.id) ?: return
            TextInputDialog("Rename Space", space.name, onDismiss = { c.renameTarget = null }) { v -> c.store.updateSpace(space.id) { it.copy(name = v.ifBlank { "Space" }) } }
        }
    }
}

/** Typing in the address a pinned or saved tab opens and resets to. */
@Composable
private fun TabUrlDialog(c: WindowController) {
    val tab = c.editUrlTabId?.let { c.store.current.tab(it) } ?: return
    val pinned = tab.kind == app.strata.browser.model.TabKind.PIN
    TextInputDialog(
        if (pinned) "Edit Pinned URL" else "Edit Saved URL",
        tab.homeUrl ?: tab.url,
        label = "URL",
        onDismiss = { c.editUrlTabId = null },
        supporting = "Where this tab opens and goes back to. Paste the full link, even one that redirects to a sign-in page.",
        keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
        validate = { if (Urls.address(it) == null) "Enter a web address, like example.com/app" else null },
    ) { input -> Urls.address(input)?.let { c.setTabHomeUrl(tab.id, it) } }
}

/** A locked Space hides its tabs until the device owner authenticates. */
@Composable
private fun LockedOverlay(c: WindowController) {
    val space = c.currentSpace()
    if (!c.app.isLocked(space)) return
    val colors = LocalSpaceColors.current
    // Keyboard focus moves to Unlock, and the page's keyboard goes away with its page.
    val unlock = remember { androidx.compose.ui.focus.FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(space.id) {
        keyboard?.hide()
        runCatching { unlock.requestFocus() }
    }
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxSize().background(colors.backgroundBrush()).absorbTaps(),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Rounded.Lock, null, Modifier.padding(8.dp), tint = colors.content)
        val private = space.isPrivate
        Text(if (private) "Private Browsing Locked" else "Space Locked", color = colors.content, style = androidx.compose.material3.MaterialTheme.typography.headlineSmall)
        Text(if (private) "Unlock to view your private tabs." else "Unlock to view your tabs.", color = colors.contentSecondary, modifier = Modifier.padding(top = 4.dp, bottom = 20.dp))
        val title = if (private) "Unlock Private Browsing" else "Unlock ${space.name}"
        androidx.compose.material3.Button(onClick = {
            c.activity?.authenticate(title) { c.app.unlock(space) }
        }, Modifier.focusRequester(unlock)) { Text(title) }
        if (private) {
            // Back to the Space before private browsing; the private tabs stay, locked.
            TextButton(onClick = { c.togglePrivate() }) { Text("Leave Private Browsing", color = colors.content) }
        } else {
            val other = c.store.current.orderedSpaces().firstOrNull { !it.isPrivate && it.id != space.id && !c.app.lockRequired(it) }
            if (other != null) TextButton(onClick = { c.switchSpace(other.id) }) { Text("Switch Space", color = colors.content) }
        }
    }
}

/** Fullscreen video (and other custom views) cover the whole window. */
@Composable
private fun FullscreenLayer(c: WindowController) {
    // Follows the store: after a tab switch the layer shows the new tab's page, not the last one's.
    val state by c.store.state.collectAsState()
    // Never over the lock screen: a page left fullscreen in a Space that locked meanwhile leaves it, so
    // Back isn't spent on a video nobody sees.
    val locked = c.app.isLocked(c.currentSpace(state), state)
    val view = if (locked) null else c.fullscreenSession(state)?.fullscreenView
    LaunchedEffect(locked) { if (locked) c.fullscreenSession()?.let { c.exitFullscreen(it) } }
    LaunchedEffect(view) { c.activity?.setFullscreenMode(view != null) }
    // Another tab came forward (a link from another app, Ctrl+Tab, a popup): the page that was
    // fullscreen leaves it, as in Chrome. Otherwise its video stays in a view no window shows.
    val focusedId = c.focusedTabId(state)
    val lastFocused = remember { arrayOfNulls<String>(1) }
    // Only a video this window showed: another window with the same tab selected keeps its fullscreen.
    val lastShown = remember { arrayOfNulls<android.view.View>(1) }
    val shownBefore = lastShown[0]
    SideEffect { lastShown[0] = view }
    LaunchedEffect(focusedId) {
        val previous = lastFocused[0]
        lastFocused[0] = focusedId
        if (previous != null && previous != focusedId) {
            c.engine.peekSession(previous)?.takeIf { it.fullscreenView != null && it.fullscreenView === shownBefore }?.let { c.exitFullscreen(it) }
        }
    }
    if (view == null) return
    androidx.compose.runtime.key(view) {
        AndroidView(
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    setBackgroundColor(android.graphics.Color.BLACK)
                    (view.parent as? ViewGroup)?.removeView(view)
                    addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
            },
            onRelease = { frame -> frame.removeAllViews() },
            modifier = Modifier.fillMaxSize(),
        )
    }
}
