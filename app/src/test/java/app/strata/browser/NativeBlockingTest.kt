package app.strata.browser

import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.adblock.AdblockNative
import app.strata.browser.adblock.FilterLists
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.PageError
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The Kotlin side of blocking against a real adblock-rust engine: a host build of rust/adblock-jni
 * (`cargo build --release --lib`), which CI makes before the tests. Without one these tests are
 * skipped locally and fail in CI. The rules themselves are tested in Rust; this checks what
 * crosses JNI: request types, verdicts and what pages get for them, trusted lists, the engine cache.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class NativeBlockingTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    @Before
    fun loadHostLibrary() {
        val lib = System.getProperty("strata.adblockHostLib")?.let(::File)?.takeIf { it.exists() }
        if (lib == null && System.getenv("CI") == "true") throw AssertionError("CI builds the host blocker library before the tests (rust/adblock-jni: cargo build --release --lib)")
        assumeTrue("No host build of the blocker: (cd rust/adblock-jni && cargo build --release --lib)", lib != null)
        // AdblockNative looks for the Android build and doesn't find it on the JVM, so ContentBlocker
        // never builds engines by itself here (other tests run without any). Loaded from this class,
        // the library binds to the class loader AdblockNative shares with the test.
        System.load(lib!!.absolutePath)
    }

    private fun call(name: String, vararg args: Any): Any? {
        val types = args.map { if (it is Long) Long::class.javaPrimitiveType!! else it::class.java }.toTypedArray()
        return app.blocker.javaClass.getDeclaredMethod(name, *types).apply { isAccessible = true }.invoke(app.blocker, *args)
    }

    /**
     * Installs an engine for [level] that ContentBlocker builds (or loads from its cache) as it
     * does on a device, from these list copies in place of the downloaded ones.
     */
    private fun engine(level: BlockingLevel = BlockingLevel.BALANCED, lists: Map<String, String> = emptyMap(), custom: String = "") {
        for (list in FilterLists.forLevel(level, app.settings.current.extraLists)) {
            File(app.blocker.listDir, "${list.id}.txt").writeText(lists[list.id] ?: "! nothing")
        }
        app.settings.update { it.copy(customFilters = custom) }
        val handle = call("loadOrBuild", level) as Long
        assertTrue("engine built", handle != 0L)
        call("install", level, handle)
    }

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

    private fun openPage(url: String): Pair<TabSession, WebView> {
        val h = host("native-blocking")
        app.engine.registerHost(h)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, url, TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), h)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        val s = app.engine.session(tab.id)
        return s to s.webView!!
    }

    @Test
    fun everyRequestTypeReachesTheEngineAsItself() {
        // AdblockNative's TYPE_* are indexes into lib.rs's REQUEST_TYPES.
        val types = mapOf(
            AdblockNative.TYPE_OTHER to "other", AdblockNative.TYPE_DOCUMENT to "document",
            AdblockNative.TYPE_SUBDOCUMENT to "subdocument", AdblockNative.TYPE_STYLESHEET to "stylesheet",
            AdblockNative.TYPE_SCRIPT to "script", AdblockNative.TYPE_IMAGE to "image", AdblockNative.TYPE_FONT to "font",
            AdblockNative.TYPE_MEDIA to "media", AdblockNative.TYPE_XHR to "xmlhttprequest", AdblockNative.TYPE_WEBSOCKET to "websocket",
            AdblockNative.TYPE_PING to "ping", AdblockNative.TYPE_OBJECT to "object",
        )
        engine(custom = types.values.joinToString("\n") { "||$it.test^\$$it" })
        for ((type, name) in types) {
            for (rule in types.values) {
                val url = "https://$rule.test/x"
                val page = if (type == AdblockNative.TYPE_DOCUMENT) url else "https://news.test/"
                assertEquals("a \$$rule rule on a $name request", if (rule == name) "B" else null, app.blocker.match(BlockingLevel.BALANCED, url, page, type))
            }
        }
    }

    @Test
    fun blockedAndRedirectedRequestsGetTheirStandIns() {
        val (s, wv) = openPage("https://news.test/")
        engine(s.levelCache, custom = "||ads.test^\n||cdn.test/lib.js\$script,redirect=noopjs")
        val client = shadowOf(wv).webViewClient
        s.blockedCounter.set(0)

        // A script (from its extension): an empty 204 the page can read across origins.
        val script = client.shouldInterceptRequest(wv, request("https://ads.test/ad.js", mainFrame = false))!!
        assertEquals(204, script.statusCode)
        assertEquals("*", script.responseHeaders["Access-Control-Allow-Origin"])
        assertEquals(0, script.data.readBytes().size)
        // A frame: an empty page, not an error page.
        val frame = client.shouldInterceptRequest(wv, request("https://ads.test/slot", mainFrame = false, headers = mapOf("Sec-Fetch-Dest" to "iframe")))!!
        assertEquals("text/html", frame.mimeType)
        assertEquals(0, frame.data.readBytes().size)
        // A redirect rule: the bundled resource (resources.json), decoded.
        val noop = client.shouldInterceptRequest(wv, request("https://cdn.test/lib.js", mainFrame = false))!!
        assertEquals(200, noop.statusCode)
        assertEquals("application/javascript", noop.mimeType)
        assertTrue(String(noop.data.readBytes()).contains("function"))
        // Not on the lists: through, and not counted.
        assertNull(client.shouldInterceptRequest(wv, request("https://news.test/app.js", mainFrame = false)))
        assertEquals(3, s.blockedCounter.get())
    }

    @Test
    fun pagesTheListsBlockShowTheNotice() {
        val (s, wv) = openPage("https://news.test/")
        engine(s.levelCache, custom = "||scam.test^\$doc")
        app.engine.load(s.tabId, "https://www.scam.test/prize")
        assertEquals(PageError.Blocked("https://www.scam.test/prize"), s.error)
        assertEquals("https://news.test/", shadowOf(wv).lastLoadedUrl)
        // Reached without load() (a redirect, back/forward): the main-frame request gets the notice page.
        s.error = null
        val page = shadowOf(wv).webViewClient.shouldInterceptRequest(wv, request("https://scam.test/next", mainFrame = true))!!
        assertEquals("text/html", page.mimeType)
        ShadowLooper.idleMainLooper()
        assertEquals(PageError.Blocked("https://scam.test/next"), s.error)
    }

    @Test
    fun trackingParametersAreStrippedFromAddresses() {
        val (s, wv) = openPage("https://news.test/")
        engine(s.levelCache, custom = "\$removeparam=utm_source")
        app.engine.load(s.tabId, "https://news.test/story?utm_source=feed&id=7")
        assertEquals("https://news.test/story?id=7", shadowOf(wv).lastLoadedUrl)
    }

    @Test
    fun onlyTrustedListsRunTrustedScriptlets() {
        // ContentBlocker marks uBO's own lists trusted; the engine reads the marker.
        assertTrue(FilterLists.byId("ubo-filters")!!.trusted)
        assertTrue(!FilterLists.byId("easylist")!!.trusted)
        val rule = "##+js(trusted-set-cookie, consent, yes)"
        engine(lists = mapOf("ubo-filters" to "trusted.test$rule", "easylist" to "untrusted.test$rule"), custom = "custom.test$rule")
        assertTrue(app.blocker.scriptlets(BlockingLevel.BALANCED, "https://trusted.test/").contains("consent"))
        assertEquals("", app.blocker.scriptlets(BlockingLevel.BALANCED, "https://untrusted.test/"))
        assertEquals("custom filters are the user's, not uBO's", "", app.blocker.scriptlets(BlockingLevel.BALANCED, "https://custom.test/"))
    }

    @Test
    fun theCachedEngineBlocksAndChangedListsRebuildIt() {
        val list = File(app.blocker.listDir, "easylist.txt")
        engine(lists = mapOf("easylist" to "||one.test^"))
        assertTrue(File(app.filesDir, "adblock/balanced.dat").exists())
        fun blocks(host: String) = app.blocker.match(BlockingLevel.BALANCED, "https://$host/a.js", "https://news.test/", AdblockNative.TYPE_SCRIPT) == "B"

        // Same size and time: the key matches, so the engine comes from the cache (not this text).
        val time = list.lastModified()
        list.writeText("||two.test^")
        list.setLastModified(time)
        val cached = call("loadOrBuild", BlockingLevel.BALANCED) as Long
        call("install", BlockingLevel.BALANCED, cached)
        assertTrue("the deserialized engine blocks", blocks("one.test"))
        assertTrue(!blocks("two.test"))

        // An updated list changes the key: rebuilt from the new text.
        engine(lists = mapOf("easylist" to "||three.test^"))
        assertTrue(blocks("three.test"))
        assertTrue(!blocks("one.test"))
    }

    @Test
    fun anEngineCacheThatCantBeReadIsRebuiltFromTheLists() {
        engine(lists = mapOf("easylist" to "||one.test^"))
        val dat = File(app.filesDir, "adblock/balanced.dat")
        val key = File(app.filesDir, "adblock/balanced.key")
        assertTrue(dat.isFile && key.isFile)
        // A folder where the cache was: reading it fails (as a storage error would), the key still matches.
        dat.delete()
        File(dat, "x").apply { parentFile!!.mkdirs(); writeText("") }
        val handle = call("loadOrBuild", BlockingLevel.BALANCED) as Long
        assertTrue("built from the lists instead", handle != 0L)
        call("install", BlockingLevel.BALANCED, handle)
        assertEquals("B", app.blocker.match(BlockingLevel.BALANCED, "https://one.test/a.js", "https://news.test/", AdblockNative.TYPE_SCRIPT))
        // Storing the new cache failed too: without a key the folder is never read as this engine.
        assertTrue(!key.exists())
        assertTrue(!File(app.filesDir, "adblock/balanced.dat.tmp").exists())
        dat.deleteRecursively()
    }

    @Test
    fun aDownloadedIndexOfUbosListGivesWayToTheCompleteOneInTheApp() {
        // What 0.1.76 and older downloaded for "uBlock filters": a short list that names the others.
        val index = File(app.blocker.listDir, "ubo-filters.txt").apply { writeText("! Title: uBlock filters\n||index-rule.test^\n!#include filters-2024.txt\n") }
        val etag = File(app.blocker.listDir, "ubo-filters.etag").apply { writeText("\"old\"") }
        val other = File(app.blocker.listDir, "easylist.txt").apply { writeText("||downloaded.test^") }
        call("install", BlockingLevel.BALANCED, call("loadOrBuild", BlockingLevel.BALANCED) as Long)
        assertTrue("the index is gone", !index.exists())
        assertTrue("so the next update downloads the list", !etag.exists())
        assertTrue("a complete download stays", other.exists())
        fun script(host: String) = app.blocker.scriptlets(BlockingLevel.BALANCED, "https://$host/home")
        assertEquals("B", app.blocker.match(BlockingLevel.BALANCED, "https://downloaded.test/x.js", "https://news.test/", AdblockNative.TYPE_SCRIPT))
        assertTrue("X's promoted posts are handled again", "promotedMetadata" in script("x.com"))
        // Only once: a list that is updated later is never looked at again.
        index.writeText("!#include filters-2024.txt\n||index-rule.test^")
        call("install", BlockingLevel.BALANCED, call("loadOrBuild", BlockingLevel.BALANCED) as Long)
        assertTrue(index.exists())
    }
}
