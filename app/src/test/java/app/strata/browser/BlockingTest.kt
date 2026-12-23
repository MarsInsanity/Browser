package app.strata.browser

import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.adblock.FilterLists
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.PageError
import app.strata.browser.engine.TabEngine
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.TabKind
import app.strata.browser.ui.page.ErrorOverlay
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ScrollWheel
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal fun request(url: String, mainFrame: Boolean, redirect: Boolean = false, headers: Map<String, String> = emptyMap()) =
    object : WebResourceRequest {
        override fun getUrl(): android.net.Uri = android.net.Uri.parse(url)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = redirect
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = headers
    }

/** How pages are tied to the blocker (the matching itself is tested in rust/adblock-jni). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class BlockingTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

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

    /** A loaded tab and its WebView (attached to a window that is never shown). */
    private fun openPage(url: String, windowId: String): Pair<TabSession, WebView> {
        val h = host(windowId)
        app.engine.registerHost(h)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, url, TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), h)
        val s = app.engine.session(tab.id)
        return s to s.webView!!
    }

    @Test
    fun balancedHasThePrivacyAndBadwareLists() {
        // As the parity spec lists them: the generic tracking-parameter rules (fbclid, gclid, ...)
        // live in uBlock Privacy, and "Strip tracking parameters" is on by default.
        val ids = FilterLists.forLevel(BlockingLevel.BALANCED, emptyList()).map { it.id }
        org.junit.Assert.assertTrue(ids.toString(), ids.containsAll(listOf("easylist", "easyprivacy", "ubo-privacy", "ubo-badware")))
        org.junit.Assert.assertFalse(ids.contains("ubo-cookies"))
    }

    @Test
    fun theSiteBlockingSwitchIsSeenByTheReloadThatFollowsIt() {
        // Site Controls writes the setting and reloads at once; the database write is queued.
        val db = app.history
        repeat(20) { i ->
            val host = "switch$i.test"
            assertEquals(null, db.siteSettings("s", host)["blocking"])
            db.setSiteSetting("s", host, "blocking", "off")
            assertEquals("off", db.siteSettings("s", host)["blocking"])
            db.setSiteSetting("s", host, "zoom", "120")
            db.setSiteSetting("s", host, "blocking", null)
            assertEquals(mapOf("zoom" to "120"), db.siteSettings("s", host))
            db.clearSiteSettings("s", host)
            assertEquals(emptyMap<String, String>(), db.siteSettings("s", host))
        }
    }

    @Test
    fun reloadingAfterTheSiteSwitchUsesTheNewLevel() {
        val (s, _) = openPage("https://reload.test/a", "blocking-reload")
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        org.junit.Assert.assertNotEquals(BlockingLevel.OFF, s.levelCache)
        // Site Controls: "Allow on this site", then reload.
        app.history.setSiteSetting(space.storageId, "reload.test", "blocking", "off")
        app.engine.reload(s.tabId)
        assertEquals(BlockingLevel.OFF, s.levelCache)
        app.history.setSiteSetting(space.storageId, "reload.test", "blocking", null)
        app.engine.reload(s.tabId)
        org.junit.Assert.assertNotEquals(BlockingLevel.OFF, s.levelCache)
    }

    @Test
    fun changingASpacesLevelReachesItsOpenPages() {
        val (s, _) = openPage("https://spa.test/", "blocking-levels")
        val space = app.store.current.space(app.store.current.tab(s.tabId)!!.spaceId)!!
        val before = space.settings.blocking
        org.junit.Assert.assertNotEquals(BlockingLevel.OFF, s.levelCache)
        app.store.setSpaceBlocking(space.id, BlockingLevel.OFF)
        app.engine.refreshBlockingLevels()
        assertEquals(BlockingLevel.OFF, s.levelCache)
        app.store.setSpaceBlocking(space.id, before)
        app.engine.refreshBlockingLevels()
        org.junit.Assert.assertNotEquals(BlockingLevel.OFF, s.levelCache)
    }

    @Test
    fun theBlockedCountShowsEveryBlock() {
        val (s, _) = openPage("https://lazy.test/", "blocking-count")
        s.blockedCounter.set(0)
        val count = TabEngine::class.java.getDeclaredMethod("countBlocked", TabSession::class.java).apply { isAccessible = true }
        // Ads lazy-loaded after the page finished: 7 blocks, no page callback after them.
        repeat(7) { count.invoke(app.engine, s) }
        org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(7, s.blocked)
        count.invoke(app.engine, s)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(8, s.blocked)
    }

    @Test
    fun framesFollowTheTopPagesBlockingSwitch() {
        // A player or checkout frame on a site with blocking off gets no cosmetics or scriptlets,
        // and a frame from a site with blocking off is still filtered on other sites.
        val asked = mutableListOf<String>()
        val s = TabSession("bridge-levels").apply { pageUrlForBlocking = "https://news.test/story" }
        val events = object : JsBridge.Events {
            override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {}
        }
        val bridge = JsBridge(s, app.blocker, levelFor = { asked += it; BlockingLevel.OFF }, zoomFor = { 100 }, events = events)
        org.junit.Assert.assertNull(bridge.cosmetic("https://www.youtube.com/embed/x", "https://news.test/"))
        assertEquals("https://news.test/", asked.last())
        // No ancestor origins (or a junk value): the tab's page decides.
        bridge.cosmetic("https://www.youtube.com/embed/x", "")
        assertEquals("https://news.test/story", asked.last())
        bridge.cosmetic("https://www.youtube.com/embed/x", "javascript:x")
        assertEquals("https://news.test/story", asked.last())
    }

    @Test
    fun scriptletsRunOnceInAFrameThatGetsBothCopies() {
        // A cross-origin frame whose origin has a native registration also runs content.js's copy:
        // both are wrapped in the same once-guard (checked in Chromium; here, that they match).
        val wrapped = TabEngine.runOnce("CODE", "__BRIDGE__")
        val (before, after) = wrapped.substringBefore("CODE") to wrapped.substringAfter("CODE")
        val js = app.assets.open("js/content.js").bufferedReader().use { it.readText() }
        val expected = "\"${before.replace("\n", "\\n")}\" + res.script + '${after.replace("\n", "\\n")}'"
        org.junit.Assert.assertTrue("content.js wraps its copy as TabEngine.runOnce does: $expected", js.contains(expected))
        org.junit.Assert.assertTrue(wrapped.startsWith("(function(){if(window['__BRIDGE__sl'])return;"))
    }

    @Test
    fun aNewDocumentIsMatchedAgainstItselfFromItsFirstRequest() {
        val (s, wv) = openPage("https://news.test/", "blocking-context")
        val client = shadowOf(wv).webViewClient
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        assertEquals("a new tab is matched against its page, not as first-party requests", "https://news.test/", s.pageUrlForBlocking)
        app.history.setSiteSetting(space.storageId, "off.test", "blocking", "off")
        s.blockedCounter.set(7)

        // The main-frame request comes before any subresource of the new document (and long before
        // the posted onPageStarted): the page, its level and its count switch right there.
        client.shouldInterceptRequest(wv, request("https://off.test/article", mainFrame = true))
        assertEquals("https://off.test/article", s.pageUrlForBlocking)
        assertEquals(BlockingLevel.OFF, s.levelCache)
        assertEquals(0, s.blockedCounter.get())

        // Blocks counted before the page callback belong to the new page.
        s.blockedCounter.set(2)
        client.onPageStarted(wv, "https://off.test/article", null)
        assertEquals(2, s.blocked)

        // A cross-site redirect switches the context before its document loads.
        client.shouldOverrideUrlLoading(wv, request("https://news.test/next", mainFrame = true, redirect = true))
        assertEquals("https://news.test/next", s.pageUrlForBlocking)
        org.junit.Assert.assertNotEquals(BlockingLevel.OFF, s.levelCache)
        app.history.setSiteSetting(space.storageId, "off.test", "blocking", null)
    }
}

