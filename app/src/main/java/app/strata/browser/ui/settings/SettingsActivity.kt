package app.strata.browser.ui.settings

import app.strata.browser.util.CrashReports
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.AlertDialog
import android.app.role.RoleManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.text.format.DateUtils
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import app.strata.browser.ui.components.CheckChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import app.strata.browser.util.AppIcons
import app.strata.browser.ui.studio.StudioContent
import app.strata.browser.ui.components.DeleteSpaceDialog
import app.strata.browser.model.Space
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.webkit.WebViewCompat
import app.strata.browser.BuildConfig
import app.strata.browser.StrataApp
import app.strata.browser.adblock.FilterLists
import app.strata.browser.adblock.FilterUpdateWorker
import app.strata.browser.data.AddressStyle
import app.strata.browser.data.AppSettings
import app.strata.browser.data.DesktopMode
import app.strata.browser.data.PinLayout
import app.strata.browser.data.SearchEngines
import app.strata.browser.data.SelectedTabStyle
import app.strata.browser.data.SessionFile
import app.strata.browser.data.SidebarEdge
import app.strata.browser.data.SpaceIconStyle
import app.strata.browser.data.ThemeMode
import app.strata.browser.engine.Profiles
import app.strata.browser.engine.UserAgents
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.SessionState
import app.strata.browser.ui.components.ConfirmDialog
import app.strata.browser.ui.components.RETENTION_CHOICES
import app.strata.browser.ui.components.ShorterRetentionDialog
import app.strata.browser.ui.components.sharedClearNote
import app.strata.browser.ui.components.shortensRetention
import app.strata.browser.ui.sync.SyncSettings
import app.strata.browser.ui.theme.Palettes
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.theme.Ink
import app.strata.browser.ui.theme.StrataTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Page(val title: String, val subtitle: String, val icon: ImageVector, val tint: Color) {
    GENERAL("General", "Browsing and startup", Icons.Rounded.Settings, Ink.blue),
    TABS("Tabs", "New, pinned and saved tabs", Icons.Rounded.Tab, Ink.sky),
    SEARCH("Search", "Search engine and command palette", Icons.Rounded.Search, Ink.butter),
    APPEARANCE("Appearance", "Window, tabs, zoom and motion", Icons.Rounded.Palette, Ink.coral),
    LINKS("Links & Peek", "Links from other apps and Peek", Icons.Rounded.Link, Ink.sage),
    SPACES("Spaces", "Profiles and appearance", Icons.Rounded.Layers, Ink.blue),
    SYNC("Sync", "Zen Browser and Firefox Sync", Icons.Rounded.Sync, Ink.sky),
    PRIVACY("Privacy & Permissions", "Site access and data", Icons.Rounded.Lock, Ink.coral),
    BLOCKING("Ad Blocking", "Filter lists, your rules and sites", Icons.Rounded.Shield, Ink.sage),
    ADVANCED("Advanced", "Pages, developer tools, import and export", Icons.Rounded.Tune, Ink.coral),
    ABOUT("About", "Version and engine", Icons.Rounded.Info, Ink.sky),
}

class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as StrataApp
        val start = intent.getStringExtra(EXTRA_PAGE)?.let { runCatching { Page.valueOf(it) }.getOrNull() }
        setContent {
            val settings by app.settings.state.collectAsState()
            StrataTheme(settings) {
                SettingsRoot(app, start) { finish() }
            }
        }
    }

    companion object {
        const val EXTRA_PAGE = "page"
    }
}

@Composable
internal fun SettingsRoot(app: StrataApp, start: Page?, onClose: () -> Unit) {
    // Kept when the system recreates the window: Advanced must also be back for a file picker's answer to reach it.
    var page by rememberSaveable { mutableStateOf(start) }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        // Edge to edge, nothing resizes the window for the keyboard: the page ends above it, so a field stays in view.
        BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
            val wide = maxWidth >= 720.dp
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.width(300.dp).fillMaxHeight()) {
                        TopBar("Settings", onBack = onClose)
                        Destinations(page ?: Page.GENERAL) { page = it }
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().padding(end = 12.dp, bottom = 12.dp).clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surface)) {
                        val shown = page ?: Page.GENERAL
                        // Each page starts at its top, not where the one before it was scrolled to.
                        key(shown) { PageContent(app, shown) }
                    }
                }
            } else {
                val current = page
                BackHandler(current != null) { page = null }
                if (current == null) {
                    Column {
                        TopBar("Settings", onBack = onClose)
                        Destinations(null) { page = it }
                    }
                } else {
                    Column {
                        TopBar(current.title, onBack = { page = null })
                        PageContent(app, current)
                    }
                }
            }
        }
    }
}

