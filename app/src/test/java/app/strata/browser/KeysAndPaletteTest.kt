package app.strata.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.EditText
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.HistoryItem
import app.strata.browser.input.Shortcuts
import app.strata.browser.model.Space
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.ReaderContent
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.command.Calculator
import app.strata.browser.ui.command.PaletteItem
import app.strata.browser.ui.command.PaletteSection
import app.strata.browser.ui.command.buildSections
import app.strata.browser.ui.command.completionFor
import app.strata.browser.ui.command.paletteActions
import app.strata.browser.ui.customtab.CustomTabConfig
import app.strata.browser.util.Urls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Locale

private fun meta(ctrl: Boolean, shift: Boolean, alt: Boolean): Int {
    var meta = 0
    if (ctrl) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    if (shift) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
    if (alt) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    return meta
}

private var clock = 1L

private fun key(code: Int, ctrl: Boolean = false, shift: Boolean = false, alt: Boolean = false, action: Int = KeyEvent.ACTION_DOWN): KeyEvent {
    val at = clock++
    return KeyEvent(at, at, action, code, 0, meta(ctrl, shift, alt))
}

/** A key as another keyboard layout has it: [types] is what it types there (Robolectric only knows the US layout). */
private class LayoutKey(code: Int, private val types: Char, metaState: Int) : KeyEvent(0, 0, ACTION_DOWN, code, 0, metaState) {
    override fun getUnicodeChar(): Int = types.code
    override fun getUnicodeChar(metaState: Int): Int = types.code
}

