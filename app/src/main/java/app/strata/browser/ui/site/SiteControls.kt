package app.strata.browser.ui.site

import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.model.TabKind
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.absorbTaps
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.components.OverlayTransition
import app.strata.browser.ui.components.rememberLast
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.util.Urls

@Composable
fun SiteControls(c: WindowController) {
    val focused = app.strata.browser.ui.focusedSessionState(c)
    if (c.siteControls && focused == null) c.siteControls = false
    val session = rememberLast(if (c.siteControls) focused else null) ?: return
    // Slides up from the bottom (compact) or springs out of the "…" button in the sidebar (wide).
    OverlayTransition(c.siteControls, c.compact, origin = androidx.compose.ui.graphics.TransformOrigin(0.08f, 0f)) { scrim, sheet ->
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = (if (c.compact) 0.28f else 0.0f) * scrim)).absorbTaps { c.siteControls = false },
        contentAlignment = if (c.compact) Alignment.BottomCenter else Alignment.TopStart,
    ) {
        Surface(
            sheet
                .padding(start = if (c.compact) 0.dp else 12.dp, top = if (c.compact) 0.dp else 52.dp)
                .widthIn(max = if (c.compact) 640.dp else 340.dp)
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .absorbTaps()
                .semantics { paneTitle = "Site controls" },
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = if (c.compact) 0.dp else 24.dp, bottomEnd = if (c.compact) 0.dp else 24.dp),
            shadowElevation = 14.dp,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp).navigationBarsPadding()) {
                Content(c, session)
            }
        }
    }
    }
}

