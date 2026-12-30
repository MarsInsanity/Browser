package app.strata.browser

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.webkit.FailedLoad
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.DesktopMode
import app.strata.browser.engine.BrowserWebView
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.MediaState
import app.strata.browser.engine.PageError
import app.strata.browser.engine.PagePrompt
import app.strata.browser.engine.TabEngine
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.customtab.CustomTabConfig
import app.strata.browser.util.Urls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Which page a tab shows, goes back to and keeps, and which browser its site is told it talks to. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class NavigationTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()
    private val space get() = app.store.current.orderedSpaces().first { !it.isPrivate }

    private open inner class TestHost(override val windowId: String) : WindowHost {
        override val activityContext: Context get() = app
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

    private fun request(url: String, redirect: Boolean = false, gesture: Boolean = true, mainFrame: Boolean = true) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = redirect
        override fun hasGesture() = gesture
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    /** Past the longest a tab's first page waits for the blocker (4 s). */
    private fun idlePastBlockerWait() = ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)

    private fun session(tab: Tab) = app.engine.session(tab.id)
    private fun page(tab: Tab): BrowserWebView = session(tab).webView!!
    private fun stored(tab: Tab) = app.store.current.tab(tab.id)?.url
    private val WebView.client: WebViewClient get() = shadowOf(this).webViewClient
    private val WebView.shown: String? get() = copyBackForwardList().currentItem?.url

    /** What WebView reports when a page opens. */
    private fun WebView.opens(url: String, reload: Boolean = false) {
        if (!reload) shadowOf(this).pushEntryToHistory(url)
        client.onPageStarted(this, url, null)
        client.doUpdateVisitedHistory(this, url, reload)
        client.onPageFinished(this, url)
        ShadowLooper.idleMainLooper()
    }

    /** What WebView reports when an address can't be reached: its error page takes an entry in the history too. */
    private fun WebView.fails(url: String) {
        client.onPageStarted(this, url, null)
        client.onReceivedError(this, request(url), FailedLoad(WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_REFUSED"))
        client.onPageFinished(this, url)
        shadowOf(this).pushEntryToHistory(url)
        client.doUpdateVisitedHistory(this, url, false)
        shadowOf(this).webChromeClient.onReceivedTitle(this, "Webpage not available")
        ShadowLooper.idleMainLooper()
    }

    /** What WebView reports when the certificate of [url] is for another name: nothing opens. */
    private fun WebView.hasABadCertificate(url: String) {
        val handler = org.robolectric.util.ReflectionHelpers.callConstructor(android.webkit.SslErrorHandler::class.java)
        @Suppress("DEPRECATION") val cert = android.net.http.SslCertificate("x", "x", "2020-01-01", "2021-01-01")
        client.onReceivedSslError(this, handler, android.net.http.SslError(android.net.http.SslError.SSL_IDMISMATCH, cert, url))
        client.onPageFinished(this, url)
        ShadowLooper.idleMainLooper()
        assertTrue(shadowOf(handler).wasCancelCalled())
    }

    /** A tab showing [url] in [host]'s window. */
    private fun open(host: WindowHost, url: String, openerId: String? = null, kind: TabKind = TabKind.TEMP): Tab {
        val tab = app.store.openTab(space.id, url, kind, openerId = openerId)
        app.engine.attach(tab.id, FrameLayout(app), host)
        idlePastBlockerWait()
        page(tab).opens(url)
        return tab
    }

    private fun close(host: WindowHost, vararg tabs: Tab) {
        tabs.forEach { app.engine.close(it.id) }
        app.engine.unregisterHost(host)
    }

    private fun question(s: TabSession) = (s.error as? PageError.Insecure)?.url

    // ---- The tab's stored address -----------------------------------------------------------

    @Test
    fun aLoadThatNeverOpensLeavesTheTabItsAddress() {
        val host = TestHost("cancelled-window").also { app.engine.registerHost(it) }
        val tab = open(host, "https://a.example/")
        // A link to a slow site, stopped before it opened (also: a 204, a redirect handed to an app).
        // WebView reports the address as finished, and the page stays.
        page(tab).client.onPageFinished(page(tab), "https://b.example/slow")
        assertEquals("https://a.example/", stored(tab))
        app.store.placeTab(tab.id, saved = true, folderId = null, anchorId = null, after = false)
        assertEquals("what saving the tab keeps", "https://a.example/", app.store.current.tab(tab.id)!!.homeUrl)
        close(host, tab)
    }

    @Test
    fun anAddressThatTurnsOutToBeADownloadLeavesTheTabItsPage() {
        val host = TestHost("typed-window").also { app.engine.registerHost(it) }
        val tab = open(host, "https://a.example/")
        val c = WindowController(app, "typed-controller")
        c.select(tab.id)
        c.open("https://files.example/setup.zip")
        assertEquals("https://files.example/setup.zip", shadowOf(page(tab)).lastLoadedUrl)
        assertEquals("the page on screen is still the first one", "https://a.example/", stored(tab))
        c.open("javascript:void(document.title='x')")
        assertEquals("https://a.example/", stored(tab))
        // A page that opens is the tab's address, as ever.
        page(tab).opens("https://b.example/")
        assertEquals("https://b.example/", stored(tab))
        close(host, tab)
    }

    @Test
    fun aWindowComingBackCorrectsATabsStoredAddress() {
        val host = TestHost("stored-window").also { app.engine.registerHost(it) }
        val tab = open(host, "https://a.example/")
        // The address field is right, the tab's stored address isn't.
        app.store.updateTab(tab.id) { it.copy(url = "market://details?id=x") }
        app.engine.syncWindowPages("stored-window")
        assertEquals("https://a.example/", stored(tab))
        close(host, tab)
    }

    @Test
    fun aTabReopensOnItsLastPageAfterTheAppDiedInUse() {
        val host = TestHost("died-window").also { app.engine.registerHost(it) }
        val tab = open(host, "https://a.example/")
        app.engine.persistStates() // a trip to the home screen
        page(tab).opens("https://b.example/")
        page(tab).opens("https://c.example/")

        // The app died in front, and starts again with what is on disk.
        fun restart(): TabSession {
            app.engine.awaitStateWrites()
            val engine = TabEngine(app)
            app.unregisterComponentCallbacks(engine)
            engine.registerHost(host)
            engine.attach(tab.id, FrameLayout(app), host)
            idlePastBlockerWait()
            return engine.session(tab.id)
        }
        val s = restart()
        assertEquals("https://c.example/", shadowOf(s.webView!!).lastLoadedUrl)
        assertEquals("https://c.example/", s.url)
        assertEquals("https://c.example/", stored(tab))
        assertTrue("the older pages are behind it", s.canGoBack)

        // What is on disk is the last page: shown as it was, not loaded over itself.
        app.engine.persistStates()
        app.store.updateTab(tab.id) { it.copy(url = "https://c.example") }
        assertNull(shadowOf(restart().webView!!).lastAdditionalHttpHeaders)
        close(host, tab)
    }

    @Test
    fun anAddressGivenWhileTheFirstPageWaitsForTheBlockerWins() {
        app.engine.blockerReady = { false } // compiling, as after an app update: the first page waits for it
        val host = TestHost("waiting-window").also { app.engine.registerHost(it) }
        val tab = app.store.openTab(space.id, "https://old.example/", TabKind.TEMP)
        app.engine.attach(tab.id, FrameLayout(app), host)
        assertNull("still waiting", shadowOf(page(tab)).lastLoadedUrl)
        app.engine.load(tab.id, "https://new.example/", host)
        idlePastBlockerWait()
        assertEquals("https://new.example/", shadowOf(page(tab)).lastLoadedUrl)
        assertEquals("https://new.example/", session(tab).url)
        assertEquals("https://new.example/", stored(tab))
        // "Return to Saved URL" on an unloaded tab, then another address while that one still waits.
        app.engine.unload(tab.id)
        app.engine.load(tab.id, "https://saved.example/", host)
        app.engine.load(tab.id, "https://typed.example/", host)
        idlePastBlockerWait()
        assertEquals("https://typed.example/", shadowOf(page(tab)).lastLoadedUrl)
        close(host, tab)
    }

    // ---- History ----------------------------------------------------------------------------

    @Test
    fun aPageThatDidNotLoadStaysOutOfHistory() {
        val host = TestHost("offline-window").also { app.engine.registerHost(it) }
        app.history.recordVisit(space.storageId, "https://good.example/", "Good page")
        val tab = open(host, "https://a.example/")
        page(tab).fails("https://good.example/")
        page(tab).fails("https://redit.example/")
        app.engine.load(session(tab), "http://plain.example/")
        page(tab).fails("https://plain.example/")
        assertEquals("http://plain.example/", question(session(tab)))
        app.history.awaitWrites()
        fun titles() = app.history.recent(space.storageId).associate { it.url to it.title }
        assertEquals("the page keeps its title", "Good page", titles()["https://good.example/"])
        assertFalse("a mistyped address", "https://redit.example/" in titles())
        assertFalse("an upgrade that failed", "https://plain.example/" in titles())
        // Back online: the page opens on Reload. That visit counts, with the page's own title.
        page(tab).fails("https://redit.example/")
        page(tab).opens("https://redit.example/", reload = true)
        shadowOf(page(tab)).webChromeClient.onReceivedTitle(page(tab), "Really there")
        app.history.awaitWrites()
        assertEquals("Really there", titles()["https://redit.example/"])
        close(host, tab)
    }

    // ---- HTTPS-First ------------------------------------------------------------------------

    @Test
    fun goingBackFromTheHttpQuestionReturnsToThePageUnderIt() {
        val host = TestHost("question-window").also { app.engine.registerHost(it) }
        val tab = open(host, "https://a.example/form")
        val s = session(tab)
        val wv = page(tab)
        // A link to an http-only site whose certificate is for another name: nothing opened over the form.
        assertTrue(wv.client.shouldOverrideUrlLoading(wv, request("http://old.example/")))
        wv.hasABadCertificate("https://old.example/")
        assertEquals("http://old.example/", question(s))
        app.engine.leaveBlocked(tab.id)
        assertNull(s.error)
        assertSame("the page is still there", wv, s.webView)
        assertEquals("https://a.example/form", s.url)
        assertEquals("https://a.example/form", stored(tab))

        // With a page before it: not one page too far.
        wv.opens("https://a.example/next")
        assertTrue(wv.client.shouldOverrideUrlLoading(wv, request("http://older.example/")))
        assertTrue("its https page sends us back to http", wv.client.shouldOverrideUrlLoading(wv, request("http://older.example/", redirect = true)))
        assertEquals("http://older.example/", question(s))
        app.engine.leaveBlocked(tab.id)
        assertNull(s.error)
        assertEquals("https://a.example/next", wv.shown)

        // A refused connection does open an error page: one page back from that.
        assertTrue(wv.client.shouldOverrideUrlLoading(wv, request("http://refused.example/")))
        wv.fails("https://refused.example/")
        assertEquals("http://refused.example/", question(s))
        app.engine.leaveBlocked(tab.id)
        assertEquals("https://a.example/next", wv.shown)
        close(host, tab)
    }

    @Test
    fun backLeavesTheHttpQuestionBeforeThePageUnderIt() {
        val host = TestHost("question-back").also { app.engine.registerHost(it) }
        val c = WindowController(app, "question-controller")
        val opener = app.store.openTab(space.id, "https://news.example/", TabKind.TEMP)
        // A tab a link opened, on its first page.
        val tab = open(host, "https://a.example/", openerId = opener.id)
        c.select(tab.id)
        val s = session(tab)
        val wv = page(tab)
        fun ask() {
            assertTrue(wv.client.shouldOverrideUrlLoading(wv, request("http://old.example/")))
            wv.hasABadCertificate("https://old.example/")
            assertEquals("http://old.example/", question(s))
        }
        assertFalse(s.canGoBack)
        ask()
        assertTrue("the toolbar's Back is on", s.canGoBack)
        assertTrue(wv.input!!.canSwipeNavigate(true))
        c.back(tab.id)
        assertNull(s.error)
        assertEquals("the tab and its page stay", "https://a.example/", stored(tab))
        assertFalse(s.canGoBack)
        ask()
        assertTrue("system Back", c.handleBack())
        assertNull(s.error)
        assertEquals("https://a.example/", stored(tab))
        assertEquals(tab.id, c.selectedTabId())
        close(host, tab)
    }

    @Test
    fun goingBackFromAnAddressThatNeverOpenedReturnsWhereItCameFrom() {
        val host = TestHost("never-opened").also { app.engine.registerHost(it) }
        val c = WindowController(app, "never-opened-controller")
        val opener = app.store.openTab(space.id, "https://news.example/", TabKind.TEMP)
        fun question(openerId: String?, hidden: Boolean): Tab {
            val tab = app.store.openTab(space.id, "http://old.example/", TabKind.TEMP, openerId = openerId, hidden = hidden)
            app.engine.attach(tab.id, FrameLayout(app), host)
            idlePastBlockerWait()
            page(tab).hasABadCertificate("https://old.example/")
            assertEquals("http://old.example/", question(session(tab)))
            return tab
        }
        val tab = question(opener.id, hidden = false)
        c.select(tab.id)
        c.leaveNotice(tab.id)
        assertNull("not left behind as an empty tab", app.store.current.tab(tab.id))
        assertEquals(opener.id, c.selectedTabId())

        // A Custom Tab's page: the one below it shows again.
        val custom = WindowController(app, "never-opened-custom")
        custom.customTab = CustomTabConfig()
        val below = app.store.openTab(space.id, "https://shop.example/", TabKind.TEMP, hidden = true)
        val top = question(null, hidden = true)
        custom.customTabStack.addAll(listOf(below.id, top.id))
        custom.select(top.id)
        custom.leaveNotice(top.id)
        assertEquals(listOf(below.id), custom.customTabStack.toList())
        assertNull(app.store.current.tab(top.id))
        close(host, below)
    }

    @Test
    fun anHttpsUpgradeNobodyAnswersAsksAboutHttpAfterAFewSeconds() {
        val host = TestHost("silent-window").also { app.engine.registerHost(it) }
        val tab = open(host, "https://a.example/")
        val s = session(tab)
        val wv = page(tab)
        fun start(site: String) {
            app.engine.load(s, "http://$site/")
            assertEquals("https://$site/", shadowOf(wv).lastLoadedUrl)
            wv.client.shouldInterceptRequest(wv, request("https://$site/")) // the request goes out
            ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
            assertNull("a slow site gets its time", s.error)
        }
        start("silent.example")
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        assertEquals("http://silent.example/", question(s))
        app.engine.leaveBlocked(tab.id)
        assertEquals("https://a.example/", s.url)

        // Stopped, answered by a download, or opened after all: nothing to ask.
        start("stopped.example")
        app.engine.stop(tab.id)
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)
        assertNull(s.error)
        start("download.example")
        shadowOf(wv).downloadListener.onDownloadStart("https://download.example/", "UA", null, "application/zip", 10)
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)
        assertNull(s.error)
        start("empty.example")
        wv.client.onPageFinished(wv, "https://empty.example/") // a 204
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)
        assertNull(s.error)
        start("moved.example")
        assertFalse(wv.client.shouldOverrideUrlLoading(wv, request("https://moved.example/home", redirect = true)))
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)
        assertNull("it answered with a redirect", s.error)
        start("slow.example")
        wv.opens("https://slow.example/")
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)
        assertNull(s.error)
        close(host, tab)
    }

    @Test
    fun backSkipsTheHttpsAddressThatNeverOpened() {
        val host = TestHost("continued-window").also { app.engine.registerHost(it) }
        val c = WindowController(app, "continued-controller")
        fun continueToHttp(tab: Tab, site: String) {
            page(tab).fails("https://$site/")
            assertEquals("http://$site/", question(session(tab)))
            app.engine.continueBlocked(tab.id)
            assertEquals("http://$site/", shadowOf(page(tab)).lastLoadedUrl)
            page(tab).opens("http://$site/welcome")
        }
        val tab = open(host, "https://a.example/")
        val wv = page(tab)
        assertTrue(wv.client.shouldOverrideUrlLoading(wv, request("http://refused.example/")))
        continueToHttp(tab, "refused.example")
        assertTrue(session(tab).canGoBack)
        app.engine.goBack(tab.id)
        assertEquals("https://a.example/", wv.shown)
        wv.client.doUpdateVisitedHistory(wv, "https://a.example/", false)
        assertTrue(session(tab).canGoForward)
        app.engine.goForward(tab.id)
        assertEquals("http://refused.example/welcome", wv.shown)

        // Nothing before it: Back returns to the tab whose link opened it.
        val child = app.store.openTab(space.id, "http://plain.example/", TabKind.TEMP, openerId = tab.id)
        app.engine.attach(child.id, FrameLayout(app), host)
        idlePastBlockerWait()
        continueToHttp(child, "plain.example")
        assertFalse(session(child).canGoBack)
        assertFalse("nothing in this tab to go back to", page(child).input!!.canSwipeNavigate(true))
        c.select(child.id)
        c.back(child.id)
        assertNull(app.store.current.tab(child.id))
        assertEquals(tab.id, c.selectedTabId())
        close(host, tab)
    }

    // ---- Desktop or mobile, Chrome or WebView -----------------------------------------------

    @Test
    fun backForwardAndReloadUseEachSitesOwnIdentity() {
        val host = TestHost("identity-window").also { app.engine.registerHost(it) }
        app.history.setSiteSetting(space.storageId, "checked.example", TabEngine.SITE_IDENTITY, TabEngine.IDENTITY_WEBVIEW)
        app.history.setSiteSetting(space.storageId, "checked.example", "desktop", "off")
        val tab = open(host, "https://a.example/")
        val s = session(tab)
        val wv = page(tab)
        val chrome = wv.settings.userAgentString
        app.engine.load(s, "https://checked.example/")
        wv.opens("https://checked.example/")
        val webview = wv.settings.userAgentString
        assertNotEquals(chrome, webview)
        assertFalse(s.desktop)

        app.engine.goBack(tab.id)
        assertEquals("https://a.example/", wv.shown)
        assertEquals("the first site never sees the other one's", chrome, wv.settings.userAgentString)
        assertTrue(s.desktop)
        app.engine.goForward(tab.id)
        assertEquals(webview, wv.settings.userAgentString)
        assertFalse(s.desktop)
        app.engine.goToHistoryIndex(tab.id, 0)
        assertEquals(chrome, wv.settings.userAgentString)
        // The site was switched meanwhile (from another tab): a reload picks it up.
        app.engine.goToHistoryIndex(tab.id, 1)
        app.history.setSiteSetting(space.storageId, "checked.example", TabEngine.SITE_IDENTITY, null)
        app.history.setSiteSetting(space.storageId, "checked.example", "desktop", null)
        app.engine.reload(tab.id)
        assertEquals(chrome, wv.settings.userAgentString)
        close(host, tab)
    }

    @Test
    fun aBackgroundTabGetsTheSiteForTheWindowItWasOpenedIn() {
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
        val wide = object : TestHost("wide-window") { override val activityContext: Context = ContextWrapper(app) }
        val phone = object : TestHost("floating-window") {
            override val activityContext: Context = ContextWrapper(app)
            override val isCompact = true
        }
        app.engine.registerHost(wide)
        app.engine.registerHost(phone) // opened later
        val tab = open(wide, "https://news.example/")
        val wv = page(tab)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        assertTrue(shadowOf(wv).webChromeClient.onCreateWindow(wv, false, true, android.os.Message.obtain(main, 0, wv.WebViewTransport())))
        val link = app.store.current.tabs.first { it.openerId == tab.id }
        assertFalse("goes ahead as it is", page(link).client.shouldOverrideUrlLoading(page(link), request("https://story.example/")))
        assertTrue("the window it was opened in is wide", session(link).desktop)

        // Without a window of its own: the window used last, not the one opened last.
        app.engine.registerHost(wide) // back in front
        val other = app.store.openTab(space.id, Urls.NEW_TAB, TabKind.TEMP)
        app.engine.load(other.id, "https://other.example/")
        assertTrue(session(other).desktop)
        close(wide, tab, link, other)
        app.engine.unregisterHost(phone)
    }

    @Test
    fun resizingAWindowKeepsThePageOnScreen() {
        fun desktop(current: String, original: String?) = TabEngine.desktopVersion(current, original)
        // One-time links that redirected, and addresses the page rewrote itself, are never opened again.
        assertEquals("https://shop.example/cart", desktop("https://shop.example/cart", "https://shop.example/cart/add?id=5"))
        assertEquals("https://maps.example/@52,13", desktop("https://maps.example/@52,13", "https://maps.example/"))
        // A redirect to www. is no reason to open the page again either.
        assertEquals("https://www.example.com/", desktop("https://www.example.com/", "https://example.com/"))
        // Mobile hosts are left for the desktop one.
        assertEquals("https://en.wikipedia.org/wiki/DHL", desktop("https://en.m.wikipedia.org/wiki/DHL", "https://en.m.wikipedia.org/wiki/DHL"))
        assertEquals("https://en.wikipedia.org/wiki/DHL", desktop("https://en.m.wikipedia.org/wiki/DHL", "https://en.wikipedia.org/wiki/DHL"))
        assertEquals("https://www.example.com/story", desktop("https://touch.example.com/story", "https://www.example.com/story"))
        assertEquals("https://touch.example.com/story/2", desktop("https://touch.example.com/story/2", "https://www.example.com/story"))
        assertEquals("https://www.shop.example/cart", desktop("https://m.shop.example/cart", "https://www.shop.example/cart/add?id=5"))
    }

    @Test
    fun aPageWithTypedTextIsNotReloadedWhenItsWindowIsResized() {
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
        var phone = false
        val host = object : TestHost("typing-window") { override val isCompact get() = phone }
        app.engine.registerHost(host)
        val tab = open(host, "https://forum.example/reply")
        val s = session(tab)
        val wv = page(tab)
        assertTrue(s.desktop)
        (wv.getTag(R.id.strata_bridge) as JsBridge).edited() // content.js: the user typed into a field
        ShadowLooper.idleMainLooper()
        phone = true
        app.engine.refreshDesktopModes(host)
        assertEquals("the text stays", 0, shadowOf(wv).reloadInvocations)
        assertTrue(s.desktop)
        // The next page switches, and is a page like any other again.
        assertTrue(wv.client.shouldOverrideUrlLoading(wv, request("https://forum.example/thread")))
        assertFalse(s.desktop)
        wv.opens("https://forum.example/thread")
        phone = false
        app.engine.refreshDesktopModes(host)
        assertEquals(1, shadowOf(wv).reloadInvocations)
        assertTrue(s.desktop)
        assertTrue(app.assets.open("js/content.js").bufferedReader().use { it.readText() }.contains("B.edited()"))
        close(host, tab)
    }

    @Test
    fun turningDesktopSiteOffAndOnAgainFollowsTheWindowAsBefore() {
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
        var phone = false
        val host = object : TestHost("toggled-window") { override val isCompact get() = phone }
        app.engine.registerHost(host)
        // A choice from an earlier version, kept for the exact host.
        app.history.setSiteSetting(space.storageId, "www.shop.example", "desktop", "on")
        val tab = open(host, "https://www.shop.example/")
        val s = session(tab)
        fun choice() = app.history.siteSettings(space.storageId, "shop.example")["desktop"]
        app.engine.toggleDesktop(tab.id)
        assertFalse(s.desktop)
        assertEquals("off", choice())
        app.engine.toggleDesktop(tab.id)
        assertTrue(s.desktop)
        phone = true
        app.engine.refreshDesktopModes(host)
        assertFalse("a phone-sized window gets the mobile site again", s.desktop)
        assertNull(choice())
        // Chosen where it isn't the default: kept.
        app.engine.toggleDesktop(tab.id)
        assertEquals("on", choice())
        close(host, tab)
    }

    @Test
    fun aRepeatedSecurityCheckReloadsOnlyTheTabThatGotIt() {
        val host = TestHost("checks-window").also { app.engine.registerHost(it) }
        val tab = open(host, "https://shop.example/item")
        val draft = open(host, "https://shop.example/review")
        val playing = open(host, "https://shop.example/video")
        val wv = page(tab)
        val chrome = page(draft).settings.userAgentString
        val challenge = request("https://shop.example/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1?ray=8f1", mainFrame = false)
        wv.client.shouldInterceptRequest(wv, challenge)
        session(tab).challengeAt -= 60_000
        wv.client.shouldInterceptRequest(wv, challenge)
        ShadowLooper.idleMainLooper()
        assertTrue(session(tab).nativeIdentity)
        assertEquals("https://shop.example/item", shadowOf(wv).lastLoadedUrl)
        assertEquals("the other tab isn't touched", chrome, page(draft).settings.userAgentString)
        assertFalse(session(draft).nativeIdentity)
        // It switches when it is reloaded, so it can't stay on the identity the site turns away.
        app.engine.reload(draft.id)
        assertTrue(session(draft).nativeIdentity)

        // Site Controls switches the site's tabs, but never cuts off one that plays.
        session(playing).media = MediaState(has = true, playing = true)
        app.engine.setNativeIdentity(tab.id, false)
        assertFalse(session(tab).nativeIdentity)
        assertFalse(session(draft).nativeIdentity)
        app.engine.setNativeIdentity(tab.id, true)
        assertTrue(session(draft).nativeIdentity)
        assertFalse(session(playing).nativeIdentity)
        close(host, tab, draft, playing)
    }

    // ---- A notice over a page ---------------------------------------------------------------

    /** The https:// address goes out, and nobody answers for 8 s. */
    private fun WebView.waitsInVainFor(url: String) {
        client.shouldInterceptRequest(this, request(url))
        ShadowLooper.idleMainLooper(9, TimeUnit.SECONDS)
    }

    @Test
    fun reloadOnTheHttpQuestionAsksForThatAddressAgain() {
        val host = TestHost("asked-window").also { app.engine.registerHost(it) }
        // In a new tab: nothing ever opened, so there is nothing underneath to reload.
        val fresh = app.store.openTab(space.id, "http://slow.example/", TabKind.TEMP)
        app.engine.attach(fresh.id, FrameLayout(app), host)
        idlePastBlockerWait()
        page(fresh).waitsInVainFor("https://slow.example/")
        assertEquals("http://slow.example/", question(session(fresh)))
        page(fresh).loadUrl("about:blank") // to see the next request
        app.engine.reload(fresh.id)
        assertEquals("https://slow.example/", shadowOf(page(fresh)).lastLoadedUrl)
        page(fresh).waitsInVainFor("https://slow.example/")
        assertEquals("still no answer: the same question", "http://slow.example/", question(session(fresh)))

        // Over a page: the address asked about, not the page underneath.
        val tab = open(host, "https://a.example/")
        page(tab).client.shouldOverrideUrlLoading(page(tab), request("http://old.example/"))
        page(tab).hasABadCertificate("https://old.example/")
        assertEquals("http://old.example/", question(session(tab)))
        app.engine.reload(tab.id)
        assertEquals("https://old.example/", shadowOf(page(tab)).lastLoadedUrl)
        assertEquals(0, shadowOf(page(tab)).reloadInvocations)
        close(host, fresh, tab)
    }

    @Test
    fun leavingALinkThatDoesntAnswerIsNotInterruptedByItsQuestion() {
        val host = TestHost("left-window").also { app.engine.registerHost(it) }
        // Each way out of a link nobody answers, to a page that takes longer than what is left of the 8 s.
        val ways = listOf<(Tab) -> Unit>({ app.engine.goBack(it.id) }, { app.engine.goToHistoryIndex(it.id, 0) }, { app.engine.reload(it.id) })
        for (leave in ways) {
            val tab = open(host, "https://a.example/")
            val wv = page(tab)
            wv.opens("https://b.example/")
            wv.client.shouldOverrideUrlLoading(wv, request("http://slow.example/"))
            wv.client.shouldInterceptRequest(wv, request("https://slow.example/"))
            ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS)
            leave(tab)
            ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS)
            assertNull(session(tab).error)
            app.engine.close(tab.id)
        }
        close(host)
    }

    /** A page of a site shown as mobile, and a link from it to an http:// site shown as desktop. */
    private fun betweenChoices(id: String, then: (Tab, BrowserWebView, () -> Unit) -> Unit) {
        val host = TestHost(id).also { app.engine.registerHost(it) }
        app.history.setSiteSetting(space.storageId, "phone.example", "desktop", "off")
        val tab = app.store.openTab(space.id, "https://phone.example/", TabKind.TEMP)
        val frame = FrameLayout(app)
        app.engine.attach(tab.id, frame, host)
        idlePastBlockerWait()
        val wv = page(tab)
        wv.opens("https://phone.example/")
        assertFalse(session(tab).desktop)
        wv.client.shouldOverrideUrlLoading(wv, request("http://old.example/"))
        assertTrue(session(tab).desktop)
        // PageSlot runs its update again whenever the session's error changes.
        then(tab, wv) { app.engine.attach(tab.id, frame, host); ShadowLooper.idleMainLooper() }
        close(host, tab)
    }

    @Test
    fun theHttpQuestionStaysOverASiteWithAnotherDesktopChoice() = betweenChoices("choices-window") { tab, wv, redraw ->
        wv.waitsInVainFor("https://old.example/")
        redraw()
        assertEquals("the page underneath isn't reloaded, which took the question away", 0, shadowOf(wv).reloadInvocations)
        assertEquals("http://old.example/", question(session(tab)))
        // Nor by resizing the window.
        app.engine.refreshDesktopModes(object : TestHost("choices-window") { override val isCompact = true })
        assertEquals(0, shadowOf(wv).reloadInvocations)
        // Go back: the page is there, as the site it is.
        app.engine.leaveBlocked(tab.id)
        redraw()
        assertNull(session(tab).error)
        assertEquals("https://phone.example/", wv.shown)
        assertFalse(session(tab).desktop)
        assertEquals(0, shadowOf(wv).reloadInvocations)
    }

    @Test
    fun continuingToAnHttpSiteWithAnotherDesktopChoiceOpensIt() = betweenChoices("continue-window") { tab, wv, redraw ->
        wv.waitsInVainFor("https://old.example/")
        app.engine.continueBlocked(tab.id)
        redraw()
        assertEquals("http://old.example/", shadowOf(wv).lastLoadedUrl)
        assertEquals("nothing cuts that off", 0, shadowOf(wv).reloadInvocations)
        assertTrue(session(tab).desktop)
    }

    @Test
    fun goingBackFromAnHttpSiteThatRefusedIsNotCutOff() = betweenChoices("refused-window") { tab, wv, redraw ->
        wv.fails("https://old.example/")
        redraw()
        app.engine.leaveBlocked(tab.id)
        assertEquals(1, shadowOf(wv).goBackInvocations)
        // The step back takes a moment on a device: the failed page is still the current entry.
        shadowOf(wv).pushEntryToHistory("https://old.example/")
        redraw()
        assertEquals("the failed page isn't loaded again instead", 0, shadowOf(wv).reloadInvocations)
        assertFalse(session(tab).desktop)
    }

    @Test
    fun aHiddenPagesAlertGoesWhenThePageDoes() {
        val host = TestHost("alert-window").also { app.engine.registerHost(it) }
        val tab = open(host, "https://a.example/")
        val s = session(tab)
        s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.ALERT, "a.example", "Hi", null) { _, _ -> s.prompt = null }
        page(tab).opens("https://b.example/")
        assertNull("a.example says nothing over b.example", s.prompt)
        close(host, tab)
    }
}