/** Keyboard shortcuts and what the palette offers, without a window on screen. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class KeysAndPaletteTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()
    private val ddg = "https://duckduckgo.com/?q=%s"

    /** A window on a Space of its own. */
    private fun window(name: String): Pair<WindowController, Space> {
        val space = app.store.createSpace(name, "K", app.store.current.spaces.first().theme)
        val c = WindowController(app, "keys-$name")
        c.switchSpace(space.id)
        return c to space
    }

    private fun open(space: Space, url: String, title: String): Tab =
        app.store.openTab(space.id, url, TabKind.TEMP, title = title, nextToOpener = false)

    private fun List<PaletteSection>.rows() = flatMap { it.items }
    private fun List<PaletteSection>.tabIds() = rows().filterIsInstance<PaletteItem.SwitchTab>().map { it.tab.id }

    // ---- The palette's rows ----------------------------------------------------------------

    @Test
    fun theSiteYouAreOnOpensInsteadOfSwitchingToTheTabYouAreOn() {
        val (c, space) = window("current-site")
        val video = open(space, "https://www.youtube.com/watch?v=1", "A video - YouTube")
        c.select(video.id)
        val history = listOf(HistoryItem(1, "https://www.youtube.com/watch?v=1", "A video - YouTube", 9, 0))
        val address = buildSections(c, "youtube.com", history, emptyList())
        assertEquals(PaletteItem.Open("https://youtube.com", "youtube.com", "Open address"), address.first().items.first())
        for (q in listOf("youtube.com", "you", "video")) {
            val sections = buildSections(c, q, history, emptyList())
            assertFalse("\"$q\" offers the tab already on screen", video.id in sections.tabIds())
            assertTrue("nor its page as history", sections.rows().none { it is PaletteItem.FromHistory })
        }
    }

    @Test
    fun aFullAddressOnlySwitchesToATabThatShowsIt() {
        val (c, space) = window("full-address")
        val deep = open(space, "https://github.com/foo/bar", "foo/bar")
        val here = open(space, "https://example.org/", "Example")
        c.select(here.id)
        // Part of a name still jumps to the site's open tab.
        assertEquals(deep.id, buildSections(c, "git", emptyList(), emptyList()).tabIds().first())
        assertEquals(deep.id, (buildSections(c, "git", emptyList(), emptyList()).first().items.first() as PaletteItem.SwitchTab).tab.id)
        // The whole address opens it; the tab on another page of that site is offered below.
        val typed = buildSections(c, "github.com", emptyList(), emptyList())
        assertEquals("https://github.com", (typed.first().items.first() as PaletteItem.Open).url)
        assertTrue(deep.id in typed.tabIds())
        // A tab that shows that very address is the top hit, with or without www. and the scheme.
        val home = open(space, "https://www.github.com/", "GitHub")
        for (q in listOf("github.com", "www.github.com", "https://github.com/")) {
            val first = buildSections(c, q, emptyList(), emptyList()).first().items.first()
            assertEquals(q, home.id, (first as? PaletteItem.SwitchTab)?.tab?.id)
        }
        // A complete name isn't the start of a longer one: not another country's site, nor another site altogether.
        val au = open(space, "https://www.amazon.com.au/gp/cart", "Cart")
        val company = open(space, "https://x.company.com/", "Company")
        for ((q, other) in listOf("amazon.com" to au, "x.com" to company)) {
            assertEquals("https://$q", (buildSections(c, q, emptyList(), emptyList()).first().items.first() as? PaletteItem.Open)?.url)
            assertNull("Return would open the completion", completionFor(q, emptyList(), listOf(other)))
        }
        assertEquals("amazon.com.au", completionFor("amazon.co", emptyList(), listOf(au)))
        assertEquals("github.com", completionFor("github.co", emptyList(), listOf(home)))
    }

    @Test
    fun oneLetterStillListsTheBestMatchingTab() {
        val (c, space) = window("one-letter")
        val x = open(space, "https://x.com/home", "Home / X")
        val other = open(space, "https://example.com/", "Example")
        c.select(open(space, "https://zzz.test/", "Here").id)
        val sections = buildSections(c, "x", emptyList(), emptyList())
        assertTrue(other.id in sections.tabIds())
        assertTrue("x.com is listed", x.id in sections.tabIds())
        assertTrue("typing one letter and Return still searches", sections.first().items.first() is PaletteItem.Search)
    }

    @Test
    fun namesWithADotThatAreNoAddressAreSearched() {
        fun search(q: String) = Urls.searchUrl(q, ddg)
        for (q in listOf("node.js", "vue.js", "package.json", "v1.2.3", "3.14", "report.pdf", "Node.JS")) assertEquals(q, search(q), Urls.fixup(q, ddg))
        for (q in listOf("example.com", "EXAMPLE.COM", "main.py", "bücher.de", "日本語.jp", "президент.рф", "example.рф", "wiki.corp/page", "wiki.corp:8080", "example.com?q=1")) {
            assertEquals("https://$q", Urls.fixup(q, ddg))
        }
        for (q in listOf("192.168.1.1", "localhost", "localhost:3000", "nas.local", "10.0.0.2:8123")) assertEquals("http://$q", Urls.fixup(q, ddg))
        assertEquals("https://router.lan", Urls.fixup("router.lan", ddg))
        // A pin's own address is one, whatever its ending.
        assertEquals("https://wiki.corp", Urls.address("wiki.corp"))
        assertNull(Urls.address("not an address"))

        // The palette searches first and keeps the address below.
        val (c, _) = window("dotted-search")
        val engine = app.settings.searchEngineFor(c.currentSpace()).name
        val top = buildSections(c, "node.js", emptyList(), emptyList()).first().items
        assertEquals(listOf(PaletteItem.Search("node.js", engine), PaletteItem.Open("https://node.js", "node.js", "Open address")), top)
        // One on the user's own network opens once they have been there, as it was opened then.
        fun visited(vararg urls: String) = urls.mapIndexed { i, url -> HistoryItem(i + 1L, url, "", 3, 0) }
        assertEquals(PaletteItem.Open("https://wiki.corp", "wiki.corp", "Open address"),
            buildSections(c, "wiki.corp", visited("https://wiki.corp/start"), emptyList()).first().items.first())
        assertEquals("http://pi.hole", (buildSections(c, "pi.hole", visited("https://other.test/pi.hole", "http://pi.hole/admin"), emptyList()).first().items.first() as PaletteItem.Open).url)
        assertTrue(buildSections(c, "node.js", visited("https://nodejs.org/node.js"), emptyList()).first().items.first() is PaletteItem.Search)
        val address = buildSections(c, "example.com", emptyList(), emptyList()).first().items
        assertTrue("$address", address[0] is PaletteItem.Open && address[1] is PaletteItem.Search)
    }

    @Test
    fun theCalculatorReadsThousandsAndKeepsTheExponent() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("37500", Calculator.evaluate("12,500*3"))
            assertEquals("1234568", Calculator.evaluate("1,234,567+1"))
            assertEquals("25001", Calculator.evaluate("12,500.50*2"))
            assertEquals("a decimal comma still is one", "1", Calculator.evaluate("0,125*8"))
            assertEquals("3", Calculator.evaluate("1,5*2"))
            assertEquals("1.475739526e+20", Calculator.evaluate("2^67"))
            assertEquals("1e+20", Calculator.evaluate("10^20"))
            assertEquals("1e-10", Calculator.evaluate("10^(-10)"))
            Locale.setDefault(Locale.GERMANY)
            assertEquals("where the comma is the decimal separator", "37,5", Calculator.evaluate("12,500*3"))
            assertEquals("1e+20", Calculator.evaluate("10^20"))
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun thePaletteNamesTheKeysItsActionsHave() {
        val (c, space) = window("hints")
        c.select(open(space, "https://a.test/", "A").id)
        val wrong = paletteActions(c).mapNotNull { action ->
            // Letters only: signs ("Ctrl +", "Ctrl ,") and F12 aren't compared.
            val named = Shortcuts.bindings.filter { it.label == action.name && it.key in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z }
            val shown = named.map { b ->
                listOfNotNull("Ctrl".takeIf { b.ctrl }, "Alt".takeIf { b.alt }, "Shift".takeIf { b.shift }, 'A' + (b.key - KeyEvent.KEYCODE_A)).joinToString(" ")
            }
            if (shown.isEmpty() || action.keys == null || action.keys == "F12" || action.keys in shown) null else "${action.name}: ${action.keys}, not $shown"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    // ---- Shortcuts -------------------------------------------------------------------------

    @Test
    fun altGrTypesItsCharacterInsteadOfSwitchingSpaces() {
        val (c, space) = window("altgr")
        val altGr = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        // Swedish @, German {, French #.
        for ((code, char) in listOf(KeyEvent.KEYCODE_2 to '@', KeyEvent.KEYCODE_7 to '{', KeyEvent.KEYCODE_1 to '#')) {
            assertFalse("$char", Shortcuts.handle(c, LayoutKey(code, char, altGr)))
            assertEquals(space.id, c.currentSpace().id)
        }
        // Left Alt still selects Spaces, and so does right Alt where the key types nothing.
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_1, alt = true)))
        assertEquals(app.store.current.orderedSpaces().first { !it.isPrivate }.id, c.currentSpace().id)
        c.switchSpace(space.id)
        assertTrue(Shortcuts.handle(c, LayoutKey(KeyEvent.KEYCODE_1, '\u0000', altGr)))
        assertEquals(app.store.current.orderedSpaces().first { !it.isPrivate }.id, c.currentSpace().id)
    }

    @Test
    fun plusAndMinusZoomWhereverTheLayoutHasThem() {
        val (c, space) = window("layouts")
        val tabs = (1..7).map { open(space, "https://t$it.test/", "T$it") }
        c.select(tabs.first().id)
        val zoom = { app.engine.session(tabs.first().id).zoom }
        val ctrl = meta(ctrl = true, shift = false, alt = false)
        val start = zoom()
        // "+" on German, Portuguese and Swedish keyboards; "-" on Swedish and French ones.
        for (code in listOf(KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.KEYCODE_MINUS)) {
            val before = zoom()
            assertTrue(Shortcuts.handle(c, LayoutKey(code, '+', ctrl)))
            assertTrue("${KeyEvent.keyCodeToString(code)} zooms in: $before to ${zoom()}", zoom() > before)
            for (minus in listOf(KeyEvent.KEYCODE_SLASH, KeyEvent.KEYCODE_6).take(if (code == KeyEvent.KEYCODE_MINUS) 2 else 1)) {
                val from = zoom()
                assertTrue(Shortcuts.handle(c, LayoutKey(minus, '-', ctrl)))
                assertTrue("${KeyEvent.keyCodeToString(minus)} zooms out: $from to ${zoom()}", zoom() < from)
            }
        }
        assertTrue(zoom() < start)
        assertEquals("no tab was picked", tabs.first().id, c.selectedTabId())
        // Czech and Slovak keyboards type "+" with the 1 key: Ctrl+1 is still the first tab.
        c.select(tabs[3].id)
        assertTrue(Shortcuts.handle(c, LayoutKey(KeyEvent.KEYCODE_1, '+', ctrl)))
        assertEquals(c.orderedTabs().first().id, c.selectedTabId())
        assertNotEquals(tabs[3].id, c.selectedTabId())
        c.select(tabs.first().id)
        // Under the Reader they wait like the other zoom keys, and never go Back or Forward instead.
        c.reader = ReaderContent(tabs.first().id, "T1", null, "<p>Text</p>", null)
        assertFalse(Shortcuts.handle(c, LayoutKey(KeyEvent.KEYCODE_RIGHT_BRACKET, '+', ctrl)))
    }

    @Test
    fun aLockedSpaceKeepsItsPageAndTabsFromTheKeyboard() {
        val (c, space) = window("locked")
        val other = open(space, "https://other.test/", "Other")
        val secret = open(space, "https://secret.test/", "Secret")
        c.select(secret.id)
        app.store.updateSpaceSettings(space.id) { it.copy(lockWithBiometrics = true) }
        app.unlockedSpaces.clear()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("before", "before"))
        val zoom = app.engine.session(secret.id).zoom
        val taken = listOf(
            key(KeyEvent.KEYCODE_C, ctrl = true, shift = true), key(KeyEvent.KEYCODE_C, ctrl = true, shift = true, alt = true),
            key(KeyEvent.KEYCODE_W, ctrl = true), key(KeyEvent.KEYCODE_E, ctrl = true), key(KeyEvent.KEYCODE_K, ctrl = true, shift = true),
            key(KeyEvent.KEYCODE_P, ctrl = true), key(KeyEvent.KEYCODE_T, ctrl = true), key(KeyEvent.KEYCODE_L, ctrl = true),
            key(KeyEvent.KEYCODE_Y, ctrl = true), key(KeyEvent.KEYCODE_EQUALS, ctrl = true), key(KeyEvent.KEYCODE_1, ctrl = true),
            key(KeyEvent.KEYCODE_2, ctrl = true), key(KeyEvent.KEYCODE_F5), key(KeyEvent.KEYCODE_F12), key(KeyEvent.KEYCODE_F, ctrl = true),
        )
        for (e in taken) assertTrue("$e", Shortcuts.handle(c, e))
        assertEquals("before", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertNotNull(app.store.current.tab(secret.id))
        assertNotNull(app.store.current.tab(other.id))
        assertEquals(secret.id, c.selectedTabId())
        assertNull(c.palette)
        assertNull(c.utility)
        assertFalse(c.findOpen)
        assertEquals(zoom, app.engine.session(secret.id).zoom)
        // Return and Tab work the Unlock button; a Space can be left.
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_ENTER)))
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_TAB)))
        assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_ESCAPE)))
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_LEFT, ctrl = true, alt = true)))
        assertTrue(c.currentSpace().id != space.id)
        c.switchSpace(space.id)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_1, alt = true)))
        assertTrue(c.currentSpace().id != space.id)
        // Unlocked, they work again.
        c.switchSpace(space.id)
        app.unlock(space)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_C, ctrl = true, shift = true)))
        assertEquals("https://secret.test/", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun aCustomTabOnlyTakesTheKeysForItsPage() {
        val (c, space) = window("custom-tab")
        val a = open(space, "https://a.test/", "A")
        val b = open(space, "https://b.test/", "B")
        val page = app.store.openTab(space.id, "https://shared.test/", TabKind.TEMP, title = "Shared", hidden = true)
        c.customTab = CustomTabConfig()
        c.customTabStack += page.id
        c.select(page.id)
        val notHere = listOf(
            key(KeyEvent.KEYCODE_TAB, ctrl = true), key(KeyEvent.KEYCODE_PAGE_DOWN, ctrl = true), key(KeyEvent.KEYCODE_1, ctrl = true),
            key(KeyEvent.KEYCODE_9, ctrl = true), key(KeyEvent.KEYCODE_1, alt = true), key(KeyEvent.KEYCODE_K, ctrl = true, shift = true),
            key(KeyEvent.KEYCODE_K, ctrl = true, shift = true, alt = true), key(KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = true, alt = true),
            key(KeyEvent.KEYCODE_T, ctrl = true), key(KeyEvent.KEYCODE_L, ctrl = true), key(KeyEvent.KEYCODE_K, ctrl = true),
            key(KeyEvent.KEYCODE_S, ctrl = true), key(KeyEvent.KEYCODE_N, ctrl = true, shift = true), key(KeyEvent.KEYCODE_D, ctrl = true),
        )
        for (e in notHere) assertFalse("$e", Shortcuts.handle(c, e))
        assertEquals(page.id, c.selectedTabId())
        assertEquals(space.id, c.currentSpace().id)
        assertNull(c.palette)
        assertTrue(listOf(a.id, b.id, page.id).all { app.store.current.tab(it) != null })
        // What acts on the page works.
        val zoom = app.engine.session(page.id).zoom
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_EQUALS, ctrl = true)))
        assertTrue(app.engine.session(page.id).zoom > zoom)
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_R, ctrl = true)))
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_F, ctrl = true)))
        assertTrue(c.findOpen)
        // Ctrl+W closes the top page of the Custom Tab, unarchived, and shows the one below.
        val popup = c.openNew("https://popup.test/", space)
        assertEquals(popup.id, c.selectedTabId())
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_W, ctrl = true)))
        assertEquals(listOf(page.id), c.customTabStack.toList())
        assertEquals(page.id, c.selectedTabId())
        assertNull(c.notice)
    }

    @Test
    fun openingOrPickingSomethingPutsAwayWhatCoversIt() {
        val (c, space) = window("covers")
        val article = open(space, "https://article.test/", "Article")
        val other = open(space, "https://other.test/", "Other")
        fun read() {
            c.select(article.id)
            c.palette = null
            c.reader = ReaderContent(article.id, "Article", null, "<p>Text</p>", null)
            c.studioSpaceId = space.id
        }
        for ((name, e) in listOf(
            "Ctrl+T" to key(KeyEvent.KEYCODE_T, ctrl = true), "Ctrl+L" to key(KeyEvent.KEYCODE_L, ctrl = true), "Ctrl+K" to key(KeyEvent.KEYCODE_K, ctrl = true),
        )) {
            read()
            assertTrue(Shortcuts.handle(c, e))
            assertNotNull(name, c.palette)
            assertNull("$name under the Reader", c.reader)
            assertNull("$name under the Space editor", c.studioSpaceId)
        }
        read()
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_TAB, ctrl = true)))
        assertEquals(other.id, c.selectedTabId())
        assertNull(c.reader)
        // Ctrl+W closes the Reader first, not the article's tab behind it.
        read()
        assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_W, ctrl = true)))
        assertNull(c.reader)
        assertNotNull(app.store.current.tab(article.id))
        // A tab picked for the user (after a page closed itself) leaves the Reader alone.
        read()
        c.select(article.id, keepTabList = true)
        assertNotNull(c.reader)
    }
}

