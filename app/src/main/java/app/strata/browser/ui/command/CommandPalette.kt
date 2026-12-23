package app.strata.browser.ui.command

import app.strata.browser.ui.components.dismissBackdrop
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.gestures.draggable
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.data.HistoryItem
import app.strata.browser.model.Space
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.Notice
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.Utility
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.SpaceIcon
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.components.watchWheel
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.util.Urls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

sealed interface PaletteItem {
    val title: String
    val subtitle: String?
    data class Open(val url: String, override val title: String, override val subtitle: String?) : PaletteItem
    data class Search(val query: String, val engine: String) : PaletteItem {
        override val title get() = query
        override val subtitle get() = "Search $engine"
    }
    data class SwitchTab(val tab: Tab, val spaceName: String?) : PaletteItem {
        override val title get() = tab.displayTitle
        override val subtitle get() = (if (spaceName != null) "$spaceName · " else "") + Urls.displayUrl(tab.url)
    }
    data class FromHistory(val item: HistoryItem) : PaletteItem {
        override val title get() = item.title.ifBlank { item.url }
        override val subtitle get() = Urls.displayUrl(item.url)
    }
    data class Action(val name: String, val icon: ImageVector, val keys: String?, val run: () -> Unit) : PaletteItem {
        override val title get() = name
        override val subtitle: String? get() = null
    }
    data class SpaceItem(val space: Space) : PaletteItem {
        override val title get() = space.name
        override val subtitle get() = "Switch to Space"
    }
    data class Calc(val expression: String, val value: String) : PaletteItem {
        override val title get() = "= $value"
        override val subtitle get() = "Copy result"
    }
}

data class PaletteSection(val title: String?, val items: List<PaletteItem>)

private val suggestClient by lazy { OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build() }

