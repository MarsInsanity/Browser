package app.strata.browser

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.ThemeMode
import app.strata.browser.engine.MediaService
import app.strata.browser.engine.MediaState
import app.strata.browser.model.Space
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.PeekState
import app.strata.browser.ui.ReaderContent
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.customtab.SheetMode
import app.strata.browser.ui.settings.Page
import app.strata.browser.ui.settings.SettingsRoot
import app.strata.browser.ui.theme.SystemPalette
import app.strata.browser.util.AppIcons
import app.strata.browser.util.Urls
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
import org.robolectric.RuntimeEnvironment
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
    fun aPeekDoesNotCrossLockOrPrivateBoundaries() {
        val main = Robolectric.buildActivity(BrowserActivity::class.java).create()
        val c = main.get().controller
        val source = app.store.openTab(home().id, "https://home.example/", TabKind.TEMP)
        fun openPeek(url: String): String {
            c.peekUrl(url, app.engine.session(source.id))
            return c.peek!!.session.tabId
        }

        val lockedPeek = openPeek("https://home.example/locked")
        c.switchSpace(lockedSpace().id)
        assertNull(c.peek)
        assertNull(app.engine.peekSession(lockedPeek))

        c.switchSpace(home().id)
        val privateEntryPeek = openPeek("https://home.example/private-entry")
        c.togglePrivate(openStartPage = false)
        assertNull(c.peek)
        assertNull(app.engine.peekSession(privateEntryPeek))

        val privateSource = app.store.openTab(app.privateSpace().id, "https://private.example/", TabKind.TEMP)
        c.peekUrl("https://private.example/secret", app.engine.session(privateSource.id))
        val privatePeek = c.peek!!.session.tabId
        c.togglePrivate(openStartPage = false)
        assertNull(c.peek)
        assertNull(app.engine.peekSession(privatePeek))
        main.pause().stop().destroy()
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

    @Test
    fun mediaBarsDontNamePrivateOrLockedTabs() {
        app.settings.update { it.copy(lockPrivate = true) }
        val private = app.privateSpace()
        app.unlock(private)
        val film = app.store.openTab(private.id, "https://films.test/1", TabKind.TEMP, title = "Secret film")
        app.engine.session(film.id).media = MediaState(has = true, playing = true, muted = false, title = "Secret film, part 1")
        app.engine.nowPlaying = listOf(film.id)
        val c = WindowController(app, "media-lock")
        c.switchSpace(home().id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        // From another Space: that something plays, and its controls, but not what.
        compose.onNodeWithText("Private tab").assertExists()
        compose.onAllNodesWithText("Secret film", substring = true).assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Secret film", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("films.test", substring = true).assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Pause").assertCountEquals(1)
        // In private browsing, unlocked, it is all there.
        compose.runOnUiThread { c.switchSpace(private.id) }
        compose.waitForIdle()
        compose.onNodeWithText("Secret film, part 1").assertExists()
        // The same for a locked Space's tab.
        val vault = lockedSpace()
        val talk = app.store.openTab(vault.id, "https://talks.test/1", TabKind.TEMP, title = "Secret talk")
        compose.runOnUiThread {
            app.engine.nowPlaying = listOf(talk.id)
            c.switchSpace(home().id)
        }
        compose.waitForIdle()
        compose.onNodeWithText("Locked tab").assertExists()
        compose.onAllNodesWithText("Secret talk", substring = true).assertCountEquals(0)
    }

    @Test
    fun theMediaNotificationDoesntNameALockedSpacesTab() {
        val space = lockedSpace()
        app.unlock(space)
        val tab = app.store.openTab(space.id, "https://talks.test/1", TabKind.TEMP, title = "Secret talk")
        val main = Robolectric.buildActivity(BrowserActivity::class.java).create().get()
        app.engine.attach(tab.id, android.widget.FrameLayout(app), main)
        app.engine.session(tab.id).media = MediaState(has = true, playing = true, muted = false, title = "Secret talk")
        val service = Robolectric.buildService(MediaService::class.java).create().startCommand(0, 1)
        val extras = shadowOf(service.get()).lastForegroundNotification.extras
        assertEquals("Locked tab", extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertEquals("", extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty())
        service.destroy()
    }

    @Test
    fun allWindowsDoesntNameThePagesOfLockedAndPrivateWindows() {
        val vault = lockedSpace()
        val private = app.privateSpace()
        fun window(id: String, space: Space, title: String) {
            val tab = app.store.openTab(space.id, "https://$id.test/", TabKind.TEMP, title = title)
            app.store.ensureWindow(id, space.id)
            app.store.updateWindow(id) { it.copy(selectedTabs = mapOf(space.id to tab.id)) }
        }
        window("w-vault", vault, "Secret page")
        window("w-private", private, "Private page")
        val c = WindowController(app, "windows-list")
        c.switchSpace(home().id)
        c.windowsDialog = true
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Secret page").assertCountEquals(0)
        compose.onAllNodesWithText("Private page").assertCountEquals(0)
        compose.onNodeWithText("Locked window").assertExists()
        compose.onNodeWithText("Private window").assertExists()
        // Unlocked, the Space's window says what it shows; private windows only from private browsing.
        compose.runOnUiThread { app.unlock(vault) }
        compose.waitForIdle()
        compose.onNodeWithText("Secret page").assertExists()
        compose.onAllNodesWithText("Private page").assertCountEquals(0)
        compose.runOnUiThread { c.switchSpace(private.id) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Private page").assertCountEquals(2) // in the sidebar and in the list
    }

    @Test
    fun pagesFollowTheAppearanceChosenInSettings() {
        // What a page is told (prefers-color-scheme, Dark pages) comes from the app's night mode.
        val night = shadowOf(app.getSystemService(UiModeManager::class.java))
        compose.setContent { SettingsRoot(app, Page.GENERAL) {} }
        compose.waitForIdle()
        fun choose(label: String) {
            compose.onNodeWithText(label).performScrollTo().performClick()
            compose.waitForIdle()
        }
        choose("Dark")
        assertEquals(ThemeMode.DARK, app.settings.current.themeMode)
        assertEquals(UiModeManager.MODE_NIGHT_YES, night.applicationNightMode)
        choose("Light")
        assertEquals(UiModeManager.MODE_NIGHT_NO, night.applicationNightMode)
        // The system remembers it: going back to System has to say so.
        choose("System")
        assertEquals(UiModeManager.MODE_NIGHT_AUTO, night.applicationNightMode)
    }

    @Test
    fun aCustomTabComesBackOnThePageItWasOn() {
        val link = customTab("https://ct.test/start")
        val before = Robolectric.buildActivity(CustomTabActivity::class.java, link).create()
        val c = before.get().controller
        app.engine.session(c.customTabStack.single()).url = "https://ct.test/enter-code"
        c.openNew("https://help.test/")
        val state = Bundle()
        before.saveInstanceState(state)
        // The process was killed: StrataApp drops Custom Tab pages and windows when it starts again.
        app.store.removeTabs(app.store.current.tabs.filter { it.hidden }.map { it.id }.toSet())
        app.store.removeWindow(before.get().windowId)
        val again = Robolectric.buildActivity(CustomTabActivity::class.java, link).create(state).get()
        assertEquals(listOf("https://ct.test/enter-code", "https://help.test/"), again.controller.customTabStack.map { app.store.current.tab(it)!!.url })
        assertEquals(again.controller.customTabStack.last(), again.controller.selectedTabId())
        assertTrue(again.controller.customTabStack.all { app.store.current.tab(it)!!.hidden })
    }

    @Test
    fun sharedLinksAndTextOpenWhereLinksFromOtherAppsDo() {
        val main = Robolectric.buildActivity(BrowserActivity::class.java).create()
        val c = main.get().controller
        val work = app.store.createSpace("Work", "💼", app.store.current.spaces.first().theme)
        app.store.updateSpaceSettings(work.id) { it.copy(routedHosts = listOf("x.test")) }
        fun share(text: CharSequence): Tab {
            c.switchSpace(home().id)
            main.newIntent(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, text))
            return app.store.current.tab(c.focusedTabId())!!
        }
        // Styled text, a routed site, and the sentence's punctuation around the address.
        val page = share(android.text.SpannableString("See this (https://x.test/page)."))
        assertEquals("https://x.test/page", page.url)
        assertEquals(work.id, page.spaceId)
        assertEquals("https://en.wikipedia.org/wiki/Heron_(bird)", share("Herons: https://en.wikipedia.org/wiki/Heron_(bird)!").url)
        assertEquals("https://x.test/a?b=[1]", share("\"https://x.test/a?b=[1]\"").url)
        // Selected text that is an address is a link too.
        c.switchSpace(home().id)
        main.newIntent(Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "x.test/selected"))
        assertEquals(work.id, app.store.current.tab(c.focusedTabId())!!.spaceId)
        // Words with a dot are searched, as in the address field.
        for (words in listOf("node.js", "3.14", "package.json")) for ((action, extra) in listOf(
            Intent.ACTION_PROCESS_TEXT to Intent.EXTRA_PROCESS_TEXT, Intent.ACTION_SEND to Intent.EXTRA_TEXT, Intent.ACTION_WEB_SEARCH to "query",
        )) {
            main.newIntent(Intent(action).putExtra(extra, words))
            assertEquals("$action $words", Urls.searchUrl(words, c.searchTemplate(c.currentSpace())), app.store.current.tab(c.focusedTabId())!!.url)
        }
        // Never into the private or locked Space the window was left in.
        for (hidden in listOf(app.privateSpace(), lockedSpace())) for (intent in listOf(
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://other.test/"),
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "just words"),
            Intent(Intent.ACTION_WEB_SEARCH).putExtra("query", "herons"),
            Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "herons"),
        )) {
            c.switchSpace(hidden.id)
            main.newIntent(intent)
            assertNotEquals("${hidden.name}: ${intent.action}", hidden.id, c.currentSpace().id)
            assertTrue(app.store.current.tabsIn(hidden.id).isEmpty())
        }
    }

    @Test
    fun aCustomTabSheetFollowsTheWindowsSize() {
        val link = customTab("https://ct.test/") { setInitialActivityWidthPx(500); setInitialActivityHeightPx(300) }
        val ct = Robolectric.buildActivity(CustomTabActivity::class.java, link).create().start().resume()
        val activity = ct.get()
        assertEquals(SheetMode.SIDE, activity.controller.customTab!!.mode)
        assertEquals(500, activity.window.attributes.width)
        // Turned upright: too narrow for a side sheet, so a bottom sheet of at least half this height.
        RuntimeEnvironment.setQualifiers("w800dp-h1280dp-port-mdpi")
        ct.configurationChange()
        assertTrue("handled, not recreated", ct.get() === activity)
        assertEquals(SheetMode.BOTTOM, activity.controller.customTab!!.mode)
        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, activity.window.attributes.width)
        assertEquals(640, activity.window.attributes.height)
        // And back.
        RuntimeEnvironment.setQualifiers("w1280dp-h800dp-land-mdpi")
        ct.configurationChange()
        assertEquals(SheetMode.SIDE, activity.controller.customTab!!.mode)
        assertEquals(500, activity.window.attributes.width)
        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, activity.window.attributes.height)
    }

    @Test
    fun aNarrowSideSheetGetsMobileSites() {
        val link = customTab("https://ct.test/") { setInitialActivityWidthPx(430) }
        val ct = Robolectric.buildActivity(CustomTabActivity::class.java, link).create().start().resume().get()
        assertEquals(SheetMode.SIDE, ct.controller.customTab!!.mode)
        // Before the first composition, so the first page already loads as the mobile site.
        assertTrue(ct.isPhoneSized)
        val page = ct.controller.customTabStack.single()
        app.engine.attach(page, android.widget.FrameLayout(app), ct)
        assertFalse(app.engine.session(page).desktop)
    }

    @Test
    fun changingTheAppIconSaysTheWindowCloses() {
        compose.setContent { SettingsRoot(app, Page.GENERAL) {} }
        compose.waitForIdle()
        compose.onNodeWithText("Material You").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("main window closes", substring = true).assertExists()
    }

    @Test
    fun settingsHidesALockedSpacesPrivacyDataAndActions() {
        val vault = lockedSpace()
        app.history.setSiteSetting(vault.storageId, "secret.test", "camera", "allow")
        app.history.awaitWrites()
        compose.setContent { SettingsRoot(app, Page.PRIVACY) {} }
        compose.onNodeWithText("Vault").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Unlock Vault in a browser window", substring = true).assertExists()
        compose.onNodeWithText("secret.test").assertDoesNotExist()
        compose.onNodeWithText("KEEP").assertDoesNotExist()
        compose.onNodeWithText("SITE PERMISSIONS").assertDoesNotExist()
        compose.onNodeWithText("Clear History…").assertDoesNotExist()
        compose.onNodeWithText("Clear Cookies and Site Data…").assertDoesNotExist()
        compose.onNodeWithText("Clear Cached Images and Files").assertDoesNotExist()
        compose.runOnUiThread { app.unlock(vault) }
        compose.waitForIdle()
        compose.onNodeWithText("secret.test").performScrollTo().assertExists()
        compose.onNodeWithText("Clear History…").performScrollTo().assertExists()
    }

    @Test
    fun relockingDismissesAnOpenClearConfirmation() {
        val vault = lockedSpace()
        compose.runOnUiThread { app.unlock(vault) }
        compose.setContent { SettingsRoot(app, Page.PRIVACY) {} }
        compose.onNodeWithText("Vault").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Clear History…").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Clear history in Vault?").assertExists()
        compose.runOnUiThread { app.unlockedSpaces.clear() }
        compose.waitForIdle()
        compose.onNodeWithText("Clear history in Vault?").assertDoesNotExist()
        compose.runOnUiThread { app.unlock(vault) }
        compose.waitForIdle()
        compose.onNodeWithText("Clear history in Vault?").assertDoesNotExist()
    }

    @Test
    fun relockingBeforeConfirmationDoesntClearSpaceHistory() {
        val vault = lockedSpace()
        compose.runOnUiThread { app.unlock(vault) }
        app.history.recordVisit(vault.storageId, "https://secret.test/", "Secret")
        app.history.awaitWrites()
        compose.setContent { SettingsRoot(app, Page.PRIVACY) {} }
        compose.onNodeWithText("Vault").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Clear History…").performScrollTo().performClick()
        compose.waitForIdle()
        val confirmClick = compose.onNodeWithText("Clear").fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action
        assertNotNull("the Clear button's click action", confirmClick)
        compose.runOnUiThread {
            app.unlockedSpaces.clear()
            confirmClick?.invoke()
        }
        compose.waitForIdle()
        app.history.awaitWrites()
        assertEquals(listOf("https://secret.test/"), app.history.recent(vault.storageId).map { it.url })
        compose.onNodeWithText("Clear history in Vault?").assertDoesNotExist()
    }

    @Test
    fun settingsDoesntExportOrListALockedSpace() {
        val vault = lockedSpace()
        app.store.openTab(vault.id, "https://secret.test/", TabKind.TEMP)
        app.history.setSiteSetting(vault.storageId, "secret.test", "blocking", "off")
        app.history.setSiteSetting(home().storageId, "news.test", "blocking", "off")
        var page by mutableStateOf(Page.BLOCKING)
        compose.setContent { key(page) { SettingsRoot(app, page) {} } }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("news.test").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("secret.test").assertCountEquals(0)
        compose.runOnUiThread { app.unlock(vault) }
        compose.waitForIdle()
        compose.onNodeWithText("secret.test").assertExists()
        // Export would write the Space's tabs to a file: not while it is locked.
        compose.runOnUiThread { app.unlockedSpaces.clear(); page = Page.ADVANCED }
        compose.waitForIdle()
        val pickers = { shadowOf(compose.activity).nextStartedActivityForResult }
        compose.onNodeWithText("Export Spaces and Tabs…").performScrollTo().performClick()
        compose.waitForIdle()
        assertNull(pickers())
        compose.onNodeWithText("Unlock your locked Spaces first", substring = true).assertExists()
        compose.runOnUiThread { app.unlock(vault) }
        compose.waitForIdle()
        compose.onNodeWithText("Export Spaces and Tabs…").performClick()
        compose.waitForIdle()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, pickers()?.intent?.action)
    }
}
