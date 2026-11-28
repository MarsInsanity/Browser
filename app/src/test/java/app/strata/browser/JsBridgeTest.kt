package app.strata.browser

import android.content.MutableContextWrapper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.BrowserWebView
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.TabSession
import app.strata.browser.model.BlockingLevel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Everything on the bridge is callable by any page: side effects need a nonce or real user input. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class JsBridgeTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()
    private val calls = mutableListOf<String>()
    private val events = object : JsBridge.Events {
        override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
        override fun onElementPicked(session: TabSession, selector: String, host: String) { calls += "picked $selector" }
        override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) { calls += "blob $base64 $fileName" }
        override fun onContextMenuRequest(session: TabSession, link: String?, linkText: String?, image: String?, selection: String?, editable: Boolean) { calls += "menu $link" }
        override fun onLinkAction(session: TabSession, action: String, url: String) { calls += "$action $url" }
    }
    private val session = TabSession("bridge-tab")
    private val bridge = JsBridge(session, app.blocker, { BlockingLevel.BALANCED }, { 100 }, events)

    private fun drain(): List<String> {
        ShadowLooper.idleMainLooper()
        return calls.toList().also { calls.clear() }
    }

    @Test
    fun theElementPickerNonceWorksOnce() {
        session.url = "https://example.com/" // the page Block Element runs on
        bridge.picked(null, ".ad", "example.com")
        bridge.picked("p1", ".ad", "example.com")
        assertEquals(emptyList<String>(), drain())
        bridge.pickerNonce = "p1"
        bridge.picked("p1", "", "example.com")
        assertEquals(emptyList<String>(), drain())
        bridge.picked("p1", ".ad", "example.com")
        bridge.picked("p1", ".other", "example.com")
        assertEquals(listOf("picked .ad"), drain())
    }

    private fun press(wv: BrowserWebView, buttons: Int = 0) {
        val mouse = buttons != 0
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = if (mouse) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = 10f; y = 10f })
        val now = SystemClock.uptimeMillis()
        val source = if (mouse) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN
        wv.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1, props, coords, 0, buttons, 1f, 1f, 0, 0, source, 0))
    }

    @Test
    fun linkAndMenuActionsNeedRecentRealInput() {
        val wv = BrowserWebView(MutableContextWrapper(app), session.tabId)
        session.webView = wv
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        // No input for a while: a page script can't open tabs or menus by itself.
        bridge.link("background", "https://ads.test/")
        bridge.menu("""{"link":"https://ads.test/"}""")
        assertEquals(emptyList<String>(), drain())

        press(wv)
        assertEquals(SystemClock.uptimeMillis(), wv.lastInputAt)
        bridge.link("background", "javascript:alert(1)")
        bridge.link("download", "https://example.com/")
        bridge.link("peek", "https://example.com/a")
        assertEquals(listOf("peek https://example.com/a"), drain())
        // A left click is not a right click.
        bridge.menu("""{"link":"https://example.com/b"}""")
        assertEquals(emptyList<String>(), drain())
        press(wv, MotionEvent.BUTTON_SECONDARY)
        assertEquals(SystemClock.uptimeMillis(), wv.lastSecondaryAt)
        bridge.menu("""{"link":"javascript:alert(1)"}""")
        assertEquals("a non-web link is dropped, the menu still opens", listOf("menu null"), drain())
        // Each right click is its own: one menu per click is all a page should count on.
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        press(wv, MotionEvent.BUTTON_SECONDARY)
        bridge.menu("""{"link":"https://example.com/b"}""")
        assertEquals(listOf("menu https://example.com/b"), drain())

        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        bridge.link("peek", "https://example.com/late")
        bridge.menu("""{"link":"https://example.com/late"}""")
        assertEquals(emptyList<String>(), drain())
        wv.destroy()
    }
}