fun paletteActions(c: WindowController): List<PaletteItem.Action> = buildList {
    val focused = c.focusedTabId()
    val tab = c.store.current.tab(focused)
    add(PaletteItem.Action("New Tab", Icons.Rounded.Add, "Ctrl T") { c.newTab() })
    add(PaletteItem.Action("New Window", Icons.Rounded.OpenInNew, "Ctrl N") { c.newWindow() })
    add(PaletteItem.Action("All Windows", Icons.Rounded.FilterNone, null) { c.windowsDialog = true })
    add(PaletteItem.Action(if (c.isPrivate()) "Leave Private Browsing" else "Private Browsing", Icons.Rounded.VisibilityOff, "Ctrl Shift N") { c.togglePrivate() })
    add(PaletteItem.Action("Reopen Closed Tab", Icons.Rounded.Restore, "Ctrl Shift T") { c.reopenClosed() })
    add(PaletteItem.Action("Show History", Icons.Rounded.History, "Ctrl Y") { c.showUtility(Utility.HISTORY) })
    add(PaletteItem.Action("Show Archive", Icons.Rounded.Inventory2, null) { c.showUtility(Utility.ARCHIVE) })
    add(PaletteItem.Action("Show Downloads", Icons.Rounded.Download, "Ctrl Shift J") { c.showUtility(Utility.DOWNLOADS) })
    add(PaletteItem.Action("Show or Hide Sidebar", Icons.AutoMirrored.Rounded.ViewSidebar, "Ctrl S") { c.toggleSidebar() })
    add(PaletteItem.Action("New Space", Icons.Rounded.AddCircle, null) { c.newSpaceDialog = true })
    add(PaletteItem.Action("Developer Tools", Icons.Rounded.DeveloperMode, "F12") { c.toggleDevTools() })
    add(PaletteItem.Action("Edit Space", Icons.Rounded.Palette, null) { c.studioSpaceId = c.currentSpace().id })
    add(PaletteItem.Action("Settings", Icons.Rounded.Settings, "Ctrl ,") { c.activity?.openSettings() })
    if (c.canTidy(c.currentSpace().id)) add(PaletteItem.Action("Tidy Tabs", Icons.Rounded.AutoAwesomeMosaic, null) { c.tidy() })
    add(PaletteItem.Action("Clear Other Tabs", Icons.Rounded.ClearAll, "Ctrl Shift K") { c.clearOtherTabs() })
    add(PaletteItem.Action("Clear All Tabs", Icons.Rounded.DeleteSweep, "Ctrl Alt Shift K") { c.clearOtherTabs(all = true) })
    add(PaletteItem.Action("Collapse All Folders", Icons.Rounded.UnfoldLess, null) { c.collapseAllFolders() })
    if (c.app.sync.signedIn) {
        add(PaletteItem.Action("Sync Now", Icons.Rounded.Sync, null) { c.app.sync.syncNow(manual = true) })
        add(PaletteItem.Action("Show Tabs from Other Devices", Icons.Rounded.Devices, null) { c.showUtility(Utility.DEVICES) })
    } else {
        add(PaletteItem.Action("Sync with Zen Browser", Icons.Rounded.Sync, null) { c.syncDialog = true })
    }
    if (tab != null) {
        add(PaletteItem.Action(if (tab.kind == TabKind.PIN) "Unpin Tab" else "Pin Tab", Icons.Rounded.PushPin, "Ctrl D") { c.togglePin(tab.id) })
        add(PaletteItem.Action(if (tab.kind == TabKind.SAVED) "Unsave Tab" else "Save Tab", Icons.Rounded.BookmarkAdd, null) { if (tab.kind == TabKind.SAVED) c.unsave(tab.id) else c.save(tab.id) })
        add(PaletteItem.Action("Archive Tab", Icons.Rounded.Archive, "Ctrl E") { c.close(tab.id) })
        add(PaletteItem.Action("Duplicate Tab", Icons.Rounded.ContentCopy, null) { c.store.duplicateTab(tab.id)?.let { c.select(it.id) } })
        add(PaletteItem.Action(if (tab.keepLoaded) "Stop Keeping Loaded" else "Keep Loaded", Icons.Rounded.Memory, null) { c.store.setKeepLoaded(tab.id, !tab.keepLoaded) })
        add(PaletteItem.Action("Split With Next Tab", Icons.Rounded.VerticalSplit, null) { c.splitWithNext(tab.id) })
        if (tab.splitGroupId != null) add(PaletteItem.Action("Separate All Tabs", Icons.Rounded.ViewAgenda, "Ctrl Alt U") { c.separateSplit() })
        c.store.current.split(tab.splitGroupId)?.let { g ->
            // The arrangement presets (any other arrangement: drag a pane's grip onto another's edge).
            add(PaletteItem.Action("Split Side by Side", app.strata.browser.ui.page.splitLayoutIcon(app.strata.browser.model.SplitLayout.COLUMNS), null) { c.store.setSplitLayout(g.id, app.strata.browser.model.SplitLayout.COLUMNS) })
            add(PaletteItem.Action("Split Stacked", app.strata.browser.ui.page.splitLayoutIcon(app.strata.browser.model.SplitLayout.ROWS), null) { c.store.setSplitLayout(g.id, app.strata.browser.model.SplitLayout.ROWS) })
            if (g.tabIds.size >= 3) add(PaletteItem.Action("Split as Grid", app.strata.browser.ui.page.splitLayoutIcon(app.strata.browser.model.SplitLayout.GRID), null) { c.store.setSplitLayout(g.id, app.strata.browser.model.SplitLayout.GRID) })
        }
        add(PaletteItem.Action("Find in Page", Icons.Rounded.Search, "Ctrl F") { c.openFind() })
        add(PaletteItem.Action("Show or Hide Reader", Icons.Rounded.ChromeReaderMode, "Ctrl Alt R") { c.toggleReader() })
        add(PaletteItem.Action("Toggle Desktop Site", Icons.Rounded.DesktopWindows, null) { c.toggleDesktop() })
        add(PaletteItem.Action("Translate Page", Icons.Rounded.Translate, null) { c.translatePage() })
        add(PaletteItem.Action("Toggle Content Blocking", Icons.Rounded.Shield, null) { c.toggleSiteBlocking() })
        add(PaletteItem.Action("Block Element", Icons.Rounded.HideSource, null) { c.blockElement() })
        add(PaletteItem.Action("Copy Page Link", Icons.Rounded.Link, "Ctrl Shift C") { c.copyLink() })
        add(PaletteItem.Action("Copy as Markdown", Icons.Rounded.Code, "Ctrl Alt Shift C") { c.copyLink(markdown = true) })
        add(PaletteItem.Action("Share…", Icons.Rounded.Share, null) { c.share() })
        add(PaletteItem.Action("Print…", Icons.Rounded.Print, "Ctrl P") { c.print() })
        add(PaletteItem.Action("Save Web Archive", Icons.Rounded.SaveAlt, null) { c.saveWebArchive() })
        add(PaletteItem.Action("Zoom In", Icons.Rounded.ZoomIn, "Ctrl +") { c.zoom(1) })
        add(PaletteItem.Action("Zoom Out", Icons.Rounded.ZoomOut, "Ctrl −") { c.zoom(-1) })
        add(PaletteItem.Action("Actual Size", Icons.Rounded.CropFree, "Ctrl 0") { c.zoom(0) })
        add(PaletteItem.Action("Clear Cookies for This Site", Icons.Rounded.Cookie, null) { c.clearSiteData() })
        add(PaletteItem.Action("Open in New Window", Icons.Rounded.OpenInBrowser, null) { c.activity?.openWindow(tab.id) })
        if (tab.kind != TabKind.TEMP && tab.homeUrl != null) add(PaletteItem.Action("Return to Saved URL", Icons.Rounded.Home, null) { c.engine.load(tab.id, tab.homeUrl, c.activity) })
    }
}