@Composable
private fun TopBar(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).browserClickable(onBack, label = "Back", keyboard = true), contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, null)
        }
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun Destinations(selected: Page?, onSelect: (Page) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
        items(Page.entries) { p ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(14.dp))
                    .background(if (p == selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
                    .browserClickable({ onSelect(p) }, keyboard = true, selected = p == selected).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(p.tint), contentAlignment = Alignment.Center) {
                    Icon(p.icon, null, Modifier.size(19.dp), tint = Color.White)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(p.title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(p.subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

// ---- Building blocks ------------------------------------------------------------------------

@Composable
private fun Section(title: String?, content: @Composable () -> Unit) {
    if (title != null) {
        Text(title.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 6.dp, top = 18.dp, bottom = 6.dp))
    } else {
        // Untitled sections (the first on Spaces, Ad Blocking and About) keep the same gap above.
        Spacer(Modifier.height(18.dp))
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) { content() }
}

@Composable
private fun Note(text: String) {
    Text(text, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 6.dp, top = 6.dp, end = 6.dp))
}

@Composable
private fun Toggle(title: String, checked: Boolean, subtitle: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    // The whole row is the switch, so accessibility services read its title with the state.
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .pointerHoverIcon(PointerIcon.Hand).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp)
            subtitle?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Switch(checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.minimumInteractiveComponentSize())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choice(title: String, options: List<Pair<T, String>>, selected: T, subtitle: String? = null, swatch: ((T) -> Color)? = null, onSelect: (T) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(title, fontSize = 15.sp)
        subtitle?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            for ((value, label) in options) CheckChip(selected == value, { onSelect(value) }, label = { Text(label) }, swatch = swatch?.invoke(value))
        }
    }
}

@Composable
private fun SliderSetting(title: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int, label: String, onChange: (Float) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row {
            Text(title, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Read as "Sidebar width, 260 dp" rather than an unnamed "44 percent".
        Slider(value, onChange, Modifier.semantics { contentDescription = title; stateDescription = label }, valueRange = range, steps = steps)
    }
}

@Composable
private fun ActionItem(title: String, subtitle: String? = null, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = 50.dp).then(if (enabled) Modifier.browserClickable(onClick, keyboard = true) else Modifier.alpha(0.5f)).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, fontSize = 15.sp, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        subtitle?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun Divider() = HorizontalDivider(Modifier.padding(start = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)

// ---- Pages ------------------------------------------------------------------------------------

@Composable
private fun PageContent(app: StrataApp, page: Page) {
    val s by app.settings.state.collectAsState()
    val session by app.store.state.collectAsState()
    fun set(t: (AppSettings) -> AppSettings) = app.settings.update(t)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 32.dp).widthIn(max = 760.dp)) {
        when (page) {
            Page.GENERAL -> General(app, s, session, ::set)
            Page.TABS -> Tabs(s, ::set)
            Page.SEARCH -> Search(s, ::set)
            Page.APPEARANCE -> Appearance(s, ::set)
            Page.LINKS -> Links(app, s, session, ::set)
            Page.SPACES -> Spaces(app, session)
            Page.SYNC -> SyncSettings(app)
            Page.PRIVACY -> Privacy(app, s, session, ::set)
            Page.BLOCKING -> Blocking(app, s, session, ::set)
            Page.ADVANCED -> Advanced(app, s, session, ::set)
            Page.ABOUT -> About(app)
        }
    }
}

@Composable
private fun General(app: StrataApp, s: AppSettings, session: SessionState, set: ((AppSettings) -> AppSettings) -> Unit) {
    val context = LocalContext.current
    Section("Default browser") {
        ActionItem("Set Strata as default browser", "Open links from other apps in Strata") {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = context.getSystemService(RoleManager::class.java)
                if (rm.isRoleAvailable(RoleManager.ROLE_BROWSER) && !rm.isRoleHeld(RoleManager.ROLE_BROWSER)) {
                    (context as? ComponentActivity)?.startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_BROWSER), 1)
                    return@ActionItem
                }
            }
            context.startActivity(Intent(AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
    }
    Section("Passwords and passkeys") {
        // Read again when the user comes back from Android's settings with a service picked.
        var service by remember { mutableStateOf(autofillServiceLabel(context)) }
        androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
            service = autofillServiceLabel(context)
            onPauseOrDispose {}
        }
        ActionItem(
            "Choose password manager",
            // Passkeys come from Android's credential providers, set up separately (Passwords, passkeys & accounts).
            if (service != null) "Sign-in forms are filled by $service" else "No autofill service is on. Pick Bitwarden or another password manager in Android's settings",
        ) { openAutofillSettings(context) }
    }
    Note("Password managers fill sign-in forms through Android: tap a username or password field and pick a login. For passkeys, Bitwarden may ask you to trust Strata as a browser the first time.")
    Section("Startup") {
        // Tabs always stay in the sidebar; this only decides what a window shows when the app starts.
        Toggle("Start on new tab", !s.restoreSession, "When the app starts, windows open on the Start Page instead of the last tab") { v -> set { it.copy(restoreSession = !v) } }
    }
    Section("Theme") {
        Choice("Appearance", listOf(ThemeMode.SYSTEM to "System", ThemeMode.LIGHT to "Light", ThemeMode.DARK to "Dark"), s.themeMode) { v -> set { it.copy(themeMode = v) }; app.applyThemeMode() }
        Divider()
        val icons = AppIcons
        if (icons.available.size > 1) {
            var icon by remember { mutableStateOf(icons.current(context)) }
            var confirm by remember { mutableStateOf<AppIcons.Choice?>(null) }
            Choice("App icon", icons.available.map { it to it.label }, icon, "Material You takes your wallpaper colors") { v -> if (v != icon) confirm = v }
            confirm?.let { choice ->
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { confirm = null },
                    title = { Text("Use the ${choice.label} icon?") },
                    text = { Text("Strata's main window closes: open it again from the new icon, your tabs are kept. Your launcher swaps the icon in a few seconds. Some launchers move it to the end of your home screen, so you may need to put it back where it was.") },
                    confirmButton = {
                        androidx.compose.material3.TextButton(onClick = {
                            app.store.flush()
                            icons.set(context, choice)
                            icon = icons.current(context)
                            confirm = null
                        }) { Text("Change icon") }
                    },
                    dismissButton = { androidx.compose.material3.TextButton(onClick = { confirm = null }) { Text("Cancel") } },
                )
            }
            Divider()
        }
        Toggle("Always use the compact layout", s.compactLayout, "Use the phone layout even on wide windows") { v -> set { it.copy(compactLayout = v) } }
    }
    @Suppress("UNUSED_EXPRESSION") session
    @Suppress("UNUSED_EXPRESSION") app
}

