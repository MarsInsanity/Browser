package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.MediaService
import app.strata.browser.engine.MediaState
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Background playback: what keeps a page playing while it is hidden, and for how long. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class MediaTest {
    private val app: StrataApp get() = ApplicationProvider.getApplicationContext()

    private fun host(holder: android.view.ViewGroup, id: String = "media-test-window", compact: () -> Boolean = { false }, context: android.content.Context = app) = object : WindowHost {
        override val windowId = id
        override val activityContext: android.content.Context = context
        override val isCompact get() = compact()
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

    /** A loaded tab, shown in [container] of [host]. */
    private fun loadedTab(host: WindowHost, container: android.widget.FrameLayout, url: String = "https://music.example.com/"): TabSession {
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, url, TabKind.TEMP)
        app.engine.attach(tab.id, container, host)
        return app.engine.session(tab.id)
    }

    /** What content.js would send for this tab's page. */
    private fun report(s: TabSession, has: Boolean, playing: Boolean, frame: String = "top", title: String = "") {
        val bridge = s.webView!!.getTag(R.id.strata_bridge) as JsBridge
        bridge.media("""{"has":$has,"playing":$playing,"muted":${!playing},"title":"$title","top":${frame == "top"},"frame":"$frame"}""")
        ShadowLooper.idleMainLooper()
    }

    private fun frameGone(s: TabSession, frame: String) {
        (s.webView!!.getTag(R.id.strata_bridge) as JsBridge).media("""{"frame":"$frame","gone":true}""")
        ShadowLooper.idleMainLooper()
    }

    private fun keepsVisible(s: TabSession) = s.webView!!.input!!.keepVisibleForMedia()

    @Test
    fun theGracePeriodCountsFromWhenPlaybackStops() {
        val container = android.widget.FrameLayout(app)
        val host = host(android.widget.FrameLayout(app))
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        report(s, has = true, playing = true)
        assertTrue(keepsVisible(s))
        // A four-minute track ends; the next one starts a moment later.
        ShadowLooper.idleMainLooper(4, TimeUnit.MINUTES)
        report(s, has = true, playing = false)
        assertTrue("the page stays visible for the next track", keepsVisible(s))
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        assertFalse("and is let go once the grace period has passed", keepsVisible(s))
        app.engine.unregisterHost(host)
    }

    @Test
    fun playFromTheNotificationThatNeverStartsLetsThePageGoAgain() {
        val container = android.widget.FrameLayout(app)
        val holder = android.widget.FrameLayout(app)
        val host = host(holder)
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        report(s, has = true, playing = true)
        report(s, has = true, playing = false)
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        app.engine.detach(s.tabId, container)
        assertNull("paused a while ago: the tab leaves the window", s.webView!!.parent)
        app.engine.mediaCommand(s.tabId, "toggle")
        assertTrue("Play parks the page so it can play hidden", s.webView!!.parent === holder)
        assertTrue(keepsVisible(s))
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        assertNull("nothing started: hidden and paused again", s.webView!!.parent)
        assertFalse(keepsVisible(s))
        app.engine.unregisterHost(host)
    }

    @Test
    fun mutingAParkedPlayingTabLetsItGo() {
        val container = android.widget.FrameLayout(app)
        val holder = android.widget.FrameLayout(app)
        val host = host(holder)
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        report(s, has = true, playing = true)
        app.engine.detach(s.tabId, container)
        val wv = s.webView!!
        assertTrue(wv.parent === holder)
        app.engine.setMuted(s.tabId, true)
        assertFalse(keepsVisible(s))
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        assertNull("nothing to hear: the page leaves the holder", wv.parent)
        app.engine.unregisterHost(host)
    }

    @Test
    fun navigatingAParkedPlayingPageReleasesIt() {
        val container = android.widget.FrameLayout(app)
        val holder = android.widget.FrameLayout(app)
        val host = host(holder)
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        report(s, has = true, playing = true)
        app.engine.detach(s.tabId, container)
        val wv = s.webView!!
        assertTrue(wv.parent === holder)
        // The radio page moves on to another document; the new one has no media and never reports.
        wv.webViewClient.onPageStarted(wv, "https://music.example.com/next", null)
        assertFalse(s.media.has)
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        assertNull("the page leaves the media holder", wv.parent)
        assertFalse(keepsVisible(s))
        app.engine.unregisterHost(host)
    }

    @Test
    fun framesReportTheirMediaIndependently() {
        val container = android.widget.FrameLayout(app)
        val host = host(android.widget.FrameLayout(app))
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        report(s, has = true, playing = true, frame = "youtube", title = "Song")
        // An ad iframe's muted clip pauses as it scrolls away: the embed still plays.
        report(s, has = true, playing = false, frame = "ad")
        assertTrue(s.media.playing)
        assertEquals("Song", s.media.title)
        // The top document empties a source-less element.
        report(s, has = false, playing = false)
        assertTrue(s.media.playing)
        // The embed's lightbox closes: its frame goes away without a pause.
        frameGone(s, "youtube")
        assertFalse(s.media.playing)
        assertTrue("the ad frame still has media", s.media.has)
        frameGone(s, "ad")
        assertFalse(s.media.has)
        // Page-supplied frame ids that aren't plain tokens are ignored.
        (s.webView!!.getTag(R.id.strata_bridge) as JsBridge).media("""{"has":true,"playing":true,"frame":"x');alert(1)//"}""")
        ShadowLooper.idleMainLooper()
        assertFalse(s.media.has)
        app.engine.unregisterHost(host)
    }

    @Test
    fun commandsAreExplicitAndPlayGoesToTheFrameThatPlayed() {
        val container = android.widget.FrameLayout(app)
        val host = host(android.widget.FrameLayout(app))
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        val wv = s.webView!!
        fun lastScript() = org.robolectric.Shadows.shadowOf(wv).lastEvaluatedJavascript
        report(s, has = true, playing = true, frame = "embed")
        report(s, has = true, playing = false, frame = "top")
        app.engine.mediaCommand(s.tabId, "toggle")
        assertTrue(lastScript(), lastScript().endsWith("('pause', '')"))
        report(s, has = true, playing = false, frame = "embed")
        app.engine.mediaCommand(s.tabId, "toggle")
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertTrue(lastScript(), lastScript().endsWith("('play', 'embed')"))
        app.engine.unregisterHost(host)
    }

    @Test
    fun theNotificationFollowsTheNewestTabThatCanBeHeard() {
        val container = android.widget.FrameLayout(app)
        val host = host(android.widget.FrameLayout(app))
        app.engine.registerHost(host)
        val music = loadedTab(host, container)
        val feed = loadedTab(host, container, "https://news.example.com/")
        fun owner(current: TabSession?) = app.engine.mediaOwner(current?.tabId)?.tabId
        report(music, has = true, playing = true)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals(music.tabId, owner(null))
        report(feed, has = true, playing = true)
        assertEquals(feed.tabId, owner(music))
        report(feed, has = true, playing = false)
        assertEquals("pausing the newer tab hands the notification back to the music", music.tabId, owner(feed))
        feed.audioMuted = true
        report(feed, has = true, playing = true)
        assertEquals("a tab the user muted never takes it", music.tabId, owner(music))
        report(music, has = true, playing = false)
        assertEquals("a paused tab keeps it while it has media", music.tabId, owner(music))
        app.engine.close(music.tabId)
        assertEquals(null, owner(music))
        app.engine.unregisterHost(host)
    }

    @Test
    fun theServiceStaysInTheForegroundBetweenTracks() {
        val container = android.widget.FrameLayout(app)
        val host = host(android.widget.FrameLayout(app))
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        report(s, has = true, playing = true)
        val controller = org.robolectric.Robolectric.buildService(MediaService::class.java).create().startCommand(0, 1)
        val shadow = org.robolectric.Shadows.shadowOf(controller.get())
        assertNotNull(shadow.lastForegroundNotification)
        assertFalse(shadow.isForegroundStopped)
        report(s, has = true, playing = false)
        assertFalse("a track ended: still in the foreground for the next one", shadow.isForegroundStopped)
        val shows = org.robolectric.Shadows.shadowOf(shadow.lastForegroundNotification.contentIntent).savedIntent
        assertEquals("tapping the notification shows the tab", BrowserActivity.ACTION_SHOW_TAB, shows.action)
        assertEquals(s.tabId, shows.getStringExtra(BrowserActivity.EXTRA_TAB))
        val play = shadow.lastForegroundNotification.actions[0]
        assertEquals("Play", play.title)
        assertEquals("the button names the tab", s.tabId, org.robolectric.Shadows.shadowOf(play.actionIntent).savedIntent.getStringExtra("tab"))
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)
        report(s, has = true, playing = true)
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        assertFalse(shadow.isForegroundStopped)
        assertEquals("Pause", shadow.lastForegroundNotification.actions[0].title)
        report(s, has = true, playing = false)
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        assertTrue("a long pause leaves the foreground", shadow.isForegroundStopped)
        assertFalse("but keeps the notification", shadow.notificationShouldRemoved)
        // Playback resumes on its own while the app is in the background: no way back into the
        // foreground, but the service keeps the controls up to date instead of stopping.
        shadow.setThrowInStartForeground(IllegalStateException("not allowed from the background"))
        report(s, has = true, playing = true)
        assertFalse(shadow.isStoppedBySelf)
        val nm = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        assertEquals("Pause", nm.allNotifications.last().actions[0].title)
        app.engine.close(s.tabId)
        assertTrue("nothing left to play: the service stops", shadow.isStoppedBySelf)
        controller.destroy()
        app.engine.unregisterHost(host)
    }

    @Test
    fun aPlayingPageIsNotReloadedWhenTheWindowChangesSize() {
        var compact = false
        val container = android.widget.FrameLayout(app)
        val host = host(android.widget.FrameLayout(app), compact = { compact })
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        assertTrue(s.desktop)
        report(s, has = true, playing = true)
        // Picture-in-picture, or a split window dragged below 600dp.
        compact = true
        app.engine.refreshDesktopModes(host)
        assertTrue("the playing page keeps its desktop site", s.desktop)
        report(s, has = true, playing = false)
        app.engine.refreshDesktopModes(host)
        assertFalse("the mobile site once it has stopped", s.desktop)
        app.engine.unregisterHost(host)
    }

    @Test
    fun idleTabCleanupLeavesATabThatPlaysInTheBackground() {
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val radio = app.store.openTab(space.id, "https://radio.example.com/", TabKind.TEMP)
        val idle = app.store.openTab(space.id, "https://idle.example.com/", TabKind.TEMP)
        for (t in listOf(radio, idle)) app.store.updateTab(t.id) { it.copy(lastActiveAt = 0) }
        app.engine.session(radio.id).media = MediaState(has = true, playing = true, muted = false)
        app.runMaintenance()
        assertNotNull("still playing: not archived", app.store.current.tab(radio.id))
        assertNull(app.store.current.tab(idle.id))
    }

    @Test
    fun aPrivateTabsNotificationShowsNothingOfThePage() {
        val container = android.widget.FrameLayout(app)
        val host = host(android.widget.FrameLayout(app))
        app.engine.registerHost(host)
        ShadowLooper.idleMainLooper() // the start-up clean-up of private tabs runs first
        val tab = app.store.openTab(app.privateSpace().id, "https://secret.example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, container, host)
        val s = app.engine.session(tab.id)
        s.title = "Something private"
        report(s, has = true, playing = true, title = "Private song")
        val controller = org.robolectric.Robolectric.buildService(MediaService::class.java).create().startCommand(0, 1)
        val n = org.robolectric.Shadows.shadowOf(controller.get()).lastForegroundNotification
        assertEquals("Private tab", n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertTrue(n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).isNullOrEmpty())
        assertNull(n.getLargeIcon())
        controller.destroy()
        app.engine.unregisterHost(host)
    }

    @Test
    fun unpluggingHeadphonesPausesPlayback() {
        val container = android.widget.FrameLayout(app)
        val host = host(android.widget.FrameLayout(app))
        app.engine.registerHost(host)
        val s = loadedTab(host, container)
        report(s, has = true, playing = true)
        val controller = org.robolectric.Robolectric.buildService(MediaService::class.java).create().startCommand(0, 1)
        app.sendBroadcast(android.content.Intent(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        ShadowLooper.idleMainLooper()
        val script = org.robolectric.Shadows.shadowOf(s.webView!!).lastEvaluatedJavascript
        assertTrue(script, script.endsWith("('pause', '')"))
        controller.destroy()
        app.engine.unregisterHost(host)
    }

    @Test
    fun closingTheWindowAPageIsParkedInMovesItToAnotherWindow() {
        val main = android.content.ContextWrapper(app)
        val floating = android.content.ContextWrapper(app)
        val mainHolder = android.widget.FrameLayout(app)
        val floatingHolder = android.widget.FrameLayout(app)
        val mainHost = host(mainHolder, "main-window", context = main)
        val floatingHost = host(floatingHolder, "floating-window", context = floating)
        app.engine.registerHost(mainHost)
        app.engine.registerHost(floatingHost)
        val container = android.widget.FrameLayout(app)
        val s = loadedTab(mainHost, container)
        report(s, has = true, playing = true)
        report(s, has = true, playing = false)
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        app.engine.detach(s.tabId, container)
        val wv = s.webView!!
        // Play from the notification parks the page in a window's holder.
        app.engine.mediaCommand(s.tabId, "play")
        assertTrue(wv.parent === floatingHolder)
        assertTrue("its context is that window's", (wv.context as android.content.MutableContextWrapper).baseContext === floating)
        report(s, has = true, playing = true)
        app.engine.unregisterHost(floatingHost)
        assertTrue("playback goes on in the window still open", wv.parent === mainHolder)
        assertTrue((wv.context as android.content.MutableContextWrapper).baseContext === main)
        app.engine.unregisterHost(mainHost)
        assertNull("no window left: nothing keeps the closed window's views", wv.parent)
        assertTrue((wv.context as android.content.MutableContextWrapper).baseContext === app)
    }
}