private fun matchesAction(name: String, q: String): Int {
    val n = name.lowercase()
    val query = q.lowercase().trim()
    if (n.startsWith(query)) return 3
    if (n.contains(query)) return 2
    val initials = n.split(' ', '-').filter { it.isNotEmpty() }.joinToString("") { it.take(1) }
    if (initials.startsWith(query)) return 1
    return 0
}

fun buildSections(c: WindowController, query: String, history: List<HistoryItem>, suggestions: List<String>): List<PaletteSection> {
    val s = c.store.current
    val space = c.currentSpace()
    val engineName = c.app.settings.searchEngineFor(space).name
    val q = query.trim()
    val focused = c.focusedTabId()
    if (q.isEmpty()) {
        val recent = s.tabsIn(space.id).filter { it.id != focused && it.url != Urls.NEW_TAB }.sortedByDescending { it.lastActiveAt }.take(5)
        // The first three in the design's priority order (New Window, Reopen Closed Tab, Show History).
        val actions = paletteActions(c).filter { it.name in setOf("Reopen Closed Tab", "Show History", "Show Downloads", "New Window", "Show or Hide Sidebar") }.take(3)
        return listOfNotNull(
            PaletteSection("Recent Tabs", recent.map { PaletteItem.SwitchTab(it, null) }).takeIf { recent.isNotEmpty() },
            PaletteSection("Actions", actions),
        )
    }
    val lower = q.lowercase()
    val sections = mutableListOf<PaletteSection>()
    val top = mutableListOf<PaletteItem>()
    Calculator.evaluate(q)?.let { top += PaletteItem.Calc(q, it) }
    val looksLikeUrl = !q.contains(' ') && (q.contains('.') || q.startsWith("localhost") || q.contains("://"))
    // A tab titled exactly what was typed comes before those that only contain it (a stable sort keeps
    // the rest in sidebar order), so a run of partial matches can't push it out of the rows.
    val exact = { t: Tab -> t.displayTitle.trim().equals(q, ignoreCase = true) }
    // A name on the user's own network (pi.hole, wiki.corp) that they have opened before is an address too.
    val visited = if (looksLikeUrl && !Urls.isAddress(q)) visitedAddress(q, history, s.tabsIn(space.id)) else null
    val fixed = visited ?: Urls.fixup(q, c.searchTemplate(space))
    val isAddress = visited != null || (looksLikeUrl && Urls.isAddress(q))
    val showsAddress = { t: Tab -> isAddress && Urls.sameAddress(t.url, fixed) }
    val openTabs = s.tabs.filter { t ->
        val sp = s.space(t.spaceId)
        if (t.hidden) return@filter false
        // Never a locked Space's tabs (their titles and addresses are what the lock hides).
        sp != null && (!sp.isPrivate || sp.id == space.id) && !c.app.isLocked(sp, s) &&
            (t.displayTitle.lowercase().contains(lower) || t.url.lowercase().contains(lower) || showsAddress(t))
    }.sortedByDescending(exact)
    // Never the tab already on screen: Return on the name of its site "switched" to it, so nothing happened.
    val inSpace = openTabs.filter { it.spaceId == space.id && it.id != focused }
    val tabMatch = if (q.length < 2) null else inSpace.firstOrNull(exact) ?: inSpace.firstOrNull(showsAddress) ?: inSpace.firstOrNull { t ->
        val host = Urls.displayHost(t.url)
        // A whole address opens: a tab on another page of that site is listed below. Part of a name goes to its tab.
        if (isAddress) host.startsWith(lower) && host != lower && !Urls.isCompleteName(q)
        else host.startsWith(lower) || t.displayTitle.lowercase().startsWith(lower)
    }
    if (tabMatch != null) top += PaletteItem.SwitchTab(tabMatch, null)
    // Intent row: open the address, or search.
    if (isAddress) top += PaletteItem.Open(fixed, Urls.displayUrl(fixed).ifBlank { q }, "Open address")
    top += PaletteItem.Search(q, engineName)
    // A name with an ending the internet doesn't have is searched first (node.js); a company's own network may have it.
    if (looksLikeUrl && !isAddress) Urls.address(q)?.let { top += PaletteItem.Open(it, Urls.displayUrl(it).ifBlank { q }, "Open address") }
    sections += PaletteSection(null, top)

    val tabs = (inSpace + openTabs.filter { it.spaceId != space.id }).sortedByDescending(exact)
        .filter { it.id != tabMatch?.id && it.kind == TabKind.TEMP }.take(8)
    if (tabs.isNotEmpty()) sections += PaletteSection("Tabs", tabs.map { PaletteItem.SwitchTab(it, if (it.spaceId != space.id) s.space(it.spaceId)?.name else null) })
    val saved = inSpace.filter { it.kind != TabKind.TEMP && it.id != tabMatch?.id }.take(5)
    if (saved.isNotEmpty()) sections += PaletteSection("Pinned & Saved", saved.map { PaletteItem.SwitchTab(it, null) })
    val openUrls = openTabs.map { it.url }.toSet()
    val hist = history.filter { it.url !in openUrls }.take(6)
    if (hist.isNotEmpty()) sections += PaletteSection("History", hist.map { PaletteItem.FromHistory(it) })
    val actions = paletteActions(c).map { it to matchesAction(it.name, q) }.filter { it.second > 0 }.sortedByDescending { it.second }.take(3).map { it.first }
    if (actions.isNotEmpty()) sections += PaletteSection("Actions", actions)
    val spaces = s.orderedSpaces().filter { !it.isPrivate && it.id != space.id && it.name.lowercase().contains(lower) }.take(2)
    if (spaces.isNotEmpty()) sections += PaletteSection("Spaces", spaces.map { PaletteItem.SpaceItem(it) })
    val remote = c.app.sync.remoteClients.value.flatMap { cl -> cl.tabs.map { cl.name to it } }
        .filter { (_, t) -> t.url !in openUrls && (t.title.lowercase().contains(lower) || t.url.lowercase().contains(lower)) }.take(4)
    if (remote.isNotEmpty()) sections += PaletteSection("Other Devices", remote.map { (device, t) -> PaletteItem.Open(t.url, t.title.ifBlank { t.url }, "$device · ${Urls.displayHost(t.url)}") })
    val sugg = suggestions.filter { !it.equals(q, ignoreCase = true) }.take(3)
    if (sugg.isNotEmpty()) sections += PaletteSection("Suggestions", sugg.map { PaletteItem.Search(it, engineName) })
    return sections
}

