package app.strata.browser

import android.view.View
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performImeAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.PaletteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * With a keyboard, Return in the palette opens a page and Space or Page Down then scroll it: the
 * page has the keyboard, not the palette that just closed. In a real window, so pages are attached.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PageFocusTest {
    @get:Rule val compose = createAndroidComposeRule<BrowserActivity>()

    @Test
    fun aPageOpenedFromThePaletteTakesTheKeyboard() {
        val activity = compose.activity
        val app = activity.application as StrataApp
        val c = activity.controller
        // Robolectric's WebView never takes focus (its engine is a stub): record what is asked of it.
        val focused = mutableListOf<View>()
        c.requestPageFocus = { focused += it }
        val page = { id: String -> app.engine.peekSession(id)?.webView }
        lateinit var previous: String
        lateinit var tab: String
        compose.runOnUiThread {
            previous = app.store.current.tabsIn(c.currentSpace().id).first().id
            c.select(previous)
            tab = app.store.openTab(c.currentSpace().id, "https://example.com/", TabKind.TEMP).id
            c.select(tab)
        }
        compose.waitForIdle()
        assertNotNull("the page is on screen", page(tab))
        assertEquals("nothing takes the keyboard by itself", emptyList<View>(), focused)

        // Before typing, Return in the address palette goes back to the previous tab (Recent Tabs come
        // first), whose page is put on screen and takes the keyboard.
        compose.runOnUiThread { c.editAddress() }
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitForIdle()
        assertNull(c.palette)
        assertEquals(previous, c.selectedTabId())
        assertEquals(listOf(page(previous)), focused)

        // A page the New Tab palette opens in a new tab takes it too.
        focused.clear()
        compose.runOnUiThread { c.paletteText = "https://example.org/"; c.palette = PaletteMode.NEW_TAB }
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitForIdle()
        val opened = c.selectedTabId()!!
        assertEquals("https://example.org/", app.store.current.tab(opened)?.url)
        assertEquals(listOf(page(opened)), focused)

        // A Peek page or a new window keeps the keyboard to itself.
        focused.clear()
        compose.runOnUiThread { c.focusPage(OpenIn.PEEK); c.focusPage(OpenIn.NEW_WINDOW) }
        compose.waitForIdle()
        assertEquals(emptyList<View>(), focused)
    }

    @Test
    fun aPeekThatHadTheKeyboardHandsItBackWhenItCloses() {
        val activity = compose.activity
        val app = activity.application as StrataApp
        val c = activity.controller
        // Robolectric's WebView never takes focus: stand in for it (what was last asked to focus has it).
        val focused = mutableListOf<View>()
        var keyboard: View? = null
        c.requestPageFocus = { focused += it; keyboard = it }
        c.pageHasKeyboard = { it === keyboard }
        val page = { id: String -> app.engine.peekSession(id)?.webView }
        lateinit var tab: String
        compose.runOnUiThread {
            tab = app.store.openTab(c.currentSpace().id, "https://example.com/", TabKind.TEMP).id
            c.select(tab)
        }
        compose.waitForIdle()
        assertNotNull(page(tab))
        fun peek(): View {
            compose.runOnUiThread { c.peekUrl("https://example.net/", app.engine.session(tab)) }
            compose.waitForIdle()
            return c.peek!!.session.webView!!
        }

        // Typing in a Peek, then Escape: the page under it has the keyboard again.
        keyboard = peek()
        compose.runOnUiThread { c.closePeek() }
        compose.waitForIdle()
        assertNull(c.peek)
        assertEquals(listOf(page(tab)), focused)

        // A Peek that never had it leaves the keyboard where it was.
        focused.clear()
        peek()
        compose.runOnUiThread { c.closePeek() }
        compose.waitForIdle()
        assertEquals(emptyList<View>(), focused)

        // Opened as a tab, the Peek's page keeps the keyboard it had.
        val peeked = peek()
        keyboard = peeked
        compose.runOnUiThread { c.promotePeek() }
        compose.waitForIdle()
        val promoted = c.selectedTabId()!!
        assertEquals("https://example.net/", app.store.current.tab(promoted)?.url)
        assertEquals(listOf(peeked), focused)
        assertEquals(page(promoted), peeked)
    }

    @Test
    fun aLockedSpaceNeverGetsPageFocus() {
        val activity = compose.activity
        val app = activity.application as StrataApp
        val c = activity.controller
        val focused = mutableListOf<View>()
        c.requestPageFocus = { focused += it }
        val vault = app.store.createSpace("Vault", "V", c.currentSpace().theme)
        app.store.updateSpaceSettings(vault.id) { it.copy(lockWithBiometrics = true) }
        val tab = app.store.openTab(vault.id, "https://locked.example/", TabKind.TEMP).id
        compose.runOnUiThread { c.switchSpace(vault.id); c.select(tab) }
        compose.waitForIdle()
        assertEquals(true, app.isLocked(app.store.current.space(vault.id)!!))

        focused.clear()
        compose.runOnUiThread { c.focusPage(); app.unlock(vault) }
        compose.waitForIdle()
        assertEquals("no focus was pending behind the lock", emptyList<View>(), focused)
        assertNotNull(app.engine.peekSession(tab)?.webView)
        compose.runOnUiThread { c.focusPage() }
        compose.waitForIdle()
        assertEquals(listOf(app.engine.peekSession(tab)?.webView), focused)
    }
}
