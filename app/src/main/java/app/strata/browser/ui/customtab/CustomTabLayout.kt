package app.strata.browser.ui.customtab

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ChromeButton
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.components.hostOverflow
import app.strata.browser.ui.page.PageArea
import app.strata.browser.ui.sidebar.MenuEntry
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.ui.theme.SystemBars
import app.strata.browser.util.Urls

/**
 * The in-app browser view another app opens a link in (Custom Tab): a compact toolbar in the app's
 * colour (close, title and address, the app's own button, share, menu) over the page. As a bottom
 * or side sheet, dragging the toolbar expands it to the full window or closes it.
 */
@Composable
fun CustomTabLayout(c: WindowController) {
    val cfg = c.customTab ?: return
    val state by c.store.state.collectAsState()
    LaunchedEffect(state) { c.syncCustomTabStack(state) }
    val session = c.focusedTabId(state)?.let { c.engine.session(it) }
    val barColor = cfg.toolbarColor?.let { Color(it) } ?: MaterialTheme.colorScheme.surface
    val onBar = app.strata.browser.ui.theme.SpaceThemes.inkOn(barColor, Color(0xFF1C1B1F))
    val sheet = cfg.partial && !c.customTabExpanded
    SystemBars(lightIcons = onBar == Color.White)
    val shape: Shape = when {
        !sheet -> RectangleShape
        cfg.mode == SheetMode.SIDE && cfg.sideAtStart -> RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)
        cfg.mode == SheetMode.SIDE -> RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp)
        else -> RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
    }
    val density = LocalDensity.current
    Column(Modifier.fillMaxSize().clip(shape).background(MaterialTheme.colorScheme.surface).imePadding()) {
        Column(
            Modifier
                .background(barColor)
                .then(if (sheet) Modifier else Modifier.statusBarsPadding())
                .then(
                    if (!cfg.partial) Modifier else Modifier.pointerInput(Unit) {
                        var total = 0f
                        detectVerticalDragGestures(
                            onDragStart = { total = 0f },
                            onDragEnd = {
                                with(density) {
                                    when {
                                        total < -48.dp.toPx() && !c.customTabExpanded -> c.activity?.setCustomTabExpanded(true)
                                        total > 64.dp.toPx() && c.customTabExpanded -> c.activity?.setCustomTabExpanded(false)
                                        total > 64.dp.toPx() -> c.activity?.finish()
                                    }
                                }
                            },
                        ) { change, dy -> change.consume(); total += dy }
                    },
                ),
        ) {
            if (cfg.partial && cfg.mode == SheetMode.BOTTOM) {
                Box(Modifier.fillMaxWidth().padding(top = 6.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.width(36.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(onBar.copy(alpha = 0.4f)))
                }
            }
            CompositionLocalProvider(LocalContentColor provides onBar) { Toolbar(c, cfg, session) }
        }
        val accent = LocalSpaceColors.current.accent
        if (session?.loading == true) {
            LinearProgressIndicator(
                progress = { (session.progress / 100f).coerceAtLeast(0.05f) },
                modifier = Modifier.fillMaxWidth().height(2.dp), color = accent, trackColor = Color.Transparent,
            )
        }
        PageArea(c, Modifier.weight(1f).fillMaxWidth())
        Spacer(Modifier.navigationBarsPadding())
    }
}

@Composable
private fun Toolbar(c: WindowController, cfg: CustomTabConfig, session: app.strata.browser.engine.TabSession?) {
    val url = session?.url.orEmpty()
    val title = session?.title.orEmpty().takeIf { cfg.showTitle && it.isNotBlank() && it != url }
    var menu by remember { mutableStateOf(false) }
    // Grows with large font sizes rather than cutting off the site address under the title.
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val close = cfg.closeIcon
        if (close != null) {
            Box(Modifier.size(44.dp).browserClickable({ c.activity?.finish() }, label = "Close"), contentAlignment = Alignment.Center) {
                Image(remember(close) { close.asImageBitmap() }, null, Modifier.size(24.dp))
            }
        } else {
            ChromeButton(Icons.Rounded.Close, "Close", { c.activity?.finish() }, size = 44.dp, iconSize = 22.dp)
        }
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            if (title != null) Text(title, fontSize = 15.sp, lineHeight = 1.25.em, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (Urls.isSecure(url)) {
                    Icon(Icons.Rounded.Lock, null, Modifier.size(12.dp), tint = LocalContentColor.current.copy(alpha = 0.7f))
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    Urls.displayHost(url).ifBlank { url }, maxLines = 1, overflow = hostOverflow(url),
                    fontSize = if (title != null) 12.sp else 15.sp, lineHeight = 1.25.em,
                    color = LocalContentColor.current.copy(alpha = if (title != null) 0.7f else 1f),
                    fontWeight = if (title != null) FontWeight.Normal else FontWeight.SemiBold,
                )
            }
        }
        cfg.actionButton?.let { action ->
            val icon = action.icon
            Box(Modifier.size(44.dp).browserClickable({ c.activity?.sendCustomTabAction(action, url) }, label = action.label), contentAlignment = Alignment.Center) {
                if (icon != null) Image(remember(icon) { icon.asImageBitmap() }, null, Modifier.size(24.dp))
                else Text(action.label.take(2), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (cfg.showShare) ChromeButton(Icons.Rounded.Share, "Share", { c.share() }, size = 44.dp, iconSize = 20.dp)
        Box {
            ChromeButton(Icons.Rounded.MoreVert, "More", { menu = true }, size = 44.dp, iconSize = 22.dp)
            DropdownMenu(menu, { menu = false }) {
                fun act(block: () -> Unit) = { menu = false; block() }
                for (item in cfg.menuItems) {
                    DropdownMenuItem(text = { Text(item.label) }, onClick = act { c.activity?.sendCustomTabAction(item, url) })
                }
                if (cfg.menuItems.isNotEmpty()) HorizontalDivider()
                // The sheet otherwise only grows or shrinks by dragging its toolbar.
                if (cfg.partial) {
                    if (c.customTabExpanded) MenuEntry("Collapse", Icons.Rounded.CloseFullscreen, onClick = act { c.activity?.setCustomTabExpanded(false) })
                    else MenuEntry("Expand", Icons.Rounded.OpenInFull, onClick = act { c.activity?.setCustomTabExpanded(true) })
                }
                MenuEntry("Open in Strata", Icons.Rounded.OpenInBrowser, onClick = act { c.openCustomTabInBrowser() })
                MenuEntry("Copy Link", Icons.Rounded.ContentCopy, onClick = act { c.copyLink() })
                if (!cfg.showShare) MenuEntry("Share…", Icons.Rounded.Share, onClick = act { c.share() })
                MenuEntry("Find in Page", Icons.Rounded.Search, onClick = act { c.openFind() })
                MenuEntry("Reload", Icons.Rounded.Refresh, onClick = act { c.reload() })
                MenuEntry(if (session?.desktop == true) "Mobile Site" else "Desktop Site", Icons.Rounded.DesktopWindows, onClick = act { c.toggleDesktop() })
            }
        }
    }
}