/** The address of [typed], a host name with an ending the internet doesn't have, when a page of that host was opened before. */
private fun visitedAddress(typed: String, history: List<HistoryItem>, tabs: List<Tab>): String? {
    val address = Urls.address(typed) ?: return null
    val host = Urls.host(address) ?: return null
    val page = (tabs.map { it.url } + history.map { it.url }).firstOrNull { Urls.host(it) == host } ?: return null
    // Routers and the like often have no https:// at all: the page opened before says which it is.
    return if (page.startsWith("http://", ignoreCase = true)) "http://" + address.substringAfter("://") else address
}

/** Gray inline completion of a host the user often visits. */
fun completionFor(query: String, history: List<HistoryItem>, tabs: List<Tab>): String? {
    if (query.length < 2 || query.contains(' ') || query.contains('/') || Urls.isCompleteName(query)) return null
    val lower = query.lowercase()
    val hosts = (tabs.map { it.url } + history.map { it.url }).mapNotNull { Urls.host(it)?.removePrefix("www.") }
    return hosts.firstOrNull { it.startsWith(lower) && it.length > lower.length }
}

@Composable
fun CommandPalette(c: WindowController) {
    val mode = app.strata.browser.ui.components.rememberLast(c.palette) ?: return
    // Rises from the bottom (compact) or springs down from the top of the window (wide).
    app.strata.browser.ui.components.OverlayTransition(c.palette != null, c.compact, origin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)) { scrim, sheet ->
        PaletteContent(c, mode, scrim, sheet)
    }
}