/** The same in a window on screen, where keys go to views. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class KeysAndPaletteWindowTest {
    @get:Rule val compose = createAndroidComposeRule<BrowserActivity>()

    private val app get() = compose.activity.application as StrataApp
    private val c get() = compose.activity.controller
    private val field get() = compose.onNode(hasSetTextAction())
    private fun typed() = field.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    private fun open(url: String, title: String): String {
        lateinit var id: String
        compose.runOnUiThread { id = app.store.openTab(c.currentSpace().id, url, TabKind.TEMP, title = title).id; c.select(id) }
        compose.waitForIdle()
        return id
    }

    /** Presses keys back to back, before the window can draw another frame. */
    private fun press(vararg events: KeyEvent) = compose.runOnUiThread { events.forEach { compose.activity.dispatchKeyEvent(it) } }

    private fun stroke(code: Int, shift: Boolean = false) =
        arrayOf(key(code, shift = shift), key(code, shift = shift, action = KeyEvent.ACTION_UP))

    @Test
    fun keysTypedRightAfterCtrlTReachThePalette() {
        open("https://page.test/", "Page")
        press(key(KeyEvent.KEYCODE_T, ctrl = true), key(KeyEvent.KEYCODE_T, action = KeyEvent.ACTION_UP), *stroke(KeyEvent.KEYCODE_A), *stroke(KeyEvent.KEYCODE_B, shift = true), *stroke(KeyEvent.KEYCODE_C), *stroke(KeyEvent.KEYCODE_DEL))
        compose.waitForIdle()
        assertEquals("aB", typed())
        // The field has the keyboard now: nothing is held any more.
        press(*stroke(KeyEvent.KEYCODE_D))
        compose.waitForIdle()
        assertEquals("aBd", typed())

        // Ctrl+L right after closing it, while it is still on its way out: the letters replace the address.
        compose.runOnUiThread { c.palette = null }
        press(key(KeyEvent.KEYCODE_L, ctrl = true), *stroke(KeyEvent.KEYCODE_X))
        compose.waitForIdle()
        assertEquals("x", typed())

        // Esc closes it before it has the keyboard too, and nothing typed then is left for the next one.
        compose.runOnUiThread { c.palette = null }
        compose.waitForIdle()
        press(key(KeyEvent.KEYCODE_T, ctrl = true), *stroke(KeyEvent.KEYCODE_Y), key(KeyEvent.KEYCODE_ESCAPE))
        compose.waitForIdle()
        assertNull(c.palette)
        press(key(KeyEvent.KEYCODE_T, ctrl = true), *stroke(KeyEvent.KEYCODE_Z))
        compose.waitForIdle()
        assertEquals("z", typed())
    }

    @Test
    fun returnTypedRightAfterCtrlTOpensWhatWasTyped() {
        val page = open("https://page.test/", "Page")
        press(key(KeyEvent.KEYCODE_T, ctrl = true), *stroke(KeyEvent.KEYCODE_Q), *stroke(KeyEvent.KEYCODE_J), *stroke(KeyEvent.KEYCODE_ENTER))
        compose.waitForIdle()
        assertNull(c.palette)
        val opened = c.selectedTabId()!!
        assertTrue(opened != page)
        assertEquals(Urls.searchUrl("qj", c.searchTemplate()), app.store.current.tab(opened)!!.url)
    }

    @Test
    fun tabMovesThroughThePalettesRows() {
        open("https://one.test/", "Row one")
        open("https://two.test/", "Row two")
        open("https://three.test/", "Row three")
        compose.runOnUiThread { c.paletteText = ""; c.palette = PaletteMode.EDIT }
        compose.waitForIdle()
        val rows = isSelected() and hasAnyAncestor(hasTestTag("palette-sheet"))
        fun selected() = compose.onNode(rows).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.first()?.text
        val first = selected()
        field.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Tab) }
        compose.waitForIdle()
        val second = selected()
        assertTrue("$first, then $second", second != first)
        field.assertIsFocused()
        field.performKeyInput { withKeyDown(androidx.compose.ui.input.key.Key.ShiftLeft) { pressKey(androidx.compose.ui.input.key.Key.Tab) } }
        compose.waitForIdle()
        assertEquals(first, selected())
        field.assertIsFocused()
    }

    @Test
    fun aWebsiteGetsItsOwnShortcutsFirst() {
        val page = open("https://editor.test/", "Editor")
        val wv = app.engine.peekSession(page)!!.webView!!
        // Robolectric's WebView never takes focus: stand in for it.
        c.pageHasKeyboard = { it === wv }
        fun sidebar() = app.store.current.window(c.windowId)!!.sidebarVisible
        assertTrue(sidebar())
        val save = key(KeyEvent.KEYCODE_S, ctrl = true)
        compose.runOnUiThread { assertFalse("the page is asked first", Shortcuts.handle(c, save)) }
        assertTrue(sidebar())
        // The page didn't use it: the browser's shortcut runs, once.
        compose.runOnUiThread { wv.webViewClient.onUnhandledKeyEvent(wv, save) }
        compose.waitForIdle()
        assertFalse(sidebar())
        compose.runOnUiThread { wv.webViewClient.onUnhandledKeyEvent(wv, save) }
        compose.waitForIdle()
        assertFalse("not twice for one press", sidebar())
        // A key that never went through the browser first isn't a shortcut either.
        compose.runOnUiThread { wv.webViewClient.onUnhandledKeyEvent(wv, key(KeyEvent.KEYCODE_S, ctrl = true)) }
        compose.waitForIdle()
        assertFalse(sidebar())

        // The browser's own keys never wait for the page.
        for (e in listOf(key(KeyEvent.KEYCODE_EQUALS, ctrl = true), key(KeyEvent.KEYCODE_1, ctrl = true), key(KeyEvent.KEYCODE_TAB, ctrl = true), key(KeyEvent.KEYCODE_L, ctrl = true))) {
            compose.runOnUiThread { assertTrue("$e", Shortcuts.handle(c, e)) }
        }
        assertEquals(PaletteMode.EDIT, c.palette)
        // With the palette over the page, the keys are the browser's again.
        compose.runOnUiThread { c.select(page); assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_S, ctrl = true))) }
        assertTrue(sidebar())
    }

    @Test
    fun selectingWordsInATextFieldLeavesTheSplitAlone() {
        val a = open("https://a.test/", "A")
        val b = open("https://b.test/", "B")
        compose.runOnUiThread { c.splitWith(a, b) }
        compose.waitForIdle()
        fun order() = app.store.current.split(app.store.current.tab(a)?.splitGroupId)!!.tabIds
        val before = order()
        lateinit var edit: EditText
        compose.runOnUiThread {
            edit = EditText(compose.activity)
            compose.activity.addContentView(edit, ViewGroup.LayoutParams(200, 100))
        }
        compose.waitForIdle()
        compose.runOnUiThread {
            assertTrue(edit.requestFocus())
            assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_LEFT, ctrl = true, shift = true)))
            assertFalse(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = true, shift = true)))
        }
        assertEquals(before, order())
        compose.runOnUiThread {
            (edit.parent as ViewGroup).removeView(edit)
            assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_DPAD_LEFT, ctrl = true, shift = true)))
        }
        assertEquals(before.reversed(), order())
    }

    @Test
    fun ctrlFGoesBackToTheFindFieldWithItsTextSelected() {
        open("https://find.test/", "Find")
        compose.runOnUiThread { c.openFind() }
        compose.waitForIdle()
        field.performTextInput("foo")
        compose.waitForIdle()
        // The keyboard goes elsewhere (the palette here; a click in the page on the tablet).
        compose.runOnUiThread { c.editAddress() }
        compose.waitForIdle()
        compose.runOnUiThread { c.palette = null }
        compose.waitForIdle()
        compose.runOnUiThread { assertTrue(Shortcuts.handle(c, key(KeyEvent.KEYCODE_F, ctrl = true))) }
        compose.waitForIdle()
        field.assertIsFocused()
        field.performTextInput("bar")
        compose.waitForIdle()
        assertEquals("the old search is replaced", "bar", typed())
    }

    @Test
    fun aTabLeftWithTheFindBarOpenLosesItsHighlights() {
        val a = open("https://a.test/", "A")
        val b = open("https://b.test/", "B")
        compose.runOnUiThread { c.select(a) }
        compose.waitForIdle()
        compose.runOnUiThread { c.openFind() }
        compose.waitForIdle()
        field.performTextInput("foo")
        compose.waitForIdle()
        assertEquals("foo", app.engine.session(a).find?.query)
        compose.runOnUiThread { c.select(b) }
        compose.waitForIdle()
        compose.runOnUiThread { c.closeFind() }
        compose.waitForIdle()
        assertNull(app.engine.session(a).find)
    }

    @Test
    fun aPeekOrReaderDoesntStayOverAnotherPage() {
        val a = open("https://a.test/", "A")
        val b = open("https://b.test/", "B")
        fun peek() {
            compose.runOnUiThread { c.peekUrl("https://peek.test/", app.engine.session(b)) }
            compose.waitForIdle()
            assertNotNull(c.peek)
        }
        peek()
        compose.runOnUiThread { c.select(a) }
        assertNull("a tab picked with a Peek open", c.peek)
        compose.waitForIdle()
        peek()
        // The palette over a Peek: the address opens in the tab under it, which then shows.
        compose.runOnUiThread { c.open("https://typed.test/", OpenIn.CURRENT) }
        assertNull(c.peek)
        assertEquals("https://typed.test/", org.robolectric.Shadows.shadowOf(app.engine.session(a).webView!!).lastLoadedUrl)
        // Opened as a tab, the Peek's own page isn't thrown away.
        peek()
        val peeked = c.peek!!.session.tabId
        compose.runOnUiThread { c.promotePeek() }
        assertEquals(peeked, c.selectedTabId())
        assertNotNull(app.engine.peekSession(peeked)?.webView)
        compose.waitForIdle()

        // The Reader goes with its article's tab, however the window leaves it.
        compose.runOnUiThread { c.reader = ReaderContent(peeked, "Peek", null, "<p>Text</p>", null) }
        compose.waitForIdle()
        assertNotNull(c.reader)
        compose.runOnUiThread { c.switchSpace(app.store.createSpace("Elsewhere", "E", c.currentSpace().theme).id) }
        compose.waitForIdle()
        assertNull(c.reader)
    }
}
