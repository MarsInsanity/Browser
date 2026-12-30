package app.strata.browser.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.print.PrintAttributes
import android.print.PrintManager
import android.widget.Toast
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import app.strata.browser.data.SidebarEdge
import app.strata.browser.BrowserActivity
import app.strata.browser.StrataApp
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.Profiles
import app.strata.browser.engine.TabSession
import app.strata.browser.input.HeldKeys
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.Folder
import app.strata.browser.model.Space
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.model.SessionState
import app.strata.browser.util.Urls
import app.strata.browser.tidy.Tidy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PaletteMode { NEW_TAB, EDIT }
enum class Utility { ARCHIVE, HISTORY, DOWNLOADS, DEVICES }
enum class OpenIn { CURRENT, NEW_TAB, BACKGROUND, SPLIT, PEEK, NEW_WINDOW }

data class PeekState(val session: TabSession, val sourceTabId: String?, val spaceId: String, val title: String = "Peek")

sealed interface MenuTarget {
    data class TabItem(val id: String) : MenuTarget
    data class FolderItem(val id: String) : MenuTarget
    data class SpaceItem(val id: String) : MenuTarget
}

data class MenuRequest(val target: MenuTarget, val offset: Offset)

data class ReaderContent(val tabId: String, val title: String, val byline: String?, val html: String, val site: String?)

/** [restoresTabs]: the action puts closed tabs back, so Reopen Closed Tab (Ctrl+Shift+T) runs it while it shows. */
data class Notice(val text: String, val actionLabel: String? = null, val id: Long = System.nanoTime(), val restoresTabs: Boolean = false, val action: (() -> Unit)? = null)

/** Sidebar content for one Space, flattened for a lazy list. */
sealed interface SidebarItem {
    val key: String
    data class TabRow(val tab: Tab, val depth: Int, val inSplit: Boolean = false) : SidebarItem { override val key get() = "t:${tab.id}" }
    data class FolderRow(val folder: Folder, val depth: Int, val count: Int) : SidebarItem { override val key get() = "f:${folder.id}" }
    data class SplitRow(val groupId: String, val tabs: List<Tab>, val depth: Int) : SidebarItem { override val key get() = "s:$groupId" }
    data object Divider : SidebarItem { override val key get() = "divider" }
    data object NewTab : SidebarItem { override val key get() = "newtab" }
}

/**
 * State and actions of one browser window. A window shows one Space at a time and remembers the
 * selected tab per Space; tabs themselves are shared by all windows.
 */
@Stable
class WindowController(val app: StrataApp, val windowId: String) {
    val store = app.store
    val engine = app.engine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var activity: BrowserActivity? = null

    private var shownPalette by mutableStateOf<PaletteMode?>(null)

    /** Counts the times the palette opened: opened again while it was still closing, its field takes the keyboard again. */
    var paletteOpenings by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    /** Keys typed before the palette's field has the keyboard, for that field. */
    val heldKeys = HeldKeys()

    var palette: PaletteMode?
        get() = shownPalette
        set(value) {
            if (value == null) heldKeys.stop()
            else if (shownPalette == null) {
                paletteOpenings++
                heldKeys.start()
            }
            shownPalette = value
        }
    var paletteText by mutableStateOf("")
    var peek by mutableStateOf<PeekState?>(null)
    var contextMenu by mutableStateOf<Pair<TabSession, ContextInfo>?>(null)
    var itemMenu by mutableStateOf<MenuRequest?>(null)
    var siteControls by mutableStateOf(false)
    private var shownUtility by mutableStateOf<Utility?>(null)

    /** The open list (Archive, History, Downloads, Devices). Opening Downloads clears the new-download badge. */
    var utility: Utility?
        get() = shownUtility
        set(value) {
            shownUtility = value
            if (value == Utility.DOWNLOADS) newDownloads = 0
        }

    /** The sidebar, which holds the lists, is on screen: docked, floating over the page or, in the compact layout, as the tab viewer. */
    val sidebarShown: Boolean
        get() = when {
            customTab != null -> false
            compact -> tabViewer
            else -> floatingSidebar || (window().sidebarVisible && !(sidebarOverlaysPage && overlayDismissed))
        }

    /**
     * Opens a list from outside the sidebar (a shortcut, the palette, a notice), bringing the sidebar on
     * screen if it is hidden and closing what would cover it. A Custom Tab has no sidebar to show it in.
     */
    fun showUtility(list: Utility) {
        if (customTab != null) return
        reader = null
        studioSpaceId = null
        siteControls = false
        closePeek()
        utility = list
        when {
            compact -> tabViewer = true
            !window().sidebarVisible -> showFloatingSidebar(sticky = true)
            sidebarOverlaysPage -> overlayDismissed = false
        }
    }

    // ---- Downloads: where they went --------------------------------------------------------

    /** A file on its way to the Archive button: [from] is where it started, in window pixels. */
    data class DownloadFlight(val id: Long, val name: String, val mime: String?, val from: androidx.compose.ui.geometry.Offset?)

    val downloadFlights = androidx.compose.runtime.mutableStateListOf<DownloadFlight>()

    /** Downloads since the Downloads list was last opened: the Archive button's badge. */
    var newDownloads by androidx.compose.runtime.mutableIntStateOf(0)

    /** Counts landings, so the button that took the file bumps. */
    var downloadLandings by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    /**
     * Where a file can fly to, in window pixels: "archive" (the Archive button, sidebar or tab
     * viewer) and "tabs" (the compact toolbar's Tabs button, which opens the viewer with it).
     * Each registers while it is on screen.
     */
    val downloadTargets = androidx.compose.runtime.mutableStateMapOf<String, androidx.compose.ui.geometry.Rect>()

    /** The button a file flies to now: the Archive button when it shows, else the Tabs button. */
    fun downloadTarget(): androidx.compose.ui.geometry.Rect? =
        downloadTargets["archive"]?.takeIf { !it.isEmpty } ?: downloadTargets["tabs"]?.takeIf { !it.isEmpty }