@Composable
private fun Tabs(s: AppSettings, set: ((AppSettings) -> AppSettings) -> Unit) {
    Section("New tabs") {
        Toggle("Switch to tabs opened from links", s.switchToNewLinkTabs) { v -> set { it.copy(switchToNewLinkTabs = v) } }
        Divider()
        Choice("Open new tabs at", listOf(true to "Top", false to "Bottom"), s.newTabsAtTop) { v -> set { it.copy(newTabsAtTop = v) } }
    }
    Section("Memory") {
        Choice(
            "Keep tabs loaded",
            listOf(0 to "Automatic", 3 to "3", 5 to "5", 8 to "8", 12 to "12", 20 to "20"),
            s.maxLiveTabs,
            "How many pages stay in memory. Pages that play media, are visible or are set to Keep Loaded never unload.",
        ) { v -> set { it.copy(maxLiveTabs = v) } }
    }
    var shorterArchive by remember { mutableStateOf<Int?>(null) }
    Section("Archive") {
        Choice("Keep archived tabs", RETENTION_CHOICES, s.archiveRetentionDays) { v ->
            if (shortensRetention(v, s.archiveRetentionDays)) shorterArchive = v else set { it.copy(archiveRetentionDays = v) }
        }
    }
    shorterArchive?.let { v ->
        ShorterRetentionDialog("archived tabs", v, onConfirm = { set { it.copy(archiveRetentionDays = v) } }, onDismiss = { shorterArchive = null })
    }
    Note("Each Space chooses when its open tabs are archived in Spaces → Browsing.")
    Section("Tidy") {
        Toggle(
            "Tidy", s.tidy,
            "With six or more loose open tabs, a Tidy button over them files them into folders by topic. Worked out on this device; nothing leaves it.",
        ) { v -> set { it.copy(tidy = v) } }
    }
    Section("Sidebar widgets") {
        Toggle("Now Playing", s.showNowPlaying) { v -> set { it.copy(showNowPlaying = v) } }
    }
}

@Composable
private fun Search(s: AppSettings, set: ((AppSettings) -> AppSettings) -> Unit) {
    Section("Search") {
        Choice("Default search", SearchEngines.builtIn.map { it.id to it.name }, s.searchEngine) { v -> set { it.copy(searchEngine = v) } }
        Divider()
        Choice("Private browsing", SearchEngines.builtIn.map { it.id to it.name }, s.privateSearchEngine) { v -> set { it.copy(privateSearchEngine = v) } }
        Divider()
        Toggle("Search suggestions", s.searchSuggestions, "Suggestions send what you type to the search engine.") { v -> set { it.copy(searchSuggestions = v) } }
    }
    Note("Private browsing never fetches suggestions. Type a calculation like 24 * 7 in the command palette to see the answer.")
}

