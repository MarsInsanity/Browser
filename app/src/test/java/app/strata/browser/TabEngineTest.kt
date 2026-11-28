package app.strata.browser

import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.MediaState
import app.strata.browser.engine.PageError
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class TabEngineTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()

    private fun host(id: String) = object : WindowHost {
        override val windowId = id
        override val activityContext: android.content.Context = app
        override val isCompact = false
        override fun showContextMenu(session: TabSession, info: ContextInfo) {}
        override fun showFileChooser(callback: android.webkit.ValueCallback<Array<android.net.Uri>>, params: android.webkit.WebChromeClient.FileChooserParams) = false
        override fun onTabOpenedFromPage(tabId: String, background: Boolean) {}
        override fun peek(url: String, source: TabSession) {}
        override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) {}
        override fun onSwipeNavigate(session: TabSession, back: Boolean) {}
        override fun onElementPicked(session: TabSession, selector: String, host: String) {}
        override fun openLinkFromPage(session: TabSession, url: String, background: Boolean) {}
    }

    /** The first page of a new WebView waits (up to 4 s) for the blocker, which never loads on the JVM. */
    private fun idlePastBlockerWait() = ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)

    @Test
    fun navigatingAnUnloadedTabGoesToTheNewAddressAndKeepsItsHistory() {
        val host = host("engine-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://home.test/", TabKind.SAVED, title = "Home")
        assertEquals("https://home.test/", tab.homeUrl)
        val container = FrameLayout(app)
        app.engine.attach(tab.id, container, host)
        idlePastBlockerWait()
        val s = app.engine.session(tab.id)
        val first = s.webView!!
        assertEquals("https://home.test/", shadowOf(first).lastLoadedUrl)
        app.engine.load(tab.id, "https://home.test/deep")
        shadowOf(first).pushEntryToHistory("https://home.test/")
        shadowOf(first).pushEntryToHistory("https://home.test/deep")

        // Unloaded (LRU limit, memory pressure): showing it again restores the page and its history.
        app.engine.detach(tab.id, container)
        app.engine.unload(tab.id)
        assertNull(s.webView)
        app.engine.attach(tab.id, container, host)
        idlePastBlockerWait()
        assertEquals("restored, not reloaded from the stored address", "https://home.test/deep", shadowOf(s.webView).lastLoadedUrl)
        assertEquals(2, s.webView!!.copyBackForwardList().size)

        // Unloaded again, then "Return to Saved URL": the home page, not the restored old page.
        app.engine.detach(tab.id, container)
        app.engine.unload(tab.id)
        assertNull(s.webView)
        app.engine.load(tab.id, tab.homeUrl!!)
        idlePastBlockerWait()
        assertNotNull(s.webView)
        assertEquals("https://home.test/", shadowOf(s.webView).lastLoadedUrl)
        assertEquals("back history survives", 2, s.webView!!.copyBackForwardList().size)
        assertEquals("https://home.test/", app.store.current.tab(tab.id)!!.url)
        app.engine.unregisterHost(host)
    }

    @Test
    fun theLiveTabLimitUnloadsOnlyHiddenIdleTabs() {
        app.settings.update { it.copy(maxLiveTabs = 2) }
        val host = host("limit-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tabs = (1..6).map { app.store.openTab(space.id, "https://t$it.test/", TabKind.TEMP) }
        val (idle, keep, playing, idle2, shown, shown2) = tabs
        app.store.updateTab(keep.id) { it.copy(keepLoaded = true) }
        fun show(id: String) = FrameLayout(app).also { app.engine.attach(id, it, host) }
        for (t in listOf(idle, keep, playing, idle2)) {
            val box = show(t.id)
            if (t == playing) app.engine.session(t.id).media = MediaState(has = true, playing = true)
            app.engine.detach(t.id, box)
        }
        show(shown.id)
        show(shown2.id)
        assertFalse("least recently used hidden tab", app.engine.isLoaded(idle.id))
        assertFalse(app.engine.isLoaded(idle2.id))
        assertTrue("Keep loaded", app.engine.isLoaded(keep.id))
        assertTrue("playing media", app.engine.isLoaded(playing.id))
        assertTrue("on screen", app.engine.isLoaded(shown.id))
        assertTrue("on screen", app.engine.isLoaded(shown2.id))
        app.engine.unregisterHost(host)
    }

    @Test
    fun aKilledRendererShowsTheErrorAndComesBackByItselfOnceAMinuteAtMost() {
        // Robolectric's uptime starts near zero; a real device has been up for more than a minute.
        ShadowLooper.idleMainLooper(61, TimeUnit.SECONDS)
        val host = host("crash-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://heavy.test/", TabKind.TEMP)
        val container = FrameLayout(app)
        val s = app.engine.session(tab.id)
        fun show(): android.webkit.WebView {
            app.engine.attach(tab.id, container, host)
            idlePastBlockerWait()
            return s.webView!!
        }
        fun gone(view: android.webkit.WebView, crashed: Boolean): Boolean =
            shadowOf(view).webViewClient.onRenderProcessGone(view, object : android.webkit.RenderProcessGoneDetail() {
                override fun didCrash() = crashed
                override fun rendererPriorityAtExit() = 0
            })

        // Killed for memory while on screen: the app survives, the page shows the error, then reloads once.
        val first = show()
        assertTrue("returning false takes the whole app down", gone(first, crashed = false))
        assertNull(s.webView)
        assertEquals(PageError.Crashed(outOfMemory = true), s.error)
        assertEquals(0, container.childCount)
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS)
        assertNull("an OOM-killed page on screen comes back once", s.error)
        val second = show()

        // Killed again within a minute: it waits for Reload, and showing it doesn't recreate it.
        assertTrue(gone(second, crashed = false))
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS)
        assertEquals(PageError.Crashed(outOfMemory = true), s.error)
        app.engine.attach(tab.id, container, host)
        assertNull("a crashed page is never recreated by itself", s.webView)
        app.engine.reload(tab.id)
        assertNull(s.error)
        val third = show()

        // A renderer that crashed (not one killed for memory) waits for Reload even after a minute.
        ShadowLooper.idleMainLooper(61, TimeUnit.SECONDS)
        assertTrue(gone(third, crashed = true))
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS)
        assertEquals(PageError.Crashed(outOfMemory = false), s.error)
        assertNull(s.webView)

        // The renderer of a WebView the tab no longer uses only takes that WebView down.
        app.engine.reload(tab.id)
        val fourth = show()
        assertTrue(gone(first, crashed = true))
        assertNull(s.error)
        assertTrue(s.webView === fourth)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    private operator fun <T> List<T>.component6() = this[5]
}