    /**
     * A download began: in the window showing its tab (or the window in front, when it has none),
     * the file flies from where it was started to the button that leads to it. With that button
     * hidden (sidebar hidden), a notice says where it is and opens it.
     */
    fun onDownloadStarted(e: app.strata.browser.engine.Downloads.Started) {
        val session = e.tabId?.let { engine.peekSession(it) }
        val owner = session?.hostWindowId
        if (owner != null && owner != windowId) return
        if (owner == null && activity?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) == false) return
        if (downloadTarget() == null) {
            newDownloads++
            notice = if (customTab != null) Notice("Downloading ${e.name}") else Notice("Downloading ${e.name}", "Show") { showUtility(Utility.DOWNLOADS) }
            return
        }
        downloadFlights += DownloadFlight(System.nanoTime(), e.name, e.mime, session?.let(::downloadOrigin))
    }

    /** Where the user tapped in the page, when that was just now; else the page's middle. */
    private fun downloadOrigin(s: TabSession): androidx.compose.ui.geometry.Offset? {
        val wv = s.webView?.takeIf { it.isAttachedToWindow && it.width > 0 } ?: return null
        val at = IntArray(2).also { wv.getLocationInWindow(it) }
        val recent = android.os.SystemClock.uptimeMillis() - wv.lastInputAt < 5_000 && wv.lastTouchX > 0f
        val x = if (recent) wv.lastTouchX else wv.width / 2f
        val y = if (recent) wv.lastTouchY else wv.height / 2f
        return androidx.compose.ui.geometry.Offset(at[0] + x, at[1] + y)
    }

    /** The file reached its button: the badge counts it and the button bumps. */
    fun downloadLanded(flight: DownloadFlight) {
        downloadFlights.remove(flight)
        // Seen arriving in the open list: nothing left to point at.
        if (!(utility == Utility.DOWNLOADS && sidebarShown)) newDownloads++
        downloadLandings++
    }
    var studioSpaceId by mutableStateOf<String?>(null)
    var reader by mutableStateOf<ReaderContent?>(null)
    var findOpen by mutableStateOf(false)
    var tabViewer by mutableStateOf(false)
    var floatingSidebar by mutableStateOf(false)
    var windowsDialog by mutableStateOf(false)
    /** Set when this window is an in-app browser view (Custom Tab) opened by another app. */
    var customTab by mutableStateOf<app.strata.browser.ui.customtab.CustomTabConfig?>(null)
    /** Pages of the Custom Tab: the link it opened, then pop-ups and new-tab links; newest last. */
    val customTabStack = androidx.compose.runtime.mutableStateListOf<String>()
    /** A bottom or side sheet Custom Tab that the user expanded to the full window. */
    var customTabExpanded by mutableStateOf(false)
    /** The floating sidebar was opened on purpose (edge handle tap or swipe), not by hovering: it stays until dismissed. */
    var floatingSticky by mutableStateOf(false)
    /** Open menus and dialogs of the sidebar: while there are any, one revealed by hovering stays (see KeepSidebar). */
    var sidebarHolds = 0
    /** The sidebar is shown but the window is too narrow to dock it: it floats over the page (set by the wide layout). */
    var sidebarOverlaysPage by mutableStateOf(false)
    /** That floating sidebar was put away (a tab was picked, or a tap outside); the edge handle brings it back. */
    var overlayDismissed by mutableStateOf(false)
    var renameTarget by mutableStateOf<MenuTarget?>(null)
    /** The pinned or saved tab whose own address is being typed in. */
    var editUrlTabId by mutableStateOf<String?>(null)
    var notice by mutableStateOf<Notice?>(null)
    var compact by mutableStateOf(false)
    /** The window is under 600dp wide. [compact] also follows the "always use the compact layout" setting. */
    var phoneSized by mutableStateOf(false)
    /** A freeform / floating window (smaller than the screen both ways): HyperOS and other systems
     *  draw their window handle over the top and a resize bar over the bottom of the content. */
    var floatingWindow by mutableStateOf(false)
    /** Shown as a picture-in-picture video: the window keeps the layout it had (see BrowserScreen). */
    var inPictureInPicture by mutableStateOf(false)
    var newSpaceDialog by mutableStateOf(false)
    var syncDialog by mutableStateOf(false)
    var syncPairingUrl by mutableStateOf<String?>(null)
    var splitDropHint by mutableStateOf(false)
    val savedCollapsed = mutableStateMapOf<String, Boolean>()
    /** The last input was a mouse or trackpad: tab rows then show their close button on hover only (touch: always). */
    var pointerInUse by mutableStateOf(false)

    init {
        store.ensureWindow(windowId)
    }

    // ---- Queries --------------------------------------------------------------------------

    fun state(): SessionState = store.current

    fun window() = store.current.window(windowId) ?: store.ensureWindow(windowId)

    fun currentSpace(s: SessionState = store.current): Space {
        val w = s.window(windowId)
        return s.space(w?.spaceId) ?: s.orderedSpaces().firstOrNull { !it.isPrivate } ?: s.spaces.first()
    }

    fun selectedTabId(spaceId: String = currentSpace().id, s: SessionState = store.current): String? =
        s.window(windowId)?.selectedTabs?.get(spaceId)?.takeIf { s.tab(it)?.spaceId == spaceId }

    /** The tab that owns the address field: the selected tab, or the focused card of its split. */
    fun focusedTabId(s: SessionState = store.current): String? {
        val sel = selectedTabId(currentSpace(s).id, s) ?: return null
        val group = s.split(s.tab(sel)?.splitGroupId) ?: return sel
        return group.focusedTabId?.takeIf { it in group.tabIds } ?: sel
    }

    fun focusedSession(): TabSession? = focusedTabId()?.let { engine.session(it) }

    /**
     * The page whose fullscreen view (video) this window shows: a Peek's, the focused tab's, else
     * another tab's shown here (a split pane). Never a page shown in another window that has the
     * same tab selected: that window took the video, and this one shows "open in another window".
     */
    fun fullscreenSession(s: SessionState = store.current): TabSession? {
        peek?.session?.takeIf { it.fullscreenView != null }?.let { return it }
        val focused = focusedTabId(s)?.let { engine.session(it) }
        if (focused?.fullscreenView != null && (focused.hostWindowId == null || focused.hostWindowId == windowId)) return focused
        return s.tabs.firstNotNullOfOrNull { t -> engine.peekSession(t.id)?.takeIf { it.fullscreenView != null && it.hostWindowId == windowId } }
    }

    fun searchTemplate(space: Space = currentSpace()) = app.settings.searchEngineFor(space).template

    fun pins(spaceId: String, s: SessionState = store.current) =
        s.tabs.filter { it.spaceId == spaceId && it.kind == TabKind.PIN && !it.hidden }.sortedBy { it.order }

    fun sidebarItems(spaceId: String, s: SessionState, savedCollapsed: Boolean): List<SidebarItem> {
        val out = mutableListOf<SidebarItem>()
        // Custom Tab pages (hidden) belong to the other app's sheet: never listed, never cycled to.
        val tabs = s.tabs.filter { it.spaceId == spaceId && it.kind != TabKind.PIN && !it.hidden }
        val folders = s.folders.filter { it.spaceId == spaceId }
        val emittedSplits = mutableSetOf<String>()

        fun emit(parent: String?, saved: Boolean, depth: Int) {
            val childFolders = folders.filter { it.parentId == parent && it.saved == saved }
            val childTabs = tabs.filter { it.folderId == parent && (it.kind == TabKind.SAVED) == saved }
            val combined = (childFolders.map { it.order to (it as Any) } + childTabs.map { it.order to (it as Any) })
                .sortedWith(compareBy({ it.first }, { (it.second as? Tab)?.createdAt ?: 0L }))
            for ((_, item) in combined) {
                when (item) {
                    is Folder -> {
                        val count = countIn(item.id, tabs, folders)
                        out += SidebarItem.FolderRow(item, depth, count)
                        if (item.expanded) emit(item.id, saved, depth + 1)
                    }
                    is Tab -> {
                        val gid = item.splitGroupId
                        val group = s.split(gid)
                        val members = group?.tabIds?.mapNotNull { id -> tabs.firstOrNull { it.id == id } }.orEmpty()
                        // A split with fewer than two members listed here shows as plain tabs.
                        if (group != null && members.size >= 2) {
                            if (gid in emittedSplits) continue
                            emittedSplits += gid!!
                            out += SidebarItem.SplitRow(group.id, members, depth)
                        } else {
                            out += SidebarItem.TabRow(item, depth)
                        }
                    }
                }
            }
        }
        if (!savedCollapsed) emit(null, saved = true, depth = 0)
        out += SidebarItem.Divider
        out += SidebarItem.NewTab
        emit(null, saved = false, depth = 0)
        return out
    }

    private fun countIn(folderId: String, tabs: List<Tab>, folders: List<Folder>): Int {
        val ids = mutableSetOf(folderId)
        var grew = true
        while (grew) {
            val more = folders.filter { it.parentId in ids && it.id !in ids }.map { it.id }
            grew = more.isNotEmpty()
            ids += more
        }
        return tabs.count { it.folderId in ids }
    }

    /** Visual order of tabs in a Space (pins first), used for next/previous and Ctrl+1..9. */
    fun orderedTabs(spaceId: String = currentSpace().id): List<Tab> {
        val s = store.current
        val pins = pins(spaceId, s)
        val rows = sidebarItems(spaceId, s, savedCollapsed = false).flatMap {
            when (it) {
                is SidebarItem.TabRow -> listOf(it.tab)
                is SidebarItem.SplitRow -> it.tabs
                else -> emptyList()
            }
        }
        return pins + rows
    }

    // ---- Selection ------------------------------------------------------------------------

    // ---- Multiple selection (Ctrl/Cmd- and Shift-click; keyboard and mouse only) ------------

    /** Tabs picked together for one action; empty when none (a single tab is just "selected"). */
    var multiSelection by mutableStateOf<Set<String>>(emptySet())
        private set
    private var selectionAnchor: String? = null

    /** The current Space's tabs in sidebar order (pins, then rows; collapsed folders left out). */
    fun visibleTabOrder(spaceId: String = currentSpace().id, s: SessionState = store.current): List<String> =
        pins(spaceId, s).map { it.id } + sidebarItems(spaceId, s, savedCollapsed[spaceId] == true).flatMap { item ->
            when (item) {
                is SidebarItem.TabRow -> listOf(item.tab.id)
                is SidebarItem.SplitRow -> item.tabs.map { it.id }
                else -> emptyList()
            }
        }

    /**
     * Ctrl/Cmd-click adds or removes a tab (starting from the open one); Shift-click picks the
     * range from the last one clicked. Returns false for a plain click.
     */
    fun modifiedClick(tabId: String, mods: androidx.compose.ui.input.pointer.PointerKeyboardModifiers): Boolean {
        val toggle = mods.isCtrlPressed || mods.isMetaPressed
        if (!toggle && !mods.isShiftPressed) return false
        val space = store.current.tab(tabId)?.spaceId ?: return false
        val open = selectedTabId(space)
        val order = visibleTabOrder(space)
        val next = if (mods.isShiftPressed) {
            val anchor = selectionAnchor?.takeIf { it in order } ?: open?.takeIf { it in order } ?: tabId
            val a = order.indexOf(anchor)
            val b = order.indexOf(tabId)
            selectionAnchor = anchor
            val range = if (a < 0 || b < 0) setOf(tabId) else order.subList(minOf(a, b), maxOf(a, b) + 1).toSet()
            if (toggle) multiSelection + range else range
        } else {
            val base = multiSelection.ifEmpty { setOfNotNull(open) }
            selectionAnchor = tabId
            if (tabId in base) base - tabId else base + tabId
        }
        multiSelection = if (next.size > 1) next else emptySet()
        return true
    }

    fun clearMultiSelection() {
        multiSelection = emptySet()
        selectionAnchor = null
    }

    /** The picked tabs that still exist, in sidebar order. */
    fun pickedTabs(): List<String> {
        val s = store.current
        val order = visibleTabOrder(currentSpace().id, s)
        return (order.filter { it in multiSelection } + multiSelection.filter { it !in order }).filter { s.tab(it) != null }
    }

    fun closePicked() {
        val ids = pickedTabs()
        clearMultiSelection()
        val before = store.current
        val shown = selectedTabId()
        ids.forEach { close(it) }
        // Pins and saved tabs only went back to their home page: there is nothing to put back.
        val gone = ids.mapNotNull { before.tab(it) }.filter { it.kind == TabKind.TEMP }
        val text = if (ids.size == 1) "1 tab closed" else "${ids.size} tabs closed"
        if (gone.isEmpty()) notice = Notice(text) else noticeWithUndo(text, before, gone, shown)
    }

    fun deletePicked() {
        val ids = pickedTabs()
        clearMultiSelection()
        val before = store.current
        val shown = selectedTabId()
        ids.forEach { app.deleteTab(it) }
        if (shown in ids) store.clearSelection(windowId, currentSpace().id)
        noticeWithUndo(if (ids.size == 1) "1 tab deleted" else "${ids.size} tabs deleted", before, ids.mapNotNull { before.tab(it) }, shown)
    }

    /** Folder menu > Archive Tabs: the tabs in the folder and in the folders inside it. */
    fun archiveFolder(folderId: String) {
        val before = store.current
        val all = store.descendantFolders(folderId) + folderId
        val tabs = before.tabs.filter { it.folderId in all }
        if (tabs.isEmpty()) return
        val shown = selectedTabId()
        tabs.forEach { app.deleteTab(it.id) }
        if (tabs.any { it.id == shown }) store.clearSelection(windowId, currentSpace().id)
        noticeWithUndo(if (tabs.size == 1) "Tab archived" else "${tabs.size} tabs archived", before, tabs, shown)
    }

    /**
     * Shows [text] with Undo for [tabs], all removed since [before]: they come back as they were then, with their
     * folders and Split Views, and [shown] back on screen if it is one of them.
     */
    private fun noticeWithUndo(text: String, before: SessionState, tabs: List<Tab>, shown: String? = null) {
        val ids = tabs.map { it.id }.toSet()
        val splits = before.splits.filter { g -> g.tabIds.any { it in ids } }
        // Folders of open tabs go with their last tab: Undo puts them back with the tabs.
        val folders = folderChains(before, tabs)
        notice = Notice(text, "Undo", restoresTabs = true) {
            store.update { st ->
                val allFolders = st.folders + folders.filter { st.folder(it.id) == null && st.space(it.spaceId) != null }
                val all = st.tabs + tabs.filter { st.tab(it.id) == null && st.space(it.spaceId) != null }
                    .map { t -> t.copy(splitGroupId = null, folderId = t.folderId?.takeIf { id -> allFolders.any { it.id == id } }) }
                // Splits come back too, when all their cards are still there and in no other split.
                val back = splits.filter { g ->
                    g.tabIds.all { id -> all.any { it.id == id && it.spaceId == g.spaceId && it.kind != TabKind.PIN && (it.splitGroupId == null || it.splitGroupId == g.id) } }
                }
                val groupOf = back.flatMap { g -> g.tabIds.map { it to g.id } }.toMap()
                st.copy(
                    tabs = all.map { t -> groupOf[t.id]?.let { t.copy(splitGroupId = it) } ?: t },
                    folders = allFolders,
                    splits = st.splits.filter { g -> back.none { it.id == g.id } } + back,
                )
            }
            ids.forEach { if (store.current.tab(it) != null) app.history.removeArchived(it) }
            if (shown in ids && store.current.tab(shown)?.spaceId == currentSpace().id) shown?.let { select(it, keepTabList = true) }
        }
    }

    /** Split View holds up to four tabs. */
    fun splitPicked() {
        val ids = pickedTabs().take(4)
        clearMultiSelection()
        if (ids.size < 2) return
        val group = store.createSplit(ids) ?: return
        select(ids.first())
        store.focusInSplit(group.id, ids.first())
    }

    fun pinPicked() {
        val ids = pickedTabs()
        clearMultiSelection()
        ids.forEach { pin(it) }
    }

    fun movePickedToSpace(spaceId: String) {
        val ids = pickedTabs()
        clearMultiSelection()
        ids.forEach { moveToSpace(it, spaceId) }
    }

    /**
     * Shows [tabId]. Picking a tab also puts away the compact tab viewer and a floating sidebar;
     * [keepTabList]: not when the tab is chosen for the user (the next one after a close, an Undo),
     * so closing tabs one after another in the tab viewer doesn't keep closing it. What covers the page
     * (Reader, a Peek…) goes too, or the tab would open behind it.
     */
    fun select(tabId: String, keepTabList: Boolean = false) {
        // A plain click (or anything else that opens a tab) ends a multiple selection.
        if (multiSelection.isNotEmpty()) clearMultiSelection()
        val tab = store.current.tab(tabId) ?: return
        store.selectTab(windowId, tabId)
        tab.splitGroupId?.let { store.focusInSplit(it, tabId) }
        if (keepTabList) return
        clearCovers()
        closePeek()
        tabViewer = false
        if (compact || floatingSticky || sidebarOverlaysPage) hideFloatingSidebar()
        if (palette == PaletteMode.NEW_TAB) palette = null
    }

    fun switchSpace(spaceId: String) {
        val s = store.current
        if (s.space(spaceId) == null) return
        store.updateWindow(windowId) { it.copy(spaceId = spaceId) }
        utility = null
        clearMultiSelection()
        closePeekAtBoundary()
    }

    fun cycleSpace(delta: Int) {
        val spaces = store.current.orderedSpaces().filter { !it.isPrivate || it.id == currentSpace().id }
        if (spaces.isEmpty()) return
        val idx = spaces.indexOfFirst { it.id == currentSpace().id }
        val next = spaces[((idx + delta) % spaces.size + spaces.size) % spaces.size]
        switchSpace(next.id)
    }

    fun selectSpaceIndex(index: Int) {
        store.current.orderedSpaces().filter { !it.isPrivate }.getOrNull(index)?.let { switchSpace(it.id) }
    }

    /**
     * A tab picked from the keyboard (Next/Previous Tab, Ctrl+1–9) whose row the sidebar scrolls into
     * view once it shows the selection; cleared by the sidebar. Other picks leave the list where it is
     * (an offscreen selection waits at its edge instead).
     */
    var revealTab by mutableStateOf<String?>(null)

    fun cycleTab(delta: Int) {
        val tabs = orderedTabs()
        if (tabs.isEmpty()) return
        val idx = tabs.indexOfFirst { it.id == selectedTabId() }
        val next = tabs[((idx + delta) % tabs.size + tabs.size) % tabs.size]
        select(next.id)
        revealTab = next.id
    }

    /** The tab beside the selected one in sidebar order, without wrapping around (compact tab swipe). */
    fun neighbourTab(delta: Int): Tab? {
        val tabs = orderedTabs()
        val idx = tabs.indexOfFirst { it.id == selectedTabId() }
        if (idx < 0) return null
        return tabs.getOrNull(idx + delta)
    }

    fun selectTabIndex(index: Int) {
        val tabs = orderedTabs()
        val tab = if (index == 8) tabs.lastOrNull() else tabs.getOrNull(index)
        tab?.let { select(it.id); revealTab = it.id }
    }

    /** Most recently used tab other than the current one (Ctrl+Tab). */
    fun selectRecentTab() {
        val sel = selectedTabId()
        store.current.tabsIn(currentSpace().id).filter { it.id != sel }.maxByOrNull { it.lastActiveAt }?.let { select(it.id) }
    }

    // ---- Opening --------------------------------------------------------------------------

    /**
     * Puts away what covers the page area, before something from outside the window (a link from another
     * app, a share, the media notification) shows there: it opened unseen behind Reader or a Peek. The
     * sign-in stays: it may be waiting for a code from the app the link came from.
     */
    fun closeOverlays() {
        closePeek()
        reader = null
        palette = null
        siteControls = false
        studioSpaceId = null
        windowsDialog = false
        contextMenu = null
        itemMenu = null
        if (findOpen) closeFind()
    }

    /** Puts away what would cover the palette or another tab: Reader, the Space editor and Site Controls. */
    fun clearCovers() {
        reader = null
        studioSpaceId = null
        siteControls = false
    }

    fun newTab() {
        clearCovers()
        if (compact) {
            val tab = store.openTab(currentSpace().id, Urls.NEW_TAB, TabKind.TEMP, nextToOpener = false, atTop = app.settings.current.newTabsAtTop)
            select(tab.id)
        }
        paletteText = ""
        palette = PaletteMode.NEW_TAB
    }

    fun editAddress() {
        clearCovers()
        paletteText = focusedSession()?.url?.takeIf { it != Urls.NEW_TAB } ?: ""
        palette = PaletteMode.EDIT
    }

    /** Opens what the user typed or picked. */
    fun open(input: String, where: OpenIn = OpenIn.CURRENT, space: Space = currentSpace()) {
        val url = Urls.fixup(input, searchTemplate(space))
        val current = focusedTabId()
        palette = null
        if (Urls.isExternalScheme(url)) { openInApp(url); return }
        if (openPairing(url)) return
        when (where) {
            OpenIn.CURRENT -> {
                closePeek() // it would cover the page that opens
                val tab = store.current.tab(current)
                if (tab == null || tab.spaceId != space.id) openNew(url, space, select = true)
                else engine.load(tab.id, url, activity)
            }
            OpenIn.NEW_TAB -> openNew(url, space, select = true)
            OpenIn.BACKGROUND -> openNew(url, space, select = false)
            OpenIn.SPLIT -> {
                // Shown at once beside the current page: no "Opened in background" notice.
                if (current == null || customTab != null || splitFull(current)) openNew(url, space, select = true)
                else splitWith(current, store.openTab(space.id, url, TabKind.TEMP, atTop = app.settings.current.newTabsAtTop).id)
            }
            OpenIn.PEEK -> peekUrl(url, current?.let { engine.session(it) })
            OpenIn.NEW_WINDOW -> {
                val t = store.openTab(space.id, url)
                activity?.openWindow(t.id)
            }
        }
    }

    /** A pasted or typed link from Zen's "Connect another device" code opens the pairing sign-in (a tab can't). */
    private fun openPairing(url: String): Boolean {
        if (!BrowserActivity.isPairingLink(url)) return false
        syncPairingUrl = url
        syncDialog = true
        return true
    }

    /** A page the palette just opened that isn't on screen yet, and when (it takes the keyboard once PageSlot attaches it). */
    private var pageFocusPending: String? = null
    private var pageFocusAt = 0L

    /**
     * Gives the focused page the keyboard, so typing, Space and Page Down reach it: after the palette
     * opens or switches to a page, and after a Peek that had the keyboard closes or becomes a tab.
     * A page that isn't on screen yet takes it when it is attached ([pageAttached]). [where]: a page
     * opened as a Peek or in another window keeps the keyboard there.
     */
    fun focusPage(where: OpenIn = OpenIn.CURRENT) {
        if (where == OpenIn.PEEK || where == OpenIn.NEW_WINDOW || app.isLocked(currentSpace())) return
        val id = focusedTabId() ?: return
        val s = engine.peekSession(id)
        val v = s?.webView
        if (v != null && v.isAttachedToWindow && s.hostWindowId == windowId) {
            pageFocusPending = null
            focusView(v)
        } else {
            pageFocusPending = id
            pageFocusAt = android.os.SystemClock.uptimeMillis()
        }
    }

    /** PageSlot attached [tabId]'s page in this window (reads no snapshot state: PageSlot's update calls it). */
    fun pageAttached(tabId: String) {
        if (pageFocusPending != tabId) return
        pageFocusPending = null
        // A page that took too long to show (another window had it) no longer takes the keyboard.
        if (android.os.SystemClock.uptimeMillis() - pageFocusAt > PAGE_FOCUS_MS) return
        engine.peekSession(tabId)?.webView?.let(::focusView)
    }

    /** Gives a page the keyboard (tests watch it: Robolectric's WebView never takes focus). */
    internal var requestPageFocus: (android.view.View) -> Unit = { requestFocusWhenSized(it) }

    /** Whether a page has the keyboard (tests stand in for it, as for [requestPageFocus]). */
    internal var pageHasKeyboard: (android.view.View) -> Boolean = { it.hasFocus() }

    /** Shortcuts the page got first, by time and key: one it didn't use comes back, once ([takeBack]). */
    private val givenToPage = ArrayDeque<Pair<Long, Int>>()

    /** Whether a website has the keyboard with nothing over it, so [e] is its own before it is a shortcut. */
    fun giveToPage(e: android.view.KeyEvent): Boolean {
        if (activity == null || palette != null || reader != null || studioSpaceId != null || windowsDialog) return false
        val s = pageForKeys() ?: return false
        // A page with a dialog up answers no keys until it is closed.
        if (!Urls.isHttp(s.url) || s.error != null || s.prompt != null) return false
        val v = s.webView ?: return false
        if (!v.isAttachedToWindow || !pageHasKeyboard(v)) return false
        givenToPage.addLast(e.eventTime to e.keyCode)
        if (givenToPage.size > 16) givenToPage.removeFirst()
        return true
    }

    /** The page didn't use [e]: true when it was given to it as a shortcut (only the first time, so none runs twice). */
    fun takeBack(e: android.view.KeyEvent): Boolean =
        e.action == android.view.KeyEvent.ACTION_DOWN && givenToPage.remove(e.eventTime to e.keyCode)

    /** The page keys go to: an open Peek's, else the focused tab's. */
    fun pageForKeys(): TabSession? = peek?.session ?: focusedSession()

    private fun focusView(v: android.view.View) {
        v.post { if (v.isAttachedToWindow) requestPageFocus(v) }
    }

    /**
     * Ctrl+[keyCode] in a page, as if typed there (Cut, Paste and Select All in its menu): the page edits
     * the field with the cursor, in whichever frame it is. Sent once the menu's own window has gone and
     * this one has the keyboard again; before that the page counts as unfocused.
     */
    fun pressInPage(tabId: String, keyCode: Int) {
        val v = engine.peekSession(tabId)?.webView ?: return
        val until = android.os.SystemClock.uptimeMillis() + 1_000
        fun send() {
            if (!v.isAttachedToWindow) return
            if (!v.hasWindowFocus() && android.os.SystemClock.uptimeMillis() < until) { v.postDelayed({ send() }, 16); return }
            if (!pageHasKeyboard(v)) requestPageFocus(v)
            v.post {
                val now = android.os.SystemClock.uptimeMillis()
                val ctrl = android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON
                for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
                    v.dispatchKeyEvent(android.view.KeyEvent(now, now, action, keyCode, 0, ctrl))
                }
            }
        }
        v.post { send() }
    }

    /**
     * Focuses [v], or, if it has no size yet, once a layout gives it one: Android drops a focus
     * request for a view without a size, and a page can be laid out empty before its first real
     * layout (PageContainer).
     */
    private fun requestFocusWhenSized(v: android.view.View) {
        if (v.requestFocus() || (v.width > 0 && v.height > 0)) return
        val until = android.os.SystemClock.uptimeMillis() + PAGE_FOCUS_MS
        v.addOnLayoutChangeListener(object : android.view.View.OnLayoutChangeListener {
            override fun onLayoutChange(view: android.view.View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (r <= l || b <= t) return
                view.removeOnLayoutChangeListener(this)
                if (view.isAttachedToWindow && android.os.SystemClock.uptimeMillis() < until) view.requestFocus()
            }
        })
    }

    /** New-tab palette commit: reuse the empty Start Page tab when there is one. */
    fun openFromNewTab(input: String, where: OpenIn) {
        val sel = store.current.tab(selectedTabId())
        if (where == OpenIn.CURRENT && sel != null && sel.url == Urls.NEW_TAB && !engine.isLoaded(sel.id)) {
            val url = Urls.fixup(input, searchTemplate())
            palette = null
            if (Urls.isExternalScheme(url)) { openInApp(url); return }
            if (openPairing(url)) return
            closePeek()
            store.updateTab(sel.id) { it.copy(url = url) }
            engine.session(sel.id).url = url
            engine.load(sel.id, url, activity)
            return
        }
        open(input, if (where == OpenIn.CURRENT) OpenIn.NEW_TAB else where)
    }

    fun openNew(url: String, space: Space = currentSpace(), select: Boolean = true, opener: String? = null): Tab {
        if (customTab != null) {
            // New-tab links inside a Custom Tab stack on top of it, like pop-ups.
            val tab = store.openTab(space.id, url, TabKind.TEMP, openerId = opener, hidden = true)
            showOpened(tab.id)
            customTabStack += tab.id
            return tab
        }
        val settings = app.settings.current
        val tab = store.openTab(space.id, url, TabKind.TEMP, openerId = opener, atTop = settings.newTabsAtTop)
        if (select) showOpened(tab.id) else notice = Notice("Opened in background", "Show") { showOpened(tab.id) }
        return tab
    }

    /**
     * Shows a tab that a page opened. Opened from the Peek, it would be behind it, and closing the Peek would take
     * away the page a sign-in pop-up reports to: the Peek's page becomes a tab first (the new tab's opener).
     */
    private fun showOpened(tabId: String) {
        val opener = peek?.session?.tabId
        if (opener != null && store.current.tab(tabId)?.openerId == opener) {
            promotePeek()
            if (customTab != null) {
                // Under the new page in a Custom Tab's stack, as the pages it opens itself.
                store.updateTab(opener) { it.copy(hidden = true) }
                customTabStack += opener
            }
        }
        select(tabId)
    }

    /** Hands an app link (mailto:, tel:, intent:, market:…) to its app: a tab can't load it. */
    fun openInApp(url: String) {
        if (!engine.openExternal(focusedTabId(), url, activity)) notice = Notice("No app can open this link")
    }

    fun peekUrl(url: String, source: TabSession?) {
        if (Urls.isExternalScheme(url)) { openInApp(url); return }
        val space = source?.let { store.current.space(store.current.tab(it.tabId)?.spaceId) } ?: currentSpace()
        val host = activity ?: return
        peek?.let { engine.discardPeek(it.session.tabId) }
        val s = engine.createPeek(space.id, url, host)
        peek = PeekState(s, source?.tabId, space.id)
    }

    fun closePeek() {
        val p = peek ?: return
        // A Peek that had the keyboard hands it back to the page under it (Escape, then Space scrolls
        // that page), not to whatever view Android picks when the Peek's page goes.
        val hadKeyboard = p.session.webView?.let(pageHasKeyboard) == true
        engine.discardPeek(p.session.tabId)
        peek = null
        if (hadKeyboard) focusPage()
    }

    /** Whether the open Peek must not stay attached in [s]'s current lock/private context. */
    internal fun peekHidden(s: SessionState = store.current): Boolean {
        val p = peek ?: return false
        val current = currentSpace(s)
        val origin = s.space(p.spaceId)
        return app.isLocked(current, s) || origin?.isPrivate != current.isPrivate || hidesPagesOf(origin, s)
    }

    /** Ordinary Space switches keep a Peek for its page's background links; lock/private boundaries do not. */
    internal fun closePeekAtBoundary(s: SessionState = store.current) {
        if (peekHidden(s)) closePeek()
    }

    /**
     * "Go back" on a notice in the Peek (a blocked page, or a site that only works over HTTP): to the page
     * the Peek was on. A Peek that opened straight at that address has none and closes.
     */
    fun leavePeekNotice() {
        val p = peek ?: return
        val failed = when (val e = p.session.error) {
            is app.strata.browser.engine.PageError.Blocked -> e.url
            is app.strata.browser.engine.PageError.Insecure -> e.url
            else -> null
        }
        val page = p.session.webView
        val shown = page?.copyBackForwardList()?.currentItem?.url
        // The failed address itself, opened over https:// or not, isn't a page to go back to.
        val onlyFailed = shown == null || (!page.canGoBack() && shown.substringAfter("://") == failed?.substringAfter("://"))
        if (onlyFailed) closePeek() else engine.leaveBlocked(p.session.tabId)
    }

    fun promotePeek(spaceId: String? = null) {
        val p = peek ?: return
        val hadKeyboard = p.session.webView?.let(pageHasKeyboard) == true
        val id = engine.promotePeek(p.session.tabId, spaceId ?: p.spaceId)
        peek = null
        if (id != null) {
            val tab = store.current.tab(id)
            if (tab != null && tab.spaceId != currentSpace().id) switchSpace(tab.spaceId)
            select(id)
            // Moved into the page area as a tab, the page keeps the keyboard it had in the Peek.
            if (hadKeyboard) focusPage()
        }
    }

    fun onTabOpenedFromPage(tabId: String, background: Boolean) {
        if (customTab != null) {
            store.updateTab(tabId) { it.copy(hidden = true) }
            showOpened(tabId)
            customTabStack += tabId
            return
        }
        if (!background) showOpened(tabId)
        else notice = Notice("Opened in background", "Show") { showOpened(tabId) }
    }

    // ---- Closing --------------------------------------------------------------------------

    fun close(tabId: String, archive: Boolean = true) {
        val s = store.current
        val tab = s.tab(tabId) ?: return
        val wasSelected = selectedTabId(tab.spaceId) == tabId || focusedTabId() == tabId
        val order = orderedTabs(tab.spaceId).map { it.id }
        val idx = order.indexOf(tabId)
        // Closing a card of a Split View keeps the rest of the split on screen: the card that
        // takes its place, else the one before it.
        val cards = s.split(tab.splitGroupId)?.tabIds.orEmpty()
        fun partner(): String? {
            val left = cards.filter { it != tabId && store.current.tab(it) != null }
            return left.getOrNull(cards.indexOf(tabId).coerceAtMost(left.lastIndex))
        }
        if (tab.kind == TabKind.TEMP) {
            // For Undo: a folder of open tabs goes with its last tab.
            val folders = folderChains(s, listOf(tab))
            if (archive) app.closeTab(tabId) else {
                engine.close(tabId)
                store.closeTab(tabId, archiveIt = false)
            }
            val sibling = if (wasSelected) partner() else null
            if (sibling != null) select(sibling, keepTabList = true)
            else if (wasSelected) {
                val opener = tab.openerId?.let { store.current.tab(it) }
                val candidates = orderedTabs(tab.spaceId).filter { it.kind == TabKind.TEMP }
                val next = opener?.takeIf { it.spaceId == tab.spaceId }
                    ?: candidates.getOrNull(candidates.indexOfFirst { o -> order.indexOf(o.id) > idx }.takeIf { it >= 0 } ?: candidates.lastIndex)
                if (next != null) select(next.id, keepTabList = true) else store.clearSelection(windowId, tab.spaceId)
            }
            if (archive) notice = Notice("Tab archived", "Undo", restoresTabs = true) { undoDelete(tab, folders, wasSelected) }
        } else {
            // Pins and saved tabs unload and return to their home URL (and leave a split they were in).
            app.closeTab(tabId)
            val sibling = if (wasSelected) partner() else null
            if (sibling != null) { store.removeFromSplit(tabId); select(sibling, keepTabList = true) }
            else if (wasSelected) store.clearSelection(windowId, tab.spaceId)
        }
    }

    /**
     * A page closed itself (window.close): a pop-up that finished (Sign in with Google, PayPal)
     * goes, unarchived, and its opener is shown again.
     */
    fun onPageClosedItself(tabId: String) {
        if (peek?.session?.tabId == tabId) { closePeek(); return }
        val tab = store.current.tab(tabId)
        // Custom Tab pages leave its stack; pins and saved tabs go back to their home page.
        if (tab == null || tab.hidden || tab.kind != TabKind.TEMP) { app.closeTab(tabId); return }
        close(tabId, archive = tab.openerId?.let { store.current.tab(it) } == null)
    }

    /** F12 / Ctrl+Shift+I / Page Actions: the in-page developer tools on or off. [panel]: open that one (on). */
    fun toggleDevTools(panel: String? = null) {
        val id = focusedTabId() ?: return
        val on = engine.session(id).devTools
        engine.setDevTools(id, open = !on || panel != null, panel = panel)
    }

    /** Right click > Inspect: the developer tools on Elements, with the element under the click selected. */
    fun inspectElement(tabId: String? = focusedTabId()) {
        val id = tabId ?: return
        engine.setDevTools(id, open = true, panel = "elements", inspect = true)
    }

    /** Ctrl+W. On a pinned tab: reset it to its pinned address and stay on it (as Zen does). */
    fun closeFocused() {
        peek?.let { closePeek(); return }
        if (reader != null) { reader = null; return }
        // A Custom Tab's page leaves the stack (the last one closes the Custom Tab), and never goes to the Archive.
        if (customTab != null) { customTabStack.lastOrNull()?.let(::closeCustomTabPage); return }
        val id = focusedTabId() ?: return
        val tab = store.current.tab(id)
        if (tab?.kind == TabKind.PIN && tab.homeUrl != null) {
            resetPinnedTab(id)
            return
        }
        close(id)
    }

    fun unload(tabId: String) {
        // An unloaded tab that stayed on screen would just load again, so show the Start Page.
        val tab = store.current.tab(tabId)
        if (tab != null && selectedTabId(tab.spaceId) == tabId) store.clearSelection(windowId, tab.spaceId)
        engine.unload(tabId)
    }

    fun delete(tabId: String) {
        val tab = store.current.tab(tabId) ?: return
        val folders = folderChains(store.current, listOf(tab))
        val wasSelected = selectedTabId() == tabId
        app.deleteTab(tabId)
        if (wasSelected) store.clearSelection(windowId, currentSpace().id)
        notice = Notice("Tab deleted", "Undo", restoresTabs = true) { undoDelete(tab, folders, wasSelected) }
    }

    /** The folders [tabs] are in, up to the top level: Undo brings back those that emptied away. */
    private fun folderChains(s: SessionState, tabs: List<Tab>): List<Folder> =
        tabs.flatMap { t -> generateSequence(s.folder(t.folderId)) { s.folder(it.parentId) }.toList() }.distinctBy { it.id }

    /** Puts a closed or deleted tab back as it was: a pin stays a pin, with its home address, folder and place. */
    private fun undoDelete(tab: Tab, folders: List<Folder>, select: Boolean) {
        if (store.current.space(tab.spaceId) == null) return
        store.update { st ->
            if (st.tab(tab.id) != null) return@update st
            val all = st.folders + folders.filter { st.folder(it.id) == null }
            st.copy(folders = all, tabs = st.tabs + tab.copy(splitGroupId = null, folderId = tab.folderId?.takeIf { id -> all.any { it.id == id } }))
        }
        app.history.removeArchived(tab.id)
        if (select && tab.spaceId == currentSpace().id) select(tab.id, keepTabList = true)
    }

    fun reopenClosed() {
        val space = currentSpace()
        scope.launch { withContext(Dispatchers.IO) { app.history.lastArchived(space.id) }?.let { restoreArchived(it) } }
    }

    /** An Archive row, looked up off the main thread (the Archive can hold many thousands). */
    fun restoreArchived(id: String) {
        scope.launch { withContext(Dispatchers.IO) { app.history.archivedById(id) }?.let { restoreArchived(it) } }
    }

    private fun restoreArchived(item: app.strata.browser.data.ArchivedTab) {
        val space = store.current.space(item.spaceId) ?: currentSpace()
        val tab = store.openTab(space.id, item.url, TabKind.TEMP, title = item.title, nextToOpener = false)
        app.history.removeArchived(item.id)
        if (space.id != currentSpace().id) switchSpace(space.id)
        select(tab.id)
    }

    /** Archives every current tab except the shown one (and its split partners). */
    // ---- Tidy ------------------------------------------------------------------------------

    /** Tidy is working out groups (the button says so and can't be pressed again). */
    var tidying by mutableStateOf(false)
        private set

    /** Open tabs of a Space not in a folder or Split View: what Tidy files (Start Pages left out). */
    fun looseTabs(spaceId: String, s: SessionState = store.current): List<Tab> =
        s.tabsIn(spaceId).filter { it.kind == TabKind.TEMP && it.folderId == null && it.splitGroupId == null && Urls.isHttp(it.url) }

    /** Tidy is on, has its model, and the Space (never Private) has enough loose tabs. */
    fun canTidy(spaceId: String, s: SessionState = store.current): Boolean =
        app.settings.current.tidy && app.tidyAvailable && s.space(spaceId)?.isPrivate == false &&
            looseTabs(spaceId, s).size >= Tidy.MIN_TABS

    private fun tidyItem(t: Tab): Tidy.Item {
        val session = engine.peekSession(t.id)
        val title = session?.title?.takeIf { it.isNotBlank() } ?: t.displayTitle
        return Tidy.Item(t.id, title, t.url, session?.description)
    }

    /**
     * Files the Space's loose open tabs into folders by topic, on the device (Settings > Tabs >
     * Tidy). Folders Tidy made before take tabs that fit them; folders the user made are left
     * alone. A notice offers Undo.
     */
    fun tidy(spaceId: String = currentSpace().id) {
        if (tidying) return
        val s = store.current
        val space = s.space(spaceId) ?: return
        if (space.isPrivate || !app.settings.current.tidy) return
        val loose = looseTabs(spaceId, s).map(::tidyItem)
        if (loose.isEmpty()) return
        val mine = s.folders.filter { it.spaceId == spaceId && it.tidy && !it.saved }
        val existing = mine.map { f -> Tidy.Existing(f.id, f.name, s.tabs.filter { it.folderId == f.id }.map(::tidyItem)) }
            .filter { it.members.isNotEmpty() }
        val taken = s.folders.filter { it.spaceId == spaceId && !it.tidy }.map { it.name }.toSet()
        tidying = true
        scope.launch {
            val groups = withContext(Dispatchers.Default) {
                app.tidyModel()?.let { model -> Tidy.plan(model::embed, loose, existing, taken) }
            }
            tidying = false
            if (groups == null) { notice = Notice("Tidy isn't available"); return@launch }
            val change = store.tidyTabs(spaceId, groups)
            if (change == null) { notice = Notice("No tabs belong together yet"); return@launch }
            val folders = store.current.tabs.filter { it.id in change.moved }.mapNotNull { it.folderId }.toSet().size
            val tabs = change.moved.size
            notice = Notice("Tidied $tabs ${if (tabs == 1) "tab" else "tabs"} into $folders ${if (folders == 1) "folder" else "folders"}", "Undo") {
                store.undoTidy(change)
            }
        }
    }

    fun clearOtherTabs(spaceId: String = currentSpace().id, all: Boolean = false) {
        val s = store.current
        val keep = mutableSetOf<String>()
        if (!all) {
            selectedTabId(spaceId)?.let { sel ->
                keep += sel
                s.split(s.tab(sel)?.splitGroupId)?.tabIds?.let { keep += it }
            }
        }
        val victims = s.tabsIn(spaceId).filter { it.kind == TabKind.TEMP && it.id !in keep }
        if (victims.isEmpty()) return
        victims.forEach { t ->
            s.space(spaceId)?.takeIf { !it.isPrivate }?.let { app.history.archiveTab(t, it.storageId) }
            engine.close(t.id)
        }
        store.removeTabs(victims.map { it.id }.toSet())
        if (all) store.clearSelection(windowId, spaceId)
        noticeWithUndo("${victims.size} tabs cleared", s, victims)
    }

    // ---- Organizing -----------------------------------------------------------------------

    fun pin(tabId: String) = store.moveTab(tabId, TabKind.PIN, null)
    fun unpin(tabId: String) = store.moveTab(tabId, TabKind.SAVED, null)

    /**
     * Sets the address a pinned or saved tab opens and resets to, typed in by hand: for pages that
     * redirect straight to a generic sign-in page, whose own address is what's worth keeping. A
     * loaded tab stays on its page; an unloaded one opens the new address next time.
     */
    fun setTabHomeUrl(tabId: String, url: String) {
        val tab = store.current.tab(tabId) ?: return
        if (tab.kind == TabKind.TEMP) return
        store.setHomeUrl(tabId, url)
        if (!engine.isLoaded(tabId)) {
            store.updateTab(tabId) { it.copy(url = url) }
            engine.resetToHome(tabId)
        }
    }

    /** Zen's "Reset Pinned Tab": back to the pinned address, with its history cleared. */
    fun resetPinnedTab(tabId: String) {
        val home = store.current.tab(tabId)?.homeUrl ?: return
        store.updateTab(tabId) { it.copy(url = home) }
        engine.resetToHome(tabId)
    }
    fun save(tabId: String, folderId: String? = null) = store.moveTab(tabId, TabKind.SAVED, folderId)
    fun unsave(tabId: String) = store.moveTab(tabId, TabKind.TEMP, null)

    fun togglePin(tabId: String) {
        val tab = store.current.tab(tabId) ?: return
        if (tab.kind == TabKind.PIN) unpin(tabId) else pin(tabId)
    }

    fun moveToSpace(tabId: String, spaceId: String) {
        val tab = store.current.tab(tabId) ?: return
        if (tab.spaceId == spaceId) return
        val target = store.current.space(spaceId) ?: return
        val sourceSpace = store.current.space(tab.spaceId)
        val wasSelected = selectedTabId(tab.spaceId) == tabId
        // A different storage partition means the page must reload in the new profile. In or out of
        // Private, without its history: private pages never join a normal tab (or the disk).
        if (sourceSpace?.isPrivate == true || target.isPrivate) engine.unloadAndForget(tabId)
        else if (sourceSpace?.storageId != target.storageId) engine.unload(tabId)
        store.moveTab(tabId, if (tab.kind == TabKind.PIN) TabKind.PIN else tab.kind, null, spaceId = spaceId)
        if (wasSelected) {
            store.clearSelection(windowId, tab.spaceId)
            switchSpace(spaceId)
            select(tabId)
        }
    }

    fun newFolder(saved: Boolean, parentId: String? = null, withTab: String? = null): Folder {
        val f = store.createFolder(currentSpace().id, "New Folder", parentId, saved)
        withTab?.let { store.moveTab(it, if (saved) TabKind.SAVED else TabKind.TEMP, f.id) }
        renameTarget = MenuTarget.FolderItem(f.id)
        return f
    }

    fun moveToFolder(tabId: String, folderId: String?) {
        val folder = store.current.folder(folderId)
        val kind = when {
            folder == null -> store.current.tab(tabId)?.kind ?: TabKind.TEMP
            folder.saved -> TabKind.SAVED
            else -> TabKind.TEMP
        }
        store.moveTab(tabId, kind, folderId)
    }

    fun collapseAllFolders() {
        val spaceId = currentSpace().id
        store.update { s -> s.copy(folders = s.folders.map { if (it.spaceId == spaceId) it.copy(expanded = false) else it }) }
    }

    /** Whether [tabId]'s Split View has no room for another tab; says so. */
    private fun splitFull(tabId: String): Boolean {
        val group = store.current.split(store.current.tab(tabId)?.splitGroupId) ?: return false
        if (group.tabIds.size < 4) return false
        notice = Notice("Split View holds up to four tabs")
        return true
    }

    fun splitWith(a: String, other: String) {
        // Before anything moves: a full Split View stays as it is, and a tab already in it is only focused.
        store.current.split(store.current.tab(a)?.splitGroupId)?.takeIf { other in it.tabIds }?.let {
            select(a)
            store.focusInSplit(it.id, other)
            return
        }
        if (splitFull(a)) return
        val space = store.current.space(store.current.tab(a)?.spaceId)
        val tabB = store.current.tab(other) ?: return
        // A tab from another Space joins this one (reloading in its profile when they differ, as Move
        // to Space does). Into or out of Private a copy of its page opens instead: a normal tab is
        // never made private (and lost at the next start), and its page never keeps other cookies.
        val b = when {
            space == null || tabB.spaceId == space.id -> other
            space.isPrivate || store.current.space(tabB.spaceId)?.isPrivate == true ->
                store.openTab(space.id, tabB.url, TabKind.TEMP, title = tabB.title, openerId = a).id
            else -> other.also { moveToSpace(it, space.id) }
        }
        val s = store.current
        val existing = s.split(s.tab(a)?.splitGroupId)
        val group = if (existing != null && existing.tabIds.size < 4) {
            store.addToSplit(existing.id, b); store.current.split(store.current.tab(a)?.splitGroupId)
        } else store.createSplit(listOf(a, b))
        select(a)
        group?.let { store.focusInSplit(it.id, b) }
    }

    fun splitWithNext(tabId: String) {
        val tabs = orderedTabs()
        val idx = tabs.indexOfFirst { it.id == tabId }
        val next = tabs.getOrNull(idx + 1) ?: tabs.getOrNull(idx - 1) ?: return
        splitWith(tabId, next.id)
    }

    fun focusSplitCard(delta: Int) {
        val s = store.current
        val group = s.split(s.tab(selectedTabId())?.splitGroupId) ?: return
        val idx = group.tabIds.indexOf(focusedTabId())
        val next = group.tabIds[((idx + delta) % group.tabIds.size + group.tabIds.size) % group.tabIds.size]
        focusSplitTab(group.id, next)
    }

    /**
     * Focuses a Split View card. The ring, address field and page actions follow the store; the
     * keyboard follows here, so typing, Space, Page Down and Tab no longer go to the previous card.
     */
    fun focusSplitTab(groupId: String, tabId: String) {
        store.focusInSplit(groupId, tabId)
        // Not from under the palette, find bar or a sheet, which keep the keyboard while they're open.
        val covered = palette != null || findOpen || peek != null || reader != null || siteControls || studioSpaceId != null || syncDialog || windowsDialog
        if (!covered) engine.peekSession(tabId)?.webView?.let { v -> v.post { if (v.isAttachedToWindow) v.requestFocus() } }
    }

    /** Moves a Split View card (the focused one by default) left or right. */
    fun moveSplitCard(delta: Int, tabId: String? = focusedTabId()) {
        val s = store.current
        val focused = tabId ?: return
        val group = s.split(s.tab(focused)?.splitGroupId) ?: return
        val ids = group.tabIds.toMutableList()
        val idx = ids.indexOf(focused)
        val to = (idx + delta).coerceIn(0, ids.lastIndex)
        if (idx == to) return
        ids.removeAt(idx); ids.add(to, focused)
        store.setSplitOrder(group.id, ids)
    }

    fun separateSplit() {
        val s = store.current
        s.split(s.tab(selectedTabId())?.splitGroupId)?.let { store.dissolveSplit(it.id) }
    }

    // ---- Page actions ---------------------------------------------------------------------

    /**
     * Back (toolbar, trackpad swipe): through the page's history, then, on the
     * first page of a tab a link opened, to the tab that opened it (this one closes), as system Back.
     */
    fun back(tabId: String? = focusedTabId()) {
        val id = tabId ?: return
        if (engine.canGoBack(id)) { engine.goBack(id); return }
        backToOpener(id)
    }

    /**
     * "Go back" on a notice over the page (blocked, no working HTTPS): to the page the tab was on.
     * When the tab never showed one: to the tab that opened it, or out of the Custom Tab, as Back.
     */
    fun leaveNotice(tabId: String) {
        if (!engine.canGoBack(tabId)) {
            if (customTab != null) {
                if (customTabStack.size > 1) closeCustomTabPage(tabId) else activity?.finish()
                return
            }
            if (backToOpener(tabId)) return
        }
        engine.leaveBlocked(tabId)
    }

    /** The tab is an open tab a link opened, and the tab that opened it is still there. */
    fun returnsToOpener(tabId: String?, s: SessionState = store.current): Boolean {
        val tab = s.tab(tabId) ?: return false
        return customTab == null && tab.kind == TabKind.TEMP && tab.openerId != null && s.tab(tab.openerId) != null
    }

    private fun backToOpener(tabId: String): Boolean {
        if (!returnsToOpener(tabId)) return false
        val opener = store.current.tab(tabId)?.openerId ?: return false
        close(tabId)
        select(opener)
        return true
    }
    fun forward() { focusedTabId()?.let { engine.goForward(it) } }
    fun reload(bypass: Boolean = false) { focusedTabId()?.let { engine.reload(it, bypass) } }
    fun stop() { focusedTabId()?.let { engine.stop(it) } }

    // ---- Custom Tabs ------------------------------------------------------------------------

    /** Closes the top page of a Custom Tab (a pop-up or new-tab link) and shows the one below. */
    fun closeCustomTabPage(tabId: String) {
        engine.close(tabId)
        store.removeTabs(setOf(tabId))
        customTabStack.remove(tabId)
        customTabStack.lastOrNull()?.let { select(it) } ?: activity?.finish()
    }

    /** Pages that closed themselves (window.close) leave the stack; an empty Custom Tab closes. */
    fun syncCustomTabStack(state: SessionState = store.current) {
        if (customTab == null) return
        val gone = customTabStack.filter { state.tab(it) == null }
        if (gone.isEmpty()) return
        customTabStack.removeAll(gone)
        val top = customTabStack.lastOrNull() ?: run { activity?.finish(); return }
        if (selectedTabId() != top) select(top)
    }

    /** "Open in Strata": the Custom Tab's pages become ordinary tabs, shown in the main window. */
    fun openCustomTabInBrowser() {
        val top = customTabStack.lastOrNull() ?: return
        customTabStack.forEach { id -> store.updateTab(id) { it.copy(hidden = false) } }
        customTabStack.clear()
        activity?.showTabInMainWindow(top)
    }

    fun exitFullscreen(s: TabSession) {
        s.fullscreenCallback?.onCustomViewHidden()
        s.fullscreenView = null
    }

    /** Back for the system back gesture/button. Returns false when nothing could go back. */
    fun handleBack(): Boolean {
        // Fullscreen covers everything else (a Peek's too): leave it first.
        fullscreenSession()?.let { exitFullscreen(it); return true }
        when {
            // The sign-in sheet covers the tabs (its own page history goes back first, in SyncDialog).
            syncDialog -> { syncDialog = false; syncPairingUrl = null; return true }
            peek != null -> { closePeek(); return true }
            contextMenu != null -> { contextMenu = null; return true }
            palette != null -> { palette = null; return true }
            reader != null -> { reader = null; return true }
            siteControls -> { siteControls = false; return true }
            utility != null && sidebarShown -> { utility = null; return true }
            studioSpaceId != null -> { studioSpaceId = null; return true }
            findOpen -> { closeFind(); return true }
            floatingSidebar -> { hideFloatingSidebar(); return true }
            windowsDialog -> { windowsDialog = false; return true }
            compact && tabViewer -> { tabViewer = false; return true }
        }
        val s = focusedSession() ?: return false
        if (s.webView != null && engine.canGoBack(s.tabId)) { engine.goBack(s.tabId); return true }
        if (customTab != null) {
            if (customTabStack.size > 1) { closeCustomTabPage(customTabStack.last()); return true }
            return false // the Custom Tab closes
        }
        if (backToOpener(s.tabId)) return true
        return false
    }

    /** Counts Ctrl+F: with the find bar already open, its field takes the keyboard back, its text selected. */
    var findRequest by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    fun openFind() { findOpen = true; findRequest++ }
    fun closeFind() {
        findOpen = false
        focusedTabId()?.let { engine.find(it, null) }
    }

    fun zoom(delta: Int) {
        val id = focusedTabId() ?: return
        val steps = ZOOM_STEPS
        val current = engine.session(id).zoom
        val next = when {
            delta == 0 -> app.settings.current.defaultZoom
            delta > 0 -> steps.firstOrNull { it > current } ?: steps.last()
            else -> steps.lastOrNull { it < current } ?: steps.first()
        }
        engine.setZoom(id, next)
    }

    fun copyLink(markdown: Boolean = false, tabId: String? = focusedTabId()) {
        val s = tabId?.let { engine.session(it) } ?: return
        val url = s.url
        val text = if (markdown) Urls.markdownLink(s.title, url) else url
        copy(text, if (markdown) "Copied as Markdown" else "Link copied")
    }

    fun copy(text: String, message: String = "Copied") {
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Strata", text))
        notice = Notice(message)
    }

    fun share(url: String? = focusedSession()?.url, title: String? = focusedSession()?.title) {
        url ?: return
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url).putExtra(Intent.EXTRA_SUBJECT, title)
        activity?.startActivity(Intent.createChooser(intent, null))
    }

    /** Prints a tab's page: the focused one, or the one whose own Print button was pressed. */
    fun print(tabId: String? = focusedTabId()) {
        val s = tabId?.let { engine.session(it) } ?: return
        val wv = s.webView ?: return
        val act = activity ?: return
        val pm = act.getSystemService(Context.PRINT_SERVICE) as PrintManager
        val name = s.title.ifBlank { "Page" }
        pm.print(name, wv.createPrintDocumentAdapter(name), PrintAttributes.Builder().build())
    }

    /** Download Linked File and Save Image: with [space]'s sign-ins, from the page at [referer]. */
    fun downloadPicked(url: String, space: Space, userAgent: String?, referer: String?, tabId: String?, image: Boolean = false) =
        engine.withDownloadPermission(activity) {
            app.downloads.startPicked(url, userAgent, Profiles.cookieManager(space), referer, space.storageId, tabId, image)
        }

    /** Prints a document a page handed over (a frame's, or one it wrote into a pop-up) instead of the tab. */
    fun printDocument(tabId: String, html: String, baseUrl: String?, title: String) {
        val act = activity ?: return
        val name = title.ifBlank { engine.session(tabId).title }.ifBlank { "Page" }
        engine.openForPrinting(tabId, act, html, baseUrl) { wv ->
            val page = wv.createPrintDocumentAdapter(name)
            // The document lives until the print dialog is done with it.
            val adapter = object : android.print.PrintDocumentAdapter() {
                override fun onStart() = page.onStart()
                override fun onLayout(
                    old: PrintAttributes?, new: PrintAttributes?, cancel: android.os.CancellationSignal?, callback: LayoutResultCallback?, extras: android.os.Bundle?,
                ) = page.onLayout(old, new, cancel, callback, extras)
                override fun onWrite(
                    pages: Array<out android.print.PageRange>?, to: android.os.ParcelFileDescriptor?, cancel: android.os.CancellationSignal?, callback: WriteResultCallback?,
                ) = page.onWrite(pages, to, cancel, callback)
                override fun onFinish() { page.onFinish(); wv.destroy() }
            }
            val pm = act.getSystemService(Context.PRINT_SERVICE) as PrintManager
            runCatching { pm.print(name, adapter, PrintAttributes.Builder().build()) }.onFailure { wv.destroy() } // the window closed meanwhile
        }
    }

    fun saveWebArchive() = engine.withDownloadPermission(activity) { writeWebArchive() }

    private fun writeWebArchive() {
        val s = focusedSession() ?: return
        val wv = s.webView ?: return
        val storageId = (store.current.space(store.current.tab(s.tabId)?.spaceId) ?: currentSpace()).storageId
        val name = (s.title.ifBlank { Urls.displayHost(s.url) }).replace(Regex("[^A-Za-z0-9 ._-]"), "_").take(60) + ".mht"
        // WebView writes it to a file of its own; that one goes once it is in Downloads.
        val file = java.io.File(java.io.File(app.cacheDir, StrataApp.ARCHIVES).apply { mkdirs() }, "${app.newTabId()}.mht")
        wv.saveWebArchive(file.absolutePath, false) { path ->
            if (path == null) { notice = Notice("Couldn't save this page"); return@saveWebArchive }
            scope.launch(Dispatchers.IO) {
                try {
                    val bytes = runCatching { file.readBytes() }.getOrNull()
                    if (bytes != null) app.downloads.saveBytes(bytes, name, "multipart/related", s.tabId, storageId)
                    else withContext(Dispatchers.Main) { notice = Notice("Couldn't save this page") }
                } finally {
                    file.delete()
                }
            }
        }
    }

    fun toggleReader() {
        if (reader != null) { reader = null; return }
        val id = focusedTabId() ?: return
        engine.runReader(id) { raw ->
            if (raw == null) { notice = Notice("Reader isn't available for this page"); return@runReader }
            val json = runCatching {
                // evaluateJavascript returns a JSON-encoded string literal.
                val unquoted = org.json.JSONTokener(raw).nextValue() as? String ?: return@runReader
                org.json.JSONObject(unquoted)
            }.getOrNull() ?: return@runReader
            reader = ReaderContent(
                id, json.optString("title"), json.optString("byline").takeIf { it.isNotBlank() && it != "null" },
                json.optString("content"), json.optString("site").takeIf { it.isNotBlank() && it != "null" },
            )
        }
    }

    fun toggleDesktop() { focusedTabId()?.let { engine.toggleDesktop(it) } }

    /** Site Controls: identify as WebView (for a site whose security check keeps coming back) or as Chrome again. */
    fun toggleNativeIdentity() { focusedTabId()?.let { engine.setNativeIdentity(it, !engine.nativeIdentityOn(it)) } }

    /** Interim translation: the page through Google Translate's web proxy, into the system language. */
    fun translatePage() {
        val s = focusedSession() ?: return
        if (!Urls.isHttp(s.url)) return
        val lang = java.util.Locale.getDefault().language.ifBlank { "en" }
        val url = "https://translate.google.com/translate?sl=auto&tl=$lang&u=" + android.net.Uri.encode(s.url)
        engine.load(s.tabId, url, activity)
    }

    fun blockElement() {
        siteControls = false
        focusedTabId()?.let { id -> engine.startElementPicker(id) { notice = Notice("Block Element doesn't work on this page") } }
    }

    fun onElementPicked(selector: String, host: String, tabId: String) {
        // The picker has hidden it in the page already. A rule would leave a private site's name in Settings.
        if (engine.isPrivate(tabId)) { notice = Notice("Element hidden until this page reloads"); return }
        app.blocker.addCustomFilter("$host##$selector")
        notice = Notice("Element hidden on $host")
    }

    fun siteBlockingEnabled(): Boolean {
        val id = focusedTabId() ?: return false
        return engine.levelFor(id, engine.session(id).url) != BlockingLevel.OFF
    }

    fun toggleSiteBlocking() {
        val id = focusedTabId() ?: return
        val s = engine.session(id)
        val host = Urls.host(s.url) ?: return
        val space = currentSpace()
        val off = app.history.siteSettings(space.storageId, host)["blocking"] == "off"
        app.history.setSiteSetting(space.storageId, host, "blocking", if (off) null else "off")
        engine.reload(id)
    }

    /** Site Controls' "Allow" for a blocked pop-up: pop-ups are allowed for the site, and the page reloads to retry. */
    fun allowPopups(tabId: String) {
        val s = engine.session(tabId)
        val host = Urls.host(s.url) ?: return
        val space = store.current.space(store.current.tab(tabId)?.spaceId) ?: currentSpace()
        app.history.setSiteSetting(space.storageId, host, "popups", "allow")
        engine.reload(tabId)
    }

    fun clearSiteData() {
        val s = focusedSession() ?: return
        val host = Urls.host(s.url) ?: return
        val space = currentSpace()
        // Client certificates picked for sites are asked for again.
        runCatching { android.webkit.WebView.clearClientCertPreferences(null) }
        // The page's own copy too (sessionStorage belongs to the tab).
        app.engine.evaluate(
            s.tabId,
            "try{localStorage.clear();sessionStorage.clear();indexedDB.databases&&indexedDB.databases().then(d=>d.forEach(x=>indexedDB.deleteDatabase(x.name)))}catch(e){}" +
                "try{self.caches&&caches.keys().then(k=>k.forEach(x=>caches.delete(x)))}catch(e){}" +
                "try{navigator.serviceWorker&&navigator.serviceWorker.getRegistrations().then(r=>r.forEach(x=>x.unregister()))}catch(e){}",
        )
        fun cleared(text: String) {
            notice = Notice(text)
            if (store.current.tab(s.tabId) != null) engine.reload(s.tabId)
        }
        if (Profiles.clearSite(space, s.url) { site -> cleared("Cookies and site data cleared for " + if (site == host) host else "all of $site") }) return
        Profiles.expireCookies(Profiles.cookieManager(space), s.url)
        cleared("Cookies cleared for $host")
    }

    // ---- Private browsing & windows ------------------------------------------------------

    fun isPrivate(): Boolean = currentSpace().isPrivate

    /**
     * Whether this window must not name [space]'s pages (media bars, All Windows): a locked Space's, or
     * private ones seen from outside private browsing.
     */
    fun hidesPagesOf(space: Space?, s: SessionState = store.current): Boolean =
        space != null && (app.isLocked(space, s) || (space.isPrivate && !currentSpace(s).isPrivate))

    fun togglePrivate(openStartPage: Boolean = true) {
        val w = window()
        if (isPrivate()) {
            val back = w.beforePrivateSpaceId?.takeIf { store.current.space(it) != null }
                ?: store.current.orderedSpaces().first { !it.isPrivate }.id
            store.updateWindow(windowId) { it.copy(spaceId = back, beforePrivateSpaceId = null) }
        } else {
            val sp = app.privateSpace()
            // Nothing to protect yet: no lock screen over the first private tab while it's being typed.
            if (store.current.tabsIn(sp.id).isEmpty()) app.unlock(sp)
            store.updateWindow(windowId) { it.copy(beforePrivateSpaceId = currentSpace().id, spaceId = sp.id) }
            if (openStartPage && store.current.tabsIn(sp.id).isEmpty()) newTab()
        }
        closePeekAtBoundary()
    }

    fun newWindow(blank: Boolean = false, privateWindow: Boolean = false) {
        activity?.openWindow(null, blank, privateWindow)
    }

    /** [hint]: explain how to get the sidebar back (the toggle was tapped, not a keyboard shortcut). */
    fun toggleSidebar(hint: Boolean = false) {
        if (compact) { tabViewer = !tabViewer; return }
        val w = window()
        // Floating over a narrow window and put away: show it again rather than hiding it for good.
        if (w.sidebarVisible && sidebarOverlaysPage && overlayDismissed && !floatingSidebar) { overlayDismissed = false; return }
        if (w.sidebarVisible) {
            store.updateWindow(windowId) { it.copy(sidebarVisible = false) }
            if (hint) {
                val edge = if (app.settings.current.sidebarEdge == SidebarEdge.LEFT) "left" else "right"
                notice = Notice("Sidebar hidden. Tap or swipe the handle on the $edge edge to show it.", "Undo") {
                    store.updateWindow(windowId) { it.copy(sidebarVisible = true) }
                }
            }
        } else {
            hideFloatingSidebar()
            store.updateWindow(windowId) { it.copy(sidebarVisible = true) }
        }
    }

    fun showFloatingSidebar(sticky: Boolean) {
        floatingSidebar = true
        floatingSticky = sticky
    }

    fun hideFloatingSidebar() {
        floatingSidebar = false
        floatingSticky = false
        if (sidebarOverlaysPage) overlayDismissed = true
    }

    fun toast(text: String) {
        Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
    }

    fun dispose() {
        peek?.let { engine.discardPeek(it.session.tabId) }
    }

    companion object {
        val ZOOM_STEPS = listOf(50, 67, 80, 90, 100, 110, 125, 150, 175, 200, 250, 300)
        private const val PAGE_FOCUS_MS = 5_000L
    }
}

/**
 * The focused tab's session for a composable. [WindowController.focusedSession] reads the newest
 * store value without subscribing, so a composable using it keeps showing the old tab when the
 * selection changes some other way (a tab closing, a swipe) until something else redraws it.
 */
@androidx.compose.runtime.Composable
fun focusedSessionState(c: WindowController): app.strata.browser.engine.TabSession? {
    val state = c.store.state.collectAsState().value
    return c.focusedTabId(state)?.let { c.engine.session(it) }
}
