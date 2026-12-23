package app.strata.browser

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.Space
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.PeekState
import app.strata.browser.ui.ReaderContent
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.settings.Page
import app.strata.browser.ui.settings.SettingsRoot
import app.strata.browser.ui.theme.SystemPalette
import app.strata.browser.util.AppIcons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppTask

/** Windows as tasks, Custom Tabs, what an intent from another app opens, and what a lock hides. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class WindowsAndLocksTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    private fun view(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url))

    private fun home(): Space = app.store.current.orderedSpaces().first { !it.isPrivate }

    /** A Space with "Lock" on, locked now. */
    private fun lockedSpace(name: String = "Vault"): Space {
        val space = app.store.createSpace(name, "🔐", app.store.current.spaces.first().theme)
        app.store.updateSpaceSettings(space.id) { it.copy(lockWithBiometrics = true) }
        return app.store.current.space(space.id)!!
    }

    private fun customTab(url: String, build: CustomTabsIntent.Builder.() -> Unit = {}): Intent =
        CustomTabsIntent.Builder().apply(build).build().intent.setData(Uri.parse(url))

    /** Tasks of this app in Recents, by what each was started with. */
    private fun recents(vararg base: Intent): List<ShadowAppTask> {
        val tasks = base.map { intent ->
            ShadowAppTask.newInstance().also { t ->
                Shadow.extract<ShadowAppTask>(t).setTaskInfo(ActivityManager.RecentTaskInfo().apply { baseIntent = intent })
            }
        }
        shadowOf(app.getSystemService(ActivityManager::class.java)).setAppTasks(tasks)
        return tasks.map { Shadow.extract(it) }
    }

    @Test
    fun theLockOfPrivateBrowsingCantBeSwitchedOffWhileItHidesTabs() {
        app.settings.update { it.copy(lockPrivate = true) }
        val private = app.privateSpace()
        app.store.openTab(private.id, "https://private.example/", TabKind.TEMP)
        app.unlockedSpaces.clear()
        compose.setContent { SettingsRoot(app, Page.PRIVACY) {} }
        compose.waitForIdle()
        val toggle = compose.onNode(isToggleable() and hasText("Lock private browsing"))
        toggle.performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue("the private tabs are still locked", app.isLocked(private))
        compose.onNodeWithText("Unlock private browsing in a browser window first", substring = true).assertExists()
        // Unlocked, it can be switched off.
        compose.runOnUiThread { app.unlock(private) }
        compose.waitForIdle()
        toggle.performClick()
        compose.waitForIdle()
        assertFalse(app.settings.current.lockPrivate)
    }

    @Test
    fun allWindowsReopensAClosedMainWindowAsTheMainWindow() {
        val first = Robolectric.buildActivity(BrowserActivity::class.java).create()
        val id = first.get().windowId
        val extra = Robolectric.buildActivity(WindowActivity::class.java, BrowserActivity.windowIntent(app, app, null, windowId = "extra")).create().get()
        first.get().finish()
        first.destroy()
        assertNotNull("listed as closed, not open", app.store.current.window(id)!!.closedAt)
        // Its own activity, not a window slot showing a second copy of it.
        extra.switchToWindow(id)
        val started = shadowOf(extra).nextStartedActivity
        assertEquals(BrowserActivity::class.java.name, started.component?.className)
        assertEquals("in its own task, or the one it has", 0, started.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val again = Robolectric.buildActivity(BrowserActivity::class.java, started).create()
        assertEquals(id, again.get().windowId)
        assertNull(app.store.current.window(id)!!.closedAt)
        again.destroy()
    }

    @Test
    fun allWindowsFindsTheMainWindowsTaskInRecents() {
        val first = Robolectric.buildActivity(BrowserActivity::class.java).create()
        val id = first.get().windowId
        val extra = Robolectric.buildActivity(WindowActivity::class.java, BrowserActivity.windowIntent(app, app, null, windowId = "extra")).create().get()
        // Destroyed in the background: its task, started by the launcher icon, is still in Recents. So is
        // what is left of a Custom Tab link that Strata's activity passed on.
        first.destroy()
        val launcher = Intent(Intent.ACTION_MAIN).setClassName(app, AppIcons.Choice.COLORFUL.alias)
        val (passedOn, main) = recents(customTab("https://ct.test/").setClass(app, BrowserActivity::class.java), launcher)
        extra.switchToWindow(id)
        assertTrue(main.hasMovedToFront())
        assertFalse(passedOn.hasMovedToFront())
        assertNull(shadowOf(extra).nextStartedActivity)
        // Closing it from there takes that task away and lists the window as closed, with its tabs.
        extra.closeWindow(id)
        assertTrue(main.isFinishedAndRemoved)
        assertNotNull(app.store.current.window(id)?.closedAt)
    }

    @Test
    fun noTwoWindowsAreTheMainWindow() {
        // An extra window opened first (the launcher's New Window shortcut): the main window is another one.
        val extra = Robolectric.buildActivity(WindowActivity::class.java, BrowserActivity.windowIntent(app, app, null, windowId = "extra")).create().get()
        val main = Robolectric.buildActivity(BrowserActivity::class.java).create().get()
        assertNotEquals(extra.windowId, main.windowId)
        // A window slot left with the main window's id goes to the main window instead of copying it.
        val copy = Robolectric.buildActivity(WindowActivity2::class.java, Intent(app, WindowActivity2::class.java).putExtra(BrowserActivity.EXTRA_WINDOW, main.windowId)).create().get()
        assertTrue(copy.isFinishing)
        assertEquals(BrowserActivity::class.java.name, shadowOf(copy).nextStartedActivity?.component?.className)
        assertTrue(app.engine.host(main.windowId) === main)
    }

    @Test
    fun windowsKeepTheirTabsWhenOnlyTheSavedTaskIsLeft() {
        // After a restart Android has a task's intent without its extras.
        fun saved(id: String) = BrowserActivity.windowIntent(app, app, null, windowId = id).replaceExtras(null as Bundle?)
        val (_, other) = recents(saved("w1"), saved("w2"))
        val restored = Robolectric.buildActivity(WindowActivity::class.java, saved("w1")).create().get()
        assertEquals("w1", restored.windowId)
        assertNull("still in Recents, so not closed", app.store.current.window("w2")!!.closedAt)
        restored.switchToWindow("w2")
        assertTrue(other.hasMovedToFront())
        assertNull(shadowOf(restored).nextStartedActivity)
        // Another app can start the main window's activity, but not name a window that way.
        val named = Robolectric.buildActivity(BrowserActivity::class.java, Intent().setData(BrowserActivity.windowIntent(app, app, null, windowId = "w2").data)).create().get()
        assertNotEquals("w2", named.windowId)
    }

    @Test
    fun whatAnotherAppOpensIsntHiddenBehindAnOverlay() {
        val main = Robolectric.buildActivity(BrowserActivity::class.java).create()
        val c = main.get().controller
        val shown = app.store.openTab(home().id, "https://playing.test/", TabKind.TEMP)
        fun opens(what: String, intent: Intent, page: String?) {
            c.peek = PeekState(app.engine.session("peek-$what"), null, home().id)
            c.reader = ReaderContent("t", "An article", null, "<p></p>", null)
            c.siteControls = true
            c.studioSpaceId = home().id
            c.windowsDialog = true
            c.palette = PaletteMode.EDIT
            main.newIntent(intent)
            assertNull("$what: Reader", c.reader)
            assertNull("$what: Peek", c.peek)
            assertNull("$what: Space editor", c.studioSpaceId)
            assertFalse("$what: Site Controls", c.siteControls)
            assertFalse("$what: All Windows", c.windowsDialog)
            if (page == null) return assertEquals(PaletteMode.NEW_TAB, c.palette)
            assertNull("$what: palette", c.palette)
            assertTrue(what, app.store.current.tab(c.focusedTabId())!!.url.contains(page))
        }
        opens("link", view("https://link.test/"), "link.test")
        opens("share", Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://share.test/"), "share.test")
        opens("search", Intent(Intent.ACTION_WEB_SEARCH).putExtra("query", "swallows"), "swallows")
        opens("selected text", Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "herons"), "herons")
        opens("media notification", Intent(BrowserActivity.ACTION_SHOW_TAB).putExtra(BrowserActivity.EXTRA_TAB, shown.id), "playing.test")
        opens("New Tab shortcut", Intent(BrowserActivity.ACTION_NEW_TAB), null)
        // A sign-in waiting for a code from a mail stays.
        c.syncDialog = true
        main.newIntent(view("https://mail-link.test/"))
        assertTrue(c.syncDialog)
    }

    @Test
    fun aCustomTabWithNewTaskNeverLandsOnAnOlderOne() {
        val asked = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or Intent.FLAG_ACTIVITY_CLEAR_TOP
        fun ownTask(what: String, started: Intent?) {
            assertEquals(what, CustomTabActivity::class.java.name, started?.component?.className)
            assertEquals("https://ct.test/", started!!.dataString)
            assertEquals(what, Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK, started.flags)
        }
        val link = customTab("https://ct.test/").addFlags(asked)
        val main = Robolectric.buildActivity(BrowserActivity::class.java).create()
        main.newIntent(link)
        ownTask("through the open main window", shadowOf(main.get()).nextStartedActivity)
        ownTask("in a task of its own", shadowOf(Robolectric.buildActivity(BrowserActivity::class.java, link).create().get()).nextStartedActivity)
        // Settings open in the main window's task: Android starts the link on top of it there.
        val onTop = Robolectric.buildActivity(BrowserActivity::class.java, link)
        shadowOf(onTop.get()).setIsTaskRoot(false)
        ownTask("on top of Settings", shadowOf(onTop.create().get()).nextStartedActivity)
        // Without NEW_TASK it opens in the calling app's own task.
        val inApp = Robolectric.buildActivity(BrowserActivity::class.java, customTab("https://ct.test/"))
        shadowOf(inApp.get()).setIsTaskRoot(false)
        assertEquals(0, shadowOf(inApp.create().get()).nextStartedActivity.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun aMainWindowBroughtForwardOnlyToPassOnACustomTabGoesBack() {
        val link = customTab("https://ct.test/").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val main = Robolectric.buildActivity(BrowserActivity::class.java).create().start().resume()
        // In front (split screen, a floating window): it stays where it is.
        main.pause().newIntent(link).resume()
        assertFalse(shadowOf(main.get()).isTaskMovedToBack)
        // In the background: started again only for this link.
        main.pause().stop().restart().start().newIntent(link)
        assertTrue(shadowOf(main.get()).isTaskMovedToBack)
        // Its activity was destroyed meanwhile, and is made again for the link.
        val saved = Bundle().also { main.saveInstanceState(it).destroy() }
        val again = Robolectric.buildActivity(BrowserActivity::class.java).create(saved).start().newIntent(link)
        assertTrue(shadowOf(again.get()).isTaskMovedToBack)
        // An ordinary link shows in it, of course.
        val other = Robolectric.buildActivity(BrowserActivity::class.java).create().start().resume()
        other.pause().stop().restart().start().newIntent(view("https://link.test/"))
        assertFalse(shadowOf(other.get()).isTaskMovedToBack)
    }

    @Test
    fun aNewWallpaperOrLanguageDoesntRebuildTheWindows() {
        val kept = ActivityInfo.CONFIG_ASSETS_PATHS or ActivityInfo.CONFIG_LOCALE or ActivityInfo.CONFIG_FONT_WEIGHT_ADJUSTMENT or
            ActivityInfo.CONFIG_COLOR_MODE or ActivityInfo.CONFIG_GRAMMATICAL_GENDER
        for (cls in BrowserActivity.WINDOW_SLOTS + BrowserActivity::class.java + CustomTabActivity::class.java) {
            val info = app.packageManager.getActivityInfo(ComponentName(app, cls), 0)
            assertEquals(cls.simpleName, kept, info.configChanges and kept)
        }
        // The window takes the new colors itself, without waiting to be opened again.
        val main = Robolectric.buildActivity(BrowserActivity::class.java).create().get()
        SystemPalette.set(SystemPalette.BASELINE, false)
        main.onConfigurationChanged(main.resources.configuration)
        assertTrue(SystemPalette.dynamic)
    }

    @Test
    fun aFullscreenVideoLeavesTheScreenWhenItsSpaceLocks() {
        val space = lockedSpace()
        app.unlock(space)
        val tab = app.store.openTab(space.id, "https://video.test/", TabKind.TEMP)
        val c = WindowController(app, "fullscreen-lock")
        c.switchSpace(space.id)
        c.select(tab.id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val s = c.engine.session(tab.id)
        val video = View(app)
        var exited = false
        compose.runOnUiThread {
            s.fullscreenCallback = android.webkit.WebChromeClient.CustomViewCallback { exited = true }
            s.fullscreenView = video
        }
        compose.waitForIdle()
        assertTrue(video.isAttachedToWindow)
        // Strata went to the background and came back.
        compose.runOnUiThread { app.unlockedSpaces.clear() }
        compose.waitForIdle()
        assertNull("not over the lock screen", video.parent)
        compose.onNodeWithText("Unlock to view your tabs.").assertExists()
        // The page left fullscreen: Back on the lock screen isn't spent on something nobody sees.
        assertTrue(exited)
        assertNull(s.fullscreenView)
    }
}
