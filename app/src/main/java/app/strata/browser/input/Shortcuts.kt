package app.strata.browser.input

import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.Utility
import app.strata.browser.ui.WindowController

/**
 * Hardware keyboard shortcuts. Crest's ⌘ maps to Ctrl, ⌥ to Alt; Space selection uses Alt+1…9
 * because Ctrl+1…9 selects tabs.
 */
object Shortcuts {
    /** [active]: whether the shortcut applies right now; when it doesn't, the key goes on to the focused view. */
    internal data class Binding(val label: String, val key: Int, val ctrl: Boolean = true, val shift: Boolean = false, val alt: Boolean = false, val active: (WindowController) -> Boolean = { true }, val run: (WindowController) -> Unit)

    /** Split View keys share Ctrl+Shift+←/→ with word selection in text fields: only taken in a split. */
    private fun inSplit(c: WindowController): Boolean = c.store.current.let { s -> s.split(s.tab(c.selectedTabId())?.splitGroupId) != null }

    /** The same keys while text is being edited (a field, or the page's own) select by word, in a split too. */
    private fun canMoveCard(c: WindowController): Boolean = inSplit(c) && c.activity?.window?.currentFocus?.onCheckIsTextEditor() != true

    /**
     * Keys that act on the page (find, zoom, reload, print) wait while Reader, Peek, Studio or All
     * Windows covers it: Ctrl+F used to focus a find field hidden under the Reader, searching the
     * page behind it.
     */
    private fun pageShown(c: WindowController): Boolean = c.reader == null && c.peek == null && c.studioSpaceId == null && !c.windowsDialog

    /**
     * What still works while the Space (or private browsing) is locked: leaving it, and what doesn't
     * touch its tabs. The page under the lock screen stays loaded, so Ctrl+P printed it, Ctrl+Shift+C
     * copied its address and Ctrl+W closed it.
     */
    private val whileLocked = setOf("New Window", "Private Browsing", "Previous Space", "Next Space", "Settings")

    /**
     * A Custom Tab shows only the pages of the link an app opened: just the keys that act on them. The
     * others would replace the app's page with one of the browser's tabs, or clear tabs nobody sees there.
     */
    private val inCustomTab = setOf(
        "Back", "Forward", "Reload Page", "Reload from Origin", "Stop Loading", "Find in Page", "Find Next", "Find Previous",
        "Zoom In", "Zoom Out", "Actual Size", "Print", "Copy Page Link", "Copy Link as Markdown",
        "Developer Tools", "JavaScript Console", "Inspect Elements", "Close Tab",
    )

    /**
     * Keys a page never gets first: tabs, windows, the address, Spaces, Split View and zoom. WebView zooms
     * on Ctrl +, - and 0 by itself, and moves the focus out of the page for arrows the page doesn't use, so
     * those can't wait for it either. Every other shortcut is the page's first, as in Chrome: Ctrl+S saves
     * in a web editor, and hides the sidebar where the page has no use for it.
     */
    private val browserKeys = setOf(
        KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_L,
        KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD,
        KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT, KeyEvent.KEYCODE_0,
    )

