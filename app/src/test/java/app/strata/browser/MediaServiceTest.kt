package app.strata.browser

import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.MediaService
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** The media service's start/stop rules: breaking them throws ForegroundServiceDidNotStartInTimeException, which kills the browser. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class MediaServiceTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()

    private val host = object : WindowHost {
        override val windowId = "media-service-window"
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

    @Test
    fun aServiceWhoseTabStoppedBeforeItStartedStillEntersTheForegroundBeforeStopping() {
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://radio.example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        (s.webView!!.getTag(R.id.strata_bridge) as JsBridge).media("""{"has":true,"playing":true,"muted":false,"top":true,"frame":"top"}""")
        ShadowLooper.idleMainLooper()

        // The app is in front and the tab can be heard: the service is started as a foreground service.
        MediaService.sync(app, app.engine, appInForeground = true)
        assertEquals(MediaService::class.java.name, shadowOf(app).nextStartedService.component!!.className)
        // The tab closes before the system gets to create the service: nothing is left to show.
        app.engine.close(tab.id)

        val controller = Robolectric.buildService(MediaService::class.java).create().startCommand(0, 1)
        val shadow = shadowOf(controller.get())
        assertNotEquals("startForegroundService() must be followed by startForeground(), even to stop", 0, shadow.lastForegroundNotificationId)
        assertTrue(shadow.isStoppedBySelf)
        assertTrue("and the notification goes", shadow.notificationShouldRemoved)
        controller.destroy()
        app.engine.unregisterHost(host)
    }
}
