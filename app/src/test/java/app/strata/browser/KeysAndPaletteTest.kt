package app.strata.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.view.KeyEvent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.HistoryItem
import app.strata.browser.input.Shortcuts
import app.strata.browser.model.Space
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.command.PaletteItem
import app.strata.browser.ui.command.PaletteSection
import app.strata.browser.ui.command.buildSections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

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
}
