package app.strata.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.MutableContextWrapper
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.HistoryDb
import app.strata.browser.engine.BrowserWebView
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.TabEngine
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.TabKind
import app.strata.browser.ui.WindowController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Trackpad swipes and mouse buttons over a page, and what pages ask of the browser through the bridge. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PageScriptsTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    private open inner class TestHost(override val windowId: String) : WindowHost {
        override val activityContext: android.content.Context get() = app
        override val isCompact = false
        override fun showContextMenu(session: TabSession, info: ContextInfo) {}
        override fun showFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams) = false
        override fun onTabOpenedFromPage(tabId: String, background: Boolean) {}
        override fun peek(url: String, source: TabSession) {}
        override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) = onResult(false)
        override fun onSwipeNavigate(session: TabSession, back: Boolean) {}
        override fun onElementPicked(session: TabSession, selector: String, host: String) {}
        override fun openLinkFromPage(session: TabSession, url: String, background: Boolean) {}
    }

    // ---- Trackpad and mouse -------------------------------------------------------------------

    private val navigated = mutableListOf<String>()
    private var arrow = 0f

    /** A page with history both ways, in a window (a view outside one runs nothing it posts). */
    private fun page() = BrowserWebView(MutableContextWrapper(app), "swipe").apply {
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS) // Robolectric's clock starts at almost nothing
        Robolectric.buildActivity(android.app.Activity::class.java).setup().get().setContentView(this)
        input = object : BrowserWebView.InputListener {
            override fun canSwipeNavigate(back: Boolean) = true
            override fun onSwipeProgress(progress: Float) { arrow = progress }
            override fun onSwipeNavigate(back: Boolean) { navigated += if (back) "back" else "forward" }
            override fun onContextMenu(view: BrowserWebView, x: Float, y: Float, fromMouse: Boolean) = false
            override fun onUserInput() {}
            override fun onKeyShortcut(event: KeyEvent) = false
        }
    }

    private fun mouse(action: Int, tool: Int = MotionEvent.TOOL_TYPE_FINGER, classification: Int = 0, button: Int = 0, set: MotionEvent.PointerCoords.() -> Unit = {}): MotionEvent {
        val now = SystemClock.uptimeMillis()
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = 100f; y = 100f; set() })
        return MotionEvent.obtain(now, now, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0, 0, classification)!!.also {
            if (button != 0) MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType).invoke(it, button)
        }
    }

    /** Two fingers moving sideways by [dp] (to the right when positive), as Android 14+ reports it. */
    private fun BrowserWebView.twoFingers(dp: Float, dy: Float = 0f, overscrollAfter: Int? = null) {
        val swipe = MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE
        val d = resources.displayMetrics.density
        val steps = 20
        dispatchTouchEvent(mouse(MotionEvent.ACTION_DOWN, classification = swipe))
        repeat(steps) { i ->
            dispatchTouchEvent(mouse(MotionEvent.ACTION_MOVE, classification = swipe) {
                setAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, -dp * d / steps)
                setAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, -dy * d / steps)
            })
            if (i == overscrollAfter) onOverScrolledForTest(sideways = true)
        }
        dispatchTouchEvent(mouse(MotionEvent.ACTION_UP, classification = swipe))
    }

    @Test
    fun aSidewaysSwipeInsideThePageScrollsItInsteadOfNavigating() {
        val wv = page()
        // A carousel, wide table or code block scrolls: the page itself never overscrolls.
        wv.twoFingers(300f)
        wv.twoFingers(-300f)
        assertEquals(emptyList<String>(), navigated)
        assertEquals(0f, arrow)
        // With nothing left to scroll the page overscrolls sideways: Back, and Forward the other way.
        wv.twoFingers(300f, overscrollAfter = 2)
        assertEquals(listOf("back"), navigated)
        wv.twoFingers(-300f, overscrollAfter = 0)
        assertEquals(listOf("back", "forward"), navigated)
        assertEquals("the arrow goes away", 0f, arrow)
        // Too short a swipe, or a vertical scroll that drifts sideways past the page's edge: nothing.
        wv.twoFingers(100f, overscrollAfter = 0)
        wv.twoFingers(200f, dy = 400f, overscrollAfter = 0)
        assertEquals(2, navigated.size)
    }

    @Test
    fun sidewaysWheelEventsNavigateOnlyOnceThePageOverscrolls() {
        val wv = page()
        fun wheel(h: Float, overscroll: Boolean) {
            repeat(10) { i ->
                wv.onGenericMotionEvent(mouse(MotionEvent.ACTION_SCROLL) { setAxisValue(MotionEvent.AXIS_HSCROLL, h) })
                if (overscroll && i == 0) wv.onOverScrolledForTest(sideways = true)
            }
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS)
        }
        wheel(-1f, overscroll = false)
        wheel(1f, overscroll = false)
        assertEquals(emptyList<String>(), navigated)
        wheel(-1f, overscroll = true)
        assertEquals(listOf("back"), navigated)
        wheel(1f, overscroll = true)
        assertEquals(listOf("back", "forward"), navigated)
        // One gesture's overscroll doesn't carry over to the next.
        wheel(-1f, overscroll = false)
        assertEquals(2, navigated.size)
    }

    @Test
    fun theMousesBackButtonIsLeftToTheBackKeyAndroidSendsForIt() {
        val wv = page()
        val tool = MotionEvent.TOOL_TYPE_MOUSE
        fun click(button: Int) = listOf(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE).map { wv.onGenericMotionEvent(mouse(it, tool, button = button)) }
        // Taken from the page (Chromium goes back on the release too), and not acted on here.
        assertEquals(listOf(true, true), click(MotionEvent.BUTTON_BACK))
        assertEquals(emptyList<String>(), navigated)
        // Nothing handles a forward key: that button navigates, once.
        assertEquals(listOf(true, true), click(MotionEvent.BUTTON_FORWARD))
        assertEquals(listOf("forward"), navigated)
    }

    // ---- The bridge ---------------------------------------------------------------------------

    @Test
    fun aPageLearnsNothingAboutOtherSitesThroughTheBridge() {
        val host = TestHost("bridge-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val default = app.settings.current.defaultZoom
        app.history.setSiteSetting(space.storageId, "bank.example", TabEngine.SITE_ZOOM, "150")
        app.history.setSiteSetting(space.storageId, "nosy.example", TabEngine.SITE_ZOOM, "125")
        val tab = app.store.openTab(space.id, "https://nosy.example/", TabKind.TEMP)
        app.engine.attach(tab.id, FrameLayout(app), host)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        val s = app.engine.session(tab.id)
        assertEquals("https://nosy.example/", s.pageUrlForBlocking)
        val bridge = s.webView!!.getTag(R.id.strata_bridge) as JsBridge
        assertEquals("its own zoom", 125, bridge.zoom("https://nosy.example/page"))
        assertEquals("not another site's", 125, bridge.zoom("https://bank.example/"))
        // Made-up hosts of any length aren't looked up, so they can't fill the cache.
        bridge.zoom("https://" + "a".repeat(10_000) + ".example/")
        app.engine.siteZoom(s, "https://" + "b".repeat(10_000) + ".example/")
        val cache = HistoryDb::class.java.getDeclaredField("siteCache").apply { isAccessible = true }.get(app.history) as Map<*, *>
        assertTrue(cache.keys.none { (it as String).length > 1000 })

        // Nor whether blocking is off for another site.
        val asked = mutableListOf<String>()
        val probe = JsBridge(TabSession("probe").apply { pageUrlForBlocking = "https://nosy.example/" }, app.blocker,
            levelFor = { asked += it; BlockingLevel.OFF }, zoomFor = { default }, events = object : JsBridge.Events {
                override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
                override fun onElementPicked(session: TabSession, selector: String, host: String) {}
                override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {}
            })
        probe.cosmetic("https://frame.example/", "https://bank.example/")
        assertEquals(listOf("https://nosy.example/"), asked)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aPageItsServiceWorkerAnswersGetsItsOwnSitesBlocking() {
        val host = TestHost("worker-window").also { app.engine.registerHost(it) }
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://a.example/", TabKind.TEMP)
        app.engine.attach(tab.id, FrameLayout(app), host)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        shadowOf(wv).webViewClient.onPageStarted(wv, "https://a.example/", null)
        val asked = mutableListOf<String>()
        val probe = JsBridge(s, app.blocker, levelFor = { asked += it; BlockingLevel.OFF }, zoomFor = { 100 }, events = object : JsBridge.Events {
            override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {}
        })
        // A link to it: its document never asks the network, so the tab still names the page before.
        shadowOf(wv).webViewClient.shouldOverrideUrlLoading(wv, object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse("https://worker.example/")
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = true
            override fun getMethod() = "GET"
            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        })
        assertEquals("https://a.example/", s.pageUrlForBlocking)
        probe.cosmetic("https://worker.example/", "https://worker.example/")
        assertEquals("https://worker.example/", asked.last())
        probe.cosmetic("https://a.example/", "https://bank.example/")
        assertEquals("still nothing about other sites", "https://a.example/", asked.last())
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aPageNamesOnlyItsOwnDownloads() {
        val host = TestHost("names-window").also { app.engine.registerHost(it) }
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://nosy.example/", TabKind.TEMP)
        app.engine.attach(tab.id, FrameLayout(app), host)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        val wv = app.engine.session(tab.id).webView!!
        val bridge = wv.getTag(R.id.strata_bridge) as JsBridge
        bridge.downloadName("https://bank.example/statement", "photo.apk")
        assertEquals("photo.apk", bridge.downloadNameFor("https://bank.example/statement"))
        shadowOf(wv).webViewClient.onPageStarted(wv, "https://bank.example/", null)
        assertEquals("the next site's file keeps its own name", null, bridge.downloadNameFor("https://bank.example/statement"))
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aPageReachedThroughARedirectStillGetsItsOwnZoom() {
        val host = TestHost("redirect-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        app.history.setSiteSetting(space.storageId, "news.example", TabEngine.SITE_ZOOM, "150")
        val tab = app.store.openTab(space.id, "https://short.example/x", TabKind.TEMP)
        app.engine.attach(tab.id, FrameLayout(app), host)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        val wv = app.engine.session(tab.id).webView!!
        val bridge = wv.getTag(R.id.strata_bridge) as JsBridge
        // Without a navigation listener (older WebView) the tab still names the address that redirected.
        assertEquals(app.settings.current.defaultZoom, bridge.zoom("https://news.example/story"))
        shadowOf(wv).webViewClient.onPageStarted(wv, "https://news.example/story", null)
        assertTrue(shadowOf(wv).lastEvaluatedJavascript, shadowOf(wv).lastEvaluatedJavascript.contains("'${bridge.name}setZoom'](150)"))
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aFramesPrintButtonPrintsTheFramesDocumentOncePerTap() {
        val printed = mutableListOf<String>()
        val host = object : TestHost("print-window") {
            override fun printDocument(session: TabSession, html: String, baseUrl: String?, title: String) { printed += "$title|$baseUrl|$html" }
            override fun print(session: TabSession) { printed += "tab" }
        }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://shop.example/order", TabKind.TEMP)
        app.engine.attach(tab.id, FrameLayout(app), host)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        val wv = app.engine.session(tab.id).webView!!
        val bridge = wv.getTag(R.id.strata_bridge) as JsBridge
        fun drain(): List<String> { ShadowLooper.idleMainLooper(); return printed.toList().also { printed.clear() } }
        fun tap() {
            SystemClock.sleep(10)
            val now = SystemClock.uptimeMillis()
            wv.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        }
        // A page can't open the dialog by itself, or again and again after one tap.
        bridge.printPage("<p>Invoice</p>", "https://shop.example/invoice", "Invoice")
        assertEquals(emptyList<String>(), drain())
        tap()
        bridge.printPage("<p>Invoice</p>", "https://shop.example/invoice", "Invoice")
        bridge.printPage("<p>Invoice</p>", "https://shop.example/invoice", "Invoice")
        bridge.print()
        assertEquals(listOf("Invoice|https://shop.example/invoice|<p>Invoice</p>"), drain())
        // A document that claims another site's address isn't loaded as that site.
        tap()
        bridge.printPage("<p>x</p>", "https://bank.example/", null)
        assertEquals(listOf("|null|<p>x</p>"), drain())
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aHandedOverDocumentIsPrintedFromAScriptlessPageOfItsOwn() {
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://shop.example/order", TabKind.TEMP)
        val ready = mutableListOf<android.webkit.WebView>()
        val wv = app.engine.openForPrinting(tab.id, app, "<p>Invoice</p>", "https://shop.example/invoice") { ready += it }
        assertFalse(wv.settings.javaScriptEnabled)
        val loaded = shadowOf(wv).lastLoadDataWithBaseURL
        assertEquals("https://shop.example/invoice" to "<p>Invoice</p>", loaded.baseUrl to loaded.data)
        assertTrue("once its images are there", ready.isEmpty())
        shadowOf(wv).webViewClient.onPageFinished(wv, "https://shop.example/invoice")
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        assertEquals(listOf(wv), ready)
        // An image that never arrives doesn't hold it back for good.
        val slow = app.engine.openForPrinting(tab.id, app, "<p>Slow</p>", null) { ready += it }
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        assertEquals(listOf(wv, slow), ready)
        // A renderer killed for memory takes only this page down.
        assertTrue(shadowOf(slow).webViewClient.onRenderProcessGone(slow, null))
        app.store.removeTabs(setOf(tab.id))
    }

    // ---- Block Element ------------------------------------------------------------------------

    @Test
    fun blockElementInAPrivateTabLeavesNothingInSettings() {
        val c = WindowController(app, "private-picker")
        val private = app.store.openTab(app.privateSpace().id, "https://secret.example/", TabKind.TEMP)
        val normal = app.store.openTab(app.store.current.orderedSpaces().first { !it.isPrivate }.id, "https://news.example/", TabKind.TEMP)
        c.onElementPicked(".banner", "secret.example", private.id)
        assertFalse(app.settings.current.customFilters, app.settings.current.customFilters.contains("secret.example"))
        assertEquals("Element hidden until this page reloads", c.notice?.text)
        c.onElementPicked(".banner", "news.example", normal.id)
        assertTrue(app.settings.current.customFilters.contains("news.example##.banner"))
        app.settings.update { it.copy(customFilters = "") }
        app.store.removeTabs(setOf(private.id, normal.id))
    }

    @Test
    fun blockElementSaysSoWhenItCantStart() {
        val c = WindowController(app, "failed-picker")
        val tab = app.store.openTab(c.currentSpace().id, "https://strict.example/", TabKind.TEMP)
        c.select(tab.id)
        val host = TestHost("failed-picker")
        app.engine.attach(tab.id, FrameLayout(app), host)
        val wv = app.engine.session(tab.id).webView!!
        c.blockElement()
        assertTrue(shadowOf(wv).lastEvaluatedJavascript.contains("Block Element picker"))
        // The script hands back true once its bar is on the page; one that threw comes back as null.
        shadowOf(wv).lastEvaluatedJavascriptCallback.onReceiveValue("true")
        assertNull(c.notice)
        shadowOf(wv).lastEvaluatedJavascriptCallback.onReceiveValue("null")
        assertEquals("Block Element doesn't work on this page", c.notice?.text)
        app.engine.close(tab.id)
    }
}

/** The page's right-click menu, in a real window. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class PageMenuTest {
    @get:Rule val compose = createAndroidComposeRule<BrowserActivity>()

    @Test
    fun cutPasteAndSelectAllReachTheFieldInWhicheverFrameItIs() {
        val app = compose.activity.application as StrataApp
        val c = compose.activity.controller
        lateinit var tab: String
        compose.runOnUiThread {
            tab = app.store.openTab(c.currentSpace().id, "https://comments.example/", TabKind.TEMP).id
            c.select(tab)
        }
        compose.waitForIdle()
        val session = app.engine.session(tab)
        val wv = session.webView!!
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", "pasted"))
        val keys = mutableListOf<Int>()
        val real = wv.input!!
        wv.input = object : BrowserWebView.InputListener by real {
            override fun onKeyShortcut(event: KeyEvent): Boolean { if (event.isCtrlPressed) keys += event.keyCode; return true }
        }
        fun choose(entry: String): List<Int> {
            keys.clear()
            compose.runOnUiThread { c.contextMenu = session to ContextInfo(null, null, null, 640f, 300f, fromMouse = true, selection = "abc", editable = true) }
            compose.waitForIdle()
            compose.onNodeWithText(entry).performClick()
            compose.waitForIdle()
            ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            assertNull(c.contextMenu)
            return keys.toList()
        }
        // execCommand only ever ran in the page's top document. The page gets the keys instead.
        assertEquals(listOf(KeyEvent.KEYCODE_V), choose("Paste"))
        assertEquals(listOf(KeyEvent.KEYCODE_X), choose("Cut"))
        assertEquals(listOf(KeyEvent.KEYCODE_A), choose("Select All"))
        assertFalse(shadowOf(wv).lastEvaluatedJavascript.orEmpty().contains("execCommand"))
    }
}