@Composable
private fun Content(c: WindowController, session: app.strata.browser.engine.TabSession) {
    val colors = LocalSpaceColors.current
    val url = session.url
    val host = Urls.displayHost(url)
    val tab = c.store.current.tab(session.tabId)
    var refresh by remember { mutableIntStateOf(0) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Favicon(url, session.favicon, 32.dp, colors.accent)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(host.ifBlank { "New Tab" }, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                val secure = Urls.isSecure(url)
                // HTTPS with a certificate error the user chose to ignore.
                val badCertificate = !secure && url.startsWith("https://")
                Icon(
                    if (badCertificate) Icons.Rounded.Warning else if (secure) Icons.Rounded.Lock else Icons.Rounded.LockOpen, null, Modifier.size(12.dp),
                    tint = if (badCertificate) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    if (badCertificate) "Certificate is not valid" else if (secure) "Connection is secure" else "Connection is not secure", fontSize = 12.sp,
                    color = if (badCertificate) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tile(Icons.Rounded.Link, "Copy Link", Modifier.weight(1f)) { c.copyLink(); c.siteControls = false }
        Tile(Icons.Rounded.Share, "Share", Modifier.weight(1f)) { c.share(); c.siteControls = false }
        Tile(Icons.Rounded.PushPin, if (tab?.kind == TabKind.PIN) "Unpin" else "Pin Tab", Modifier.weight(1f)) { tab?.let { c.togglePin(it.id) }; c.siteControls = false }
        Tile(Icons.Rounded.Search, "Find", Modifier.weight(1f)) { c.siteControls = false; c.openFind() }
    }
    if (session.popupBlocked) {
        // A pop-up the page opened without a tap was blocked: allow them for the site and retry.
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.errorContainer).padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Block, null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.width(10.dp))
            Text("Pop-up blocked", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = MaterialTheme.colorScheme.onErrorContainer)
            Text(
                "Allow", color = MaterialTheme.colorScheme.primary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).browserClickable({ c.siteControls = false; c.allowPopups(session.tabId) }).padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
    }
    Spacer(Modifier.height(12.dp))
    // Ads and trackers
    val enabled = remember(refresh, url) { c.siteBlockingEnabled() }
    // With the Space (or the default) set to Off, a site can't be turned on: say so instead of a switch that snaps back.
    val space = c.store.current.space(tab?.spaceId) ?: c.currentSpace()
    val blocksNothing = (space.settings.blocking ?: c.app.settings.current.blocking) == app.strata.browser.model.BlockingLevel.OFF
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            // A Space that blocks nothing has no switch here (its "Change" button goes where the level is set).
            .then(if (blocksNothing) Modifier else Modifier.toggleable(enabled, role = Role.Switch) { c.toggleSiteBlocking(); refresh++ }).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Shield, null, tint = if (enabled) colors.accent else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (blocksNothing) "This Space blocks nothing" else if (enabled) "Blocking on $host" else "Allowed on $host",
                fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (blocksNothing) "Ads and trackers are allowed on every site in ${space.name}"
                else if (enabled) "${session.blocked} ads and trackers blocked · ${c.engine.levelFor(session.tabId, url).name.lowercase().replaceFirstChar { it.uppercase() }}"
                else "Ads and trackers are allowed on this site",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (blocksNothing) {
            // The Space's own level is in its Studio; the default one in Settings.
            TextButton({
                c.siteControls = false
                if (space.settings.blocking != null) c.studioSpaceId = space.id else c.activity?.openSettings()
            }) { Text("Change") }
        } else {
            Switch(enabled, onCheckedChange = null, modifier = Modifier.minimumInteractiveComponentSize())
        }
    }
    Spacer(Modifier.height(10.dp))
    // One height for the three, though Block Element has no On/Off line.
    Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Toggle(Icons.Rounded.ChromeReaderMode, "Reader", c.reader != null, Modifier.weight(1f).fillMaxHeight()) { c.siteControls = false; c.toggleReader() }
        Toggle(Icons.Rounded.DesktopWindows, "Desktop Site", session.desktop, Modifier.weight(1f).fillMaxHeight()) { c.toggleDesktop(); c.siteControls = false }
        Toggle(Icons.Rounded.HideSource, "Block Element", null, Modifier.weight(1f).fillMaxHeight()) { c.blockElement() }
    }
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Zoom", Modifier.padding(start = 8.dp).weight(1f), fontSize = 14.sp)
        app.strata.browser.ui.components.ChromeButton(Icons.Rounded.Remove, "Zoom out", { c.zoom(-1) }, tint = MaterialTheme.colorScheme.onSurface)
        Text("${session.zoom}%", Modifier.width(56.dp).browserClickable({ c.zoom(0) }, label = "Reset zoom", state = "${session.zoom}%"), textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
        app.strata.browser.ui.components.ChromeButton(Icons.Rounded.Add, "Zoom in", { c.zoom(1) }, tint = MaterialTheme.colorScheme.onSurface)
    }
    Spacer(Modifier.height(10.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        ActionRow(Icons.Rounded.OpenInNew, "New Window") { c.siteControls = false; c.newWindow() }
        ActionRow(Icons.Rounded.VisibilityOff, "New Private Window") { c.siteControls = false; c.newWindow(privateWindow = true) }
        tab?.let { t -> ActionRow(Icons.Rounded.OpenInBrowser, "Open Tab in New Window") { c.siteControls = false; c.activity?.openWindow(t.id) } }
        ActionRow(Icons.Rounded.FilterNone, "All Windows…") { c.siteControls = false; c.windowsDialog = true }
    }
    Spacer(Modifier.height(10.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        ActionRow(Icons.Rounded.Translate, "Translate Page (Google Translate)") { c.siteControls = false; c.translatePage() }
        ActionRow(Icons.Rounded.Code, "Copy Link as Markdown") { c.copyLink(markdown = true); c.siteControls = false }
        ActionRow(Icons.Rounded.Print, "Print or Save as PDF…") { c.siteControls = false; c.print() }
        ActionRow(Icons.Rounded.SaveAlt, "Save Web Archive") { c.siteControls = false; c.saveWebArchive() }
        ActionRow(Icons.Rounded.ContentCopy, "Duplicate Tab") { c.siteControls = false; tab?.let { t -> c.store.duplicateTab(t.id)?.let { c.select(it.id) } } }
        ActionRow(Icons.Rounded.Archive, "Archive Tab") { c.siteControls = false; tab?.let { c.close(it.id) } }
        ActionRow(Icons.Rounded.Refresh, "Reload (Ignore Cache)") { c.siteControls = false; c.reload(bypass = true) }
        // For a site whose security check ("Just a moment...") keeps coming back; switched automatically when it does.
        if (Urls.isHttp(session.url)) {
            ActionRow(Icons.Rounded.VerifiedUser, if (session.nativeIdentity) "Identify as Chrome on This Site" else "Identify as WebView on This Site") {
                c.siteControls = false; c.toggleNativeIdentity()
            }
        }
        ActionRow(Icons.Rounded.Cookie, "Clear Cookies and Site Data") { c.siteControls = false; c.clearSiteData() }
        // A launcher shortcut would keep a private page's address, title and icon, and reopen it outside Private.
        if (!c.engine.isPrivate(session.tabId)) {
            ActionRow(Icons.Rounded.AppShortcut, "Add to Home Screen") { c.siteControls = false; c.activity?.addToHomeScreen(session) }
        ActionRow(Icons.Rounded.DeveloperMode, if (session.devTools) "Close Developer Tools" else "Developer Tools") { c.siteControls = false; c.toggleDevTools() }
        }
    }
    SitePermissions(c, session)
}

/** The dot on Page Actions while something waits there (a blocked pop-up). */
@Composable
fun PageActionsBadge(session: app.strata.browser.engine.TabSession?, modifier: Modifier = Modifier) {
    if (session?.popupBlocked != true) return
    Box(modifier.size(7.dp).clip(androidx.compose.foundation.shape.CircleShape).background(MaterialTheme.colorScheme.error))
}

@Composable
private fun SitePermissions(c: WindowController, session: app.strata.browser.engine.TabSession) {
    val host = Urls.host(session.url) ?: return
    val space = c.currentSpace()
    var version by remember { mutableIntStateOf(0) }
    val saved = remember(version, host) { c.app.history.siteSettings(space.storageId, host) }
    val keys = listOf(
        Triple("camera", "Camera", Icons.Rounded.PhotoCamera),
        Triple("microphone", "Microphone", Icons.Rounded.Mic),
        Triple("location", "Location", Icons.Rounded.LocationOn),
        Triple("popups", "Pop-ups", Icons.Rounded.OpenInNew),
        Triple("downloads", "Automatic Downloads", Icons.Rounded.Download),
        Triple(app.strata.browser.engine.TabEngine.SITE_APPS, "External Apps", Icons.Rounded.Apps),
    )
    Spacer(Modifier.height(12.dp))
    Text("PERMISSIONS", fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        for ((key, label, icon) in keys) {
            // null = the default (ask for device permissions, block pop-ups).
            val options = if (key == "popups") listOf(null to "Block", "allow" to "Allow")
            else listOf(null to "Ask", "allow" to "Allow", "deny" to "Block")
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 14.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Text(label, Modifier.weight(1f), fontSize = 14.sp)
                PermissionDropdown(label, saved[key], options) { v ->
                    c.app.history.setSiteSetting(space.storageId, host, key, v); version++
                }
            }
        }
    }
}