/** The notice shown instead of a page the lists block. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class BlockedPageTest {
    @get:org.junit.Rule val compose = androidx.compose.ui.test.junit4.createComposeRule()

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(sdk = [35], qualifiers = "w1000dp-h800dp-mdpi")
    fun aNoticeLeavesTrackpadSwipesToThePageUnderIt() {
        var height by androidx.compose.runtime.mutableStateOf(800)
        var reached = 0
        compose.setContent {
            Box(Modifier.size(1000.dp, height.dp)) {
                // Stands in for the page view, which turns swipes and a mouse's Forward button into navigation.
                Box(Modifier.fillMaxSize().pointerInput(Unit) { awaitPointerEventScope { while (true) { awaitPointerEvent(); reached++ } } }.testTag("page"))
                ErrorOverlay(PageError.Insecure("http://only-http.test/"), onRetry = {})
            }
        }
        compose.onNodeWithTag("page").performMouseInput { moveTo(androidx.compose.ui.geometry.Offset(60f, 60f)); scroll(3f, ScrollWheel.Horizontal) }
        compose.runOnIdle { assertTrue("the page view gets the events", reached > 0) }
        // Too low for the notice (a Peek): it scrolls instead, so its buttons stay in reach.
        height = 200
        compose.waitForIdle()
        compose.onNodeWithText("Continue to http://only-http.test").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aBlockedPageOffersGoingBackOrContinuingOnce() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://news.test/", TabKind.TEMP)
        app.engine.load(tab.id, "https://news.test/")
        val s = app.engine.session(tab.id)
        val blocked = PageError.Blocked("https://www.scam.test/prize")
        s.error = blocked
        var back = 0
        var continued = 0
        compose.setContent {
            ErrorOverlay(blocked, onRetry = {}, onBack = { back++ }, onContinue = { continued++ })
        }
        compose.onNodeWithText("Strata blocked scam.test", substring = true).assertExists()
        compose.onNodeWithText("Reload").assertDoesNotExist()
        compose.onNodeWithText("Go back").performClick()
        compose.onNodeWithText("Continue once").performClick()
        assertEquals(1, back)
        assertEquals(1, continued)

        // Go back: the notice goes, the page under it stays.
        compose.runOnIdle { app.engine.leaveBlocked(tab.id) }
        assertEquals(null, s.error)
        // Continue once: the blocked page opens, for this visit only.
        s.error = blocked
        compose.runOnIdle { app.engine.continueBlocked(tab.id) }
        assertEquals(null, s.error)
        assertEquals("www.scam.test", s.allowedDocumentHost)
        assertEquals("https://www.scam.test/prize", shadowOf(s.webView).lastLoadedUrl)
        // Leaving the site ends the exception.
        shadowOf(s.webView).webViewClient.shouldInterceptRequest(s.webView, request("https://news.test/", mainFrame = true))
        assertEquals(null, s.allowedDocumentHost)
    }
}
