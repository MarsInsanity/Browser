package app.strata.browser

import android.app.ActivityManager
import android.app.DownloadManager
import android.content.ComponentCallbacks2
import android.content.ContentProvider
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.Downloads
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.PageError
import app.strata.browser.engine.PagePrompt
import app.strata.browser.engine.Profiles
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.Space
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.WindowController
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowDownloadManager
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowWebView
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Waits for work done off the main thread, running what it posts back. */
private fun until(what: String, condition: () -> Boolean) {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (true) {
        ShadowLooper.idleMainLooper()
        if (condition()) return
        if (System.nanoTime() > end) fail("Timed out waiting: $what")
        Thread.sleep(10)
    }
}

/** A web server on this machine: [answer] gives a request's status line and headers, and its body. */
private class LocalServer(private val answer: (method: String, path: String) -> Pair<List<String>, ByteArray>) : AutoCloseable {
    private val socket = ServerSocket(0)
    /** Request lines and headers, as they came. */
    val requests = CopyOnWriteArrayList<List<String>>()
    val url = "http://localhost:${socket.localPort}"

    init {
        Thread {
            while (!socket.isClosed) {
                val s = runCatching { socket.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        s.use {
                            val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val head = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                            requests += head
                            val (method, path) = head.first().split(' ')
                            val (headers, body) = answer(method, path)
                            val out = s.getOutputStream()
                            out.write((headers + "Content-Length: ${body.size}" + "Connection: close" + "" + "").joinToString("\r\n").toByteArray())
                            if (method != "HEAD") out.write(body)
                            out.flush()
                        }
                    }
                }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    override fun close() = socket.close()
}

/** The file types this device knows, until [realMimeTypes] (Robolectric's MediaStore takes no others). */
private fun mimeTypes(vararg types: Pair<String, String>) = shadowOf(MimeTypeMap.getSingleton()).run {
    clearMappings()
    types.forEach { (ext, mime) -> addExtensionMimeTypeMapping(ext, mime) }
}

/** Android's own again: the map outlives a test, and later ones read it. */
private fun realMimeTypes() = ReflectionHelpers.setField(shadowOf(MimeTypeMap.getSingleton()), "hasClearedMappings", false)

/** The request behind the newest download recorded for [space]. */
private fun lastRequest(app: StrataApp, space: Space): ShadowDownloadManager.ShadowRequest {
    app.history.awaitWrites()
    val id = app.history.downloadIds(storageId = space.storageId).first()
    return shadowOf(shadowOf(app.getSystemService(DownloadManager::class.java)).getRequest(id))
}

/** What happens to downloads, hidden tabs and website data behind the pages. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DownloadsAndMemoryTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()
    private val space get() = app.store.current.orderedSpaces().first { !it.isPrivate }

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

    private fun window(id: String) = TestHost(id).also { app.engine.registerHost(it) }

    private fun open(url: String, spaceId: String = space.id): Tab = app.store.openTab(spaceId, url, TabKind.TEMP)

    /** Shows [tab] and waits out the first page's wait for the blocker, where there is one. */
    private fun show(tab: Tab, host: WindowHost): FrameLayout = FrameLayout(app).also {
        app.engine.attach(tab.id, it, host)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
    }

    private fun view(tab: Tab): WebView = app.engine.session(tab.id).webView!!

    /** What a dialog answers the page with: [answers] gets each "OK" (Robolectric keeps cancels itself, wasCancelled). */
    private fun <T : JsResult> result(type: Class<T>, answers: MutableList<Boolean> = mutableListOf()): T {
        val receiverClass = Class.forName("android.webkit.JsResult\$ResultReceiver")
        val receiver = java.lang.reflect.Proxy.newProxyInstance(receiverClass.classLoader, arrayOf(receiverClass)) { _, m, args ->
            if (m.name == "onJsResultComplete") answers += JsResult::class.java.getMethod("getResult").invoke(args[0]) as Boolean
            null
        }
        return ReflectionHelpers.callConstructor(type, ReflectionHelpers.ClassParameter.from(receiverClass, receiver))
    }

    // ---- Dialogs --------------------------------------------------------------------------

    @Test
    fun aHiddenTabsDialogNeverLeavesItsSpaceWaiting() {
        val host = window("hidden-dialogs")
        val tab = open("https://bank.example/account")
        val frame = show(tab, host)
        val wv = view(tab)
        val chrome = shadowOf(wv).webChromeClient
        val s = app.engine.session(tab.id)
        app.engine.detach(tab.id, frame)

        // A question nobody can see is answered no, and the page isn't left either.
        val questions = listOf(result(JsResult::class.java), result(JsPromptResult::class.java), result(JsResult::class.java))
        assertTrue(chrome.onJsConfirm(wv, "https://bank.example/", "Stay signed in?", questions[0]))
        assertTrue(chrome.onJsPrompt(wv, "https://bank.example/", "Code?", "", questions[1] as JsPromptResult))
        assertTrue(chrome.onJsBeforeUnload(wv, "https://bank.example/", "", questions[2]))
        assertEquals(listOf(true, true, true), questions.map { shadowOf(it).wasCancelled() })
        assertNull(s.prompt)

        // An alert lets the page go on at once; its text is there when the tab is opened.
        val alerts = mutableListOf<Boolean>()
        assertTrue(chrome.onJsAlert(wv, "https://bank.example/", "You were signed out", result(JsResult::class.java, alerts)))
        assertEquals(listOf(true), alerts)
        val kept = s.prompt as PagePrompt.JsDialog
        assertEquals("You were signed out", kept.message)
        kept.onResult(true, null)
        assertNull(s.prompt)
        assertEquals("answered once", listOf(true), alerts)

        // On screen, the user is asked as before.
        app.engine.attach(tab.id, frame, host)
        val shown = mutableListOf<Boolean>()
        chrome.onJsConfirm(wv, "https://bank.example/", "Transfer?", result(JsResult::class.java, shown))
        assertEquals(emptyList<Boolean>(), shown)
        (s.prompt as PagePrompt.JsDialog).onResult(true, null)
        assertEquals(listOf(true), shown)

        // So is one from a new tab its window has selected but not drawn yet.
        val msg = android.os.Message.obtain(android.os.Handler(Looper.getMainLooper()), 0, wv.WebViewTransport())
        chrome.onCreateWindow(wv, false, true, msg)
        val popup = app.store.current.tabs.last { it.openerId == tab.id }
        WindowController(app, host.windowId).select(popup.id)
        val answers = mutableListOf<Boolean>()
        shadowOf(view(popup)).webChromeClient.onJsConfirm(view(popup), "https://bank.example/", "Pay now?", result(JsResult::class.java, answers))
        assertEquals(emptyList<Boolean>(), answers)
        assertNotNull(app.engine.session(popup.id).prompt)
        app.engine.close(popup.id)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun theSplitTabANarrowWindowDoesntShowIsHiddenToo() {
        var narrow = false
        val host = object : TestHost("narrow-split") { override val isCompact get() = narrow }.also { app.engine.registerHost(it) }
        val tabs = listOf(open("https://a.example/"), open("https://bank.example/"))
        val group = app.store.createSplit(tabs.map { it.id })!!
        WindowController(app, host.windowId).select(tabs[0].id)
        app.store.focusInSplit(group.id, tabs[0].id)
        val frame = show(tabs[1], host)
        app.engine.detach(tabs[1].id, frame)
        val wv = view(tabs[1])
        fun asks() = result(JsResult::class.java).also { shadowOf(wv).webChromeClient.onJsConfirm(wv, "https://bank.example/", "Stay?", it) }
        // Side by side both are on screen, or about to be.
        assertFalse(shadowOf(asks()).wasCancelled())
        app.engine.session(tabs[1].id).prompt = null
        // A narrow window shows one of them: nobody can answer the other's question.
        narrow = true
        assertTrue(shadowOf(asks()).wasCancelled())
        assertNull(app.engine.session(tabs[1].id).prompt)
        tabs.forEach { app.engine.close(it.id) }
        app.engine.unregisterHost(host)
    }

    // ---- Memory ---------------------------------------------------------------------------

    @Test
    fun comingBackToASplitKeepsBothItsPagesWhenMemoryIsShort() {
        app.settings.update { it.copy(maxLiveTabs = 12) }
        val host = window("short-split")
        val c = WindowController(app, host.windowId)
        val tabs = (1..3).map { open("https://s$it.example/") }
        app.store.createSplit(tabs.take(2).map { it.id })
        c.select(tabs[2].id)
        tabs.forEach { app.engine.detach(it.id, show(it, host)) }
        val second = view(tabs[1])
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { lowMemory = true })
        c.select(tabs[0].id)
        show(tabs[0], host) // the other card is drawn a moment later
        assertTrue("it isn't loaded anew", app.engine.session(tabs[1].id).webView === second)
        tabs.forEach { app.engine.close(it.id) }
        app.engine.unregisterHost(host)
    }

    @Test
    fun aHiddenTabWhoseProcessAndroidTookBackJustLoadsAgain() {
        ShadowLooper.idleMainLooper(61, TimeUnit.SECONDS)
        val host = window("reclaimed")
        val tab = open("https://news.example/")
        val frame = show(tab, host)
        app.engine.detach(tab.id, frame)
        fun gone(crashed: Boolean) = view(tab).let { v ->
            shadowOf(v).webViewClient.onRenderProcessGone(v, object : android.webkit.RenderProcessGoneDetail() {
                override fun didCrash() = crashed
                override fun rendererPriorityAtExit() = 0
            })
        }
        assertTrue(gone(crashed = false))
        val s = app.engine.session(tab.id)
        assertNull(s.webView)
        assertNull("no notice for a page nobody was looking at", s.error)
        app.engine.attach(tab.id, frame, host)
        assertNotNull("shown again, it loads", s.webView)

        // A page that crashed keeps its notice, hidden or not.
        app.engine.detach(tab.id, frame)
        assertTrue(gone(crashed = true))
        assertEquals(PageError.Crashed(outOfMemory = false), s.error)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun hiddenTabsAreUnloadedOnlyWhenMemoryIsShort() {
        app.settings.update { it.copy(maxLiveTabs = 12) }
        val host = window("short-memory")
        val tabs = (1..5).map { open("https://t$it.example/") }
        tabs.dropLast(1).forEach { app.engine.detach(it.id, show(it, host)) }
        val shown = show(tabs.last(), host)
        fun loaded() = tabs.map { app.engine.isLoaded(it.id) }
        val am = shadowOf(app.getSystemService(ActivityManager::class.java))

        // Leaving the app with memory to spare keeps every tab as it is.
        am.setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30; availMem = 4L shl 30; threshold = 256L shl 20 })
        app.engine.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(listOf(true, true, true, true, true), loaded())

        // Short of memory, the hidden tabs used longest ago go (Android 14 and later send no other level).
        am.setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30; availMem = 300L shl 20; threshold = 256L shl 20 })
        app.engine.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(listOf(false, false, true, true, true), loaded())

        // The same while Strata is in front, once Android itself calls memory low.
        am.setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30; availMem = 200L shl 20; threshold = 256L shl 20; lowMemory = true })
        val next = open("https://next.example/")
        show(next, host)
        assertEquals(listOf(false, false, false, true, true), loaded())
        assertTrue(app.engine.isLoaded(next.id))
        // Never one with something typed in it, though it was used longest ago.
        app.engine.session(tabs[3].id).edited = true
        app.engine.detach(tabs.last().id, shown)
        app.engine.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(listOf(false, false, false, true, false), loaded())
        app.engine.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(listOf(false, false, false, true, false), loaded())
        (tabs + next).forEach { app.engine.close(it.id) }
        app.engine.unregisterHost(host)
    }

    // ---- Back/forward history on disk -------------------------------------------------------

    private fun stateFile(tab: Tab) = File(app.filesDir, "tabstate/${tab.id}.bin")

    @Test
    fun aTabsHistoryIsOnDiskWhileItIsBrowsedAndWrittenOnlyWhenItChanged() {
        val host = window("states")
        val tab = open("https://history.example/1")
        show(tab, host)
        shadowOf(view(tab)).pushEntryToHistory("https://history.example/1")
        shadowOf(view(tab)).pushEntryToHistory("https://history.example/2")
        shadowOf(view(tab)).webViewClient.doUpdateVisitedHistory(view(tab), "https://history.example/2", false)
        // Strata may be killed while it is in front: nothing has sent it to the background yet.
        ShadowLooper.idleMainLooper(4, TimeUnit.SECONDS)
        until("the tab's history is written while it is in use") { stateFile(tab).exists() }

        // Leaving the app twice with nothing new writes nothing.
        stateFile(tab).setLastModified(1_000_000)
        app.engine.persistStates()
        app.engine.persistStates()
        // (Another tab's file, written after: whatever was queued before it is done.)
        val other = open("https://other.example/")
        val frame = show(other, host)
        shadowOf(view(other)).pushEntryToHistory("https://other.example/")
        app.engine.detach(other.id, frame)
        app.engine.unload(other.id)
        until("an unloaded tab's history is written") { stateFile(other).exists() }
        assertEquals("unchanged, so not written again", 1_000_000, stateFile(tab).lastModified())

        // Closed right after a change: its file doesn't come back.
        shadowOf(view(tab)).pushEntryToHistory("https://history.example/3")
        app.engine.persistStates()
        app.engine.close(tab.id)
        app.engine.persistStates()
        app.engine.close(other.id)
        Thread.sleep(200)
        assertFalse(stateFile(tab).exists())
        app.engine.unregisterHost(host)
    }

    @Test
    fun anUnloadedTabsHistoryLeavesMemoryAndComesBackFromDisk() {
        val host = window("unloaded-states")
        val tab = open("https://deep.example/")
        val frame = show(tab, host)
        shadowOf(view(tab)).pushEntryToHistory("https://deep.example/")
        shadowOf(view(tab)).pushEntryToHistory("https://deep.example/page")
        app.engine.detach(tab.id, frame)
        app.engine.unload(tab.id)
        val inMemory = ReflectionHelpers.getField<Map<String, *>>(app.engine, "savedStates")
        until("on disk, and no longer in memory") { stateFile(tab).exists() && tab.id !in inMemory }
        // (The page went there without the tab hearing of it: the address follows the page.)
        assertEquals("https://deep.example/page", app.store.current.tab(tab.id)!!.url)
        show(tab, host)
        assertEquals(2, view(tab).copyBackForwardList().size)
        assertNull("restored, not loaded anew", shadowOf(view(tab)).lastAdditionalHttpHeaders)

        // Private browsing's history never touches the disk.
        val secret = open("https://secret.example/", app.privateSpace().id)
        val box = show(secret, host)
        shadowOf(view(secret)).pushEntryToHistory("https://secret.example/")
        shadowOf(view(secret)).webViewClient.doUpdateVisitedHistory(view(secret), "https://secret.example/", false)
        ShadowLooper.idleMainLooper(4, TimeUnit.SECONDS)
        app.engine.detach(secret.id, box)
        app.engine.unload(secret.id)
        app.engine.persistStates()
        Thread.sleep(200)
        assertFalse(stateFile(secret).exists())
        assertTrue("kept for this session", secret.id in inMemory)
        app.engine.close(secret.id)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun leavingBeforeATabHasLoadedKeepsItsSavedHistory() {
        val host = window("pending-states")
        val last = android.os.Bundle()
        WebView(app).also { shadowOf(it).pushEntryToHistory("https://saved.example/"); shadowOf(it).pushEntryToHistory("https://saved.example/2") }.saveState(last)
        val parcel = android.os.Parcel.obtain().apply { writeBundle(last) }
        val saved = parcel.marshall()
        parcel.recycle()

        // A tab from the last run, on screen but with nothing loaded yet when the app is left: it reads its file once
        // the blocker is ready. (On the JVM there is no blocker to wait for, so the file comes after the page.)
        val tab = open("https://saved.example/2")
        val frame = show(tab, host)
        stateFile(tab).writeBytes(saved)
        app.engine.persistStates()
        Thread.sleep(200)
        assertArrayEquals("an empty state never replaces a good one", saved, stateFile(tab).readBytes())
        app.engine.detach(tab.id, frame)
        app.engine.unload(tab.id)
        show(tab, host)
        assertEquals(2, view(tab).copyBackForwardList().size)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    // ---- Settings of open pages -------------------------------------------------------------

    @Test
    @Config(shadows = [ShadowRecordingCookies::class])
    fun pageSettingsReachTabsAlreadyOpen() {
        ShadowLooper.idleMainLooper() // the start-up clean-up of private tabs runs first
        val host = window("open-settings")
        val tab = open("https://signin.example/")
        val secret = open("https://secret.example/", app.privateSpace().id)
        show(tab, host)
        show(secret, host)
        assertTrue(view(tab).settings.javaScriptEnabled)
        ShadowRecordingCookies.thirdParty.clear()
        app.settings.update { it.copy(javascript = false, autoplay = !it.autoplay, thirdPartyCookies = true, trackpadSwipeNavigation = false) }
        ShadowLooper.idleMainLooper()
        assertFalse(view(tab).settings.javaScriptEnabled)
        assertEquals(!app.settings.current.autoplay, view(tab).settings.mediaPlaybackRequiresUserGesture)
        assertFalse(app.engine.session(tab.id).webView!!.swipeEnabled)
        assertEquals(true, ShadowRecordingCookies.thirdParty[view(tab)])
        assertEquals("never in private browsing", false, ShadowRecordingCookies.thirdParty[view(secret)])
        // Settings that aren't the pages' own leave them (and their back/forward cache) alone.
        ShadowRecordingCookies.thirdParty.clear()
        app.settings.update { it.copy(linkStatus = !it.linkStatus) }
        ShadowLooper.idleMainLooper()
        assertTrue(ShadowRecordingCookies.thirdParty.isEmpty())
        app.engine.close(tab.id)
        app.engine.close(secret.id)
        app.engine.unregisterHost(host)
    }

    // ---- Downloads ------------------------------------------------------------------------

    @After fun forgetTypes() = realMimeTypes()

    @Test
    fun aFileSentAsPlainBytesOpensAsWhatItsNameSays() {
        mimeTypes("pdf" to "application/pdf", "apk" to "application/vnd.android.package-archive")
        val cookies = CookieManager.getInstance()
        for (generic in listOf("application/octet-stream", "binary/octet-stream", "application/force-download")) {
            app.downloads.start("https://bank.example/document?id=7", "UA", "attachment; filename=\"invoice.pdf\"", generic, cookies, null, space.storageId)
            assertEquals(generic, "application/pdf", lastRequest(app, space).mimeType)
        }
        // One downloaded before, listed with the server's type: it opens too. (Robolectric's DownloadManager lists no types.)
        assertEquals("application/vnd.android.package-archive", Downloads.typeFor("application/octet-stream", "app-1.2.apk"))
    }

    @Test
    fun downloadedAppsCanBeInstalledFromTheList() {
        val asked = app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue("Android's installer closes at once for an app that doesn't declare it", "android.permission.REQUEST_INSTALL_PACKAGES" in asked)
    }

    /** Answers the script that reads a blob: download, as content.js does in the page. */
    private fun handOver(wv: WebView, content: String, mime: String, name: String) {
        val js = shadowOf(wv).lastEvaluatedJavascript
        val bridge = Regex("window\\[\"(\\w+)\"]\\.blob\\(").find(js)!!.groupValues[1]
        val nonce = Regex("const n=\"(\\w+)\"").find(js)!!.groupValues[1]
        (shadowOf(wv).getJavascriptInterface(bridge) as JsBridge).blob(nonce, Base64.encodeToString(content.toByteArray(), Base64.NO_WRAP), mime, name)
    }

    @Test
    fun aFileThePageMadeIsListedInDownloadsAndOpens() {
        mimeTypes("csv" to "text/csv", "txt" to "text/plain")
        ShadowLooper.idleMainLooper() // the start-up clean-up of private tabs runs first
        val host = window("made-files")
        val tab = open("https://sheets.example/")
        show(tab, host)
        shadowOf(view(tab)).downloadListener.onDownloadStart("blob:https://sheets.example/3f2a", "UA", null, "text/csv", 10)
        handOver(view(tab), "a,b", "text/csv", "export.csv")
        fun listed(): List<app.strata.browser.engine.DownloadItem> { app.history.awaitWrites(); return app.downloads.list(storageId = space.storageId) }
        until("the saved file is listed") { listed().any { it.title == "export.csv" } }
        val item = listed().single { it.title == "export.csv" }
        assertEquals("text/csv", item.mime)
        assertEquals(DownloadManager.STATUS_SUCCESSFUL, item.status)
        val uri = app.downloads.uriFor(item.id)!!
        assertEquals("a,b", app.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() })
        // Removing the row forgets it; the file stays, as with other downloads.
        app.downloads.remove(item.id, deleteFile = false)
        assertTrue(listed().none { it.title == "export.csv" })
        assertNotNull(app.contentResolver.openInputStream(uri))

        // A private tab's file is listed in private windows only.
        val private = app.privateSpace()
        val secret = open("https://secret.example/", private.id)
        show(secret, host)
        shadowOf(view(secret)).downloadListener.onDownloadStart("blob:https://secret.example/77", "UA", null, "text/plain", 10)
        handOver(view(secret), "x", "text/plain", "secret.txt")
        until("listed in the private window") { app.downloads.list(includePrivate = true, storageId = private.storageId).any { it.title == "secret.txt" } }
        assertTrue(listed().none { it.title == "secret.txt" })
        assertTrue(app.history.also { it.awaitWrites() }.downloadIds().isEmpty())
        app.engine.close(secret.id)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun theBlobScriptUsesTheFileThePageMade() {
        // Reading the blob: address is a fetch, which a page's security policy can refuse (Bitwarden's vault).
        val host = window("blob-script")
        val tab = open("https://vault.example/")
        show(tab, host)
        shadowOf(view(tab)).downloadListener.onDownloadStart("blob:https://vault.example/3f2a", "UA", null, "application/json", 10)
        val js = shadowOf(view(tab)).lastEvaluatedJavascript
        assertTrue(js, js.contains("blobof") && js.indexOf("blobof") < js.indexOf("fetch(u)"))
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    /** Robolectric's MediaStore, noting which thread adds files. */
    private class WatchedMedia(private val media: ContentProvider) : ContentProvider() {
        val insertedOn = CopyOnWriteArrayList<Thread>()
        val names = CopyOnWriteArrayList<String>()
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) =
            media.query(uri, projection, selection, selectionArgs, sortOrder)
        override fun getType(uri: Uri) = media.getType(uri)
        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            insertedOn += Thread.currentThread()
            names += values!!.getAsString(MediaStore.Downloads.DISPLAY_NAME)
            return media.insert(uri, values)
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = media.delete(uri, selection, selectionArgs)
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = media.update(uri, values, selection, selectionArgs)
        override fun openFile(uri: Uri, mode: String) = media.openFile(uri, mode)
    }

    private fun watchMedia(): WatchedMedia {
        val watched = WatchedMedia(ShadowContentResolver.getProvider(MediaStore.Downloads.EXTERNAL_CONTENT_URI)!!)
        watched.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = "media"; grantUriPermissions = true })
        ShadowContentResolver.registerProviderInternal("media", watched)
        return watched
    }

    /** What content.js tells the browser when a link with a file name is clicked. */
    private fun pageNames(wv: WebView, url: String, name: String) =
        ReflectionHelpers.callInstanceMethod<JsBridge>(app.engine, "bridgeOf", ReflectionHelpers.ClassParameter.from(WebView::class.java, wv))
            .downloadName(JsBridge.nameKey(url), name)

    @Test
    fun aDataLinksFileKeepsThePagesNameAndIsWrittenInTheBackground() {
        mimeTypes("png" to "image/png", "csv" to "text/csv")
        val media = watchMedia()
        val host = window("data-links")
        val tab = open("https://charts.example/")
        show(tab, host)
        fun download(url: String, name: String?): String {
            val before = media.names.size
            app.engine.session(tab.id).downloadsThisPage = 0
            if (name != null) pageNames(view(tab), url, name)
            shadowOf(view(tab)).downloadListener.onDownloadStart(url, "UA", null, url.substringAfter(':').substringBefore(';').substringBefore(','), 10)
            until("saved") { media.names.size > before }
            return media.names.last()
        }
        // (A real one is far longer than its key.)
        val chart = "data:image/png;base64," + Base64.encodeToString(ByteArray(3000) { it.toByte() }, Base64.NO_WRAP)
        assertEquals("chart.png", download(chart, "chart.png"))
        assertEquals("a path is never followed", "_.._sales.csv", download("data:text/csv,a%2Cb", "/../sales.csv"))
        assertEquals("the type's ending, when the page's name has none", "Sales v1.2.png", download(chart, "Sales v1.2"))
        assertEquals("download.png", download("data:image/png;base64,iVBORw0KGgo=", null))
        assertTrue("large ones froze every window", media.insertedOn.none { it === Looper.getMainLooper().thread })
        until("listed") { app.history.awaitWrites(); app.downloads.list(storageId = space.storageId).any { it.title == "Sales v1.2.png" } }
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aDownloadLinksOwnNameIsKeptUnlessTheServerGivesOne() {
        mimeTypes("pdf" to "application/pdf")
        val host = window("named-links")
        val tab = open("https://billing.example/")
        show(tab, host)
        fun download(disposition: String?, mime: String): String {
            app.engine.session(tab.id).downloadsThisPage = 0
            pageNames(view(tab), "https://billing.example/api/invoice/123", "invoice-2026.pdf")
            shadowOf(view(tab)).downloadListener.onDownloadStart("https://billing.example/api/invoice/123", "UA", disposition, mime, 10)
            return lastRequest(app, space).destination.lastPathSegment!!
        }
        assertEquals("invoice-2026.pdf", download(null, "application/pdf"))
        assertEquals("invoice-2026.pdf", download("attachment", "application/octet-stream"))
        assertEquals("and opens as what the name says", "application/pdf", lastRequest(app, space).mimeType)
        assertEquals("server.pdf", download("attachment; filename=server.pdf", "application/pdf"))
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    @Config(shadows = [ShadowArchivingWebView::class])
    fun aSavedWebArchiveIsOneFileThatDownloadsLists() {
        mimeTypes("mht" to "multipart/related")
        val media = watchMedia()
        val c = WindowController(app, "archives")
        val host = window("archives")
        val tab = open("https://story.example/")
        app.store.updateTab(tab.id) { it.copy(title = "Long read") }
        c.select(tab.id)
        app.engine.session(tab.id).title = "Long read"
        show(tab, host)
        c.saveWebArchive()
        until("saved to Downloads") { app.history.awaitWrites(); app.downloads.list(storageId = space.storageId).any { it.title == "Long read.mht" } }
        assertTrue("not on the main thread", media.insertedOn.none { it === Looper.getMainLooper().thread })
        val hidden = listOf(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!, app.filesDir, app.cacheDir)
        until("no second copy") { hidden.flatMap { it.walk().toList() }.none { it.name.endsWith(".mht") } }

        // A page that can't be saved says so.
        ShadowArchivingWebView.fails = true
        try {
            c.notice = null
            c.saveWebArchive()
            until("told") { c.notice != null }
            assertEquals("Couldn't save this page", c.notice!!.text)
        } finally {
            ShadowArchivingWebView.fails = false
        }
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun onAndroid9TheFirstDownloadAsksForStorage() {
        val asked = mutableListOf<List<String>>()
        var answer: ((Boolean) -> Unit)? = null
        val host = object : TestHost("android-9") {
            override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) { asked += permissions.toList(); answer = onResult }
        }
        app.engine.registerHost(host)
        val tab = open("https://files.example/")
        show(tab, host)
        val dm = shadowOf(app.getSystemService(DownloadManager::class.java))
        fun download() {
            app.engine.session(tab.id).downloadsThisPage = 0
            shadowOf(view(tab)).downloadListener.onDownloadStart("https://files.example/a.pdf", "UA", "attachment; filename=a.pdf", "application/pdf", 10)
        }
        // From Android 10 on, saving to Downloads needs no permission.
        download()
        assertEquals(emptyList<List<String>>(), asked)
        assertEquals(1, dm.requestCount)
        val sdk = android.os.Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", 28)
        try {
            download()
            assertEquals(listOf(listOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)), asked)
            assertEquals("waits for the answer", 1, dm.requestCount)
            answer!!(true)
            assertEquals(2, dm.requestCount)
        } finally {
            ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", sdk)
        }
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    // ---- Clearing data ----------------------------------------------------------------------

    @Test
    @Config(shadows = [ShadowRecordingCookies::class])
    fun clearingASitesCookiesReachesTheOnesOnlyHttpsMaySet() {
        val c = WindowController(app, "clear-cookies")
        val host = window("clear-cookies")
        val tab = open("https://accounts.example.com/")
        c.select(tab.id)
        show(tab, host)
        app.engine.session(tab.id).url = "https://accounts.example.com/"
        val jar = CookieManager.getInstance()
        for (name in listOf("__Host-GAPS", "__Secure-1PSID", "plain")) jar.setCookie("https://accounts.example.com/", "$name=1; Secure; Path=/")
        ShadowRecordingCookies.lines.clear()
        c.clearSiteData()
        // Chromium drops a line for a prefixed cookie that breaks the prefix's rules, instead of expiring the cookie.
        fun attributes(line: String) = line.split(';').drop(1).map { it.trim().substringBefore('=').lowercase() }
        val lines = ShadowRecordingCookies.lines.filter { (url, _) -> url.startsWith("https://") }.map { it.second }
        for (name in listOf("__Host-GAPS", "plain")) {
            assertTrue(name, lines.any { it.startsWith("$name=;") && "secure" in attributes(it) && "domain" !in attributes(it) && "path=/" in it.lowercase() && "max-age=0" in it.lowercase() })
        }
        assertTrue(lines.any { it.startsWith("__Secure-1PSID=;") && "secure" in attributes(it) && "domain=.example.com" in it.lowercase() })
        assertEquals("only what this WebView can clear", "Cookies cleared for accounts.example.com", c.notice!!.text)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun deletingASubSpaceForgetsItsArchiveAndWhatItHadOnItsOwn() {
        val store = app.store
        val home = store.createSpace("Home", "🏠", space.theme)
        val sub = store.createSpace("Shop", "🛍", space.theme)
        app.history.recordVisit(sub.storageId, "https://own.example/", "Before it joined")
        app.history.archiveTab(Tab(spaceId = sub.id, url = "https://own.example/closed", title = "Closed before"), sub.storageId)
        store.setSharedStorage(sub.id, home.id)
        val joined = store.current.space(sub.id)!!
        assertEquals(home.id, joined.storageId)
        app.history.recordVisit(joined.storageId, "https://shared.example/", "Shared")
        app.history.archiveTab(Tab(spaceId = sub.id, url = "https://shared.example/closed", title = "Closed after"), joined.storageId)
        app.history.archiveTab(Tab(spaceId = home.id, url = "https://home.example/closed", title = "Home's"), home.storageId)
        assertTrue(app.deleteSpace(sub.id))
        app.history.awaitWrites()
        assertEquals("nothing could list or clear these any more", emptyList<String>(), app.history.archived(sub.id).map { it.url })
        assertEquals(emptyList<String>(), app.history.recent(sub.id).map { it.url })
        // Their website profiles go at the next start: those of deleted Spaces, never one in use again.
        assertEquals(setOf("space-${sub.id}"), Profiles.deletable(setOf("space-${sub.id}", "space-${home.id}", "Default"), store.current.spaces))
        // What Home shares with it stays.
        assertEquals(listOf("https://shared.example/"), app.history.recent(home.id).map { it.url })
        assertEquals(listOf("https://home.example/closed"), app.history.archived(home.id).map { it.url })
        store.deleteSpace(home.id)
    }

    // ---- Site icons -------------------------------------------------------------------------

    @Test
    fun aSitesLargeOrUnreadableIconIsFetchedOnce() {
        val png = ByteArrayOutputStream().also { Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val small = ByteArrayOutputStream().also { Bitmap.createBitmap(180, 180, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        LocalServer { _, path ->
            when {
                path.endsWith(".svg") -> { Thread.sleep(300); listOf("HTTP/1.1 200 OK", "Content-Type: image/svg+xml") to "<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray() }
                path == "/down.png" -> listOf("HTTP/1.1 503 Busy") to ByteArray(0)
                path == "/touch.png" -> listOf("HTTP/1.1 200 OK", "Content-Type: image/png") to small
                else -> listOf("HTTP/1.1 200 OK", "Content-Type: image/png") to png
            }
        }.use { server ->
            fun count(path: String) = server.requests.count { it.first().contains(" $path ") }
            val icons = app.favicons
            fun load(page: String, path: String, size: Int) = icons.fetchHighRes(page, server.url + path, size, false) {}

            // Kept at 192 px at most, so a page declaring 512 (or sizes="any") never had enough.
            load("https://big.example/", "/icon.png", 512)
            until("the icon arrives") { icons.memory("https://big.example/")?.width == 192 }
            load("https://big.example/2", "/icon.png", 512)
            Thread.sleep(300)
            assertEquals(1, count("/icon.png"))

            // Android can't draw an SVG: asked for once, and it doesn't keep the touch icon out meanwhile.
            load("https://vector.example/", "/icon.svg", 256)
            load("https://vector.example/", "/touch.png", 180)
            until("the touch icon arrives") { icons.memory("https://vector.example/")?.width == 180 }
            Thread.sleep(400)
            load("https://vector.example/2", "/icon.svg", 256)
            Thread.sleep(400)
            assertEquals(1, count("/icon.svg"))

            // An icon the network lost is tried again on the next page.
            load("https://busy.example/", "/down.png", 180)
            until("asked") { count("/down.png") == 1 }
            Thread.sleep(200)
            load("https://busy.example/", "/down.png", 180)
            until("asked again") { count("/down.png") == 2 }
        }
    }
}

/** Saves a page's web archive where it is told to, as WebView does. */
@Implements(WebView::class)
class ShadowArchivingWebView : ShadowWebView() {
    @Implementation
    protected fun saveWebArchive(basename: String, autoname: Boolean, callback: ValueCallback<String>?) {
        if (fails) { callback?.onReceiveValue(null); return }
        File(basename).writeText("MIME-Version: 1.0")
        callback?.onReceiveValue(basename)
    }

    companion object {
        var fails = false
    }
}

/** A cookie store that remembers what it was asked for. */
@Implements(CookieManager::class)
class ShadowRecordingCookies {
    companion object {
        val lines = CopyOnWriteArrayList<Pair<String, String>>()
        val thirdParty = HashMap<WebView, Boolean>()
        private val jar = object : android.webkit.RoboCookieManager() {
            override fun setCookie(url: String, value: String?) {
                lines += url to value.orEmpty()
                super.setCookie(url, value)
            }

            override fun setAcceptThirdPartyCookies(webview: WebView, accept: Boolean) {
                thirdParty[webview] = accept
            }
        }

        @JvmStatic
        @Implementation
        fun getInstance(): CookieManager = jar
    }
}

/** The same in the browser's own windows. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class DownloadsAndMemoryUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun savingAnImageAsksTheServerWhatItIs() {
        LocalServer { method, path ->
            when {
                method != "HEAD" -> listOf("HTTP/1.1 500 Only asked about") to ByteArray(0)
                path.startsWith("/media") -> listOf("HTTP/1.1 200 OK", "Content-Type: image/png") to ByteArray(0)
                path.startsWith("/get") -> listOf("HTTP/1.1 200 OK", "Content-Type: application/octet-stream", "Content-Disposition: attachment; filename=\"source.zip\"") to ByteArray(0)
                else -> listOf("HTTP/1.1 405 Method Not Allowed") to ByteArray(0)
            }
        }.use { server ->
            val c = WindowController(app, "save-image")
            val space = c.currentSpace()
            val tab = app.store.openTab(space.id, "https://social.example/post", TabKind.TEMP, title = "Post")
            compose.runOnUiThread { c.select(tab.id) }
            val session = c.engine.session(tab.id).apply { url = "https://social.example/post" }
            CookieManager.getInstance().setCookie(server.url, "session=abc; Path=/")
            compose.setContent { BrowserScreen(c) }
            fun pick(entry: String, link: String?, image: String?): ShadowDownloadManager.ShadowRequest {
                val dm = shadowOf(app.getSystemService(DownloadManager::class.java))
                val before = dm.requestCount
                compose.runOnUiThread { c.contextMenu = session to ContextInfo(link, null, image, 600f, 120f, fromMouse = true) }
                compose.waitForIdle()
                compose.onNodeWithText(entry).performClick()
                compose.waitForIdle()
                until("the download starts") { dm.requestCount > before }
                return lastRequest(app, space)
            }
            val photo = pick("Save Image", null, "${server.url}/media/Gabc?format=jpg&name=large")
            assertEquals("Gabc.png", photo.destination.lastPathSegment)
            assertEquals("image/png", photo.mimeType)
            val asked = server.requests.single()
            assertTrue("with the page's sign-in", asked.any { it.equals("Cookie: session=abc", ignoreCase = true) })
            assertTrue(asked.any { it.equals("Referer: https://social.example/post", ignoreCase = true) })
            assertEquals("source.zip", pick("Download Linked File", "${server.url}/get?id=12", null).destination.lastPathSegment)
            assertEquals("a server that won't say: a picture is most likely a JPEG", "Gdef.jpg", pick("Save Image", null, "${server.url}/other/Gdef").destination.lastPathSegment)
            // An address that says what it is isn't asked about.
            val count = server.requests.size
            assertEquals("cat.jpg", pick("Save Image", null, "${server.url}/pics/cat.jpg").destination.lastPathSegment)
            assertEquals(count, server.requests.size)
        }
    }

    @Test
    fun aDialogFromTheOtherSplitPaneShows() {
        val c = WindowController(app, "split-dialogs")
        val space = c.currentSpace()
        val a = app.store.openTab(space.id, "https://left.example/", TabKind.TEMP, title = "Left")
        val b = app.store.openTab(space.id, "https://right.example/", TabKind.TEMP, title = "Right")
        c.select(a.id)
        c.splitWith(a.id, b.id)
        val group = app.store.current.split(app.store.current.tab(a.id)!!.splitGroupId)!!
        app.store.focusInSplit(group.id, a.id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        // While it waits, the page being used waits too: they share one process.
        c.engine.session(b.id).prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.ALERT, "right.example", "Your session ends soon", null) { _, _ -> c.engine.session(b.id).prompt = null }
        compose.waitForIdle()
        compose.onNodeWithText("Your session ends soon").assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Your session ends soon").assertDoesNotExist()
        assertEquals(a.id, c.focusedTabId())
    }
}