@Composable
private fun PaletteContent(c: WindowController, mode: PaletteMode, scrim: Float, sheet: Modifier) {
    val colors = LocalSpaceColors.current
    val space = c.currentSpace()
    var field by remember(mode, c.paletteOpenings) { mutableStateOf(TextFieldValue(c.paletteText, TextRange(0, c.paletteText.length))) }
    var history by remember { mutableStateOf<List<HistoryItem>>(emptyList()) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedIndex by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val query = field.text
    val typedSinceOpen = query != c.paletteText
    // Esc or Delete rejects the gray completion (Return then runs what was typed); typing brings it back.
    var allowCompletion by remember(mode, c.paletteOpenings) { mutableStateOf(true) }

    LaunchedEffect(query, space.storageId) {
        history = if (query.isBlank() || space.isPrivate) emptyList()
        else withContext(Dispatchers.IO) { runCatching { c.app.history.search(space.storageId, query, 10) }.getOrDefault(emptyList()) }
        selectedIndex = 0
    }
    LaunchedEffect(query) {
        suggestions = emptyList()
        val engine = c.app.settings.searchEngineFor(space)
        if (!c.app.settings.current.searchSuggestions || space.isPrivate || query.isBlank() || engine.suggest == null) return@LaunchedEffect
        delay(160)
        suggestions = withContext(Dispatchers.IO) {
            runCatching {
                suggestClient.newCall(Request.Builder().url(Urls.searchUrl(query, engine.suggest)).build()).execute().use { r ->
                    val arr = JSONArray(r.body.string())
                    val list = arr.getJSONArray(1)
                    (0 until list.length()).map { list.getString(it) }
                }
            }.getOrDefault(emptyList())
        }
    }
    LaunchedEffect(c.paletteOpenings) {
        val focused = runCatching { focus.requestFocus() }.getOrDefault(false)
        // What was typed while it opened, a frame apart: each key acts on the text and rows the one before left.
        while (focused) {
            val keys = c.heldKeys.next()
            if (keys.isEmpty()) break
            keys.forEach { c.activity?.deliverKey(it) }
            androidx.compose.runtime.withFrameNanos { }
        }
        c.heldKeys.stop()
    }

    // The rows follow the tabs and Spaces while the palette is open (one closed in another window leaves them).
    val session by c.store.state.collectAsState()
    val sections = remember(query, history, suggestions, session) {
        if (mode == PaletteMode.EDIT && !typedSinceOpen) buildSections(c, "", history, emptyList()) else buildSections(c, query, history, suggestions)
    }
    val flat = sections.flatMap { it.items }
    val completion = if (allowCompletion && typedSinceOpen && field.selection.collapsed && field.selection.end == query.length) completionFor(query, history, c.store.current.tabsIn(space.id)) else null

    fun run(item: PaletteItem, where: OpenIn) {
        c.palette = null
        // A tab or Space that went away before the list caught up can't be opened: say so rather than do nothing.
        val gone = when (item) {
            is PaletteItem.SwitchTab -> c.store.current.tab(item.tab.id) == null
            is PaletteItem.SpaceItem -> c.store.current.space(item.space.id) == null
            else -> false
        }
        if (gone) {
            c.notice = Notice("Couldn't open that")
            return
        }
        val newTab = mode == PaletteMode.NEW_TAB
        when (item) {
            is PaletteItem.Open -> if (newTab) c.openFromNewTab(item.url, where) else c.open(item.url, where)
            is PaletteItem.Search -> {
                val url = Urls.searchUrl(item.query, c.searchTemplate(space))
                if (newTab) c.openFromNewTab(url, where) else c.open(url, where)
            }
            is PaletteItem.SwitchTab -> {
                if (where == OpenIn.SPLIT) c.selectedTabId()?.let { c.splitWith(it, item.tab.id) }
                else {
                    // An empty Start Page tab that was only used to search is discarded (read before switching).
                    val blank = c.store.current.tab(c.selectedTabId())
                        ?.takeIf { newTab && it.id != item.tab.id && it.url == Urls.NEW_TAB && it.kind == TabKind.TEMP && !c.engine.isLoaded(it.id) }
                    if (item.tab.spaceId != c.currentSpace().id) c.switchSpace(item.tab.spaceId)
                    c.select(item.tab.id)
                    blank?.let { c.app.closeTab(it.id) }
                }
            }
            is PaletteItem.FromHistory -> if (newTab) c.openFromNewTab(item.item.url, where) else c.open(item.item.url, where)
            is PaletteItem.Action -> item.run()
            is PaletteItem.SpaceItem -> c.switchSpace(item.space.id)
            is PaletteItem.Calc -> c.copy(item.value, "Result copied")
        }
        // The page opened or switched to takes the keyboard (Space scrolls it, typing reaches it).
        val opensPage = item is PaletteItem.Open || item is PaletteItem.Search || item is PaletteItem.SwitchTab || item is PaletteItem.FromHistory
        if (opensPage) c.focusPage(where)
    }

    fun submit(where: OpenIn) {
        if (completion != null && flat.getOrNull(selectedIndex) !is PaletteItem.SwitchTab && selectedIndex == 0) {
            // A site visited before.
            val url = (if (Urls.isAddress(completion)) null else visitedAddress(completion, history, c.store.current.tabsIn(space.id)))
                ?: Urls.fixup(completion, c.searchTemplate(space), anyEnding = true)
            c.palette = null
            if (mode == PaletteMode.NEW_TAB) c.openFromNewTab(url, where) else c.open(url, where)
            c.focusPage(where)
            return
        }
        val item = flat.getOrNull(selectedIndex) ?: return
        run(item, where)
    }

    val dragScope = androidx.compose.runtime.rememberCoroutineScope()
    val drag = remember { app.strata.browser.ui.components.SheetDrag(dragScope) }
    // Dragged closed, the sheet stays out of view through the exit; opened again, it starts in place.
    val open = c.palette != null
    androidx.compose.runtime.LaunchedEffect(open) { if (open) drag.reset() }
    val close = { c.palette = null }
    val dragDown = remember(drag) { drag.nestedScroll(close) }
    val dragState = androidx.compose.foundation.gestures.rememberDraggableState { dy -> drag.dragBy(dy) }
    BoxWithConstraints(
        Modifier.fillMaxSize(),
        contentAlignment = if (c.compact) Alignment.BottomCenter else Alignment.TopCenter,
    ) {
        // Around the palette: a tap or swipe closes it, and the page underneath never gets it.
        Box(
            Modifier
                .matchParentSize()
                .background(Color.Black.copy(alpha = 0.18f * scrim))
                .dismissBackdrop(close),
        )
        Surface(
            sheet
                .padding(top = if (c.compact) 0.dp else (maxHeight * 0.08f), start = 16.dp, end = 16.dp, bottom = if (c.compact) 12.dp else 0.dp)
                .imePadding()
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                // On a phone-sized window it can be dragged down to close (also by pulling the list down past its top).
                .then(
                    if (!c.compact) Modifier else Modifier
                        .onSizeChanged { drag.height = it.height.toFloat().coerceAtLeast(1f) }
                        .graphicsLayer { translationY = drag.offset.value }
                        .watchWheel { drag.wheel = it }
                        .nestedScroll(dragDown)
                        .draggable(dragState, androidx.compose.foundation.gestures.Orientation.Vertical, onDragStopped = { v -> drag.release(v, close) }),
                )
                .testTag("palette-sheet"),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 16.dp,
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Search, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(12.dp))
                    Box(Modifier.weight(1f)) {
                        if (completion != null) {
                            Text(
                                buildAnnotatedString {
                                    withStyle(SpanStyle(color = Color.Transparent)) { append(query) }
                                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))) { append(completion.substring(query.length.coerceAtMost(completion.length))) }
                                },
                                fontSize = 19.sp, maxLines = 1,
                            )
                        }
                        BasicTextField(
                            field,
                            { if (it.text != field.text) allowCompletion = it.text.length > field.text.length; field = it },
                            singleLine = true,
                            textStyle = TextStyle(fontSize = 19.sp, color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(colors.accentOn(MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.primary)),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                            keyboardActions = KeyboardActions(onGo = { submit(OpenIn.CURRENT) }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focus)
                                .onPreviewKeyEvent { e ->
                                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (e.key) {
                                        Key.DirectionDown -> { selectedIndex = (selectedIndex + 1).coerceAtMost(flat.lastIndex.coerceAtLeast(0)); true }
                                        Key.DirectionUp -> { selectedIndex = (selectedIndex - 1).coerceAtLeast(0); true }
                                        Key.N -> if (e.isCtrlPressed) { selectedIndex = (selectedIndex + 1).coerceAtMost(flat.lastIndex); true } else false
                                        Key.P -> if (e.isCtrlPressed) { selectedIndex = (selectedIndex - 1).coerceAtLeast(0); true } else false
                                        // Tab takes the completion, else moves through the rows: it never leaves the field.
                                        Key.Tab -> {
                                            if (completion != null && !e.isShiftPressed) field = TextFieldValue(completion, TextRange(completion.length))
                                            else selectedIndex = (selectedIndex + if (e.isShiftPressed) -1 else 1).coerceIn(0, flat.lastIndex.coerceAtLeast(0))
                                            true
                                        }
                                        Key.DirectionRight, Key.MoveEnd -> if (completion != null) {
                                            field = TextFieldValue(completion, TextRange(completion.length)); true
                                        } else false
                                        Key.Escape -> { if (completion != null) allowCompletion = false else c.palette = null; true }
                                        Key.Backspace -> if (completion != null) { allowCompletion = false; true } else false
                                        Key.Enter, Key.NumPadEnter -> {
                                            submit(
                                                when {
                                                    (e.isCtrlPressed || e.isMetaPressed) && e.isShiftPressed -> OpenIn.NEW_TAB
                                                    e.isCtrlPressed || e.isMetaPressed -> OpenIn.BACKGROUND
                                                    e.isShiftPressed -> OpenIn.SPLIT
                                                    e.isAltPressed -> OpenIn.PEEK
                                                    else -> OpenIn.CURRENT
                                                },
                                            ); true
                                        }
                                        else -> false
                                    }
                                },
                            decorationBox = { inner ->
                                if (query.isEmpty()) Text("Search or enter address", fontSize = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                inner()
                            },
                        )
                    }
                    if (query.isNotEmpty()) {
                        Icon(Icons.Rounded.Cancel, null, Modifier.size(20.dp).browserClickable({ field = TextFieldValue("") }, label = "Clear"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (flat.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    LazyColumn(Modifier.heightIn(max = 420.dp), state = listState) {
                        var index = 0
                        for (section in sections) {
                            if (section.title != null && section.items.isNotEmpty()) {
                                item(key = "h:${section.title}") {
                                    Text(section.title, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = 14.dp, top = 12.dp, bottom = 4.dp))
                                }
                            }
                            val start = index
                            itemsIndexed(section.items, key = { i, it -> "${section.title}:$i:${it.title}" }) { i, item ->
                                PaletteRow(c, item, selected = start + i == selectedIndex) { run(item, OpenIn.CURRENT) }
                            }
                            index += section.items.size
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(selectedIndex) {
        if (flat.isEmpty()) return@LaunchedEffect
        // The list also holds a header per titled section: find the selected row's own index, and
        // scroll only as far as needed to show it (it used to jump on every press, to a row off by
        // the headers above). The first row of a section brings its header along.
        var headers = 0
        var start = 0
        var titled = false
        for (section in sections) {
            if (section.items.isEmpty()) continue
            if (section.title != null) headers++
            if (selectedIndex < start + section.items.size) { titled = section.title != null; break }
            start += section.items.size
        }
        val row = selectedIndex + headers
        val top = if (selectedIndex == start && titled) row - 1 else row
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == row }
        val above = row < (info.visibleItemsInfo.firstOrNull()?.index ?: 0)
        runCatching {
            when {
                item == null && above -> listState.scrollToItem(top)
                item == null -> {
                    // Below the list: bring it up to the bottom edge.
                    listState.scrollToItem(row)
                    val shown = listState.layoutInfo
                    shown.visibleItemsInfo.firstOrNull { it.index == row }?.let { listState.scrollBy((it.offset + it.size - shown.viewportEndOffset).coerceAtMost(0).toFloat()) }
                }
                item.offset < info.viewportStartOffset -> listState.scrollToItem(top)
                item.offset + item.size > info.viewportEndOffset -> listState.scrollBy((item.offset + item.size - info.viewportEndOffset).toFloat())
            }
        }
    }
}

@Composable
private fun PaletteRow(c: WindowController, item: PaletteItem, selected: Boolean, onClick: () -> Unit) {
    val colors = LocalSpaceColors.current
    // The row Enter opens: a tint plus a bar that stands out from the sheet in every Space (a
    // light accent's tint alone was invisible on the light surface).
    val mark = colors.accentOn(MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.primary)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f) else Color.Transparent)
            .drawBehind {
                if (selected) drawRoundRect(mark, Offset(3.dp.toPx(), 12.dp.toPx()), Size(3.dp.toPx(), size.height - 24.dp.toPx()), CornerRadius(1.5.dp.toPx()))
            }
            .browserClickable(onClick, selected = selected)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)), contentAlignment = Alignment.Center) {
            when (item) {
                is PaletteItem.SwitchTab -> Favicon(item.tab.url, c.engine.peekSession(item.tab.id)?.favicon, 20.dp, colors.accent)
                is PaletteItem.FromHistory -> Favicon(item.item.url, null, 20.dp, colors.accent)
                is PaletteItem.Open -> Favicon(item.url, null, 20.dp, colors.accent)
                is PaletteItem.Search -> Icon(Icons.Rounded.Search, null, Modifier.size(18.dp))
                is PaletteItem.Action -> Icon(item.icon, null, Modifier.size(18.dp))
                is PaletteItem.SpaceItem -> SpaceIcon(item.space.icon, item.space.name, 22.dp, MaterialTheme.colorScheme.onSurface)
                is PaletteItem.Calc -> Icon(Icons.Rounded.Calculate, null, Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.title, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            item.subtitle?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        when (item) {
            is PaletteItem.SwitchTab -> Text("Switch to Tab", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            is PaletteItem.Action -> item.keys?.let {
                Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clip(RoundedCornerShape(5.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)).padding(horizontal = 6.dp, vertical = 2.dp))
            }
            else -> {}
        }
    }
}

/** Tiny arithmetic evaluator for the palette: + − × ÷ ^ % and parentheses. */
object Calculator {
    /** 12,500 or 1,234,567: commas between groups of three digits. */
    private val thousands = Regex("(?<![\\d.,])[1-9]\\d{0,2}(,\\d{3})+(?![\\d,])")

    fun evaluate(input: String): String? {
        val text = input.replace('×', '*').replace('÷', '/').replace('−', '-').replace(" ", "")
        if (text.length < 3 || !text.any { it in "+-*/^%" } || !text.all { it.isDigit() || it in "+-*/^%().," }) return null
        if (!text.any { it.isDigit() }) return null
        return runCatching {
            // Any other comma, and each one where it is the decimal separator, is a decimal point.
            val grouped = java.text.DecimalFormatSymbols.getInstance().decimalSeparator != ','
            val p = Parser((if (grouped) thousands.replace(text) { it.value.replace(",", "") } else text).replace(',', '.'))
            val v = p.expr()
            if (p.pos != p.s.length || v.isNaN() || v.isInfinite()) null
            else if (v == Math.floor(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString()
            else "%.10g".format(v).let { r -> r.substringBefore('e').trimEnd('0').trimEnd('.', ',') + r.drop(r.substringBefore('e').length) }
        }.getOrNull()
    }

    private class Parser(val s: String) {
        var pos = 0
        fun peek() = if (pos < s.length) s[pos] else '\u0000'
        fun expr(): Double {
            var v = term()
            while (peek() == '+' || peek() == '-') { val op = s[pos++]; val r = term(); v = if (op == '+') v + r else v - r }
            return v
        }
        fun term(): Double {
            var v = factor()
            while (peek() == '*' || peek() == '/' || peek() == '%') {
                val op = s[pos++]; val r = factor()
                v = when (op) { '*' -> v * r; '/' -> v / r; else -> v % r }
            }
            return v
        }
        fun factor(): Double {
            val base = unary()
            if (peek() == '^') { pos++; return Math.pow(base, factor()) }
            return base
        }
        fun unary(): Double {
            if (peek() == '-') { pos++; return -unary() }
            if (peek() == '+') { pos++; return unary() }
            if (peek() == '(') { pos++; val v = expr(); require(peek() == ')'); pos++; return v }
            val start = pos
            while (peek().isDigit() || peek() == '.') pos++
            require(pos > start)
            return s.substring(start, pos).toDouble()
        }
    }
}