@Composable
private fun Appearance(s: AppSettings, set: ((AppSettings) -> AppSettings) -> Unit) {
    Section("Window") {
        Choice("Sidebar", listOf(SidebarEdge.LEFT to "Left", SidebarEdge.RIGHT to "Right"), s.sidebarEdge) { v -> set { it.copy(sidebarEdge = v) } }
        Divider()
        SliderSetting("Sidebar width", s.sidebarWidthDp.toFloat(), 164f..380f, 0, "${s.sidebarWidthDp} dp") { v -> set { it.copy(sidebarWidthDp = v.toInt()) } }
        Divider()
        SliderSetting("Window border", s.borderDp.toFloat(), 0f..10f, 9, if (s.borderDp == 0) "Borderless" else "${s.borderDp} dp") { v -> set { it.copy(borderDp = v.toInt()) } }
        Divider()
        Toggle("Follow Space accent", s.followSpaceAccent, "Off uses one accent color for tabs, pins and the address field in every Space") { v -> set { it.copy(followSpaceAccent = v) } }
        if (!s.followSpaceAccent) {
            // Each chip shows its color and name (they were twelve identical black squares).
            Choice("Accent", Palettes.tinctures.map { it to Palettes.tinctureName(it) }, s.customAccent ?: 0L, swatch = { Color(it) }) { v -> set { it.copy(customAccent = v) } }
        }
        Divider()
        Toggle("Animate pages when switching Spaces", s.animateSpacePages) { v -> set { it.copy(animateSpacePages = v) } }
        Divider()
        Choice("Space icons", listOf(SpaceIconStyle.ICONS to "Icons", SpaceIconStyle.DOTS to "Dots"), s.spaceIconStyle) { v -> set { it.copy(spaceIconStyle = v) } }
    }
    Section("Page") {
        Choice("Default page zoom", WindowController.ZOOM_STEPS.map { it to "$it%" }, s.defaultZoom) { v -> set { it.copy(defaultZoom = v) } }
    }
    Section("Tabs and pins") {
        Choice("Corner radius", listOf(0 to "Square", 6 to "Soft", 10 to "Round", 40 to "Capsule"), s.cornerRadius) { v -> set { it.copy(cornerRadius = v) } }
        Divider()
        SliderSetting("Tab size", s.tabScale, 0.6f..1.4f, 7, when { s.tabScale < 0.7f -> "Thin"; s.tabScale < 0.9f -> "Compact"; s.tabScale < 1.1f -> "Default"; s.tabScale < 1.3f -> "Comfortable"; else -> "Large" }) { v ->
            set { it.copy(tabScale = (Math.round(v * 10) / 10f)) }
        }
        Divider()
        Choice("Spacing", listOf(0f to "None", 0.5f to "Tight", 1f to "Default", 1.5f to "Relaxed"), s.spacing) { v -> set { it.copy(spacing = v) } }
        Divider()
        Choice("Pin layout", listOf(PinLayout.GRID to "Balanced rows", PinLayout.LIST to "One per row"), s.pinLayout) { v -> set { it.copy(pinLayout = v) } }
        Divider()
        Toggle("Stretch pins to fill the row", s.stretchPins) { v -> set { it.copy(stretchPins = v) } }
        Divider()
        Choice("Selected tab", listOf(SelectedTabStyle.WHITE to "White", SelectedTabStyle.MATERIAL to "Material"), s.selectedTabStyle) { v -> set { it.copy(selectedTabStyle = v) } }
        Divider()
        SliderSetting("Selected tab opacity", s.selectedTabOpacity, 0.5f..1f, 4, if (s.selectedTabOpacity >= 0.99f) "Opaque" else "${(s.selectedTabOpacity * 100).toInt()}%") { v ->
            set { it.copy(selectedTabOpacity = v) }
        }
        Divider()
        Toggle("Accent outline on selected tabs", s.accentOutlineSelected) { v -> set { it.copy(accentOutlineSelected = v) } }
        Divider()
        Toggle("Website colors for pins", s.websiteColorsForPins) { v -> set { it.copy(websiteColorsForPins = v) } }
        Divider()
        Toggle("Dim unloaded tabs", s.dimUnloadedTabs) { v -> set { it.copy(dimUnloadedTabs = v) } }
    }
    Section("Address field") {
        Choice("Address", listOf(AddressStyle.TWO_LINES to "Two lines", AddressStyle.ONE_LINE to "One line", AddressStyle.SITE_ONLY to "Site only"), s.addressStyle) { v ->
            set { it.copy(addressStyle = v) }
        }
        Divider()
        SliderSetting("Color fill", s.addressFill, 0f..1f, 0, "${(s.addressFill * 100).toInt()}%") { v -> set { it.copy(addressFill = v) } }
        Divider()
        Toggle("Copy URL button", s.copyUrlButton, subtitle = "Copy the page's address from the sidebar in one tap") { v -> set { it.copy(copyUrlButton = v) } }
    }
    Section("Folders") {
        Toggle("Show folder tab counts", s.showFolderCounts) { v -> set { it.copy(showFolderCounts = v) } }
    }
    var confirmReset by remember { mutableStateOf(false) }
    TextButton(onClick = { confirmReset = true }) {
        Text("Reset All Appearance Settings", color = MaterialTheme.colorScheme.error)
    }
    if (confirmReset) {
        ConfirmDialog(
            "Reset appearance?", "Every setting on this page goes back to its default. Other settings stay as they are.",
            confirm = "Reset", danger = true,
            onConfirm = { set { it.withDefaultAppearance() } },
            onDismiss = { confirmReset = false },
        )
    }
}

@Composable
private fun Links(app: StrataApp, s: AppSettings, session: SessionState, set: ((AppSettings) -> AppSettings) -> Unit) {
    Section("Links from other apps") {
        Choice(
            "Open in",
            listOf<Pair<String?, String>>(null to "Current Space") + session.orderedSpaces().filter { !it.isPrivate }.map { it.id to it.name },
            s.openExternalInSpace,
        ) { v -> set { it.copy(openExternalInSpace = v) } }
    }
    Section("Routing") {
        for (space in session.orderedSpaces().filter { !it.isPrivate }) {
            var text by remember(space.id) { mutableStateOf(space.settings.routedHosts.joinToString(", ")) }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("${space.icon} ${space.name}".trim(), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    text, { v ->
                        text = v
                        app.store.updateSpaceSettings(space.id) { it.copy(routedHosts = v.split(',', ' ', '\n').map { h -> h.trim().removePrefix("www.").lowercase() }.filter { h -> h.contains('.') }) }
                    },
                    placeholder = { Text("e.g. github.com, docs.google.com") }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
            }
        }
    }
    Note("Links to these sites from other apps open in that Space. The first matching Space wins.")
    Section("Peek") {
        Toggle("Hold a link to Peek", s.peekOnLongPress, "Off shows the link menu instead") { v -> set { it.copy(peekOnLongPress = v) } }
        Divider()
        Toggle("Open cross-site links from pinned and saved tabs in Peek", s.peekCrossSiteFromPinned) { v -> set { it.copy(peekCrossSiteFromPinned = v) } }
    }
}