/** The current choice as a tonal pill with a chevron; opens a menu of the choices. */
@Composable
private fun PermissionDropdown(label: String, value: String?, options: List<Pair<String?, String>>, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = options.firstOrNull { it.first == value } ?: options.first()
    val tint = when (value) {
        "allow" -> MaterialTheme.colorScheme.primary
        "deny" -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box {
        Row(
            Modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .browserClickable({ open = true }, label = "$label: ${current.second}")
                .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(current.second + if (current.first == null) " (default)" else "", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = tint)
            Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(
            open, { open = false },
            shape = RoundedCornerShape(14.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        ) {
            for ((v, name) in options) {
                DropdownMenuItem(
                    text = { Text(name + if (v == null) " (default)" else "") },
                    onClick = { open = false; if (v != value) onSelect(v) },
                    leadingIcon = {
                        Icon(
                            when (v) { "allow" -> Icons.Rounded.CheckCircle; "deny" -> Icons.Rounded.Block; else -> Icons.Rounded.QuestionMark },
                            null, Modifier.size(18.dp),
                        )
                    },
                    trailingIcon = { if (v == value) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) },
                )
            }
        }
    }
}

/**
 * A top action: only its symbol, as the person knows what they put there. Its name is its tooltip,
 * shown while a mouse rests on it or after a touch hold, and what accessibility services read.
 */
@Composable
private fun Tile(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    var tip by remember { mutableStateOf(false) }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    LaunchedEffect(hovered) {
        if (hovered) { delay(TIP_DELAY_MS); tip = true } else tip = false
    }
    // A hold shows the name for a moment; a resting pointer keeps it until it leaves.
    LaunchedEffect(tip, hovered) { if (tip && !hovered) { delay(TIP_SHOWN_MS); tip = false } }
    Box(
        modifier.height(56.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .hoverable(hover).browserClickable(onClick, onContextMenu = { tip = true }, label = label),
        contentAlignment = Alignment.Center,
    ) {
        // The tile carries the name (browserClickable's label); the icon would be read again.
        Icon(icon, null, Modifier.size(22.dp))
        if (tip) TileTip(label)
    }
}

/** A tile's name above it (below it when there's no room above), like a plain tooltip. */
@Composable
private fun TileTip(label: String) {
    val gap = with(LocalDensity.current) { 6.dp.roundToPx() }
    val position = remember(gap) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
                val x = (anchorBounds.center.x - popupContentSize.width / 2).coerceIn(0, maxOf(0, windowSize.width - popupContentSize.width))
                val above = anchorBounds.top - gap - popupContentSize.height
                return IntOffset(x, if (above >= 0) above else anchorBounds.bottom + gap)
            }
        }
    }
    Popup(popupPositionProvider = position, properties = PopupProperties(focusable = false)) {
        Text(
            label, fontSize = 12.sp, color = MaterialTheme.colorScheme.inverseOnSurface, maxLines = 1,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.inverseSurface)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

private const val TIP_DELAY_MS = 500L
private const val TIP_SHOWN_MS = 1_500L

/** [on] null: an action (Block Element), not a setting with a state. */
@Composable
private fun Toggle(icon: ImageVector, label: String, on: Boolean?, modifier: Modifier, onClick: () -> Unit) {
    val colors = LocalSpaceColors.current
    Column(
        modifier.heightIn(min = 100.dp).clip(RoundedCornerShape(16.dp))
            .background(if (on == true) colors.accent.copy(alpha = 0.22f) else MaterialTheme.colorScheme.surfaceContainerHigh)
            // A switch with its state for accessibility services, not a button followed by an "On" text.
            .then(if (on != null) Modifier.toggleable(on, role = Role.Switch) { onClick() }.pointerHoverIcon(PointerIcon.Hand) else Modifier.browserClickable(onClick, label = label))
            .padding(vertical = 16.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, Modifier.size(24.dp))
        Spacer(Modifier.height(10.dp))
        Text(label, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        if (on != null) {
            Spacer(Modifier.height(4.dp))
            Text(if (on) "On" else "Off", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.clearAndSetSemantics {})
        }
    }
}

@Composable
private fun ActionRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    // Grows with a wrapped label (large font sizes) instead of cutting its second line off.
    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).browserClickable(onClick, label = label).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(label, fontSize = 14.sp)
    }
}
