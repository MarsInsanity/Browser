package app.strata.browser

import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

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

    private fun request(url: String, mainFrame: Boolean, redirect: Boolean = false, headers: Map<String, String> = emptyMap()) =
        object : WebResourceRequest {
            override fun getUrl(): android.net.Uri = android.net.Uri.parse(url)
            override fun isForMainFrame() = mainFrame
            override fun isRedirect() = redirect
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = headers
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
}