@Composable
private fun Spaces(app: StrataApp, session: SessionState) {
    val spaces = session.orderedSpaces().filter { !it.isPrivate }
    var deleting by remember { mutableStateOf<Space?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    deleting?.let { sp -> DeleteSpaceDialog(app, sp, onDismiss = { deleting = null }) }
    editing?.let { id -> session.space(id) }?.let { sp ->
        // The same editor as Edit Space in the sidebar.
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { editing = null },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            androidx.compose.material3.Surface(
                Modifier.padding(24.dp).widthIn(max = 720.dp).fillMaxWidth().heightIn(max = 860.dp),
                shape = RoundedCornerShape(24.dp),
                shadowElevation = 18.dp,
            ) {
                StudioContent(
                    app, sp,
                    onDone = { editing = null },
                    notify = { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show() },
                )
            }
        }
    }
    Section(null) {
        spaces.forEachIndexed { i, sp ->
            val parent = spaces.firstOrNull { it.id != sp.id && it.storageId == sp.storageId && it.storageId == it.id }
            // Settings can't ask for the device lock: a locked Space is edited or deleted once unlocked.
            val locked = app.isLocked(sp, session)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 60.dp).browserClickable({ if (!locked) editing = sp.id }, label = "Edit ${sp.name}", keyboard = true)
                    .padding(start = if (parent != null) 44.dp else 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(sp.icon.ifBlank { "•" }, fontSize = 20.sp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(sp.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        listOfNotNull(
                            parent?.let { "Sub-Space of ${it.name}" },
                            if (locked) "Locked" else "${session.tabsIn(sp.id).size} tabs",
                            sp.settings.blocking?.let { "Blocking ${it.name.lowercase()}" },
                        ).joinToString(" · "),
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val muted = MaterialTheme.colorScheme.onSurfaceVariant
                androidx.compose.material3.IconButton(onClick = { app.store.moveSpace(sp.id, i - 1) }, enabled = i > 0) {
                    Icon(Icons.Rounded.ArrowUpward, "Move ${sp.name} up", tint = if (i > 0) muted else muted.copy(alpha = 0.3f))
                }
                androidx.compose.material3.IconButton(onClick = { app.store.moveSpace(sp.id, i + 1) }, enabled = i < spaces.lastIndex) {
                    Icon(Icons.Rounded.ArrowDownward, "Move ${sp.name} down", tint = if (i < spaces.lastIndex) muted else muted.copy(alpha = 0.3f))
                }
                androidx.compose.material3.IconButton(onClick = { editing = sp.id }, enabled = !locked) {
                    Icon(Icons.Rounded.Edit, "Edit ${sp.name}", tint = if (!locked) MaterialTheme.colorScheme.primary else muted.copy(alpha = 0.3f))
                }
                // Asks first (DeleteSpaceDialog); the last Space can't go.
                val deletable = app.canDeleteSpace(sp.id) && !locked
                androidx.compose.material3.IconButton(onClick = { deleting = sp }, enabled = deletable) {
                    Icon(Icons.Rounded.Delete, "Delete ${sp.name}", tint = if (deletable) MaterialTheme.colorScheme.error else muted.copy(alpha = 0.3f))
                }
            }
            if (i < spaces.lastIndex) Divider()
        }
    }
    Note("Tap a Space, or its pencil, to edit its look, search engine, blocking level, cleanup schedule, Sub-Space sharing and lock. The bin deletes it (after asking). A locked Space can be edited or deleted after you unlock it in a browser window.")
    if (!Profiles.supported) {
        Note("⚠️ This Android System WebView can't isolate Spaces yet, so they share website data. Update Android System WebView to enable isolation.")
    }
}

@Composable
private fun Privacy(app: StrataApp, s: AppSettings, session: SessionState, set: ((AppSettings) -> AppSettings) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val spaces = session.orderedSpaces().filter { !it.isPrivate }
    var spaceId by remember { mutableStateOf(spaces.firstOrNull()?.id) }
    val space = session.space(spaceId) ?: return
    // Settings can't ask for the device lock. Re-resolve at action time too, so a re-lock while a
    // confirmation is open can't clear its data.
    fun unlockedSpace() = app.store.current.space(space.id)?.takeIf { !app.isLocked(it) }
    val locked = app.isLocked(space, session)
    // A re-lock or Space change dismisses the confirmation instead of retargeting or resurrecting it.
    var confirm by remember(space.id, locked) { mutableStateOf<String?>(null) }
    var version by remember { mutableIntStateOf(0) }
    Section("Space") {
        Choice("Settings for", spaces.map { it.id to it.name }, space.id) { spaceId = it }
    }
    // Spaces that share sign-ins and history are cleared together: named here and in the dialog.
    val shared = sharedClearNote(session, space)
    if (locked) {
        Note("Unlock ${space.name} in a browser window to see or clear its data.")
    } else {
        var shorterHistory by remember { mutableStateOf<Int?>(null) }
        Section("Keep") {
            // A Sub-Space group shares its history, so it shares this too.
            val kept = app.store.groupPrimary(space, session).settings.retentionDays
            Choice("History", RETENTION_CHOICES, kept) { v ->
                if (unlockedSpace() != null) {
                    if (shortensRetention(v, kept)) shorterHistory = v
                    else app.store.updateGroupSettings(space.id) { it.copy(retentionDays = v) }
                }
            }
        }
        shorterHistory?.let { v ->
            ShorterRetentionDialog("history", v, onConfirm = {
                if (unlockedSpace() != null) app.store.updateGroupSettings(space.id) { it.copy(retentionDays = v) }
            }, onDismiss = { shorterHistory = null })
        }
        val perms = remember(space.storageId, version) { app.history.allSiteSettings(space.storageId) }
        Section("Site permissions") {
            if (perms.isEmpty()) Text("No saved permissions", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            for ((host, list) in perms.groupBy { it.host }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(host, fontSize = 15.sp)
                        Text(list.joinToString(" · ") { "${it.key}: ${it.value}" }, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = {
                        unlockedSpace()?.let { target ->
                            app.history.clearSiteSettings(target.storageId, host)
                            version++
                        }
                    }) { Text("Remove") }
                }
            }
        }
        Section("Clear browsing data") {
            ActionItem("Clear History…", shared.trim().ifEmpty { "Other Spaces aren't affected." }, danger = true) {
                if (unlockedSpace() != null) confirm = "history"
            }
            Divider()
            ActionItem("Clear Cookies and Site Data…", "You'll be signed out of every site in this Space.$shared", danger = true) {
                if (unlockedSpace() != null) confirm = "cookies"
            }
            Divider()
            ActionItem("Clear Cached Images and Files", null) {
                if (unlockedSpace() != null) {
                    scope.launch {
                        withContext(Dispatchers.Main) {
                            unlockedSpace()?.let { target ->
                                runCatching {
                                    WebView(context).apply { Profiles.apply(this, target) }.also { it.clearCache(true); it.destroy() }
                                }
                                app.favicons.clear()
                            }
                        }
                    }
                }
            }
        }
    }
    Section("Private browsing") {
        val secure = remember { context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure == true }
        // Switching the lock off would show the tabs it hides now; Settings can't ask for the device lock.
        val hiding = s.lockPrivate && session.spaces.any { it.isPrivate && app.isLocked(it, session) && session.tabsIn(it.id).isNotEmpty() }
        Toggle(
            "Lock private browsing", s.lockPrivate,
            if (hiding) "Your private tabs are locked. Unlock private browsing in a browser window first"
            else if (secure) "Your fingerprint, face or screen lock is needed to see private tabs again after leaving Strata"
            else "Set up a screen lock in Android's settings first: without one there is nothing to unlock with",
            enabled = !hiding,
        ) { v -> set { it.copy(lockPrivate = v) } }
    }
    Section("Protection") {
        Toggle("Strip tracking parameters from links", s.stripTrackingParams) { v -> set { it.copy(stripTrackingParams = v) } }
        Divider()
        Toggle("HTTPS-First", s.httpsUpgrade, "Open sites over HTTPS, and ask before opening one that only works over HTTP") { v -> set { it.copy(httpsUpgrade = v) } }
        Divider()
        Toggle("Send Do Not Track and Global Privacy Control", s.doNotTrack) { v -> set { it.copy(doNotTrack = v) } }
        Divider()
        Toggle("Safe Browsing", s.safeBrowsing, "Warn about dangerous sites (Google Safe Browsing)") { v -> set { it.copy(safeBrowsing = v) } }
        Divider()
        Toggle("Allow third-party cookies", s.thirdPartyCookies, "Some sign-ins and embeds need them") { v -> set { it.copy(thirdPartyCookies = v) } }
    }
    confirm?.let { what ->
        if (!locked) {
            ConfirmDialog(
                if (what == "history") "Clear history in ${space.name}?" else "Clear cookies and site data in ${space.name}?",
                (if (what == "history") "Completed visits in this Space are deleted." else "You'll be signed out of every site in this Space.") + shared,
                confirm = "Clear", danger = true,
                onConfirm = {
                    unlockedSpace()?.let { target ->
                        if (what == "history") app.history.clearHistory(target.storageId) else Profiles.clearData(target)
                    }
                },
                onDismiss = { confirm = null },
            )
        }
    }
}

@Composable
private fun Blocking(app: StrataApp, s: AppSettings, session: SessionState, set: ((AppSettings) -> AppSettings) -> Unit) {
    val blocked by app.blocker.blockedFlow.collectAsState()
    // Rules typed but not saved yet (null: none), kept when the system recreates the window. Not a very long
    // list: the saved state goes through Binder, which fails past about a megabyte for everything in it.
    val draftSaver = Saver<String?, String>(save = { draft -> draft?.takeIf { it.length <= 50_000 } }, restore = { it })
    var draft by rememberSaveable(stateSaver = draftSaver) { mutableStateOf<String?>(null) }
    val prefs = app.getSharedPreferences("strata_blocker", 0)
    val updated = prefs.getLong("lists_updated_at", 0)
    Section(null) {
        Choice(
            "Blocking", listOf(BlockingLevel.OFF to "Off", BlockingLevel.BALANCED to "Balanced", BlockingLevel.STRICT to "Strict"), s.blocking,
            when (s.blocking) {
                BlockingLevel.OFF -> "Strata doesn't block ads or trackers."
                BlockingLevel.BALANCED -> "Blocks ads and trackers while keeping sites working."
                BlockingLevel.STRICT -> "Also hides cookie notices and other annoyances. A few sites may not work."
            },
        ) { v -> set { it.copy(blocking = v) }; app.blocker.prepare(v); app.engine.refreshBlockingLevels() }
        Divider()
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Shield, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Text("$blocked ads and trackers blocked so far", fontSize = 14.sp)
        }
    }
    Section("Filter lists") {
        for ((category, lists) in FilterLists.all.groupBy { it.category }) {
            Text(category, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 16.dp, top = 10.dp))
            for (list in lists) {
                val inLevel = s.blocking in list.levels
                Toggle(
                    list.name, inLevel || list.id in s.extraLists,
                    if (inLevel) "${list.description} · included in ${s.blocking.name.lowercase()}" else list.description,
                    enabled = !inLevel,
                ) { on ->
                    if (inLevel) return@Toggle
                    set { it.copy(extraLists = if (on) it.extraLists + list.id else it.extraLists - list.id) }
                    if (on) FilterUpdateWorker.runNow(app)
                    app.blocker.rebuild()
                }
            }
        }
        Divider()
        ActionItem("Update Now", if (updated > 0) "Updated ${DateUtils.getRelativeTimeSpanString(updated)}" else "Using the lists bundled with this version") {
            FilterUpdateWorker.runNow(app)
        }
    }
    Section("My filters") {
        Column(Modifier.padding(12.dp)) {
            OutlinedTextField(
                draft ?: s.customFilters, { draft = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                placeholder = { Text("example.com##.annoying-banner\n||tracker.example^") },
            )
            Row {
                TextButton(onClick = {
                    draft?.let { text -> set { it.copy(customFilters = text) } }
                    draft = null
                    app.blocker.rebuild()
                }) { Text("Save") }
                TextButton(onClick = { draft = null }) { Text("Revert") }
            }
        }
    }
    Note("One rule per line, as filter lists write them. Block Element adds its rules here.")
    // One list per Sub-Space group (they share site settings), read off the main thread; Turn On refreshes it.
    var version by remember { mutableIntStateOf(0) }
    val off by androidx.compose.runtime.produceState(emptyList<Pair<app.strata.browser.model.Space, String>>(), session, version) {
        value = withContext(Dispatchers.IO) {
            session.spaces.filter { !it.isPrivate }.distinctBy { it.storageId }.flatMap { sp ->
                app.history.allSiteSettings(sp.storageId).filter { it.key == "blocking" && it.value == "off" }
                    // The cache has a Turn On whose database write hasn't landed yet.
                    .filter { app.history.siteSettings(sp.storageId, it.host)["blocking"] == "off" }.map { sp to it.host }
            }
        }
    }
    Section("Sites with blocking off") {
        // Not the sites of a locked Space.
        val shown = off.filter { (sp, _) -> !app.isLocked(sp, session) }
        if (shown.isEmpty()) Text("None", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((sp, host) in shown) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(host)
                    Text(
                        session.orderedSpaces().filter { !it.isPrivate && it.storageId == sp.storageId }.joinToString(", ") { it.name },
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { app.history.setSiteSetting(sp.storageId, host, "blocking", null); version++ }) { Text("Turn On") }
            }
        }
    }
}

