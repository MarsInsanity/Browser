package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.HistoryDb
import app.strata.browser.engine.BrowserWebView
import app.strata.browser.engine.Favicons
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.TabSession
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.TabKind
import app.strata.browser.ui.WindowController
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PrivacyTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    private fun rows(table: String, storageId: String): Int =
        app.history.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table WHERE storage_id=?", arrayOf(storageId)).use { it.moveToFirst(); it.getInt(0) }

    /** Waits until the database writer has run everything queued so far. */
    private fun awaitWrites() {
        val marker = "writes-done-${System.nanoTime()}"
        app.history.setSiteSetting("marker", marker, "k", "v")
        val until = System.currentTimeMillis() + 5000
        while (rows("site_settings", "marker") == 0 && System.currentTimeMillis() < until) Thread.sleep(10)
        app.history.clearSiteSettings("marker", marker)
    }

    @Test
    fun privateSiteSettingsStayInMemoryAndEndWithTheSession() {
        val sp = app.privateSpace()
        val h = app.history
        h.setSiteSetting(sp.storageId, "cam.example", "camera", "allow")
        h.setSiteSetting(sp.storageId, "ads.example", "blocking", "off")
        // They apply for the rest of the session...
        assertEquals("allow", h.siteSettings(sp.storageId, "cam.example")["camera"])
        assertEquals(listOf("ads.example", "cam.example"), h.allSiteSettings(sp.storageId).map { it.host })
        h.setSiteSetting(sp.storageId, "ads.example", "blocking", null)
        assertEquals(emptyMap<String, String>(), h.siteSettings(sp.storageId, "ads.example"))
        // ...but none is written to disk.
        awaitWrites()
        assertEquals(0, rows("site_settings", sp.storageId))
        // Close Private Tabs ends the session: a later private session asks again.
        app.closePrivateTabs()
        assertNull(h.siteSettings(sp.storageId, "cam.example")["camera"])
        assertTrue(h.allSiteSettings(sp.storageId).isEmpty())
        // Normal Spaces keep theirs.
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        h.setSiteSetting(normal.storageId, "cam.example", "camera", "allow")
        awaitWrites()
        assertEquals(1, rows("site_settings", normal.storageId))
        h.clearSiteSettings(normal.storageId, "cam.example")
    }

    @Test
    fun pagesCantGrowTheSiteSettingsCacheWithoutBound() {
        // Every frame can ask for cosmetics naming any top-level address, and each new host was cached.
        val h = app.history
        repeat(4200) { h.siteSettings("s", "host$it.example") }
        val cache = HistoryDb::class.java.getDeclaredField("siteCache").apply { isAccessible = true }.get(h) as Map<*, *>
        assertTrue("${cache.size}", cache.size <= 4096)
        // Settings written past the bound still read back at once.
        h.setSiteSetting("s", "late.example", "blocking", "off")
        assertEquals("off", h.siteSettings("s", "late.example")["blocking"])
        h.clearSiteSettings("s", "late.example")

        val asked = mutableListOf<String>()
        val s = TabSession("bridge-long").apply { pageUrlForBlocking = "https://news.test/story" }
        val events = object : JsBridge.Events {
            override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {}
        }
        val bridge = JsBridge(s, app.blocker, levelFor = { asked += it; BlockingLevel.OFF }, zoomFor = { 100 }, events = events)
        val huge = "https://" + "a".repeat(1_000_000) + ".example/"
        bridge.cosmetic(huge, huge)
        assertTrue(asked.single().length <= 8192)
        // A host no DNS name can have isn't looked up (or cached) at all.
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://news.test/", TabKind.TEMP)
        app.engine.levelFor(tab.id, "https://" + "b".repeat(300) + ".example/")
        assertTrue(cache.keys.none { (it as String).contains("b".repeat(300)) })
    }

    @Test
    fun aPageOpensAtMostOneLinkPerTapOrClick() {
        val links = mutableListOf<String>()
        val s = TabSession("link-gesture")
        val wv = BrowserWebView(android.content.MutableContextWrapper(app), s.tabId)
        s.webView = wv
        fun tap() {
            val now = android.os.SystemClock.uptimeMillis()
            wv.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, 1f, 1f, 0))
            wv.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_UP, 1f, 1f, 0))
        }
        val events = object : JsBridge.Events {
            override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {}
            override fun onLinkAction(session: TabSession, action: String, url: String) { links += url }
        }
        val bridge = JsBridge(s, app.blocker, levelFor = { BlockingLevel.OFF }, zoomFor = { 100 }, events = events)
        fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
        // No input: nothing opens.
        bridge.link("background", "https://a.example/")
        idle()
        assertTrue(links.isEmpty())
        // One click opens one link, however many times a script asks.
        tap()
        repeat(5) { bridge.link("background", "https://a$it.example/") }
        idle()
        assertEquals(listOf("https://a0.example/"), links)
        // The next click opens the next one.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(50))
        tap()
        bridge.link("peek", "https://b.example/")
        idle()
        assertEquals(listOf("https://a0.example/", "https://b.example/"), links)
        wv.destroy()
    }

    @Test
    fun privateAndLockedSpacesStayOutOfRecentsScreenshots() {
        val activity = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create().get()
        val c = activity.controller
        fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
        idle()
        assertTrue(!activity.hiddenFromRecents)
        c.togglePrivate(openStartPage = false)
        idle()
        assertTrue("a private window", activity.hiddenFromRecents)
        c.togglePrivate()
        idle()
        assertTrue(!activity.hiddenFromRecents)
        val space = c.currentSpace()
        app.store.updateSpaceSettings(space.id) { it.copy(lockWithBiometrics = true) }
        idle()
        assertTrue("a Space locked with biometrics", activity.hiddenFromRecents)
        app.store.updateSpaceSettings(space.id) { it.copy(lockWithBiometrics = false) }
        idle()
        assertTrue(!activity.hiddenFromRecents)
    }

    @Test
    fun eachWebViewHasItsOwnBridgeName() {
        // Every frame can read the bridge's name: one shared by all tabs would tell trackers it's
        // the same browser on every site, in every Space and in Private browsing.
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tabs = listOf(normal, normal, app.privateSpace()).map { sp ->
            app.store.openTab(sp.id, "https://site.example/", TabKind.TEMP).also { app.engine.load(it.id, "https://site.example/") }
        }
        val views = tabs.map { app.engine.session(it.id).webView!! }
        val bridges = views.map { it.getTag(R.id.strata_bridge) as JsBridge }
        assertEquals(3, bridges.map { it.name }.toSet().size)
        views.zip(bridges).forEach { (wv, b) -> org.junit.Assert.assertSame(b, org.robolectric.Shadows.shadowOf(wv).getJavascriptInterface(b.name)) }
        // What the browser runs in a page names that page's own bridge.
        app.engine.setZoom(tabs[1].id, 150)
        assertTrue(org.robolectric.Shadows.shadowOf(views[1]).lastEvaluatedJavascript.contains("'${bridges[1].name}setZoom'"))
        app.engine.mediaCommand(tabs[2].id, "pause")
        assertTrue(org.robolectric.Shadows.shadowOf(views[2]).lastEvaluatedJavascript.contains("'${bridges[2].name}media'"))
        // content.js keeps its globals out of Object.keys() and the name out of the DOM.
        val js = app.assets.open("js/content.js").bufferedReader().use { it.readText() }
        assertTrue(js.contains("hideGlobal('__BRIDGE__', B)"))
        org.junit.Assert.assertFalse(js.contains("window['__BRIDGE__media'] =") || js.contains("id = '__BRIDGE__"))
        tabs.forEach { app.engine.close(it.id) }
        app.store.removeTabs(tabs.map { it.id }.toSet())
    }

    @Test
    fun closingPrivateTabsDeletesTheirCameraCaptures() {
        fun awaitCleanup() = Thread.getAllStackTraces().keys.filter { it.name == StrataApp.CAPTURE_CLEANUP }.forEach { it.join(5000) }
        awaitCleanup() // the one at startup
        val dir = java.io.File(app.cacheDir, "captures")
        val private = java.io.File(dir, "private/capture-1.jpg").apply { parentFile!!.mkdirs(); writeText("photo") }
        val normal = java.io.File(dir, "capture-2.jpg").apply { writeText("photo") }
        app.privateSpace()
        app.closePrivateTabs()
        awaitCleanup()
        org.junit.Assert.assertFalse(private.exists())
        assertTrue("a normal tab's upload is left alone", normal.exists())
        normal.delete()
    }

    @Test
    fun blockElementStoresOnlyAPlainSelectorForTheTabsOwnSite() {
        val picked = mutableListOf<Pair<String, String>>()
        val s = TabSession("picker").apply { url = "https://news.test/story" }
        val events = object : JsBridge.Events {
            override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) { picked += selector to host }
            override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {}
        }
        val bridge = JsBridge(s, app.blocker, levelFor = { BlockingLevel.OFF }, zoomFor = { 100 }, events = events)
        fun pick(selector: String, host: String = "news.test") {
            bridge.pickerNonce = "p-test"
            bridge.picked("p-test", selector, host)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
        // The page's scripts can tamper with what the picker builds: no further rules or rule types...
        listOf("x\n@@||evil.example^\$document", "x\r||bank.example^", "div##+js(set-constant, a, 1)", "x#@#y", "x#?#y:has-text(a)", "a{color:red}", "x".repeat(1001))
            .forEach { pick(it) }
        assertTrue(picked.toString(), picked.isEmpty())
        // ...and no other site: the rule is for the tab's own.
        pick("div.ad > span:nth-of-type(2)", host = "bank.example")
        assertEquals(listOf("div.ad > span:nth-of-type(2)" to "news.test"), picked)
        // The custom list takes one rule at a time.
        val before = app.settings.current.customFilters
        app.blocker.addCustomFilter("news.test##x\n||bank.example^")
        assertEquals(before, app.settings.current.customFilters)
    }

    @Test
    fun exportingTheSessionLeavesPrivateTabsOut() {
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        val kept = app.store.openTab(normal.id, "https://kept.example/", TabKind.TEMP)
        val secret = app.store.openTab(app.privateSpace().id, "https://secret.example/", TabKind.TEMP)
        val customTab = app.store.openTab(normal.id, "https://login.example/?token=1", TabKind.TEMP, hidden = true)
        val exported = app.store.exportable().tabs.map { it.id }
        assertTrue(kept.id in exported)
        org.junit.Assert.assertFalse("a private tab", secret.id in exported)
        org.junit.Assert.assertFalse("another app's Custom Tab page", customTab.id in exported)
        assertTrue(app.store.exportable().windows.isEmpty())
        app.store.removeTabs(setOf(kept.id, secret.id, customTab.id))
    }

    @Test
    fun sessionSavesNeverOverlap() {
        // The debounced save and flush() both write the session file on Dispatchers.IO: two writes at
        // once through one AtomicFile can leave a broken session file, and every tab lost at the next start.
        val writeNow = app.store.javaClass.getDeclaredMethod("writeNow")
        assertTrue(java.lang.reflect.Modifier.isSynchronized(writeNow.modifiers))
    }

    @Test
    fun linksFromOtherAppsOpenOnlyWebAddresses() {
        fun view(url: String) {
            org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java, android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))).create()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
        view("content://com.other.app.provider/page.html")
        view("file:///sdcard/Download/page.html")
        assertTrue(app.store.current.tabs.none { it.url.startsWith("content:") || it.url.startsWith("file:") })
        view("https://web.example/article")
        assertTrue(app.store.current.tabs.any { it.url == "https://web.example/article" })
    }

    @Test
    fun aPrivateTabMovedToANormalSpaceLeavesItsHistoryBehind() {
        val c = WindowController(app, "move-private")
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(app.privateSpace().id, "https://secret.example/1", TabKind.TEMP)
        app.engine.load(tab.id, "https://secret.example/1")
        app.engine.load(tab.id, "https://secret.example/2")
        c.moveToSpace(tab.id, normal.id)
        // Shown again (or saved for the next start), it starts from its address, without the private pages before it.
        app.engine.persistStates()
        app.engine.awaitStateWrites()
        org.junit.Assert.assertFalse(java.io.File(app.filesDir, "tabstate/${tab.id}.bin").exists())
        app.engine.load(tab.id, "https://secret.example/2")
        org.junit.Assert.assertFalse(app.engine.session(tab.id).webView!!.canGoBack())
        app.engine.close(tab.id)
        app.store.removeTabs(setOf(tab.id))
    }

    @Test
    fun splittingWithAnotherSpacesTabNeverKeepsItsProfile() {
        val c = WindowController(app, "split-spaces")
        val home = c.currentSpace()
        val work = app.store.createSpace("Work", "briefcase", home.theme)
        val here = app.store.openTab(home.id, "https://here.example/", TabKind.TEMP)
        val there = app.store.openTab(work.id, "https://mail.work.example/", TabKind.TEMP)
        app.engine.load(there.id, there.url)
        c.select(here.id)
        // From another Space: it joins this one and reloads in this Space's profile.
        c.splitWith(here.id, there.id)
        assertEquals(home.id, app.store.current.tab(there.id)?.spaceId)
        org.junit.Assert.assertFalse("the Work page doesn't keep Work's cookies", app.engine.isLoaded(there.id))
        assertEquals(app.store.current.tab(here.id)?.splitGroupId, app.store.current.tab(there.id)?.splitGroupId)
        // In a private window, a normal tab stays where it is: a private copy of its page joins the split.
        c.togglePrivate(openStartPage = false)
        val secret = app.store.openTab(c.currentSpace().id, "https://secret.example/", TabKind.TEMP)
        c.select(secret.id)
        c.splitWith(secret.id, there.id)
        assertEquals(home.id, app.store.current.tab(there.id)?.spaceId)
        val partner = app.store.current.split(app.store.current.tab(secret.id)?.splitGroupId)!!.tabIds.single { it != secret.id }
        assertEquals("https://mail.work.example/", app.store.current.tab(partner)?.url)
        assertTrue(app.engine.isPrivate(partner))
        c.togglePrivate()
        app.store.removeTabs(setOf(here.id, there.id, secret.id, partner))
        app.store.deleteSpace(work.id)
    }

    @Test
    fun theKeyboardDoesntLearnWhatIsTypedIntoPrivatePages() {
        fun learns(spaceId: String): Boolean {
            val tab = app.store.openTab(spaceId, "https://form.example/", TabKind.TEMP)
            app.engine.load(tab.id, tab.url)
            val info = android.view.inputmethod.EditorInfo()
            app.engine.session(tab.id).webView!!.onCreateInputConnection(info)
            app.engine.close(tab.id)
            app.store.removeTabs(setOf(tab.id))
            return info.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING == 0
        }
        assertTrue(learns(app.store.current.orderedSpaces().first { !it.isPrivate }.id))
        org.junit.Assert.assertFalse(learns(app.privateSpace().id))
    }

    @Test
    fun linksFromOtherAppsDontOpenInALockedSpace() {
        val spaces = app.store.current.orderedSpaces().filter { !it.isPrivate }
        val other = if (spaces.size > 1) null else app.store.createSpace("Other", "globe", spaces.first().theme)
        val locked = spaces.first()
        app.store.updateSpaceSettings(locked.id) { it.copy(lockWithBiometrics = true) }
        try {
            org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java, android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://app-link.example/"))).create()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val tab = app.store.current.tabs.last { it.url == "https://app-link.example/" }
            org.junit.Assert.assertNotEquals(locked.id, tab.spaceId)
            org.junit.Assert.assertFalse(app.store.current.space(tab.spaceId)!!.isPrivate)
            app.store.removeTabs(setOf(tab.id))
        } finally {
            app.store.updateSpaceSettings(locked.id) { it.copy(lockWithBiometrics = false) }
            other?.let { app.store.deleteSpace(it.id) }
        }
    }

    @Test
    fun privateDownloadsAreListedOnlyInPrivateWindowsAndNeverWritten() {
        val sp = app.privateSpace()
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        val h = app.history
        h.recordDownload(9001, "https://private.example/file.pdf", "file.pdf", "application/pdf", sp.storageId)
        h.recordDownload(9002, "https://normal.example/file.pdf", "file.pdf", "application/pdf", normal.storageId)
        awaitWrites()
        assertEquals(0, rows("downloads", sp.storageId))
        assertEquals(listOf(9002L), h.downloadIds())
        assertEquals(setOf(9001L, 9002L), h.downloadIds(includePrivate = true).toSet())
        // Close Private Tabs: the private session's downloads leave the list (the files stay).
        app.closePrivateTabs()
        assertEquals(listOf(9002L), h.downloadIds(includePrivate = true))
        h.removeDownload(9002)
    }

    @Test
    fun aPageReportsItsIconOncePerDocumentAndTheBrowserReadsLittleOfIt() {
        val reports = mutableListOf<Pair<String?, Int>>()
        val s = TabSession("page-info").apply { url = "https://bank.example/" }
        val bridge = JsBridge(s, app.blocker, levelFor = { BlockingLevel.OFF }, zoomFor = { 100 }, events = object : JsBridge.Events {
            override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) { reports += iconUrl to iconSize }
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {}
        })
        fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
        // A frame claiming a giant icon, over and over: one report, its size capped at what content.js sends.
        repeat(5) { bridge.pageInfo("""{"icon":"https://tracker.example/i$it.png","iconSize":100000}""") }
        idle()
        assertEquals(listOf("https://tracker.example/i0.png" to 512), reports)
        // The next document reports again.
        s.resetForNavigation("https://bank.example/account")
        bridge.pageInfo("""{"icon":"https://bank.example/icon.png","iconSize":180}""")
        idle()
        assertEquals("https://bank.example/icon.png" to 180, reports.last())
        assertEquals(2, reports.size)

        // The icon itself: never read past 1 MB, whether or not the server says how long it is.
        val small = byteArrayOf(1, 2, 3)
        org.junit.Assert.assertArrayEquals(small, Favicons.readCapped(small.toResponseBody()))
        val big = ByteArray((Favicons.MAX_ICON_BYTES + 1).toInt())
        assertNull(Favicons.readCapped(big.toResponseBody()))
        val endless = okio.Buffer().write(big)
        assertNull(Favicons.readCapped(endless.asResponseBody(null, -1)))
    }

    @Test
    fun otherAppsCantNameAWindowOrOpenOneThroughTheBrowsersOwnExtras() {
        fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val view = { url: String -> android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)) }
        // A link from another app carrying the extras Strata's own windows get.
        val controller = org.robolectric.Robolectric.buildActivity(
            BrowserActivity::class.java,
            view("https://shared.example/").putExtra(BrowserActivity.EXTRA_WINDOW, "named-by-app")
                .putExtra(BrowserActivity.EXTRA_PRIVATE, true).putExtra(BrowserActivity.EXTRA_BLANK, true),
        ).create()
        idle()
        val activity = controller.get()
        assertNull(app.store.current.window("named-by-app"))
        org.junit.Assert.assertNotEquals("named-by-app", activity.windowId)
        org.junit.Assert.assertFalse(activity.controller.isPrivate())
        assertTrue(app.store.current.tabs.any { it.url == "https://shared.example/" })
        // Delivered to the open window: it opens the link, not another window.
        controller.newIntent(view("https://second.example/").putExtra(BrowserActivity.EXTRA_WINDOW, "another"))
        idle()
        assertNull(org.robolectric.Shadows.shadowOf(activity).nextStartedActivity)
        assertNull(app.store.current.window("another"))
        assertTrue(app.store.current.tabs.any { it.url == "https://second.example/" })

        // The launcher shortcut trampoline is exported too: it reopens a named window only for Strata's own retries.
        fun newWindow(extras: android.content.Intent.() -> Unit): android.content.Intent {
            val trampoline = org.robolectric.Robolectric.buildActivity(ShortcutActivity::class.java, android.content.Intent(BrowserActivity.ACTION_NEW_WINDOW).apply(extras)).create().get()
            return org.robolectric.Shadows.shadowOf(trampoline).nextStartedActivity
        }
        val fromApp = newWindow { putExtra(BrowserActivity.EXTRA_WINDOW, "app-window").putExtra(BrowserActivity.EXTRA_TAB, "some-tab") }
        org.junit.Assert.assertNotEquals("app-window", fromApp.getStringExtra(BrowserActivity.EXTRA_WINDOW))
        assertNull(fromApp.getStringExtra(BrowserActivity.EXTRA_TAB))
        val retry = newWindow { putExtra(BrowserActivity.EXTRA_WINDOW, "retried").putExtra(BrowserActivity.EXTRA_TOKEN, BrowserActivity.TOKEN) }
        assertEquals("retried", retry.getStringExtra(BrowserActivity.EXTRA_WINDOW))
        listOfNotNull(fromApp.getStringExtra(BrowserActivity.EXTRA_WINDOW), "retried").forEach { app.store.removeWindow(it) }
        app.store.removeTabs(app.store.current.tabs.filter { it.url == "https://shared.example/" || it.url == "https://second.example/" }.map { it.id }.toSet())
        controller.destroy()
    }

    @Test
    fun aPagesIntentLinkBackIntoTheBrowserIsJustALink() {
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(normal.id, "https://page.example/", TabKind.TEMP)
        app.engine.load(tab.id, "https://page.example/")
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val shadow = org.robolectric.Shadows.shadowOf(wv)
        val request = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(
                "intent://other.example/next#Intent;scheme=https;package=${app.packageName};" +
                    "S.${BrowserActivity.EXTRA_WINDOW}=x;S.android.support.customtabs.extra.SESSION=y;end",
            )
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = true
            override fun getMethod() = "GET"
            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        }
        assertTrue(shadow.webViewClient.shouldOverrideUrlLoading(wv, request))
        // No "Open in another app?" for Strata itself, and nothing started with the page's extras.
        assertNull(s.prompt)
        assertNull(org.robolectric.Shadows.shadowOf(app).nextStartedActivity)
        assertEquals("https://other.example/next", shadow.lastLoadedUrl)
        app.engine.close(tab.id)
        app.store.removeTabs(setOf(tab.id))
    }

    @Test
    fun linksSentWithNewDocumentFlagsReachTheMainWindow() {
        fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val view = { url: String -> android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)) }
        val main = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create()
        idle()
        fun launch(intent: android.content.Intent, taskRoot: Boolean = true): Pair<BrowserActivity, android.content.Intent?> {
            val c = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java, intent)
            org.robolectric.Shadows.shadowOf(c.get()).setIsTaskRoot(taskRoot)
            c.create()
            return c.get() to org.robolectric.Shadows.shadowOf(c.get()).nextStartedActivity
        }
        val ownTask = android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        // A link an app opened with NEW_DOCUMENT (or the old CLEAR_WHEN_TASK_RESET, the same bit): to the main window.
        val (doc, handed) = launch(view("https://doc.example/").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT))
        assertTrue(doc.isFinishing)
        assertEquals(BrowserActivity::class.java.name, handed!!.component!!.className)
        assertEquals("https://doc.example/", handed.dataString)
        assertEquals(0, handed.flags and ownTask)
        main.newIntent(handed)
        idle()
        assertTrue(app.store.current.tabs.any { it.url == "https://doc.example/" })
        // Opened inside another app's task with MULTIPLE_TASK: handed over without it, so no second task opens empty.
        val (_, fromApp) = launch(view("https://in-app.example/").addFlags(android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK), taskRoot = false)
        assertEquals("https://in-app.example/", fromApp!!.dataString)
        assertEquals(0, fromApp.flags and ownTask)
        // The system's own New Window (the launcher entry again) still opens another window.
        val (_, window) = launch(
            android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
        )
        assertTrue(window!!.component!!.className in BrowserActivity.WINDOW_SLOTS.map { it.name })
        window.getStringExtra(BrowserActivity.EXTRA_WINDOW)?.let { app.store.removeWindow(it) }
        app.store.removeTabs(app.store.current.tabs.filter { it.url == "https://doc.example/" }.map { it.id }.toSet())
        main.destroy()
    }

    @Test
    fun aHandOffRoutedBackToTheFinishingCopyStillReachesTheMainWindow() {
        fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val main = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create()
        idle()
        // A link sent with NEW_TASK + MULTIPLE_TASK while the main window is open: this copy, the root of
        // a task of its own, hands it to the main window and finishes...
        val copy = org.robolectric.Robolectric.buildActivity(
            BrowserActivity::class.java,
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://multi.example/"))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
        ).create()
        assertTrue(copy.get().isFinishing)
        val handed = org.robolectric.Shadows.shadowOf(copy.get()).nextStartedActivity!!
        // ...but its own task matches the hand-off first, so the system can deliver it back here: no
        // crash (it never set up a window), and it goes on to the main window.
        copy.newIntent(handed)
        val again = org.robolectric.Shadows.shadowOf(copy.get()).nextStartedActivity!!
        assertEquals(BrowserActivity::class.java.name, again.component!!.className)
        assertEquals("https://multi.example/", again.dataString)
        main.newIntent(again)
        idle()
        assertTrue(app.store.current.tabs.any { it.url == "https://multi.example/" })
        app.store.removeTabs(app.store.current.tabs.filter { it.url == "https://multi.example/" }.map { it.id }.toSet())
        main.destroy()
    }

    @Test
    fun newWindowFromTheLauncherKeepsToTheWindowLimit() {
        fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val main = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create()
        idle()
        // Every window slot has an open window, each in its own task.
        val windows = BrowserActivity.WINDOW_SLOTS.mapIndexed { i, cls ->
            org.robolectric.Robolectric.buildActivity(cls, BrowserActivity.windowIntent(app, app, null, windowId = "slot-$i").setClass(app, cls)).create()
        }
        val tasks = BrowserActivity.WINDOW_SLOTS.map { cls ->
            org.robolectric.shadows.ShadowAppTask.newInstance().also { t ->
                org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowAppTask>(t)
                    .setTaskInfo(android.app.ActivityManager.RecentTaskInfo().apply { baseIntent = android.content.Intent(app, cls) })
            }
        }
        org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.ActivityManager::class.java)).setAppTasks(tasks)
        assertNull(BrowserActivity.windowSlot(app, app))
        val limit = { n: android.content.Intent? ->
            assertEquals(BrowserActivity::class.java.name, n!!.component!!.className)
            assertEquals(BrowserActivity.ACTION_NEW_WINDOW, n.action)
        }
        // The launcher's New Window shortcut: to the main window, not into a slot that's in use...
        val shortcut = org.robolectric.Robolectric.buildActivity(ShortcutActivity::class.java, android.content.Intent(BrowserActivity.ACTION_NEW_WINDOW)).create().get()
        val fromShortcut = org.robolectric.Shadows.shadowOf(shortcut).nextStartedActivity
        limit(fromShortcut)
        // ...which says why.
        main.newIntent(fromShortcut)
        idle()
        assertTrue(main.get().controller.notice!!.text.contains("up to ${BrowserActivity.WINDOW_SLOTS.size + 1} windows"))
        // The system's New Window (the launcher entry again, as another task) too.
        val again = org.robolectric.Robolectric.buildActivity(
            BrowserActivity::class.java,
            android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
        ).create().get()
        limit(org.robolectric.Shadows.shadowOf(again).nextStartedActivity)
        assertTrue(again.isFinishing)
        windows.forEach { it.destroy() }
        BrowserActivity.WINDOW_SLOTS.indices.forEach { app.store.removeWindow("slot-$it") }
        main.destroy()
    }

    @Test
    fun aFrameCantReplaceOrReopenTheRightClickMenu() {
        val menus = mutableListOf<String?>()
        val s = TabSession("menu-click")
        val wv = BrowserWebView(android.content.MutableContextWrapper(app), s.tabId)
        s.webView = wv
        fun rightClick() {
            val now = android.os.SystemClock.uptimeMillis()
            val props = arrayOf(android.view.MotionEvent.PointerProperties().apply { id = 0; toolType = android.view.MotionEvent.TOOL_TYPE_MOUSE })
            val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply { x = 5f; y = 5f })
            wv.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, 1, props, coords, 0,
                android.view.MotionEvent.BUTTON_SECONDARY, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0))
        }
        val bridge = JsBridge(s, app.blocker, levelFor = { BlockingLevel.OFF }, zoomFor = { 100 }, events = object : JsBridge.Events {
            override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {}
            override fun onContextMenuRequest(session: TabSession, link: String?, linkText: String?, image: String?, selection: String?, editable: Boolean) { menus += link }
        })
        fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
        bridge.menu("""{"link":"https://ad.example/"}""")
        idle()
        assertTrue("no right click, no menu", menus.isEmpty())
        rightClick()
        repeat(4) { bridge.menu("""{"link":"https://site$it.example/"}""") }
        idle()
        assertEquals(listOf<String?>("https://site0.example/"), menus)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(50))
        rightClick()
        bridge.menu("""{"link":"https://next.example/"}""")
        idle()
        assertEquals(listOf<String?>("https://site0.example/", "https://next.example/"), menus)
        wv.destroy()
    }
}
