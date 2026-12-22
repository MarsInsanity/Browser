package app.strata.browser

import app.strata.browser.ui.command.PaletteItem
import app.strata.browser.ui.command.buildSections
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.DesktopMode
import app.strata.browser.engine.BrowserWebView
import app.strata.browser.ui.customtab.CustomTabConfig
import app.strata.browser.ui.customtab.SheetMode
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.MediaState
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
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

    private fun customTabIntent(app: StrataApp, url: String, sheet: Boolean = false): android.content.Intent {
        val pi = android.app.PendingIntent.getBroadcast(app, 0, android.content.Intent("test.SAVE"), android.app.PendingIntent.FLAG_IMMUTABLE)
        val builder = androidx.browser.customtabs.CustomTabsIntent.Builder()
            .setDefaultColorSchemeParams(androidx.browser.customtabs.CustomTabColorSchemeParams.Builder().setToolbarColor(0xFF1DA1F2.toInt()).build())
            .setShowTitle(true)
            .setShareState(androidx.browser.customtabs.CustomTabsIntent.SHARE_STATE_OFF)
            .addMenuItem("Save to app", pi)
        if (sheet) builder.setInitialActivityHeightPx(900)
        return builder.build().intent.setData(android.net.Uri.parse(url)).setPackage(app.packageName)
    }

    @Test
    fun resizingAWindowSwitchesBetweenMobileAndDesktopSites() {
        val e = app.strata.browser.engine.TabEngine
        assertEquals("https://en.wikipedia.org/wiki/DHL", e.desktopAddress("https://en.m.wikipedia.org/wiki/DHL"))
        assertEquals("https://youtube.com/watch?v=1", e.desktopAddress("https://m.youtube.com/watch?v=1"))
        assertEquals("https://twitter.com/a", e.desktopAddress("https://mobile.twitter.com/a"))
        assertEquals("https://example.com/m.html", e.desktopAddress("https://example.com/m.html"))
        assertEquals("https://m.com/", e.desktopAddress("https://m.com/"))

        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
        var compact = true
        val host = object : WindowHost {
            override val windowId = "resize-window"
            override val activityContext: android.content.Context = app
            override val isCompact get() = compact
            override fun showContextMenu(session: TabSession, info: ContextInfo) {}
            override fun showFileChooser(callback: android.webkit.ValueCallback<Array<android.net.Uri>>, params: android.webkit.WebChromeClient.FileChooserParams) = false
            override fun onTabOpenedFromPage(tabId: String, background: Boolean) {}
            override fun peek(url: String, source: TabSession) {}
            override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) {}
            override fun onSwipeNavigate(session: TabSession, back: Boolean) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun openLinkFromPage(session: TabSession, url: String, background: Boolean) {}
        }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://en.m.wikipedia.org/wiki/DHL", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        org.junit.Assert.assertFalse("a phone-sized window gets the mobile site", s.desktop)
        s.url = tab.url
        s.loading = false
        // Full screen: the desktop site, from the desktop address.
        compact = false
        app.engine.refreshDesktopModes(host)
        assertTrue(s.desktop)
        assertEquals("https://en.wikipedia.org/wiki/DHL", org.robolectric.Shadows.shadowOf(s.webView).lastLoadedUrl)
        app.engine.unregisterHost(host)
    }

    @Test
    fun customTabIntentsAreRecognisedAndParsed() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val intent = customTabIntent(app, "https://example.com/article", sheet = true)
        assertTrue(CustomTabConfig.isCustomTab(intent))
        org.junit.Assert.assertFalse(CustomTabConfig.isCustomTab(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://example.com"))))
        val cfg = CustomTabConfig.from(intent, app.resources)
        assertEquals(0xFF1DA1F2.toInt(), cfg.toolbarColor)
        assertTrue(cfg.showTitle)
        org.junit.Assert.assertFalse(cfg.showShare)
        assertEquals(listOf("Save to app"), cfg.menuItems.map { it.label })
        assertEquals(SheetMode.BOTTOM, cfg.mode)
        assertEquals(900, cfg.heightPx)
    }

    @Test
    fun linksFromAppsOpenACompactCustomTab() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val intent = customTabIntent(app, "https://example.com/from-app")
        // The browser hands a Custom Tab link to the compact view instead of opening it in full.
        val trampoline = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java, intent).create().get()
        assertTrue(trampoline.isFinishing)
        assertEquals(CustomTabActivity::class.java.name, org.robolectric.Shadows.shadowOf(trampoline).nextStartedActivity?.component?.className)

        val ct = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup()
        val c = ct.get().controller
        assertNotNull(c.customTab)
        val page = app.store.current.tab(c.customTabStack.single())!!
        assertEquals("https://example.com/from-app", page.url)
        assertTrue(page.hidden)
        assertTrue("its window is a Custom Tab", app.store.current.window(c.windowId)!!.customTab)
        org.junit.Assert.assertFalse("never listed in the sidebar", app.store.current.tabsIn(page.spaceId).any { it.id == page.id })
        // The main window never shows or cycles to it, and Sync never uploads it.
        val main = WindowController(app, "ct-main-window")
        org.junit.Assert.assertFalse(main.sidebarItems(page.spaceId, app.store.current, false).any { it is SidebarItem.TabRow && it.tab.id == page.id })
        org.junit.Assert.assertFalse(main.orderedTabs(page.spaceId).any { it.id == page.id })
        org.junit.Assert.assertFalse(kotlinx.coroutines.runBlocking { app.sync.localTabs() }.any { page.url in it.urlHistory })
        // Closing leaves nothing behind.
        ct.get().finish()
        ct.pause().stop().destroy()
        assertNull(app.store.current.tab(page.id))
        assertNull(app.store.current.window(c.windowId))

        // "Open in Strata" turns the page into an ordinary tab.
        val ct2 = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup()
        val c2 = ct2.get().controller
        val id = c2.customTabStack.single()
        c2.openCustomTabInBrowser()
        assertTrue(ct2.get().isFinishing)
        ct2.pause().stop().destroy()
        val kept = app.store.current.tab(id)
        assertNotNull(kept)
        org.junit.Assert.assertFalse(kept!!.hidden)
        assertTrue(app.store.current.tabsIn(kept.spaceId).any { it.id == id })
    }

    @Test
    fun webPagesAreVisibleToAutofillServices() {
        // Password managers (Bitwarden) fill pages through the Android autofill framework, which only
        // sees a page if the Compose host doesn't report virtual children of its own.
        // Select the page before the window is shown, so the first (synchronous) composition has it.
        val controller = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create()
        val activity = controller.get()
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val c = activity.controller
        val tab = app.store.openTab(c.currentSpace().id, "https://example.com/login", TabKind.TEMP)
        c.select(tab.id)
        c.findOpen = true // a Compose text field next to the page
        controller.start().postCreate(null).resume().visible()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val root = RecordingStructure()
        activity.window.decorView.dispatchProvideAutofillStructure(root, 0)
        val classes = root.all().mapNotNull { it.recordedClass }
        fun views(v: android.view.View, indent: String = ""): String = "$indent${v.javaClass.name}\n" +
            ((v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { views(g.getChildAt(it), "$indent  ") } } ?: "")
        assertTrue("WebView missing from the autofill structure:\n${root.dump()}\n${views(activity.window.decorView)}\nselected=${c.selectedTabId()} tab=${tab.id} customTab=${c.customTab} flag=${androidx.compose.ui.ComposeUiFlags.isSemanticAutofillEnabled}", classes.any { it == "android.webkit.WebView" })
        controller.pause().stop().destroy()
    }

    @Test
    fun playingPagesStayVisibleToWebView() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        var keep = true
        val wv = BrowserWebView(android.content.MutableContextWrapper(app), "media")
        wv.input = object : BrowserWebView.InputListener {
            override fun canSwipeNavigate(back: Boolean) = false
            override fun onSwipeProgress(progress: Float) {}
            override fun onSwipeNavigate(back: Boolean) {}
            override fun onContextMenu(view: BrowserWebView, x: Float, y: Float, fromMouse: Boolean) = false
            override fun onUserInput() {}
            override fun onKeyShortcut(event: android.view.KeyEvent) = false
            override fun keepVisibleForMedia() = keep
        }
        // Home / screen off while playing: WebView keeps being told the window is visible.
        wv.dispatchWindowVisibilityChanged(android.view.View.GONE)
        assertEquals(android.view.View.VISIBLE, wv.reportedVisibilityForTest)
        // Playback over: WebView learns the real state.
        keep = false
        wv.syncMediaVisibility()
        assertEquals(android.view.View.GONE, wv.reportedVisibilityForTest)
        // Play from the notification: visible again before the page resumes.
        keep = true
        wv.syncMediaVisibility()
        assertEquals(android.view.View.VISIBLE, wv.reportedVisibilityForTest)
    }

    @Test
    fun switchingAwayFromAPlayingTabKeepsItInTheWindow() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val holder = android.widget.FrameLayout(app)
        val host = object : WindowHost {
            override val windowId = "media-window"
            override val activityContext: android.content.Context = app
            override val isCompact = false
            override val mediaHolder: android.view.ViewGroup = holder
            override fun showContextMenu(session: TabSession, info: ContextInfo) {}
            override fun showFileChooser(callback: android.webkit.ValueCallback<Array<android.net.Uri>>, params: android.webkit.WebChromeClient.FileChooserParams) = false
            override fun onTabOpenedFromPage(tabId: String, background: Boolean) {}
            override fun peek(url: String, source: TabSession) {}
            override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) {}
            override fun onSwipeNavigate(session: TabSession, back: Boolean) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun openLinkFromPage(session: TabSession, url: String, background: Boolean) {}
        }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val playing = app.store.openTab(space.id, "https://m.youtube.com/watch?v=1", TabKind.TEMP)
        val quiet = app.store.openTab(space.id, "https://example.com/", TabKind.TEMP)
        val muted = app.store.openTab(space.id, "https://example.org/", TabKind.TEMP)
        val container = android.widget.FrameLayout(app)
        for ((tab, media) in listOf(playing to MediaState(has = true, playing = true, muted = false), quiet to MediaState(), muted to MediaState(has = true, playing = true, muted = false))) {
            app.engine.attach(tab.id, container, host)
            val s = app.engine.session(tab.id)
            s.media = media
            if (tab == muted) s.audioMuted = true
            app.engine.detach(tab.id, container)
        }
        assertTrue("a playing tab waits in the media holder", app.engine.session(playing.id).webView?.parent === holder)
        assertNull("other tabs leave the window", app.engine.session(quiet.id).webView?.parent)
        assertNull("a tab muted by the user has nothing to keep playing", app.engine.session(muted.id).webView?.parent)
        app.engine.unregisterHost(host)
    }

    @Test
    fun privateBrowsingHasItsOwnSearchEngine() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val private = app.privateSpace()
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        app.settings.update { it.copy(searchEngine = "google", privateSearchEngine = "duckduckgo") }
        assertEquals("duckduckgo", app.settings.searchEngineFor(private).id)
        app.settings.update { it.copy(privateSearchEngine = "bing") }
        assertEquals("bing", app.settings.searchEngineFor(private).id)
        assertEquals("google", app.settings.searchEngineFor(normal).id)
    }

    @Test
    fun pullToRefreshStartsOnlyWhenThePageOverscrollsAtTheTop() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        var refreshed = 0
        var progress = 0f
        val wv = BrowserWebView(android.content.MutableContextWrapper(app), "t")
        wv.input = object : BrowserWebView.InputListener {
            override fun canSwipeNavigate(back: Boolean) = false
            override fun onSwipeProgress(progress: Float) {}
            override fun onSwipeNavigate(back: Boolean) {}
            override fun onContextMenu(view: BrowserWebView, x: Float, y: Float, fromMouse: Boolean) = false
            override fun onUserInput() {}
            override fun onKeyShortcut(event: android.view.KeyEvent) = false
            override fun canPullToRefresh() = true
            override fun onPullProgress(p: Float) { progress = maxOf(progress, p) }
            override fun onPullRefresh() { refreshed++ }
        }
        fun touch(action: Int, y: Float): android.view.MotionEvent {
            val props = arrayOf(android.view.MotionEvent.PointerProperties().apply { id = 0; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER })
            val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply { x = 100f; this.y = y })
            return android.view.MotionEvent.obtain(0, 0, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        }
        val d = app.resources.displayMetrics.density
        fun gesture(overscroll: Boolean) {
            wv.dispatchTouchEvent(touch(android.view.MotionEvent.ACTION_DOWN, 100f))
            wv.dispatchTouchEvent(touch(android.view.MotionEvent.ACTION_MOVE, 110f))
            if (overscroll) wv.onOverScrolledForTest()
            var y = 120f
            while (y < 100f + 260 * d) { wv.dispatchTouchEvent(touch(android.view.MotionEvent.ACTION_MOVE, y)); y += 10 * d }
            wv.dispatchTouchEvent(touch(android.view.MotionEvent.ACTION_UP, y))
        }
        // Dragging inside the page (an inner scroller, a map) never overscrolls the page: no refresh.
        gesture(overscroll = false)
        assertEquals(0, refreshed)
        // Overscrolling at the top and pulling far enough reloads.
        gesture(overscroll = true)
        assertEquals(1, refreshed)
        assertTrue(progress >= 1f)

        // Trackpads that scroll with wheel events: scrolling up past the top pulls, a mouse wheel doesn't.
        fun wheel(tool: Int, v: Float): android.view.MotionEvent {
            val props = arrayOf(android.view.MotionEvent.PointerProperties().apply { id = 0; toolType = tool })
            val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply { x = 100f; y = 100f; setAxisValue(android.view.MotionEvent.AXIS_VSCROLL, v) })
            return android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0)
        }
        fun wheelGesture(tool: Int) {
            wv.dispatchGenericMotionEvent(wheel(tool, 0.5f))
            wv.onOverScrolledForTest()
            repeat(20) { wv.dispatchGenericMotionEvent(wheel(tool, 0.5f)) }
            org.robolectric.shadows.ShadowLooper.idleMainLooper(400, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        wheelGesture(android.view.MotionEvent.TOOL_TYPE_MOUSE)
        assertEquals(1, refreshed)
        wheelGesture(android.view.MotionEvent.TOOL_TYPE_FINGER)
        assertEquals(2, refreshed)
    }

    @Test
    fun scriptletsAreRegisteredForRedirectSiblings() {
        val o = app.strata.browser.engine.TabEngine
        assertEquals(listOf("https://www.youtube.com", "https://youtube.com", "https://m.youtube.com"), o.scriptletOrigins("https://www.youtube.com/watch?v=1"))
        assertEquals(listOf("https://youtube.com", "https://www.youtube.com", "https://m.youtube.com"), o.scriptletOrigins("https://youtube.com/"))
        assertEquals(listOf("https://www.bbc.co.uk", "https://bbc.co.uk", "https://m.bbc.co.uk"), o.scriptletOrigins("https://www.bbc.co.uk/news"))
        assertEquals(listOf("https://music.youtube.com", "https://music.m.youtube.com"), o.scriptletOrigins("https://music.youtube.com/"))
        assertEquals(listOf("https://en.wikipedia.org", "https://en.m.wikipedia.org"), o.scriptletOrigins("https://en.wikipedia.org/wiki/A"))
        assertEquals(listOf("https://en.m.wikipedia.org", "https://en.wikipedia.org"), o.scriptletOrigins("https://en.m.wikipedia.org/wiki/A"))
        assertEquals(listOf("https://a.b.example.com"), o.scriptletOrigins("https://a.b.example.com/"))
        // youtu.be links (apps, Custom Tabs) redirect to YouTube: registered before the redirect starts its document.
        assertEquals(listOf("https://youtu.be", "https://www.youtu.be", "https://m.youtu.be"), o.scriptletOrigins("https://youtu.be/ID"))
        // http:// links and bookmarks are usually upgraded by the server.
        assertEquals(
            listOf("http://youtube.com", "http://www.youtube.com", "http://m.youtube.com", "https://youtube.com", "https://www.youtube.com", "https://m.youtube.com"),
            o.scriptletOrigins("http://youtube.com/watch?v=1"),
        )
        assertEquals(emptyList<String>(), o.scriptletOrigins("about:blank"))
    }

    @Test
    fun windowsAreSeparateTasksAndClosedOnesAreKept() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val intent = BrowserActivity.windowIntent(app, app, app.store.current.orderedSpaces().first().id)
        val flags = intent.flags
        org.junit.Assert.assertTrue("standard multi-instance launch", flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        org.junit.Assert.assertTrue(flags and android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0)
        assertEquals("not a document launch (some systems fold those into the current task)", 0, flags and android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
        assertEquals("adjacent launches only from multi-window mode", 0, flags and android.content.Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        assertEquals("windows have their own task affinity", WindowActivity::class.java.name, intent.component?.className)
        // Each concurrent window gets its own activity (and affinity): a free slot first, then the
        // slot whose closed task is oldest, never one with an open window.
        val slots = listOf("A", "B", "C")
        assertEquals(1, BrowserActivity.pickWindowSlot(slots, recent = listOf("A", "Main"), open = setOf("A")))
        assertEquals(0, BrowserActivity.pickWindowSlot(slots, recent = listOf("C", "B", "A"), open = setOf("C")))
        assertEquals(1, BrowserActivity.pickWindowSlot(slots, recent = listOf("C", "B", "A"), open = setOf("C", "A")))
        assertNull(BrowserActivity.pickWindowSlot(slots, recent = listOf("C", "B", "A"), open = setOf("A", "B", "C")))
        assertEquals(6, BrowserActivity.WINDOW_SLOTS.size)
        assertNotNull(app.store.current.window(intent.getStringExtra(BrowserActivity.EXTRA_WINDOW)!!))
        // Reopening keeps the window id.
        assertEquals("w1", BrowserActivity.windowIntent(app, app, null, windowId = "w1").getStringExtra(BrowserActivity.EXTRA_WINDOW))
        // Closed windows: the 8 most recent of the last 14 days are kept.
        val day = 86_400_000L
        val now = 100 * day
        val closed = (1..10).map { "w$it" to now - it * 1000L } + ("old" to now - 20 * day)
        assertEquals(listOf("w9", "w10", "old"), BrowserActivity.closedWindowsToForget(closed, now))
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
        // Internationalised names show in Unicode only when they can't pass for another site.
        assertEquals("bücher.de", Urls.displayHost("https://xn--bcher-kva.de/"))
        assertEquals("日本語.jp", Urls.displayHost("https://xn--wgv71a119e.jp/"))
        assertEquals("президент.рф", Urls.displayHost("https://xn--d1abbgf6aiiy.xn--p1ai/"))
        assertEquals("ελλάδα.gr", Urls.displayHost("https://xn--hxakic4aa.gr/"))
        assertEquals("all-Cyrillic look-alike of apple.com", "xn--80ak6aa92e.com", Urls.displayHost("https://xn--80ak6aa92e.com/"))
        assertEquals("Cyrillic а in a Latin name", "xn--pple-43d.com", Urls.displayHost("https://xn--pple-43d.com/login"))
        assertEquals("a combining accent", "xn--i-9bb.com", Urls.displayHost("https://xn--i-9bb.com/"))
        assertEquals("a zero-width joiner", "xn--paypal-uf0c.com", Urls.displayHost("https://xn--paypal-uf0c.com/"))
        assertEquals("sub.xn--80ak6aa92e.com", Urls.displayHost("https://www.sub.xn--80ak6aa92e.com/"))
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
        // Always a released Firefox, a little behind: 2026-11-28 → 156; the day 147 shipped → 146.
        assertEquals(156, ua.firefoxVersion(1_795_824_000_000L))
        assertEquals(146, ua.firefoxVersion(1_768_262_400_000L))
    }

    @Test
    fun aQueryStartingWithASiteNameIsSearchedAsTyped() {
        // No keyword shortcuts: "ai ..." used to go to Duck.ai, "yt ..." to YouTube, "w ..." to Wikipedia.
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val c = WindowController(app, "no-providers")
        val engine = app.settings.searchEngineFor(c.currentSpace()).name
        for (q in listOf("ai what is a transformer", "yt lofi beats", "w paris", "claude hello", "gh browser")) {
            val first = buildSections(c, q, emptyList(), emptyList()).first().items.first()
            assertEquals(q, PaletteItem.Search(q, engine), first)
        }
    }

    @Test
    fun anOpenTabTitledExactlyWhatWasTypedIsNeverCrowdedOut() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val store = app.store
        val space = store.createSpace("Exact", "🎯", store.current.spaces.first().theme)
        val elsewhere = store.createSpace("Exact elsewhere", "🎯", store.current.spaces.first().theme)
        val c = WindowController(app, "exact-title")
        c.switchSpace(space.id)
        repeat(10) { i -> store.openTab(space.id, "https://notes.test/$i", TabKind.TEMP, title = "Notes from meeting $i", nextToOpener = false) }
        val here = store.openTab(space.id, "https://write.test/", TabKind.TEMP, title = "Notes", nextToOpener = false)
        val there = store.openTab(elsewhere.id, "https://other.test/", TabKind.TEMP, title = "notes", nextToOpener = false)
        val sections = buildSections(c, "Notes", emptyList(), emptyList())
        assertEquals("the top hit", PaletteItem.SwitchTab(store.current.tab(here.id)!!, null), sections.first().items.first())
        val tabs = sections.single { it.title == "Tabs" }.items.map { (it as PaletteItem.SwitchTab).tab.id }
        assertEquals("the other Space's exact match leads the Tabs rows", there.id, tabs.first())
        assertEquals(8, tabs.size)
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
        app.history.awaitWrites()
        assertEquals(d.url, app.history.archived(space.id).first().url)

        // Closing a saved tab keeps it in the sidebar.
        c.close(a.id)
        assertNotNull(store.current.tab(a.id))

        // Deleting a folder moves its contents up.
        store.deleteFolder(folder.id)
        assertNull(store.current.tab(a.id)!!.folderId)
    }
    @Test
    fun materialYouThemeFollowsTheDeviceColorsAndDarkMode() {
        val theme = app.strata.browser.ui.theme.Palettes.themeFor(app.strata.browser.ui.theme.Palettes.material)
        assertEquals(app.strata.browser.ui.theme.Palettes.MATERIAL_ID, theme.paletteId)
        val tones = app.strata.browser.ui.theme.SystemPalette.Tones(
            light = listOf(0xFFD8E2FF, 0xFFDAE2F9), lightAccent = 0xFF3A5BA9,
            dark = listOf(0xFF0F2D6B, 0xFF253046), darkAccent = 0xFFB1C5FF,
        )
        app.strata.browser.ui.theme.SystemPalette.set(tones)
        try {
            val light = app.strata.browser.ui.theme.SpaceThemes.resolve(theme)
            assertEquals(tones.light.map { androidx.compose.ui.graphics.Color(it) }, light.background)
            assertEquals(androidx.compose.ui.graphics.Color(tones.lightAccent), light.accent)
            assertTrue("dark text on light containers", !light.lightContent)
            val dark = app.strata.browser.ui.theme.SpaceThemes.resolve(theme, dark = true)
            assertEquals(tones.dark.map { androidx.compose.ui.graphics.Color(it) }, dark.background)
            assertEquals(androidx.compose.ui.graphics.Color(tones.darkAccent), dark.accent)
            assertTrue("light text on dark surfaces", dark.lightContent)
            // Other presets look the same either way.
            val harbor = app.strata.browser.ui.theme.Palettes.themeFor(app.strata.browser.ui.theme.Palettes.all[0])
            assertEquals(app.strata.browser.ui.theme.SpaceThemes.resolve(harbor), app.strata.browser.ui.theme.SpaceThemes.resolve(harbor, dark = true))
            assertEquals(app.strata.browser.ui.theme.Palettes.MATERIAL_ID, app.strata.browser.ui.theme.Palettes.all.last().id)
        } finally {
            app.strata.browser.ui.theme.SystemPalette.set(app.strata.browser.ui.theme.SystemPalette.BASELINE, isDynamic = false)
        }
    }
    @Test
    fun typedTabAddressesAreWebAddressesNotSearches() {
        val u = app.strata.browser.util.Urls
        assertEquals("https://portal.example.com/sso?app=payroll", u.address("  portal.example.com/sso?app=payroll "))
        assertEquals("https://github.com/login?return_to=%2Fsettings", u.address("https://github.com/login?return_to=%2Fsettings"))
        assertEquals("http://localhost:8080/admin", u.address("localhost:8080/admin"))
        assertNull(u.address(""))
        assertNull(u.address("payroll login"))
        assertNull(u.address("javascript:alert(1)"))
        assertNull(u.address("mailto:someone@example.com"))
    }
    @Test
    fun pageKeepsItsSizeWhileTheAreaKeepsResizing() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val box = app.strata.browser.ui.page.PageContainer(ctx)
        val page = android.view.View(ctx)
        box.addView(page)
        fun lay(left: Int, right: Int) {
            val spec = { v: Int -> android.view.View.MeasureSpec.makeMeasureSpec(v, android.view.View.MeasureSpec.EXACTLY) }
            box.measure(spec(right - left), spec(800))
            box.layout(left, 0, right, 800)
        }
        lay(0, 1000)
        assertEquals(1000, page.width)
        // A sidebar on the left being dragged wider: the area's left edge moves frame after frame.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(16))
        lay(10, 1000)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(16))
        lay(20, 1000)
        assertTrue(box.holdingSize)
        assertEquals("page keeps its size", 1000, page.width)
        assertEquals("pinned to the edge that isn't moving", -20, page.left)
        // The drag stops: the page takes the new size.
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
        lay(20, 1000)
        assertTrue(!box.holdingSize)
        assertEquals(980, page.width)
        assertEquals(0, page.left)
        // A lone change (rotation, a window snapped to a new size) applies at once.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(500))
        lay(0, 700)
        assertEquals(700, page.width)
    }
    @Test
    fun appIconChoiceSwapsTheLauncherEntry() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val icons = app.strata.browser.util.AppIcons
        val pm = ctx.packageManager
        fun state(c: app.strata.browser.util.AppIcons.Choice) = pm.getComponentEnabledSetting(android.content.ComponentName(ctx.packageName, c.alias))
        assertEquals(app.strata.browser.util.AppIcons.Choice.COLORFUL, icons.current(ctx))
        icons.set(ctx, app.strata.browser.util.AppIcons.Choice.MATERIAL_YOU)
        assertEquals(app.strata.browser.util.AppIcons.Choice.MATERIAL_YOU, icons.current(ctx))
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, state(app.strata.browser.util.AppIcons.Choice.COLORFUL))
        icons.set(ctx, app.strata.browser.util.AppIcons.Choice.COLORFUL)
        assertEquals(app.strata.browser.util.AppIcons.Choice.COLORFUL, icons.current(ctx))
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, state(app.strata.browser.util.AppIcons.Choice.MATERIAL_YOU))
    }

    @Test
    fun historyArchiveAndDownloadsAreHeadedByDayThenWeekThenMonth() {
        // Saturday 5 December 2026, 9:30 in New York.
        val zone = java.time.ZoneId.of("America/New_York")
        val now = java.time.ZonedDateTime.of(2026, 12, 5, 9, 30, 0, 0, zone).toInstant().toEpochMilli()
        fun at(year: Int, month: Int, day: Int, hour: Int = 12) =
            java.time.ZonedDateTime.of(year, month, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()
        fun heading(t: Long) = app.strata.browser.ui.panels.TimeSections.of(t, now, zone, java.util.Locale.US)
            .let { listOf(it.id, it.title, it.caption) }
        assertEquals(listOf("day-2026-12-05", "Today", "Dec 5"), heading(at(2026, 12, 5, 0)))
        assertEquals("a time ahead of the clock is today", "Today", heading(now + 3_600_000L)[1])
        assertEquals(listOf("day-2026-12-04", "Yesterday", "Dec 4"), heading(at(2026, 12, 4, 23)))
        // The rest of the past week by each day's name.
        assertEquals(listOf("day-2026-12-03", "Thursday", "Dec 3"), heading(at(2026, 12, 3)))
        assertEquals(listOf("day-2026-11-29", "Sunday", "Nov 29"), heading(at(2026, 11, 29, 0)))
        // Then whole weeks, captioned with the day they began.
        assertEquals(listOf("week-1", "Last Week", "Nov 28"), heading(at(2026, 11, 28, 23)))
        assertEquals(listOf("week-1", "Last Week", "Nov 28"), heading(at(2026, 11, 22)))
        assertEquals(listOf("week-2", "2 weeks ago", "Nov 21"), heading(at(2026, 11, 21)))
        assertEquals(listOf("week-5", "5 weeks ago", "Oct 31"), heading(at(2026, 10, 25)))
        // Six weeks back and older: the month, with its year.
        assertEquals(listOf("month-2026-10", "October", "2026"), heading(at(2026, 10, 24)))
        assertEquals(listOf("month-2025-12", "December", "2025"), heading(at(2025, 12, 31)))
    }

    @Test
    fun aListTheDeviceCantStoreKeepsTheCopyItHadAndIsFetchedAgain() {
        val dir = kotlin.io.path.createTempDirectory("lists").toFile()
        val list = java.io.File(dir, "easylist.txt").apply { writeText("old") }
        val etag = java.io.File(dir, "easylist.etag").apply { writeText("\"v1\"") }
        val tmp = java.io.File(dir, "easylist.tmp")
        assertTrue(app.strata.browser.adblock.FilterUpdateWorker.keep(dir, "easylist", "new", "\"v2\""))
        assertEquals("new", list.readText())
        assertEquals("\"v2\"", etag.readText())
        assertTrue("no temporary file left", !tmp.exists())

        // The download can't be written (a folder refuses it): the list stays, and without its
        // ETag the next update downloads it again instead of hearing "not modified".
        java.io.File(tmp, "x").apply { parentFile!!.mkdirs(); writeText("") }
        assertTrue(!app.strata.browser.adblock.FilterUpdateWorker.keep(dir, "easylist", "newer", "\"v3\""))
        assertEquals("new", list.readText())
        assertTrue(!etag.exists())
        tmp.deleteRecursively()

        // The list can't be replaced: same, and the written copy doesn't stay behind taking room.
        val other = java.io.File(dir, "other.txt").apply { mkdirs(); java.io.File(this, "x").writeText("") }
        java.io.File(dir, "other.etag").writeText("\"o1\"")
        assertTrue(!app.strata.browser.adblock.FilterUpdateWorker.keep(dir, "other", "body", "\"o2\""))
        assertTrue(other.isDirectory)
        assertTrue(!java.io.File(dir, "other.etag").exists())
        assertTrue(!java.io.File(dir, "other.tmp").exists())
        dir.deleteRecursively()
    }
}