    internal val bindings = listOf(
        Binding("New Tab", KeyEvent.KEYCODE_T) { it.newTab() },
        Binding("New Window", KeyEvent.KEYCODE_N) { it.newWindow() },
        Binding("Private Browsing", KeyEvent.KEYCODE_N, shift = true) { it.togglePrivate() },
        // With several tabs picked (Ctrl/Shift-click), closes them all.
        Binding("Close Tab", KeyEvent.KEYCODE_W) { if (it.multiSelection.size > 1) it.closePicked() else it.closeFocused() },
        // While a "tabs cleared" (or tab closed) notice shows, its Undo: the whole set comes back where it was.
        Binding("Reopen Closed Tab", KeyEvent.KEYCODE_T, shift = true) { c ->
            val n = c.notice?.takeIf { it.restoresTabs }
            val undo = n?.action
            if (undo != null) { c.notice = null; undo() } else c.reopenClosed()
        },
        Binding("Open Location", KeyEvent.KEYCODE_L) { it.editAddress() },
        Binding("Command Palette", KeyEvent.KEYCODE_K) { it.clearCovers(); it.paletteText = ""; it.palette = PaletteMode.EDIT },
        Binding("Back", KeyEvent.KEYCODE_LEFT_BRACKET) { it.back() },
        Binding("Forward", KeyEvent.KEYCODE_RIGHT_BRACKET) { it.forward() },
        Binding("Back", KeyEvent.KEYCODE_DPAD_LEFT, ctrl = false, alt = true) { it.back() },
        Binding("Forward", KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = false, alt = true) { it.forward() },
        Binding("Reload Page", KeyEvent.KEYCODE_R, active = ::pageShown) { it.reload() },
        Binding("Reload from Origin", KeyEvent.KEYCODE_R, shift = true, active = ::pageShown) { it.reload(bypass = true) },
        Binding("Stop Loading", KeyEvent.KEYCODE_PERIOD) { it.stop() },
        Binding("Pin or Unpin Tab", KeyEvent.KEYCODE_D) { c -> c.focusedTabId()?.let { c.togglePin(it) } },
        Binding("Archive Tab", KeyEvent.KEYCODE_E) { c -> c.focusedTabId()?.let { c.close(it) } },
        Binding("Clear Other Tabs", KeyEvent.KEYCODE_K, shift = true) { it.clearOtherTabs() },
        Binding("Clear All Tabs", KeyEvent.KEYCODE_K, shift = true, alt = true) { it.clearOtherTabs(all = true) },
        Binding("Previous Tab", KeyEvent.KEYCODE_DPAD_UP, alt = true) { it.cycleTab(-1) },
        Binding("Next Tab", KeyEvent.KEYCODE_DPAD_DOWN, alt = true) { it.cycleTab(1) },
        Binding("Next Tab", KeyEvent.KEYCODE_TAB) { it.cycleTab(1) },
        Binding("Previous Tab", KeyEvent.KEYCODE_TAB, shift = true) { it.cycleTab(-1) },
        Binding("Next Tab", KeyEvent.KEYCODE_PAGE_DOWN) { it.cycleTab(1) },
        Binding("Previous Tab", KeyEvent.KEYCODE_PAGE_UP) { it.cycleTab(-1) },
        Binding("Previous Space", KeyEvent.KEYCODE_DPAD_LEFT, alt = true) { it.cycleSpace(-1) },
        Binding("Next Space", KeyEvent.KEYCODE_DPAD_RIGHT, alt = true) { it.cycleSpace(1) },
        Binding("Focus Previous Split Card", KeyEvent.KEYCODE_DPAD_LEFT, shift = true, alt = true, active = ::inSplit) { it.focusSplitCard(-1) },
        Binding("Focus Next Split Card", KeyEvent.KEYCODE_DPAD_RIGHT, shift = true, alt = true, active = ::inSplit) { it.focusSplitCard(1) },
        Binding("Move Split Card Left", KeyEvent.KEYCODE_DPAD_LEFT, shift = true, active = ::canMoveCard) { it.moveSplitCard(-1) },
        Binding("Move Split Card Right", KeyEvent.KEYCODE_DPAD_RIGHT, shift = true, active = ::canMoveCard) { it.moveSplitCard(1) },
        Binding("Separate All Tabs", KeyEvent.KEYCODE_U, alt = true) { it.separateSplit() },
        Binding("Find in Page", KeyEvent.KEYCODE_F, active = ::pageShown) { it.openFind() },
        // As in Chrome: the next or previous match, opening the find bar if it's closed.
        Binding("Find Next", KeyEvent.KEYCODE_G, active = ::pageShown) { c -> if (!c.findOpen) c.openFind() else c.focusedTabId()?.let { c.engine.findNext(it, true) } },
        Binding("Find Previous", KeyEvent.KEYCODE_G, shift = true, active = ::pageShown) { c -> if (!c.findOpen) c.openFind() else c.focusedTabId()?.let { c.engine.findNext(it, false) } },
        // Chrome's keys (Cmd+Option+I/J/C on a Mac): Ctrl+Shift+J and C already show Downloads and copy the link.
        Binding("Developer Tools", KeyEvent.KEYCODE_I, shift = true, active = ::pageShown) { it.toggleDevTools() },
        Binding("Developer Tools", KeyEvent.KEYCODE_I, alt = true, active = ::pageShown) { it.toggleDevTools() },
        Binding("JavaScript Console", KeyEvent.KEYCODE_J, alt = true, active = ::pageShown) { it.toggleDevTools("console") },
        Binding("Inspect Elements", KeyEvent.KEYCODE_C, alt = true, active = ::pageShown) { it.toggleDevTools("elements") },
        Binding("Zoom In", KeyEvent.KEYCODE_EQUALS, active = ::pageShown) { it.zoom(1) },
        Binding("Zoom In", KeyEvent.KEYCODE_PLUS, active = ::pageShown) { it.zoom(1) },
        // Ctrl++ on most layouts is Ctrl+Shift+=.
        Binding("Zoom In", KeyEvent.KEYCODE_EQUALS, shift = true, active = ::pageShown) { it.zoom(1) },
        Binding("Zoom In", KeyEvent.KEYCODE_NUMPAD_ADD, active = ::pageShown) { it.zoom(1) },
        Binding("Zoom Out", KeyEvent.KEYCODE_MINUS, active = ::pageShown) { it.zoom(-1) },
        Binding("Zoom Out", KeyEvent.KEYCODE_NUMPAD_SUBTRACT, active = ::pageShown) { it.zoom(-1) },
        Binding("Actual Size", KeyEvent.KEYCODE_0, active = ::pageShown) { it.zoom(0) },
        Binding("Copy Page Link", KeyEvent.KEYCODE_C, shift = true) { it.copyLink() },
        Binding("Copy Link as Markdown", KeyEvent.KEYCODE_C, shift = true, alt = true) { it.copyLink(markdown = true) },
        Binding("Print", KeyEvent.KEYCODE_P, active = ::pageShown) { it.print() },
        Binding("Show or Hide Sidebar", KeyEvent.KEYCODE_S) { it.toggleSidebar() },
        Binding("Show History", KeyEvent.KEYCODE_Y) { it.showUtility(Utility.HISTORY) },
        Binding("Show Downloads", KeyEvent.KEYCODE_J, shift = true) { it.showUtility(Utility.DOWNLOADS) },
        Binding("Show or Hide Reader", KeyEvent.KEYCODE_R, alt = true) { it.toggleReader() },
        Binding("Settings", KeyEvent.KEYCODE_COMMA) { it.activity?.openSettings() },
        Binding("Open Peek as Tab", KeyEvent.KEYCODE_O, active = { it.peek != null }) { it.promotePeek() },
    )