@Composable
private fun Advanced(app: StrataApp, s: AppSettings, session: SessionState, set: ((AppSettings) -> AppSettings) -> Unit) {
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let { SessionFile.export(app, it) }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { SessionFile.import(app, it) }
    }
    Section("Pages") {
        Choice("Desktop site", listOf(DesktopMode.AUTO to "Automatic", DesktopMode.ALWAYS to "Always", DesktopMode.NEVER to "Never"), s.desktopMode,
            "Automatic requests desktop sites in wide windows and mobile sites in phone-sized windows, and switches when a window is resized.") { v -> set { it.copy(desktopMode = v) } }
        Divider()
        Toggle("Dark pages", s.forceDarkPages, "Darken pages that have no dark theme (when Strata is dark)") { v -> set { it.copy(forceDarkPages = v) } }
        Divider()
        Toggle("Autoplay media", s.autoplay) { v -> set { it.copy(autoplay = v) } }
        Divider()
        Toggle(
            "Play media in the background", s.backgroundPlayback,
            "Video and audio keep playing when you switch tabs or Spaces or leave the app (applies to pages loaded afterwards)",
        ) { v -> set { it.copy(backgroundPlayback = v) } }
        Divider()
        Toggle("Show link addresses on hover", s.linkStatus) { v -> set { it.copy(linkStatus = v) } }
        Divider()
        Toggle("Pull to refresh", s.pullToRefresh, "Pull down at the top of a page to reload it") { v -> set { it.copy(pullToRefresh = v) } }
        Divider()
        Toggle("JavaScript", s.javascript) { v -> set { it.copy(javascript = v) } }
        Divider()
        Toggle(
            "Report the current Chrome version", s.followChromeStable,
            "Sites see the latest Chrome stable release (${UserAgents.fullVersion(false)}) even when Android System WebView (${UserAgents.webViewVersion}) hasn't updated yet",
        ) { v -> set { it.copy(followChromeStable = v) }; app.refreshIdentity(force = true) }
    }
    Section("Trackpad and mouse") {
        Toggle("Two-finger swipe to go back and forward", s.trackpadSwipeNavigation) { v -> set { it.copy(trackpadSwipeNavigation = v) } }
    }
    Section("Developer") {
        Toggle("Remote debugging", s.remoteDebugging, "Inspect pages from desktop Chrome at chrome://inspect. On this tablet: Page Actions > Developer Tools, right click > Inspect, or F12") { v ->
            set { it.copy(remoteDebugging = v) }
            WebView.setWebContentsDebuggingEnabled(v || BuildConfig.DEBUG)
        }
    }
    Section("Getting started") {
        ActionItem(
            "Show Getting Started Again",
            if (s.gettingStartedShown) "Brings the tips card back to the Start Page" else "The tips card is on the Start Page",
        ) { set { it.copy(gettingStartedShown = false) } }
    }
    Section("Import and export") {
        // The file would hold a locked Space's tabs. Decided here: picking the file's place locks the Spaces again.
        val locked = session.spaces.any { !it.isPrivate && app.isLocked(it, session) }
        ActionItem(
            "Export Spaces and Tabs…",
            if (locked) "Unlock your locked Spaces first, in a browser window: the file holds their tabs"
            else "Saves Spaces, pins, saved tabs, folders and open tabs as JSON",
            enabled = !locked,
        ) { exporter.launch("strata-spaces.json") }
        Divider()
        ActionItem("Import Spaces and Tabs…") { importer.launch(arrayOf("application/json")) }
    }
}

