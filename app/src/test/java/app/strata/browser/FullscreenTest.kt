package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.PeekState
import app.strata.browser.ui.WindowController
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Fullscreen video covers the window that shows the page, whichever tab that is. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class FullscreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun fullscreenFollowsTheSelectedTab() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val a = app.store.openTab(space.id, "https://a.example.com/", TabKind.TEMP)
        val b = app.store.openTab(space.id, "https://b.example.com/", TabKind.TEMP)
        val c = WindowController(app, "fullscreen-window")
        c.switchSpace(space.id)
        c.select(a.id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        // Another tab of the same Space comes forward, then its video goes fullscreen.
        compose.runOnUiThread { c.select(b.id) }
        compose.waitForIdle()
        val video = android.view.View(app)
        compose.runOnUiThread {
            c.engine.session(b.id).hostWindowId = c.windowId
            c.engine.session(b.id).fullscreenView = video
        }
        compose.waitForIdle()
        assertNotNull("the video is shown", video.parent)
        assertTrue(video.isAttachedToWindow)
        // Back to the first tab: the other tab's video doesn't stay over it, and its page leaves fullscreen.
        var exited = false
        c.engine.session(b.id).fullscreenCallback = android.webkit.WebChromeClient.CustomViewCallback { exited = true }
        compose.runOnUiThread {
            c.select(a.id)
            c.engine.session(b.id).hostWindowId = null // its page slot detaches it
        }
        compose.waitForIdle()
        assertNull(video.parent)
        assertTrue(exited)
        assertNull(c.engine.session(b.id).fullscreenView)
    }

    @Test
    fun aVideoShownInAnotherWindowStaysThere() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://video.example.com/", TabKind.TEMP)
        val c = WindowController(app, "second-window")
        c.switchSpace(space.id)
        c.select(tab.id)
        val other = android.widget.FrameLayout(app)
        val video = android.view.View(app)
        other.addView(video)
        c.engine.session(tab.id).hostWindowId = "first-window"
        c.engine.session(tab.id).fullscreenView = video
        var exited = false
        c.engine.session(tab.id).fullscreenCallback = android.webkit.WebChromeClient.CustomViewCallback { exited = true }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        assertTrue("the window playing the video keeps it", video.parent === other)
        // Switching tabs here doesn't end the fullscreen the other window shows.
        val next = app.store.openTab(space.id, "https://next.example.com/", TabKind.TEMP)
        compose.runOnUiThread { c.select(next.id) }
        compose.waitForIdle()
        assertTrue("the other window's video stays fullscreen", !exited && c.engine.session(tab.id).fullscreenView === video)
    }

    @Test
    fun backLeavesFullscreenFirstAndAPeekCanGoFullscreen() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://video.example.com/", TabKind.TEMP)
        val c = WindowController(app, "back-window")
        c.switchSpace(space.id)
        c.select(tab.id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val video = android.view.View(app)
        compose.runOnUiThread {
            c.findOpen = true // opened before the video went fullscreen, hidden under it
            c.engine.session(tab.id).fullscreenView = video
        }
        compose.waitForIdle()
        compose.runOnUiThread { assertTrue(c.handleBack()) }
        compose.waitForIdle()
        assertNull("the first Back leaves fullscreen", c.engine.session(tab.id).fullscreenView)
        assertTrue("and leaves the find bar alone", c.findOpen)

        val peek = c.engine.session("peek-fullscreen")
        val peekVideo = android.view.View(app)
        compose.runOnUiThread {
            c.peek = PeekState(peek, tab.id, space.id)
            peek.fullscreenView = peekVideo
        }
        compose.waitForIdle()
        assertTrue("a Peek's fullscreen video is shown", peekVideo.isAttachedToWindow)
        compose.runOnUiThread { assertTrue(c.handleBack()) }
        compose.waitForIdle()
        assertNull(peek.fullscreenView)
        assertNotNull("Back left fullscreen, not the Peek", c.peek)
    }
}
