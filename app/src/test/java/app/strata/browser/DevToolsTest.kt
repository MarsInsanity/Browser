package app.strata.browser

import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.TabEngine
import app.strata.browser.input.Shortcuts
import app.strata.browser.model.TabKind
import app.strata.browser.ui.WindowController
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** On-tablet developer tools (Elements, Console, Network, …), as Chrome and Firefox have. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DevToolsTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    private fun key(code: Int, ctrl: Boolean = false, shift: Boolean = false, alt: Boolean = false): KeyEvent {
        var meta = 0
        if (ctrl) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (shift) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (alt) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        return KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)
    }

    @Test
    fun theToolsAreBundledWithTheirLicense() {
        // Bundled, never fetched: opening the tools makes no network request.
        val src = app.assets.open("js/eruda.js").bufferedReader().use { it.readText() }
        assertTrue(src.length > 100_000)
        assertTrue(src.contains("eruda"))
        val license = app.assets.open("js/eruda.LICENSE.txt").bufferedReader().use { it.readText() }
        assertTrue(license.contains("MIT") || license.contains("Permission is hereby granted"))
    }

    @Test
    fun theScriptLoadsTheToolsOnceAndOpensThePanelAskedFor() {
        val console = TabEngine.devToolsScript("/*tools*/", show = true, panel = "console", selectAt = null, dark = true)
        assertTrue("loaded once per page", console.contains("if(!window.eruda)"))
        // A page's AMD loader (define) or CommonJS shims never capture the tools: they always land on window.
        assertTrue(console.contains("(function(define,module,exports){"))
        // show(name) only switches panels in Eruda: the tools are opened first.
        assertTrue(console.contains("e.show();e.show('console');"))
        assertTrue(console.contains("theme:'Dark'"))
        assertTrue(TabEngine.devToolsScript("", show = true, panel = null, selectAt = null, dark = false).contains("theme:'Light'"))
        // Only known panel names reach the script.
        val odd = TabEngine.devToolsScript("", show = true, panel = "x');alert(1);('", selectAt = null, dark = false)
        assertFalse(odd.contains("alert"))
        assertTrue(odd.contains("e.show();"))
        assertFalse(odd.contains("e.show('"))
        // Inspect: the element under the right click (device pixels to CSS pixels) is selected in Elements.
        val inspect = TabEngine.devToolsScript("", show = true, panel = "elements", selectAt = 300f to 600f, dark = false)
        assertTrue(inspect.contains("elementFromPoint(300.0/d,600.0/d)"))
        assertTrue(inspect.contains("select(el)"))
        // Restored after a navigation: loaded again, but not popped open over the new page.
        assertFalse(TabEngine.devToolsScript("", show = false, panel = null, selectAt = null, dark = false).contains("e.show("))
        assertTrue(TabEngine.DEVTOOLS_CLOSE.contains("eruda.destroy()"))
    }

    @Test
    fun keysMenusAndThePaletteOpenTheTools() {
        val store = app.store
        val space = store.createSpace("Dev", "D", store.current.spaces.first().theme)
        val c = WindowController(app, "devtools-window")
        c.switchSpace(space.id)
        val tab = store.openTab(space.id, "https://site.test/", TabKind.TEMP, title = "Site")
        c.select(tab.id)
        val s = app.engine.session(tab.id)
        assertFalse(s.devTools)
        // F12 and Ctrl+Shift+I toggle them, as in Chrome and Firefox.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_F12)))
        assertTrue(s.devTools)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_F12)))
        assertFalse(s.devTools)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_I, ctrl = true, shift = true)))
        assertTrue(s.devTools)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_I, ctrl = true, alt = true)))
        assertFalse(s.devTools)
        // Ctrl+Alt+J (Console) and Ctrl+Alt+C (Elements) open a panel and leave the tools open.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_J, ctrl = true, alt = true)))
        assertTrue(s.devTools)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_C, ctrl = true, alt = true)))
        assertTrue(s.devTools)
        // Ctrl+Shift+J and Ctrl+Shift+C keep their own jobs (Downloads, Copy Page Link).
        assertTrue(Shortcuts.bindings.single { it.key == KeyEvent.KEYCODE_J && it.shift && !it.alt }.label == "Show Downloads")
        assertTrue(Shortcuts.bindings.single { it.key == KeyEvent.KEYCODE_C && it.shift && !it.alt }.label == "Copy Page Link")
        c.toggleDevTools()
        assertFalse(s.devTools)
        // Right click > Inspect.
        c.inspectElement(tab.id)
        assertTrue(s.devTools)
    }
}