@Composable
private fun About(app: StrataApp) {
    val context = LocalContext.current
    val webview = remember { runCatching { WebViewCompat.getCurrentWebViewPackage(context) }.getOrNull() }
    Section(null) {
        Column(Modifier.padding(16.dp)) {
            Text("Strata", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            Text("Engine: ${webview?.packageName ?: "Android System WebView"} ${webview?.versionName ?: ""}", fontSize = 13.sp)
            Text("Space isolation: ${if (Profiles.supported) "available" else "needs a newer WebView"}", fontSize = 13.sp)
            Text("Ad blocking: adblock-rust ${if (app.blocker.available) "loaded" else "unavailable"} · ${app.blocker.ready.value.joinToString { it.name.lowercase() }.ifBlank { "warming up" }}", fontSize = 13.sp)
        }
        Divider()
        ActionItem("Source code and releases") { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/MarsInsanity/Browser"))) }
        Divider()
        ActionItem("Update Android System WebView") {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.webview"))) }
        }
    }
    CrashReportsSection(app)
    Note("Design and features follow Crest (MPL-2.0). Ad blocking uses Brave's adblock-rust (MPL-2.0) with EasyList, EasyPrivacy and uBlock Origin lists and resources (GPL-3.0). Reader uses Mozilla Readability (Apache-2.0). Developer tools use Eruda (MIT).")
}

/** Crash reports kept on the device (see CrashReports): copy one into a bug report. */
@Composable
private fun CrashReportsSection(app: StrataApp) {
    val context = LocalContext.current
    var version by remember { mutableStateOf(0) }
    var reports by remember { mutableStateOf<List<CrashReports.Report>?>(null) }
    LaunchedEffect(version) {
        reports = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { CrashReports.list(context) }
    }
    val list = reports ?: return
    var open by remember { mutableStateOf<CrashReports.Report?>(null) }
    val format = remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT) }
    Section("Crash reports") {
        if (list.isEmpty()) {
            Text("No crashes recorded.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            list.forEachIndexed { i, r ->
                if (i > 0) Divider()
                ActionItem("${r.kind} · ${format.format(java.util.Date(r.time))}", r.text.lineSequence().drop(1).firstOrNull { it.isNotBlank() }?.take(120)) { open = r }
            }
            Divider()
            ActionItem("Clear Crash Reports", danger = true) { CrashReports.clear(context); version++ }
        }
    }
    Note("Kept on this device only and never sent anywhere. Copy one into a bug report; it can include the address of a page.")
    open?.let { r ->
        AlertDialog(
            onDismissRequest = { open = null },
            title = { Text(r.kind) },
            text = {
                Text(
                    r.text, fontSize = 11.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton({
                    val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("Strata crash report", r.text))
                    open = null
                }) { Text("Copy") }
            },
            dismissButton = { TextButton({ open = null }) { Text("Close") } },
        )
    }
}

/** The autofill service the user picked (e.g. Bitwarden), or null when autofill is off. */
private fun autofillServiceLabel(context: android.content.Context): String? = runCatching {
    val am = context.getSystemService(android.view.autofill.AutofillManager::class.java) ?: return null
    if (!am.isEnabled) return null
    val component = if (Build.VERSION.SDK_INT >= 28) am.autofillServiceComponentName else null
    val pkg = component?.packageName ?: return "your autofill service"
    runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
}.getOrNull()

/** Android's password manager / autofill service settings. */
private fun openAutofillSettings(context: android.content.Context) {
    val intents = buildList {
        if (Build.VERSION.SDK_INT >= 34) add(Intent(AndroidSettings.ACTION_CREDENTIAL_PROVIDER))
        add(Intent("android.settings.AUTOFILL_SETTINGS"))
        add(Intent(AndroidSettings.ACTION_SETTINGS))
    }
    for (intent in intents) {
        if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
}
