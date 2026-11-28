package app.strata.browser

import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.input.Shortcuts
import app.strata.browser.model.TabKind
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.ReaderContent
import app.strata.browser.ui.WindowController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ShortcutsTest {
    private fun key(code: Int, ctrl: Boolean = false, shift: Boolean = false, alt: Boolean = false): KeyEvent {
        var meta = 0
        if (ctrl) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (shift) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (alt) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        return KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)
    }

    @Test
    fun noTwoShortcutsShareAKey() {
        val dupes = Shortcuts.bindings.groupBy { listOf(it.key, it.ctrl, it.shift, it.alt) }.filterValues { it.size > 1 }
        assertTrue("shadowed shortcuts: ${dupes.values.map { b -> b.map { it.label } }}", dupes.isEmpty())
    }

    @Test
    fun textEditingKeysReachTheFocusedField() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val store = app.store
        val space = store.createSpace("Keys", "K", store.current.spaces.first().theme)
        val c = WindowController(app, "keys-window")
        c.switchSpace(space.id)
        val a = store.openTab(space.id, "https://a.test", TabKind.TEMP, title = "A")
        val b = store.openTab(space.id, "https://b.test", TabKind.TEMP, title = "B")
        c.select(a.id)

        // Copy, paste, select all and undo belong to the text field (or page).
        for (code in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_Z)) {
            assertFalse("Ctrl+${KeyEvent.keyCodeToString(code)}", Shortcuts.handle(c, key(code, ctrl = true)))
        }
        // Without a split, Ctrl+Shift+←/→ selects words and Ctrl+Shift+Alt+←/→ is not ours either.
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_LEFT, ctrl = true, shift = true)))
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = true, shift = true)))
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = true, shift = true, alt = true)))
        // Ctrl+O only opens a Peek page as a tab when there is one.
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_O, ctrl = true)))

        // In Split View they move and focus the cards.
        c.splitWith(a.id, b.id)
        val group = { store.current.split(store.current.tab(a.id)?.splitGroupId)!! }
        assertEquals(listOf(a.id, b.id), group().tabIds)
        assertEquals(b.id, c.focusedTabId())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_LEFT, ctrl = true, shift = true)))
        assertEquals(listOf(b.id, a.id), group().tabIds)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = true, shift = true, alt = true)))
        assertEquals(a.id, c.focusedTabId())
    }

    @Test
    fun browserShortcutsDispatchToTheirActions() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val store = app.store
        val space = store.createSpace("Keys", "K", store.current.spaces.first().theme)
        val c = WindowController(app, "keys-window")
        c.switchSpace(space.id)
        val a = store.openTab(space.id, "https://a.test", TabKind.TEMP, title = "A")
        val b = store.openTab(space.id, "https://b.test", TabKind.TEMP, title = "B")

        // Ctrl+1 selects the first tab in sidebar order (newest first), Ctrl+2 the next.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_1, ctrl = true)))
        assertEquals(c.orderedTabs().first().id, c.selectedTabId())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_2, ctrl = true)))
        assertEquals(c.orderedTabs()[1].id, c.selectedTabId())

        // Zoom: Ctrl+= and Ctrl++ (Shift+= on most layouts, or the numpad) zoom in, Ctrl+- out, Ctrl+0 resets.
        val zoom = { app.engine.session(c.focusedTabId()!!).zoom }
        assertEquals(100, zoom())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_EQUALS, ctrl = true)))
        assertEquals(110, zoom())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_EQUALS, ctrl = true, shift = true)))
        assertEquals(125, zoom())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_NUMPAD_ADD, ctrl = true)))
        assertEquals(150, zoom())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, ctrl = true)))
        assertEquals(125, zoom())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_MINUS, ctrl = true)))
        assertEquals(110, zoom())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_0, ctrl = true)))
        assertEquals(app.settings.current.defaultZoom, zoom())

        // Ctrl+W closes the focused tab.
        val closing = c.focusedTabId()!!
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_W, ctrl = true)))
        assertNull(store.current.tab(closing))
        assertTrue(listOf(a.id, b.id).any { store.current.tab(it) != null })

        // Ctrl+T opens the new-tab palette.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_T, ctrl = true)))
        assertEquals(PaletteMode.NEW_TAB, c.palette)

        // Alt+1 selects the first Space.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_1, alt = true)))
        assertEquals(store.current.orderedSpaces().first { !it.isPrivate }.id, c.currentSpace().id)

        // Plain keys are never taken.
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_W)))
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_1)))
    }

    @Test
    fun ctrlGStepsThroughFindMatches() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val c = WindowController(app, "find-window")
        val tab = app.store.openTab(c.currentSpace().id, "https://find.test", TabKind.TEMP, title = "Find")
        c.select(tab.id)
        // Closed: Ctrl+G or Ctrl+Shift+G opens the find bar; open, they go to the next or previous match.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_G, ctrl = true, shift = true)))
        assertTrue(c.findOpen)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_G, ctrl = true, shift = true)))
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_G, ctrl = true)))
        assertTrue(c.findOpen)
        assertTrue(Shortcuts.groups().flatMap { it.items }.any { it.label == "Find Previous" })
    }

    @Test
    fun reopenClosedTabUndoesClearingTabsWhileTheNoticeShows() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val store = app.store
        val space = store.createSpace("Undo", "U", store.current.spaces.first().theme)
        val c = WindowController(app, "undo-window")
        c.switchSpace(space.id)
        val tabs = (1..4).map { store.openTab(space.id, "https://t$it.test", TabKind.TEMP, title = "T$it") }
        c.select(tabs.last().id)
        c.clearOtherTabs(space.id)
        assertEquals(1, store.current.tabsIn(space.id).size)
        // The notice's Undo, from the keyboard: all three come back, not just the last one archived.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_T, ctrl = true, shift = true)))
        assertEquals(tabs.map { it.id }.toSet(), store.current.tabsIn(space.id).map { it.id }.toSet())
        assertNull(c.notice)
    }

    @Test
    fun pageKeysWaitWhileAnOverlayCoversThePage() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val c = WindowController(app, "covered-window")
        val tab = app.store.openTab(c.currentSpace().id, "https://read.test", TabKind.TEMP, title = "Read")
        c.select(tab.id)
        // Under the Reader, Ctrl+F used to open (and focus) a find bar hidden behind it.
        c.reader = ReaderContent(tab.id, "Read", null, "<p>Text</p>", null)
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_F, ctrl = true)))
        assertFalse(c.findOpen)
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_EQUALS, ctrl = true)))
        assertEquals(100, c.engine.session(tab.id).zoom)
        c.reader = null
        c.studioSpaceId = c.currentSpace().id
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_F, ctrl = true)))
        c.studioSpaceId = null
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_F, ctrl = true)))
        assertTrue(c.findOpen)
    }

    @Test
    fun escapeClosesStudioEvenWhileThePageLoads() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val c = WindowController(app, "escape-window")
        val tab = app.store.openTab(c.currentSpace().id, "https://slow.test", TabKind.TEMP, title = "Slow")
        c.select(tab.id)
        c.engine.session(tab.id).loading = true
        c.studioSpaceId = c.currentSpace().id
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_ESCAPE)))
        assertNull(c.studioSpaceId)
        // Then Escape stops the page, as before.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_ESCAPE)))
    }
}
