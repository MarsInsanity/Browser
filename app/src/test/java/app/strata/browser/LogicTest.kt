package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.ui.SidebarItem
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.command.Calculator
import app.strata.browser.util.Urls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class LogicTest {
    private val ddg = "https://duckduckgo.com/?q=%s"

    @Test
    fun scriptletsAreRegisteredForRedirectSiblings() {
        val o = app.strata.browser.engine.TabEngine
        assertEquals(listOf("https://www.youtube.com", "https://youtube.com", "https://m.youtube.com"), o.scriptletOrigins("https://www.youtube.com/watch?v=1"))
        assertEquals(listOf("https://youtube.com", "https://www.youtube.com", "https://m.youtube.com"), o.scriptletOrigins("https://youtube.com/"))
        assertEquals(listOf("https://www.bbc.co.uk", "https://bbc.co.uk", "https://m.bbc.co.uk"), o.scriptletOrigins("https://www.bbc.co.uk/news"))
        assertEquals(listOf("https://music.youtube.com"), o.scriptletOrigins("https://music.youtube.com/"))
        assertEquals(emptyList<String>(), o.scriptletOrigins("about:blank"))
    }

    @Test
    fun windowsStayInRecentsAndArePrunedWhenGone() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val intent = BrowserActivity.windowIntent(app, app, app.store.current.orderedSpaces().first().id)
        val flags = intent.flags
        org.junit.Assert.assertTrue("closed windows must stay in Recents", flags and android.content.Intent.FLAG_ACTIVITY_RETAIN_IN_RECENTS != 0)
        org.junit.Assert.assertTrue(flags and android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT != 0)
        org.junit.Assert.assertTrue(flags and android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0)
        assertEquals("adjacent launches only from multi-window mode", 0, flags and android.content.Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        assertNotNull(app.store.current.window(intent.getStringExtra(BrowserActivity.EXTRA_WINDOW)!!))
        // Kept: the main window, windows still in Recents, and open windows.
        assertEquals(listOf("gone"), BrowserActivity.staleWindows(listOf("main", "recent", "open", "gone"), setOf("main", "recent")) { it == "open" })
    }

    @Test
    fun urlFixup() {
        assertEquals("https://example.com", Urls.fixup("example.com", ddg))
        assertEquals("https://example.com/path?q=1", Urls.fixup("example.com/path?q=1", ddg))
        assertEquals("http://localhost:3000", Urls.fixup("localhost:3000", ddg))
        assertEquals("http://192.168.1.1", Urls.fixup("192.168.1.1", ddg))
        assertEquals("https://duckduckgo.com/?q=hello%20world", Urls.fixup("hello world", ddg))
        assertEquals("https://duckduckgo.com/?q=kotlin", Urls.fixup("kotlin", ddg))
        assertEquals("https://news.ycombinator.com/", Urls.fixup("https://news.ycombinator.com/", ddg))
        assertEquals("about:blank", Urls.fixup("  ", ddg))
        assertEquals("[A \\[b\\]](https://x.test/a%29)", Urls.markdownLink("A [b]", "https://x.test/a)"))
        assertEquals("example.com", Urls.displayHost("https://www.example.com/a"))
        assertEquals("bbc.co.uk", Urls.baseDomain("news.bbc.co.uk"))
        assertTrue(Urls.sameSite("https://a.github.com", "https://github.com/x"))
    }

    @Test
    fun calculator() {
        assertEquals("168", Calculator.evaluate("24 * 7"))
        assertEquals("3.5", Calculator.evaluate("7/2"))
        assertEquals("1024", Calculator.evaluate("2^10"))
        assertEquals("9", Calculator.evaluate("(1+2)*3"))
        assertNull(Calculator.evaluate("hello"))
        assertNull(Calculator.evaluate("2024"))
    }

    @Test
    fun chromeIdentity() {
        val ua = app.strata.browser.engine.UserAgents
        // Brand lists real Chrome sends (GREASE brand and order depend on the major version).
        assertEquals(
            listOf("Not_A Brand" to "8", "Chromium" to "120", "Google Chrome" to "120"),
            ua.brandList(120, full = false, fullVersion = "120.0.6099.230").map { it.brand to it.version },
        )
        assertEquals(
            listOf("Not(A:Brand" to "99", "Google Chrome" to "133", "Chromium" to "133"),
            ua.brandList(133, full = false, fullVersion = "133.0.6943.49").map { it.brand to it.version },
        )
        assertTrue(ua.compare("159.0.8154.33", "157.0.7000.1") > 0)
        assertTrue(ua.compare("158.0.1.2", "158.0.1.10") < 0)
        // 2026-11-28 → Firefox 159 on the four-week cadence.
        assertEquals(159, ua.firefoxVersion(1_795_824_000_000L))
    }

    @Test
    fun searchProviders() {
        val (yt, terms) = app.strata.browser.ui.command.providerFor("yt lofi beats")!!
        assertEquals("YouTube", yt.name)
        assertEquals("lofi beats", terms)
        assertEquals("Claude", app.strata.browser.ui.command.providerFor("\$claude hello")!!.first.name)
        assertNull(app.strata.browser.ui.command.providerFor("yt"))
        assertNull(app.strata.browser.ui.command.providerFor("unknownkey something"))
    }

    @Test
    fun storeAndSidebar() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val store = app.store
        val space = store.createSpace("Test", "🧪", store.current.spaces.first().theme)
        val c = WindowController(app, "logic-window")
        c.switchSpace(space.id)

        val a = store.openTab(space.id, "https://a.test", title = "A")
        val b = store.openTab(space.id, "https://b.test", title = "B")
        // New current tabs go to the top.
        val currentOrder = c.sidebarItems(space.id, store.current, false).filterIsInstance<SidebarItem.TabRow>().map { it.tab.id }
        assertEquals(listOf(b.id, a.id), currentOrder)

        // Saving moves a tab above the divider and remembers its home URL.
        c.save(a.id)
        val saved = store.current.tab(a.id)!!
        assertEquals(TabKind.SAVED, saved.kind)
        assertEquals("https://a.test", saved.homeUrl)
        val items = c.sidebarItems(space.id, store.current, false)
        val divider = items.indexOf(SidebarItem.Divider)
        assertTrue(items.indexOfFirst { it is SidebarItem.TabRow && it.tab.id == a.id } < divider)

        // Folders and tabs sort together without crashing.
        val folder = store.createFolder(space.id, "F")
        c.moveToFolder(a.id, folder.id)
        val withFolder = c.sidebarItems(space.id, store.current, false)
        assertTrue(withFolder.any { it is SidebarItem.FolderRow && it.count == 1 })

        // Split View
        val d = store.openTab(space.id, "https://d.test", title = "D")
        c.select(b.id)
        c.splitWith(b.id, d.id)
        val group = store.current.split(store.current.tab(b.id)!!.splitGroupId)
        assertNotNull(group)
        assertEquals(listOf(b.id, d.id), group!!.tabIds)
        assertTrue(c.sidebarItems(space.id, store.current, false).any { it is SidebarItem.SplitRow })

        // Closing a current tab archives it and leaves the split dissolved.
        c.close(d.id)
        assertNull(store.current.tab(d.id))
        assertNull(store.current.tab(b.id)!!.splitGroupId)

        // Closing a saved tab keeps it in the sidebar.
        c.close(a.id)
        assertNotNull(store.current.tab(a.id))

        // Deleting a folder moves its contents up.
        store.deleteFolder(folder.id)
        assertNull(store.current.tab(a.id)!!.folderId)
    }
}