    /** [pageFirst]: a page with the keyboard gets the shortcuts that aren't [browserKeys] first (false once it passed on one). */
    fun handle(c: WindowController, e: KeyEvent, pageFirst: Boolean = true): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) return false
        // The Mozilla sign-in sheet is modal: keys go to its page (Escape closes it), not to the tabs behind it.
        if (c.syncDialog) return e.keyCode == KeyEvent.KEYCODE_ESCAPE && c.handleBack()
        val ctrl = e.isCtrlPressed || e.isMetaPressed
        val shift = e.isShiftPressed
        val alt = e.isAltPressed
        // The palette's field uses Esc (reject the gray completion, then close) and Ctrl+N/P (move the selection).
        if (c.palette != null && (e.keyCode == KeyEvent.KEYCODE_ESCAPE || (ctrl && !shift && !alt && e.keyCode in setOf(KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_P)))) return false
        val locked = c.app.isLocked(c.currentSpace())
        // "+" and "-" zoom by what the key types: on many layouts they are where the US has ] [ = / or 6.
        // Not the "+" on the Czech and Slovak 1 key, though: Ctrl+1 is the first tab everywhere.
        val digit = e.keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 && !shift
        if (ctrl && !alt) when (e.getUnicodeChar(e.metaState and KeyEvent.META_SHIFT_MASK)) {
            '+'.code -> if (!digit) return locked || pageShown(c).also { if (it) c.zoom(1) }
            '-'.code -> return locked || pageShown(c).also { if (it) c.zoom(-1) }
        }
        // Tab and Space selection by number.
        if (e.keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 && !shift && c.customTab == null) {
            val n = e.keyCode - KeyEvent.KEYCODE_1
            if (ctrl && !alt) { if (!locked) c.selectTabIndex(n); return true }
            // Right Alt with a key that types something is AltGr: @, {, [, #… on most European layouts.
            val types = e.metaState and KeyEvent.META_ALT_RIGHT_ON != 0 && e.getUnicodeChar(e.metaState) != 0
            if (alt && !ctrl && !types) { c.selectSpaceIndex(n); return true }
        }
        when (e.keyCode) {
            KeyEvent.KEYCODE_F5 -> {
                if (!locked && pageFirst && c.giveToPage(e)) return false
                if (!locked) c.reload(bypass = ctrl)
                return true
            }
            KeyEvent.KEYCODE_F12 -> { if (!locked) c.toggleDevTools(); return true }
            KeyEvent.KEYCODE_ESCAPE -> {
                c.fullscreenSession()?.let { c.exitFullscreen(it); return true }
                if (c.palette != null || c.peek != null || c.siteControls || c.findOpen || c.reader != null || (c.utility != null && c.sidebarShown) || c.contextMenu != null ||
                    c.studioSpaceId != null || c.windowsDialog || c.floatingSidebar || (c.compact && c.tabViewer)) {
                    return c.handleBack()
                }
                if (c.multiSelection.isNotEmpty()) { c.clearMultiSelection(); return true }
                if (c.focusedSession()?.loading == true) { c.stop(); return true }
                return false
            }
            KeyEvent.KEYCODE_BACK -> return false
        }
        if (!ctrl && !alt) return false
        val match = bindings.firstOrNull { it.key == e.keyCode && it.ctrl == ctrl && it.shift == shift && it.alt == alt } ?: return false
        if (c.customTab != null && match.label !in inCustomTab) return false
        if (locked && match.label !in whileLocked) return true
        if (!match.active(c)) return false
        if (pageFirst && match.key !in browserKeys && c.giveToPage(e)) return false
        match.run(c)
        return true
    }

    /** Shown by Android's keyboard shortcut helper (Meta + /). */
    fun groups(): List<KeyboardShortcutGroup> {
        fun info(b: Binding): KeyboardShortcutInfo {
            var meta = 0
            if (b.ctrl) meta = meta or KeyEvent.META_CTRL_ON
            if (b.shift) meta = meta or KeyEvent.META_SHIFT_ON
            if (b.alt) meta = meta or KeyEvent.META_ALT_ON
            return KeyboardShortcutInfo(b.label, b.key, meta)
        }
        val seen = mutableSetOf<String>()
        val unique = bindings.filter { seen.add(it.label) }
        val tabs = unique.filter { it.label.contains("Tab") || it.label.contains("Split") || it.label.contains("Space") }
        val page = unique.filter { it !in tabs }
        return listOf(
            KeyboardShortcutGroup("Tabs, Spaces and Split View", tabs.map(::info) + listOf(
                KeyboardShortcutInfo("Select Tab 1–9", KeyEvent.KEYCODE_1, KeyEvent.META_CTRL_ON),
                KeyboardShortcutInfo("Select Space 1–9", KeyEvent.KEYCODE_1, KeyEvent.META_ALT_ON),
            )),
            KeyboardShortcutGroup("Browsing", page.map(::info)),
        )
    }
}
