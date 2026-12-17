package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.swipe
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMultiModalInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.ThemeMode
import app.strata.browser.model.TabKind
import app.strata.browser.ui.theme.Palettes
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.components.dismissBackdrop
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.Utility
import app.strata.browser.ui.panels.TimeSections
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Renders the real browser chrome on the JVM so layout changes can be reviewed as images. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class ScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val zone = java.util.TimeZone.getDefault()

    /** The start page greets by the hour: always morning, so the images don't change with the time of day. */
    @Before
    fun morning() {
        val offset = ((9 - java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).hour) % 24 + 24) % 24
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(java.time.ZoneOffset.ofHours(if (offset > 14) offset - 24 else offset)))
    }

    @After
    fun restoreZone() = java.util.TimeZone.setDefault(zone)

    private fun seeded(): WindowController {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val store = app.store
        val space = store.current.orderedSpaces().first()
        if (store.current.tabsIn(space.id).isEmpty()) {
            listOf("https://mail.google.com" to "Gmail", "https://calendar.google.com" to "Calendar", "https://github.com" to "GitHub",
                "https://news.ycombinator.com" to "Hacker News", "https://www.figma.com" to "Figma")
                .forEach { (u, t) -> store.openTab(space.id, u, TabKind.PIN, title = t) }
            store.openTab(space.id, "https://en.wikipedia.org/wiki/Android", TabKind.SAVED, title = "Android — Wikipedia")
            val folder = store.createFolder(space.id, "Weekend trip")
            store.openTab(space.id, "https://www.alltrails.com/trail/us/california", TabKind.SAVED, title = "Best trails in California", folderId = folder.id)
            store.openTab(space.id, "https://www.booking.com", TabKind.SAVED, title = "Cabin booking", folderId = folder.id)
            val a = store.openTab(space.id, "https://developer.android.com/develop/ui/compose", title = "Jetpack Compose | Android Developers")
            store.openTab(space.id, "https://www.theverge.com", title = "The Verge")
            val b = store.openTab(space.id, "https://docs.rs/adblock", title = "adblock — Rust")
            store.openTab(space.id, "https://kotlinlang.org/docs/coroutines-overview.html", title = "Coroutines | Kotlin Documentation")
            store.createSplit(listOf(a.id, b.id))
        }
        return WindowController(app, "screenshot-window")
    }

    @Test
    fun theCopyUrlButtonCopiesTheAddressTheFieldShows() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val c = seeded()
        val space = c.currentSpace()
        val tab = app.store.current.tabsIn(space.id).first { it.url.startsWith("https://en.wikipedia.org") }
        c.select(tab.id)
        app.engine.session(tab.id).url = tab.url
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        // Off by default (Appearance › Address field).
        compose.onAllNodesWithContentDescription("Copy URL").assertCountEquals(0)
        compose.runOnUiThread { app.settings.update { it.copy(copyUrlButton = true) } }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("screenshots/wide-copy-url.png")
        // A tap copies the address and stays with the button: the field behind it doesn't open the palette.
        compose.onNodeWithContentDescription("Copy URL").performClick()
        val clip = app.getSystemService(android.content.ClipboardManager::class.java).primaryClip
        assertEquals(tab.url, clip?.getItemAt(0)?.text?.toString())
        assertEquals("Link copied", c.notice?.text)
        assertEquals(null, c.palette)
        compose.runOnUiThread { app.settings.update { it.withDefaultAppearance() } }
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Copy URL").assertCountEquals(0)
    }

    @Test
    fun historyIsHeadedByDayWithTheDateBesideIt() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val c = seeded()
        val space = c.currentSpace()
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        val visits = listOf(
            Triple("https://developer.android.com/develop/ui/compose", "Jetpack Compose | Android Developers", 0L),
            Triple("https://kotlinlang.org/docs/coroutines-overview.html", "Coroutines | Kotlin Documentation", 0L),
            Triple("https://www.theverge.com", "The Verge", 1L),
            Triple("https://docs.rs/adblock", "adblock — Rust", 3L),
            Triple("https://www.alltrails.com/trail/us/california", "Best trails in California", 9L),
            Triple("https://www.booking.com", "Cabin booking", 23L),
            Triple("https://en.wikipedia.org/wiki/Android", "Android — Wikipedia", 70L),
        )
        visits.forEach { (url, title, _) -> app.history.recordVisit(space.storageId, url, title) }
        app.history.awaitWrites()
        visits.forEachIndexed { i, (url, _, daysAgo) ->
            app.history.writableDatabase.execSQL("UPDATE history SET last_visit=? WHERE storage_id=? AND url=?",
                arrayOf<Any>(now - daysAgo * day - i * 60_000L, space.storageId, url))
        }
        c.utility = Utility.HISTORY
        compose.setContent { BrowserScreen(c) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("The Verge", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onRoot().captureRoboImage("screenshots/wide-history-days.png")
        // Today, Yesterday, a weekday's name, Last Week, weeks ago, then the month; each heading once.
        val titles = listOf(0L, 1L, 3L, 9L, 23L, 70L).map { TimeSections.of(now - it * day).title }
        assertEquals(listOf("Today", "Yesterday"), titles.take(2))
        assertEquals(listOf("Last Week", "3 weeks ago"), titles.subList(3, 5))
        val list = compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("The Verge")))
        for (title in titles) {
            list.performScrollToNode(hasText(title))
            compose.onAllNodesWithText(title, useUnmergedTree = true).assertCountEquals(1)
        }
    }

    @Test
    fun wideSidebar() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-sidebar.png")
    }

    @Test
    fun tidyFilesLooseTabsIntoFoldersByTopicAndUndoPutsThemBack() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        org.junit.Assume.assumeTrue("Tidy's model isn't in the assets", app.tidyAvailable)
        val store = app.store
        val space = store.current.orderedSpaces().first()
        val c = WindowController(app, "tidy-window")
        listOf(
            "https://kotlinlang.org/docs/coroutines-basics.html" to "Coroutines basics | Kotlin Documentation",
            "https://kotlinlang.org/docs/flow.html" to "Asynchronous Flow | Kotlin Documentation",
            "https://developer.android.com/kotlin/flow/stateflow-and-sharedflow" to "StateFlow and SharedFlow | Kotlin | Android Developers",
            "https://www.kingarthurbaking.com/recipes/sourdough-bread" to "Sourdough Bread for Beginners | King Arthur Baking",
            "https://www.youtube.com/watch?v=abc123" to "How to make a sourdough starter - YouTube",
            "https://mail.google.com/mail/u/0/#inbox" to "Inbox (3) - Gmail",
            "https://weather.com/weather/today/l/Seattle" to "Weather forecast - Seattle, WA",
        ).forEach { (u, t) -> store.openTab(space.id, u, TabKind.TEMP, title = t) }
        // Off by default: no button.
        assertEquals(false, c.canTidy(space.id))
        app.settings.update { it.copy(tidy = true) }
        assertEquals(true, c.canTidy(space.id))
        assertEquals("never in private browsing", false, c.canTidy(app.privateSpace().id))
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("screenshots/wide-tidy-button.png")

        compose.onNodeWithContentDescription("Tidy", useUnmergedTree = true).performClick()
        val deadline = System.currentTimeMillis() + 15_000
        while (c.tidying && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
        compose.waitForIdle()
        val made = store.current.folders.filter { it.spaceId == space.id && it.tidy }
        val names = made.associate { f -> f.name to store.current.tabs.filter { it.folderId == f.id }.map { it.title }.toSet() }
        assertEquals("$names", setOf("Kotlin", "Sourdough"), names.keys)
        assertEquals(3, names.getValue("Kotlin").size)
        assertTrue("open tabs, not saved ones", made.none { it.saved })
        assertTrue(store.current.tabs.single { it.title == "Inbox (3) - Gmail" }.folderId == null)
        assertEquals("Tidied 5 tabs into 2 folders", c.notice?.text)
        compose.onRoot().captureRoboImage("screenshots/wide-tidied.png")

        // Undo: the tabs are loose again and the folders Tidy made are gone.
        c.notice?.action?.invoke()
        assertTrue(store.current.folders.none { it.tidy })
        assertTrue(store.current.tabsIn(space.id).filter { it.kind == TabKind.TEMP }.all { it.folderId == null })
        app.settings.update { it.copy(tidy = false) }
    }

    @Test
    fun aDownloadFliesToTheArchiveButtonWhichShowsWhereItWent() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        org.junit.Assert.assertNotNull("the Archive button takes downloads", c.downloadTarget())
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { c.onDownloadStarted(app.strata.browser.engine.Downloads.Started("Quarterly report 2026.pdf", "application/pdf", null)) }
        // Frame by frame: the card pops up where the download began, then arcs to the button.
        // Frame by frame: the card pops up where the download began, then arcs into the button.
        repeat(7) { compose.mainClock.advanceTimeBy(64); compose.waitForIdle() }
        compose.onRoot().captureRoboImage("screenshots/wide-download-flight.png")
        assertEquals(1, c.downloadFlights.size)
        compose.mainClock.advanceTimeBy(1500)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("landed", 0, c.downloadFlights.size)
        assertEquals(1, c.newDownloads)
        compose.onRoot().captureRoboImage("screenshots/wide-download-badge.png")
        // The Archive button says so, and opens on Downloads; seeing them clears the badge.
        compose.onNodeWithContentDescription("Archive, History and Downloads, 1 new download").performClick()
        assertEquals(Utility.DOWNLOADS, c.utility)
        assertEquals(0, c.newDownloads)
        compose.runOnUiThread { c.utility = null }

        // With the sidebar hidden there is no button to fly to: a notice says where it is.
        compose.runOnUiThread { c.toggleSidebar() }
        compose.waitForIdle()
        compose.runOnUiThread { c.onDownloadStarted(app.strata.browser.engine.Downloads.Started("photo.jpg", "image/jpeg", null)) }
        compose.waitForIdle()
        assertEquals(0, c.downloadFlights.size)
        assertEquals("Downloading photo.jpg", c.notice?.text)
        compose.runOnUiThread { c.notice?.action?.invoke() }
        assertEquals(Utility.DOWNLOADS, c.utility)
    }

    @Test
    fun compactDownloadsFlyToTheTabsButton() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        org.junit.Assert.assertNotNull(c.downloadTargets["tabs"])
        assertEquals("the tab viewer's Archive button is off screen", c.downloadTargets["tabs"], c.downloadTarget())
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { c.onDownloadStarted(app.strata.browser.engine.Downloads.Started("boarding-pass.pdf", "application/pdf", null)) }
        repeat(7) { compose.mainClock.advanceTimeBy(64); compose.waitForIdle() }
        compose.onRoot().captureRoboImage("screenshots/compact-download-flight.png")
        compose.mainClock.advanceTimeBy(1500)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(1, c.newDownloads)
        // The tab viewer's Archive button wears the badge.
        compose.runOnUiThread { c.tabViewer = true }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Archive, History and Downloads, 1 new download").assertExists()
        compose.onRoot().captureRoboImage("screenshots/compact-download-badge.png")
    }

    @Test
    fun widePalette() {
        val c = seeded()
        c.paletteText = ""
        c.palette = PaletteMode.EDIT
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-palette.png")
    }

    @Test
    fun wideStudio() {
        val c = seeded()
        c.studioSpaceId = c.currentSpace().id
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-studio.png")
    }

    @Test
    fun secondSpace() {
        val c = seeded()
        c.switchSpace(c.store.current.orderedSpaces()[1].id)
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-work-space.png")
    }

    @Test
    fun dragTabToPinsAndIntoFolder() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        val tab = c.store.current.tabs.first { it.title.startsWith("Coroutines") }
        compose.onNodeWithContentDescription(tab.displayTitle).performTouchInput {
            down(center)
            advanceEventTime(800)
            repeat(20) { moveBy(androidx.compose.ui.geometry.Offset(0f, -22f)) ; advanceEventTime(16) }
            up()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(app.strata.browser.model.TabKind.PIN, c.store.current.tab(tab.id)!!.kind)

        // Drag a saved tab onto a folder row: it is filed inside.
        val saved = c.store.current.tabs.first { it.title.startsWith("Android") }
        val folder = c.store.current.folders.first { it.name == "Weekend trip" }
        val from = compose.onNodeWithContentDescription(saved.displayTitle).fetchSemanticsNode().boundsInRoot.center
        val to = compose.onNodeWithContentDescription(folder.name).fetchSemanticsNode().boundsInRoot.center
        val dy = (to.y - from.y) / 10f
        compose.onNodeWithContentDescription(saved.displayTitle).performTouchInput {
            down(center)
            advanceEventTime(800)
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(0f, dy)); advanceEventTime(16) }
            up()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(folder.id, c.store.current.tab(saved.id)!!.folderId)

        // Drag a current tab out of the sidebar onto the page: it opens in Split View with the selected tab.
        val verge = c.store.current.tabs.first { it.title == "The Verge" }
        val selected = c.store.current.tabs.first { it.title.startsWith("Jetpack") }
        compose.runOnUiThread { c.select(selected.id) }
        compose.waitForIdle()
        // The tab list (the vertical one; the Space pager scrolls sideways).
        compose.onAllNodes(androidx.compose.ui.test.hasScrollToNodeAction() and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange))[0]
            .performScrollToNode(androidx.compose.ui.test.hasContentDescription(verge.displayTitle))
        compose.waitForIdle()
        val node = compose.onNodeWithContentDescription(verge.displayTitle)
        run {
            node.performTouchInput {
                down(center)
                advanceEventTime(800)
                repeat(20) { moveBy(androidx.compose.ui.geometry.Offset(30f, 0f)); advanceEventTime(16) }
                up()
            }
            compose.waitForIdle()
            val group = c.store.current.split(c.store.current.tab(verge.id)!!.splitGroupId)
            org.junit.Assert.assertNotNull(group)
            org.junit.Assert.assertTrue(selected.id in group!!.tabIds)
        }
    }

    @Test
    fun tapsInsideSheetsDontCloseThem() {
        val c = seeded()
        c.studioSpaceId = c.currentSpace().id
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Blossom").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertNotNull("Studio closed after a tap inside it", c.studioSpaceId)
        org.junit.Assert.assertEquals("blossom", c.currentSpace().theme.paletteId)
        // A tap on the backdrop still closes it.
        compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(width - 20f, height - 20f)) }
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.studioSpaceId)
    }

    @Test
    fun newTabButtonOffersNewWindows() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        // The sidebar's "+ New Tab" row is the one New Tab control (no second + in the bottom bar),
        // and holding it offers new windows.
        compose.onAllNodesWithContentDescription("New Tab").assertCountEquals(1)
        compose.onNodeWithContentDescription("New Tab").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("New Window").assertExists()
        compose.onNodeWithText("New Private Window").assertExists()
        androidx.test.espresso.Espresso.pressBack()
        compose.waitForIdle()
        compose.onNodeWithText("New Private Window").assertDoesNotExist()
    }

    @Test
    fun compactTabsButtonOffersNewWindows() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onAllNodesWithContentDescription("Tabs").onFirst().performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("New Window").assertExists()
        org.junit.Assert.assertFalse("A right click opened the tab viewer", c.tabViewer)
    }

    @Test
    fun hiddenSidebarCanBeRevealedByTouch() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onAllNodesWithContentDescription("Hide Sidebar").onFirst().performClick()
        compose.waitForIdle()
        org.junit.Assert.assertFalse(c.window().sidebarVisible)
        org.junit.Assert.assertNotNull("No hint after hiding the sidebar", c.notice)
        compose.onRoot().captureRoboImage("screenshots/wide-sidebar-hidden.png")

        // Tap the edge handle: the sidebar floats over the page and stays (no hover to lose).
        compose.onNodeWithContentDescription("Show Sidebar").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertTrue(c.floatingSidebar)
        compose.onRoot().captureRoboImage("screenshots/wide-sidebar-floating.png")

        // A tap outside closes it.
        compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.7f, height * 0.5f)) }
        compose.waitForIdle()
        org.junit.Assert.assertFalse(c.floatingSidebar)

        // An inward swipe on the handle opens it too.
        compose.onNodeWithContentDescription("Show Sidebar").performTouchInput { swipeRight(startX = 4f, endX = 240f) }
        compose.waitForIdle()
        org.junit.Assert.assertTrue(c.floatingSidebar)
        compose.runOnUiThread { c.toggleSidebar() }
        org.junit.Assert.assertTrue(c.window().sidebarVisible)
    }

    @Test
    fun tabMenuMutesAndUnmutesTab() {
        val c = seeded()
        val tab = c.store.current.tabs.first { it.title == "Android — Wikipedia" }
        compose.setContent { BrowserScreen(c) }
        compose.onAllNodesWithText("Android — Wikipedia").onFirst().performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Mute Tab").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertTrue(c.engine.session(tab.id).audioMuted)
        compose.onAllNodesWithText("Android — Wikipedia").onFirst().performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Unmute Tab").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertFalse(c.engine.session(tab.id).audioMuted)
    }

    @Test
    fun allWindowsListsOpenAndClosedWindows() {
        val c = seeded()
        val space = c.currentSpace()
        val verge = c.store.current.tabs.first { it.title == "The Verge" }
        c.store.ensureWindow(c.windowId, space.id)
        c.store.ensureWindow("other", space.id)
        c.store.updateWindow("other") { it.copy(selectedTabs = mapOf(space.id to verge.id)) }
        c.store.ensureWindow("closed", space.id)
        c.store.updateWindow("closed") { it.copy(closedAt = System.currentTimeMillis() - 120_000) }
        c.windowsDialog = true
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithText("RECENTLY CLOSED").assertExists()
        com.github.takahirom.roborazzi.captureScreenRoboImage("screenshots/wide-windows.png")
        compose.onNodeWithText("The Verge").assertExists()
        compose.onAllNodesWithText("This window", substring = true).onFirst().assertExists()
        // Forgetting a closed window removes it: the close button at the end of its row.
        compose.onAllNodesWithContentDescription("Close window").assertCountEquals(2)
        compose.onNode(androidx.compose.ui.test.hasText("Closed", substring = true)).performTouchInput {
            click(centerRight - androidx.compose.ui.geometry.Offset(32f, 0f))
        }
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.store.current.window("closed"))
        org.junit.Assert.assertNotNull(c.store.current.window("other"))
        compose.onNodeWithText("RECENTLY CLOSED").assertDoesNotExist()
    }

    @Test
    fun customTab() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val intent = androidx.browser.customtabs.CustomTabsIntent.Builder()
            .setDefaultColorSchemeParams(androidx.browser.customtabs.CustomTabColorSchemeParams.Builder().setToolbarColor(0xFF1F6FEB.toInt()).build())
            .setShowTitle(true)
            .build().intent.setData(android.net.Uri.parse("https://github.com/explore")).setPackage(app.packageName)
        val built = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup()
        val activity = built.get()
        app.engine.session(activity.controller.customTabStack.single()).title = "Explore GitHub"
        // The activity recomposes on the compose rule's clock, which only the rule advances.
        compose.waitForIdle()
        compose.onNodeWithText("Explore GitHub").assertExists()
        activity.window.decorView.captureRoboImage("screenshots/custom-tab.png")
        built.pause().stop().destroy()
    }

    @Test
    fun compactFloatingWindow() {
        // A floating (freeform) window: room at the top for the system's window handle and at the
        // bottom for its resize bar.
        RuntimeEnvironment.setQualifiers("w420dp-h640dp-port")
        val c = seeded()
        c.floatingWindow = true
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/compact-floating.png")
    }

    @Test
    fun swipingTheCompactAddressBarMovesBetweenTabs() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        val tabs = c.orderedTabs()
        val tab = tabs[tabs.size - 2]
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        val host = app.strata.browser.util.Urls.displayHost(tab.url)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val next = c.neighbourTab(1)!!
        // A short swipe springs back; a long one settles on the next tab.
        compose.onNodeWithText(host).performTouchInput { swipeLeft(startX = centerX, endX = centerX - 60f, durationMillis = 600) }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(tab.id, c.selectedTabId())
        compose.onNodeWithText(host).performTouchInput { swipeLeft(startX = right - 4f, endX = left - 600f, durationMillis = 400) }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(next.id, c.selectedTabId())
        // Past the last tab: it springs back and stays.
        compose.onAllNodesWithContentDescription("Page actions").onFirst().performTouchInput { swipeLeft(startX = right, endX = left - 700f, durationMillis = 400) }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(next.id, c.selectedTabId())
    }

    @Test
    fun compactTabSwipeMidway() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        val tabs = c.orderedTabs()
        val tab = tabs[tabs.size - 2]
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val node = compose.onNodeWithText(app.strata.browser.util.Urls.displayHost(tab.url))
        node.performTouchInput { down(center); moveBy(androidx.compose.ui.geometry.Offset(-40f, 0f)); moveBy(androidx.compose.ui.geometry.Offset(-120f, 0f)) }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("screenshots/compact-swipe.png")
        node.performTouchInput { up() }
    }

    @Test
    fun hidingTheSidebarSlidesItAway() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { c.toggleSidebar() }
        compose.mainClock.advanceTimeBy(100)
        // Mid-way the sidebar is still on screen, moving out.
        compose.onAllNodesWithContentDescription("Hide Sidebar").onFirst().assertExists()
        compose.onRoot().captureRoboImage("screenshots/wide-sidebar-sliding.png")
        compose.mainClock.advanceTimeBy(600)
        compose.onAllNodesWithContentDescription("Hide Sidebar").assertCountEquals(0)
        compose.mainClock.autoAdvance = true
        compose.runOnUiThread { c.toggleSidebar() }
    }

    @Test
    fun dragToPinWithAMouse() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        val tab = c.store.current.tabs.first { it.title.startsWith("Coroutines") }
        compose.onNodeWithContentDescription(tab.displayTitle).performMouseInput {
            moveTo(center); press()
            repeat(20) { moveBy(androidx.compose.ui.geometry.Offset(0f, -22f)); advanceEventTime(16) }
            release()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(app.strata.browser.model.TabKind.PIN, c.store.current.tab(tab.id)!!.kind)
    }

    @Test
    fun draggingAPinIntoTheTabListUnpinsIt() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun tab(title: String) = c.store.current.tabs.first { it.title == title }
        fun bounds(label: String) = compose.onAllNodesWithContentDescription(label).onFirst().fetchSemanticsNode().boundsInRoot
        // With a mouse: Figma onto the lower half of a temporary tab is a tab after it.
        val figma = bounds("Figma")
        val verge = bounds("Coroutines | Kotlin Documentation")
        compose.onRoot().performMouseInput {
            moveTo(figma.center); press()
            val to = androidx.compose.ui.geometry.Offset(verge.center.x, verge.top + verge.height * 0.8f)
            repeat(20) { moveBy((to - figma.center) / 20f); advanceEventTime(16) }
            release()
        }
        compose.waitForIdle()
        val moved = tab("Figma")
        org.junit.Assert.assertEquals(TabKind.TEMP, moved.kind)
        org.junit.Assert.assertNull(moved.homeUrl)
        val order = c.orderedTabs().map { it.title }
        org.junit.Assert.assertEquals("$order", order.indexOf("Coroutines | Kotlin Documentation") + 1, order.indexOf("Figma"))
        org.junit.Assert.assertFalse(c.pins(c.currentSpace().id, c.store.current).any { it.title == "Figma" })
        // Let go over the pins again: it stays a pin.
        val hn = bounds("Hacker News")
        compose.onRoot().performMouseInput {
            moveTo(hn.center); press()
            repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(6f, 3f)); advanceEventTime(16) }
            release()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(TabKind.PIN, tab("Hacker News").kind)
        // By touch (hold, then move): GitHub into the saved tabs becomes a saved tab there.
        val github = bounds("GitHub")
        val saved = bounds("Android — Wikipedia")
        compose.onRoot().performTouchInput {
            down(github.center)
            advanceEventTime(600)
            val to = androidx.compose.ui.geometry.Offset(saved.center.x, saved.top + saved.height * 0.8f)
            repeat(20) { moveBy((to - github.center) / 20f, delayMillis = 16) }
            up()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(TabKind.SAVED, tab("GitHub").kind)
        org.junit.Assert.assertEquals("https://github.com", tab("GitHub").homeUrl)
    }

    @Test
    fun dragToPinFromALongScrolledList() {
        val c = seeded()
        val space = c.currentSpace()
        repeat(30) { i -> c.store.openTab(space.id, "https://example.com/$i", TabKind.TEMP, title = "Example $i", nextToOpener = false) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        // Scroll the list down so the pins are out of view, then drag a tab to the top edge and wait.
        val last = c.store.current.tabs.first { it.title == "Example 0" }
        repeat(4) {
            compose.onAllNodesWithText("Example", substring = true).onFirst().performTouchInput { swipeUp(startY = bottom, endY = top - 400f, durationMillis = 150) }
            compose.waitForIdle()
        }
        val node = compose.onAllNodesWithContentDescription(last.displayTitle).onFirst()
        // Drag up to just inside the top of the list (above it there's no drop target) and rest there.
        val rowY = node.fetchSemanticsNode().boundsInRoot.center.y
        val listTop = compose.onAllNodesWithText("Example", substring = true).fetchSemanticsNodes().minOf { it.boundsInRoot.top }
        val dy = (listTop + 12f - rowY) / 20f
        node.performTouchInput {
            down(center)
            advanceEventTime(800)
            repeat(20) { moveBy(androidx.compose.ui.geometry.Offset(0f, dy)); advanceEventTime(16) }
        }
        // Auto-scroll brings the pins under the finger.
        repeat(60) { compose.mainClock.advanceTimeBy(32); node.performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(0f, 0.01f)) } }
        node.performTouchInput { up() }
        compose.waitForIdle()
        org.junit.Assert.assertEquals("dropped on the pins after auto-scrolling", app.strata.browser.model.TabKind.PIN, c.store.current.tab(last.id)!!.kind)
    }

    @Test
    fun theSelectedTabWaitsAtTheEdgeOfTheSidebarWhileItsRowIsScrolledAway() {
        val c = seeded()
        val space = c.currentSpace()
        repeat(30) { i -> c.store.openTab(space.id, "https://example.com/$i", TabKind.TEMP, title = "Example $i", nextToOpener = false) }
        val wiki = c.store.current.tabs.first { it.title == "Android — Wikipedia" }
        c.select(wiki.id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val pillUp = hasContentDescription("Scroll to Android — Wikipedia") and hasClickAction()
        compose.onAllNodes(pillUp).assertCountEquals(0)
        // Scroll the list down past the selected row: it waits at the top edge.
        repeat(4) {
            compose.onAllNodesWithText("Example", substring = true).onFirst().performTouchInput { swipeUp(startY = bottom, endY = top - 400f, durationMillis = 150) }
            compose.waitForIdle()
        }
        compose.onAllNodesWithText("Android — Wikipedia").assertCountEquals(0)
        compose.onAllNodes(pillUp).assertCountEquals(1)
        compose.onRoot().captureRoboImage("screenshots/wide-selected-tab-edge.png")
        // A tap brings the row back and the chip goes.
        compose.onNode(pillUp).performClick()
        compose.waitForIdle()
        compose.onAllNodes(pillUp).assertCountEquals(0)
        compose.onAllNodesWithText("Android — Wikipedia").assertCountEquals(1)
        // A tab picked further down than the list shows waits at the bottom edge.
        val far = c.store.current.tabs.first { it.title == "Example 0" }
        compose.runOnUiThread { c.select(far.id) }
        compose.waitForIdle()
        val pillDown = hasContentDescription("Scroll to Example 0") and hasClickAction()
        compose.onAllNodes(pillDown).assertCountEquals(1)
        assertTrue("at the bottom", compose.onNode(pillDown).fetchSemanticsNode().boundsInRoot.top > 400f)
        compose.onNode(pillDown).performClick()
        compose.waitForIdle()
        compose.onAllNodes(pillDown).assertCountEquals(0)
        compose.onAllNodesWithText("Example 0").assertCountEquals(1)
    }

    @Test
    fun nextAndPreviousTabKeepThePickedRowInView() {
        val c = seeded()
        val space = c.currentSpace()
        repeat(30) { i -> c.store.openTab(space.id, "https://example.com/$i", TabKind.TEMP, title = "Example $i", nextToOpener = false) }
        fun tab(title: String) = c.store.current.tabs.first { it.title == title }
        // Picked with a tap elsewhere (here: directly), an offscreen row only waits at the edge.
        c.select(tab("Example 1").id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Example 0").assertCountEquals(0)
        compose.onAllNodes(hasContentDescription("Scroll to Example 1") and hasClickAction()).assertCountEquals(1)
        // Next Tab scrolls the list just far enough to show the new row at the bottom edge.
        compose.runOnUiThread { c.cycleTab(1) }
        compose.waitForIdle()
        assertEquals(tab("Example 0").id, c.selectedTabId())
        compose.onAllNodesWithText("Example 0").assertCountEquals(1)
        compose.onAllNodes(hasContentDescription("Scroll to Example 0") and hasClickAction()).assertCountEquals(0)
        compose.onAllNodesWithText("Example 1").assertCountEquals(1)
        // Ctrl+1 picks the first pin: the list scrolls back up to the pins.
        compose.onAllNodes(hasContentDescription("Gmail") and hasClickAction()).assertCountEquals(0)
        compose.runOnUiThread { c.selectTabIndex(0) }
        compose.waitForIdle()
        assertEquals(tab("Gmail").id, c.selectedTabId())
        compose.onAllNodes(hasContentDescription("Gmail") and hasClickAction()).assertCountEquals(1)
    }

    @Test
    fun dragToPinInTheCompactTabViewer() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        c.tabViewer = true
        compose.setContent { BrowserScreen(c) }
        val tab = c.store.current.tabs.first { it.title.startsWith("Coroutines") }
        val from = compose.onNodeWithContentDescription(tab.displayTitle).fetchSemanticsNode().boundsInRoot.center
        val pin = compose.onAllNodesWithContentDescription("Gmail").onFirst().fetchSemanticsNode().boundsInRoot.center
        val dy = (pin.y - from.y) / 15f
        compose.onNodeWithContentDescription(tab.displayTitle).performTouchInput {
            down(center)
            advanceEventTime(800)
            repeat(15) { moveBy(androidx.compose.ui.geometry.Offset(0f, dy)); advanceEventTime(16) }
            up()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(app.strata.browser.model.TabKind.PIN, c.store.current.tab(tab.id)!!.kind)
    }

    @Test
    fun rightClickMenu() {
        val c = seeded()
        val tab = c.store.current.tabs.first { it.title == "The Verge" }
        compose.runOnUiThread { c.select(tab.id) }
        val session = c.engine.session(tab.id)
        c.contextMenu = session to app.strata.browser.engine.ContextInfo(
            "https://www.theverge.com/tech", "Tech news", null, 700f, 220f, fromMouse = true, selection = "Android tablets",
        )
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-context-menu.png")
    }

    @Test
    fun siteControls() {
        val c = seeded()
        val tab = c.store.current.tabs.first { it.title == "The Verge" }
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-site-controls.png")
        // The top actions are symbols: a hold shows the name for a moment, a tap still acts.
        compose.onAllNodesWithText("Copy Link").assertCountEquals(0)
        compose.onNode(hasContentDescription("Copy Link") and hasClickAction()).performTouchInput { longClick() }
        compose.onNodeWithText("Copy Link").assertExists()
        compose.onRoot().captureRoboImage("screenshots/wide-site-controls-tip.png")
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onAllNodesWithText("Copy Link").assertCountEquals(0)
        compose.mainClock.autoAdvance = true
        assertEquals("a hold only names the tile", null, c.notice)
        assertEquals(true, c.siteControls)
        compose.onNode(hasContentDescription("Copy Link") and hasClickAction()).performClick()
        compose.waitForIdle()
        assertEquals("Link copied", c.notice?.text)
    }

    private fun selectTheVerge(c: WindowController): app.strata.browser.engine.TabSession {
        val tab = c.store.current.tabs.first { it.title == "The Verge" }
        compose.runOnUiThread { c.select(tab.id) }
        return c.engine.session(tab.id).also { it.url = tab.url }
    }

    @Test
    fun thePageCardIsDrawnWithoutAWindow() {
        // No activity here, so no WebView: the selected page's card is still drawn (white, not the
        // window's gradient), so the images show the page area and what draws over it.
        val c = seeded()
        selectTheVerge(c)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val root = compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
        val image = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { root.draw(android.graphics.Canvas(image)) }
        org.junit.Assert.assertEquals(android.graphics.Color.WHITE, image.getPixel(image.width * 7 / 10, image.height / 2))
    }

    @Test
    fun findBar() {
        val c = seeded()
        selectTheVerge(c)
        c.findOpen = true
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithText("Find in page").assertExists()
        compose.onRoot().captureRoboImage("screenshots/wide-find.png")
        compose.onAllNodesWithContentDescription("Done").onFirst().performClick()
        compose.waitForIdle()
        org.junit.Assert.assertFalse(c.findOpen)
        compose.onNodeWithText("Find in page").assertDoesNotExist()
    }

    @Test
    fun pageError() {
        val c = seeded()
        val s = selectTheVerge(c)
        s.error = app.strata.browser.engine.PageError.Network(-2, "net::ERR_NAME_NOT_RESOLVED", s.url)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithText("Can't open this page").assertExists()
        compose.onNodeWithText("Reload").assertExists()
        compose.onRoot().captureRoboImage("screenshots/wide-page-error.png")
    }

    @Test
    fun permissionPrompt() {
        val c = seeded()
        val s = selectTheVerge(c)
        var answer: Pair<Boolean, Boolean>? = null
        s.prompt = app.strata.browser.engine.PagePrompt.Permission("https://www.theverge.com", listOf("camera")) { allow, remember ->
            answer = allow to remember
            s.prompt = null
        }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithText("Use your camera?").assertExists()
        com.github.takahirom.roborazzi.captureScreenRoboImage("screenshots/wide-permission.png")
        compose.onNodeWithText("Allow").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(true to true, answer)
        compose.onNodeWithText("Use your camera?").assertDoesNotExist()
    }

    @Test
    fun darkStartPage() {
        RuntimeEnvironment.setQualifiers("+night")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-start-dark.png")
        compose.onNodeWithText("Good morning").assertExists()
    }

    @Test
    fun compactTabViewer() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        c.tabViewer = true
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/compact-tabs.png")
    }

    /** Delivers window insets to the Compose host as the system does when the keyboard opens. */
    private fun showKeyboard(imeDp: Int, navDp: Int) {
        compose.runOnUiThread {
            val host = compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars(), androidx.core.graphics.Insets.of(0, 24, 0, 0))
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(), androidx.core.graphics.Insets.of(0, 0, 0, navDp))
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, imeDp))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), imeDp > 0)
                .build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(host, insets)
        }
        compose.waitForIdle()
    }

    @Test
    fun keyboardLeavesThePageVisibleInCompactWindows() {
        // The keyboard used to be counted twice, which squashed the page to nothing and lost focus.
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        showKeyboard(imeDp = 340, navDp = 24)
        val back = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
        // The toolbar sits right on top of the keyboard, and the page keeps the rest of the screen.
        org.junit.Assert.assertTrue("toolbar bottom ${back.bottom}", back.bottom in (891f - 340f - 40f)..(891f - 340f))
        org.junit.Assert.assertTrue("page height ${back.top - 24f}", back.top - 24f > 400f)
        compose.onRoot().captureRoboImage("screenshots/compact-keyboard.png")
    }

    @Test
    fun keyboardShrinksOnlyThePageInWideWindows() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        showKeyboard(imeDp = 0, navDp = 0)
        val before = compose.onAllNodesWithText("Android — Wikipedia").onFirst().fetchSemanticsNode().boundsInRoot
        showKeyboard(imeDp = 300, navDp = 0)
        val after = compose.onAllNodesWithText("Android — Wikipedia").onFirst().fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertEquals(before.top, after.top, 0.5f)
        compose.onRoot().captureRoboImage("screenshots/wide-keyboard.png")
    }

    @Test
    fun pinnedTabMenuResetsToThePinnedAddress() {
        val c = seeded()
        val pin = c.store.current.tabs.first { it.title == "GitHub" && it.kind == TabKind.PIN }
        // Browsed away from the pinned address, then unloaded: the menu still offers the reset.
        c.store.updateTab(pin.id) { it.copy(url = "https://github.com/notifications") }
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithContentDescription("GitHub").performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Replace Pinned URL with Current").assertExists()
        compose.onNodeWithText("Reset Pinned Tab").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals("https://github.com", c.store.current.tab(pin.id)!!.url)
        // At the pinned address the reset stays on offer (as in Zen); replacing has nothing to do.
        compose.onNodeWithContentDescription("GitHub").performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Reset Pinned Tab").assertExists()
        compose.onAllNodesWithText("Replace Pinned URL with Current").assertCountEquals(0)
    }

    @Test
    fun swipingPastTheLastSpaceCreatesOne() {
        val c = seeded()
        val last = c.store.current.orderedSpaces().last { !it.isPrivate }
        c.switchSpace(last.id)
        compose.setContent { BrowserScreen(c) }
        fun swipePastLast() {
            compose.onRoot().performTouchInput { swipe(androidx.compose.ui.geometry.Offset(200f, 430f), androidx.compose.ui.geometry.Offset(20f, 430f), 250) }
            compose.waitForIdle()
        }
        swipePastLast()
        org.junit.Assert.assertTrue(c.newSpaceDialog)
        compose.onNodeWithText("Another set of tabs and pins, with its own look").assertExists()
        // Cancelled: back on the Space it was on.
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertFalse(c.newSpaceDialog)
        org.junit.Assert.assertEquals(last.id, c.currentSpace().id)
        compose.onAllNodesWithText("Another set of tabs and pins, with its own look").assertCountEquals(0)
        // Created: the new Space takes that page.
        val before = c.store.current.spaces.size
        swipePastLast()
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(before + 1, c.store.current.spaces.size)
        org.junit.Assert.assertEquals(c.store.current.orderedSpaces().last { !it.isPrivate }.id, c.currentSpace().id)
        org.junit.Assert.assertFalse(c.newSpaceDialog)
        compose.onAllNodesWithText("Another set of tabs and pins, with its own look").assertCountEquals(0)
    }

    @Test
    fun materialYouSpaceInDarkMode() {
        val c = seeded()
        val strata = ApplicationProvider.getApplicationContext<StrataApp>()
        strata.settings.update { it.copy(themeMode = ThemeMode.DARK) }
        val space = c.currentSpace()
        c.store.updateSpace(space.id) { it.copy(theme = Palettes.themeFor(Palettes.material)) }
        c.studioSpaceId = space.id
        try {
            compose.setContent { BrowserScreen(c) }
            compose.onNodeWithText("Material You").assertExists()
            compose.onRoot().captureRoboImage("screenshots/wide-material-you-dark.png")
        } finally {
            strata.settings.update { it.copy(themeMode = ThemeMode.SYSTEM) }
        }
    }

    @Test
    fun pinnedTabUrlCanBeTypedIn() {
        val c = seeded()
        val pin = c.store.current.tabs.first { it.title == "Calendar" && it.kind == TabKind.PIN }
        compose.setContent { BrowserScreen(c) }
        fun openDialog() {
            compose.onNodeWithContentDescription("Calendar").performMouseInput { rightClick() }
            compose.waitForIdle()
            compose.onNodeWithText("Edit Pinned URL…").performClick()
            compose.waitForIdle()
        }
        openDialog()
        val field = compose.onNode(androidx.compose.ui.test.hasSetTextAction())
        field.assertTextContains("https://calendar.google.com")
        // Not an address: says so and keeps the dialog open.
        field.performTextReplacement("calendar for work")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Enter a web address, like example.com/app").assertExists()
        org.junit.Assert.assertEquals("https://calendar.google.com", c.store.current.tab(pin.id)!!.homeUrl)
        // A deep link that would redirect to a generic sign-in page; https:// is added.
        field.performTextReplacement("calendar.google.com/calendar/u/1/r/week")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Edit Pinned URL").assertCountEquals(0)
        val tab = c.store.current.tab(pin.id)!!
        org.junit.Assert.assertEquals("https://calendar.google.com/calendar/u/1/r/week", tab.homeUrl)
        // Not loaded: it opens the new address next time.
        org.junit.Assert.assertEquals("https://calendar.google.com/calendar/u/1/r/week", tab.url)
        openDialog()
        compose.onRoot().captureRoboImage("screenshots/wide-edit-pinned-url.png")
    }

    @Test
    fun selectedPinUsesTheSelectedTabHighlight() {
        // Selected before the window is shown (state changed afterwards doesn't redraw under Robolectric).
        val c = seeded()
        val space = c.currentSpace()
        val pin = c.store.current.tabsIn(space.id).first { it.title == "GitHub" }
        compose.runOnUiThread { c.select(pin.id) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val b = compose.onNodeWithContentDescription("GitHub").fetchSemanticsNode().boundsInRoot
        var inside = 0
        var outside = 0
        compose.runOnUiThread {
            val root = compose.activity.window.decorView
            val img = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
            root.draw(android.graphics.Canvas(img))
            inside = img.getPixel((b.left + 6).toInt(), b.center.y.toInt())
            outside = img.getPixel((b.left - 4).toInt(), b.center.y.toInt())
        }
        // A selected tab row: paper at the selected-tab opacity (0.8) over the sidebar, nothing else.
        val paper = 0xFFFFFDF7.toInt()
        fun ch(c: Int, sh: Int) = (c shr sh) and 255
        val expected = listOf(16, 8, 0).map { sh -> (ch(paper, sh) * 0.8f + ch(outside, sh) * 0.2f).toInt() }
        val actual = listOf(16, 8, 0).map { sh -> ch(inside, sh) }
        org.junit.Assert.assertTrue("pin $actual vs selected tab $expected", expected.zip(actual).all { (e, a) -> kotlin.math.abs(e - a) <= 10 })
        compose.onRoot().captureRoboImage("screenshots/wide-selected-pin.png")
    }

    @Test
    fun appIcons() {
        // Colorful, Material You (light and dark), and the themed-icon glyph on a tinted tile.
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val nightConfig = android.content.res.Configuration(ctx.resources.configuration).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        val night = ctx.createConfigurationContext(nightConfig)
        val size = 320
        val gap = 40
        val tiles = listOf(ctx to R.mipmap.ic_launcher, ctx to R.mipmap.ic_launcher_material, night to R.mipmap.ic_launcher_material, ctx to -1)
        val out = android.graphics.Bitmap.createBitmap(tiles.size * (size + gap) + gap, size + 2 * gap, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(0xFF8A8F98.toInt())
        tiles.forEachIndexed { i, (context, id) ->
            val left = gap + i * (size + gap)
            canvas.save()
            canvas.translate(left.toFloat(), gap.toFloat())
            val clip = android.graphics.Path().apply { addRoundRect(0f, 0f, size.toFloat(), size.toFloat(), size * 0.3f, size * 0.3f, android.graphics.Path.Direction.CW) }
            canvas.clipPath(clip)
            val icon = context.getDrawable(if (id == -1) R.mipmap.ic_launcher else id) as android.graphics.drawable.AdaptiveIconDrawable
            // Layers are 108dp with the middle 72dp visible.
            val extra = size / 4
            if (id == -1) {
                canvas.drawColor(0xFFD3E3FD.toInt())
                icon.monochrome!!.mutate().apply { setTint(0xFF0B57D0.toInt()); setBounds(-extra, -extra, size + extra, size + extra) }.draw(canvas)
            } else {
                icon.background.setBounds(-extra, -extra, size + extra, size + extra)
                icon.background.draw(canvas)
                icon.foreground.setBounds(-extra, -extra, size + extra, size + extra)
                icon.foreground.draw(canvas)
            }
            canvas.restore()
        }
        out.captureRoboImage("screenshots/app-icons.png")
    }

    private fun switcherSegment(name: String) =
        compose.onAllNodesWithContentDescription(name).fetchSemanticsNodes()
            .first { it.boundsInRoot.height in 30f..44f && it.boundsInRoot.width in 40f..60f }.boundsInRoot

    @Test
    fun spacesReorderByDraggingWithAMouse() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        val names = c.store.current.orderedSpaces().filter { !it.isPrivate }.map { it.name }
        val first = switcherSegment(names[0])
        val second = switcherSegment(names[1])
        compose.onRoot().performMouseInput {
            moveTo(first.center)
            press()
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset((second.center.x - first.center.x + 6f) / 10f, 0f)) }
            release()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(listOf(names[1], names[0]), c.store.current.orderedSpaces().filter { !it.isPrivate }.map { it.name }.take(2))
    }

    @Test
    fun spacesReorderByHoldingAndDraggingWithTouch() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        val names = c.store.current.orderedSpaces().filter { !it.isPrivate }.map { it.name }
        val first = switcherSegment(names[0])
        val second = switcherSegment(names[1])
        compose.onRoot().performTouchInput {
            down(first.center)
            advanceEventTime(700)
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset((second.center.x - first.center.x + 6f) / 10f, 0f)) }
            up()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(listOf(names[1], names[0]), c.store.current.orderedSpaces().filter { !it.isPrivate }.map { it.name }.take(2))
        // A tap still switches Spaces.
        compose.onRoot().performTouchInput { click(switcherSegment(names[0]).center) }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(names[0], c.currentSpace().name)
    }

    @Test
    fun sitePermissionsAreDropdowns() {
        val c = seeded()
        val tab = c.store.current.tabs.first { it.title == "The Verge" }
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithContentDescription("Camera: Ask").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("screenshots/wide-site-permissions.png")
        compose.onNodeWithText("Block").performClick()
        compose.waitForIdle()
        val space = c.currentSpace()
        org.junit.Assert.assertEquals("deny", c.app.history.siteSettings(space.storageId, "www.theverge.com")["camera"])
        compose.onNodeWithContentDescription("Camera: Block").assertExists()
    }

    @Test
    fun sidebarFollowsTheResizeHandleWhileDragging() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun addressRight() = compose.onNodeWithContentDescription("Address").fetchSemanticsNode().boundsInRoot.right
        fun pageCentre() = compose.onNodeWithContentDescription("Search or enter address").fetchSemanticsNode().boundsInRoot.center.x
        val startWidth = c.app.settings.current.sidebarWidthDp
        // Several resizes in a row: each must follow the pointer while dragging, not only the first
        // (later ones used to change nothing until the drag ended, then jump).
        repeat(3) { n ->
            val pageBefore = pageCentre()
            compose.onRoot().performMouseInput {
                moveTo(androidx.compose.ui.geometry.Offset(addressRight() + 4f, 420f))
                press()
                repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(5f, 0f)) }
            }
            compose.waitForIdle()
            org.junit.Assert.assertEquals("drag ${n + 1}: page moved before letting go", pageBefore + 15f, pageCentre(), 3f)
            compose.onRoot().performMouseInput { release() }
            compose.waitForIdle()
            org.junit.Assert.assertEquals((startWidth + 30 * (n + 1)).toFloat(), c.app.settings.current.sidebarWidthDp.toFloat(), 3f)
        }
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    private fun clickWith(key: androidx.compose.ui.input.key.Key, label: String) {
        val b = compose.onAllNodesWithContentDescription(label).onFirst().fetchSemanticsNode().boundsInRoot
        compose.onRoot().performMultiModalInput {
            key { keyDown(key) }
            mouse { moveTo(b.center); click(b.center) }
            key { keyUp(key) }
        }
        compose.waitForIdle()
    }

    @Test
    fun ctrlClickPicksTabsAndSplitsThem() {
        val c = seeded()
        val tabs = c.store.current.tabs
        val verge = tabs.first { it.title == "The Verge" }
        val kotlin = tabs.first { it.title == "Coroutines | Kotlin Documentation" }
        compose.runOnUiThread { c.select(verge.id) }
        compose.setContent { BrowserScreen(c) }
        clickWith(androidx.compose.ui.input.key.Key.CtrlLeft, kotlin.displayTitle)
        org.junit.Assert.assertEquals(setOf(verge.id, kotlin.id), c.multiSelection)
        compose.onRoot().captureRoboImage("screenshots/wide-picked-tabs.png")
        compose.onAllNodesWithContentDescription(kotlin.displayTitle).onFirst().performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("2 tabs selected").assertExists()
        compose.onNodeWithText("Open in Split View").performClick()
        compose.waitForIdle()
        val group = c.store.current.split(c.store.current.tab(verge.id)!!.splitGroupId)!!
        org.junit.Assert.assertEquals(listOf(verge.id, kotlin.id).toSet(), group.tabIds.toSet())
        org.junit.Assert.assertTrue(c.multiSelection.isEmpty())
    }

    @Test
    fun shiftClickPicksARangeAndTheMenuClosesThem() {
        val c = seeded()
        val space = c.currentSpace()
        val order = c.visibleTabOrder(space.id)
        val pinsCount = c.pins(space.id).size
        // Three rows in a row below the pins.
        val first = order[pinsCount]
        val third = order[pinsCount + 2]
        compose.runOnUiThread { c.select(first) }
        compose.setContent { BrowserScreen(c) }
        clickWith(androidx.compose.ui.input.key.Key.ShiftLeft, c.store.current.tab(third)!!.displayTitle)
        org.junit.Assert.assertEquals(order.subList(pinsCount, pinsCount + 3).toSet(), c.multiSelection)
        // Esc lets go of them; a plain click does too.
        compose.runOnUiThread { c.clearMultiSelection() }
        clickWith(androidx.compose.ui.input.key.Key.ShiftLeft, c.store.current.tab(third)!!.displayTitle)
        org.junit.Assert.assertEquals(3, c.multiSelection.size)
        val picked = c.multiSelection
        compose.onAllNodesWithContentDescription(c.store.current.tab(third)!!.displayTitle).onFirst().performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Delete 3 Tabs").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertTrue(picked.none { c.store.current.tab(it) != null })
    }

    @Test
    fun spaceMenuDeletesASpaceAfterAsking() {
        val c = seeded()
        val work = c.store.current.orderedSpaces().first { it.name == "Work" }
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().performMouseInput { rightClick(switcherSegment("Work").center) }
        compose.waitForIdle()
        compose.onNodeWithText("Delete Space…").performClick()
        compose.waitForIdle()
        // Asks first; Cancel keeps it.
        compose.onNodeWithText("Delete “Work”?").assertExists()
        compose.onRoot().captureRoboImage("screenshots/wide-delete-space.png")
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertNotNull(c.store.current.space(work.id))
        compose.onRoot().performMouseInput { rightClick(switcherSegment("Work").center) }
        compose.waitForIdle()
        compose.onNodeWithText("Delete Space…").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Delete Space").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.store.current.space(work.id))
        // The last Space can't be deleted: no entry.
        val last = c.store.current.orderedSpaces().first { !it.isPrivate }
        compose.onRoot().performMouseInput { rightClick(switcherSegment(last.name).center) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Delete Space…").assertCountEquals(0)
    }

    @Test
    fun studioDeletesASpaceAfterAsking() {
        val c = seeded()
        val work = c.store.current.orderedSpaces().first { it.name == "Work" }
        c.studioSpaceId = work.id
        compose.setContent { BrowserScreen(c) }
        // On the first (Appearance) tab, not hidden under Privacy.
        compose.onNodeWithText("Delete Space…").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Delete “Work”?").assertExists()
        compose.onNodeWithText("Delete Space").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.store.current.space(work.id))
        org.junit.Assert.assertNull(c.studioSpaceId)
    }

    @Test
    fun ctrlWOnAPinnedTabResetsItAndStaysOnIt() {
        val c = seeded()
        val space = c.currentSpace()
        val pin = c.store.current.tabsIn(space.id).first { it.title == "GitHub" }
        compose.runOnUiThread { c.select(pin.id) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { c.store.updateTab(pin.id) { it.copy(url = "https://github.com/notifications") } }
        // Ctrl+W (Shortcuts → closeFocused).
        compose.runOnUiThread { c.closeFocused() }
        compose.waitForIdle()
        org.junit.Assert.assertEquals("still on the pin", pin.id, c.selectedTabId(space.id))
        org.junit.Assert.assertEquals("https://github.com", c.store.current.tab(pin.id)!!.url)
        org.junit.Assert.assertEquals("https://github.com", c.engine.session(pin.id).url)
        // An ordinary tab still closes.
        val verge = c.store.current.tabs.first { it.title == "The Verge" }
        compose.runOnUiThread { c.select(verge.id); c.closeFocused() }
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.store.current.tab(verge.id))
    }

    @Test
    fun settingsSpacesEditsAndDeletesSpaces() {
        val c = seeded()
        val strata = ApplicationProvider.getApplicationContext<StrataApp>()
        val work = c.store.current.orderedSpaces().first { it.name == "Work" }
        compose.setContent {
            app.strata.browser.ui.theme.StrataTheme(strata.settings.current) {
                app.strata.browser.ui.settings.SettingsRoot(strata, app.strata.browser.ui.settings.Page.SPACES) {}
            }
        }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("screenshots/settings-spaces.png")
        // The list keeps a gap above it, like titled sections.
        val firstRow = compose.onAllNodesWithContentDescription("Edit Personal").onFirst().fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("top gap ${firstRow.top}", firstRow.top >= 18f)
        compose.onAllNodesWithContentDescription("Edit Work").onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Done").assertExists()
        compose.onNodeWithText("Done").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Delete Work").onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Delete “Work”?").assertExists()
        compose.onNodeWithText("Delete Space").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.store.current.space(work.id))
    }

    @Test
    fun compactTabSheetFollowsTheFingerBothWays() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun sheetTop() = compose.onNodeWithTag("tab-sheet").fetchSemanticsNode().boundsInRoot.top
        // The address capsule sits right of the Back button.
        val back = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
        val capsule = androidx.compose.ui.geometry.Offset(back.right + 120f, back.center.y)
        // Up from the address bar, still holding: the sheet is part-way up, under the finger.
        compose.onRoot().performTouchInput {
            down(capsule)
            repeat(15) { moveBy(androidx.compose.ui.geometry.Offset(0f, -20f), delayMillis = 40) }
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals("sheet follows the finger", 891f - 300f, sheetTop(), 24f)
        compose.onRoot().performTouchInput { up() }
        compose.waitForIdle()
        org.junit.Assert.assertTrue(c.tabViewer)
        org.junit.Assert.assertEquals(0f, sheetTop(), 2f)
        compose.onRoot().captureRoboImage("screenshots/compact-tab-sheet.png")
        // Down from the top of the sheet, slowly and less than a quarter: springs back open.
        compose.onRoot().performTouchInput { down(androidx.compose.ui.geometry.Offset(205f, 40f)) }
        val tops = mutableListOf<Float>()
        repeat(5) {
            compose.onRoot().performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(0f, 30f), delayMillis = 100) }
            compose.waitForIdle()
            tops += sheetTop()
        }
        // 1:1 with the finger once past the touch slop (the test harness holds back the last move).
        org.junit.Assert.assertEquals("$tops", 30f, tops[2] - tops[1], 2f)
        org.junit.Assert.assertEquals("$tops", 30f, tops[3] - tops[2], 2f)
        compose.onRoot().performTouchInput { up() }
        compose.waitForIdle()
        org.junit.Assert.assertTrue(c.tabViewer)
        org.junit.Assert.assertEquals(0f, sheetTop(), 2f)
        // Further down: closes and slides away.
        compose.onRoot().performTouchInput {
            down(androidx.compose.ui.geometry.Offset(205f, 40f))
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(0f, 40f), delayMillis = 100) }
            up()
        }
        compose.waitForIdle()
        org.junit.Assert.assertFalse(c.tabViewer)
        compose.onAllNodesWithTag("tab-sheet").assertCountEquals(0)
        // The Tabs button slides it up; pulling the tab list down past its top closes it.
        compose.onNodeWithContentDescription("Tabs").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(0f, sheetTop(), 2f)
        compose.onRoot().performTouchInput {
            down(androidx.compose.ui.geometry.Offset(205f, 520f))
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(0f, 40f), delayMillis = 100) }
            up()
        }
        compose.waitForIdle()
        org.junit.Assert.assertFalse(c.tabViewer)
        // Back slides it down too.
        compose.onNodeWithContentDescription("Tabs").performClick()
        compose.waitForIdle()
        compose.runOnUiThread { c.handleBack() }
        compose.waitForIdle()
        compose.onAllNodesWithTag("tab-sheet").assertCountEquals(0)
    }

    @Test
    fun aBackdropOverAnAndroidViewKeepsTapsFromIt() {
        // How the palette's backdrop sits over the page's WebView.
        var viewTouches = 0
        var backdropTaps = 0
        compose.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { ctx -> android.view.View(ctx).apply { setOnTouchListener { _, _ -> viewTouches++; true } } },
                    modifier = androidx.compose.ui.Modifier.fillMaxSize(),
                )
                androidx.compose.foundation.layout.Box(
                    androidx.compose.ui.Modifier.fillMaxSize().dismissBackdrop { backdropTaps++ },
                )
            }
        }
        compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(200f, 120f)) }
        compose.onRoot().performTouchInput { swipeUp() }
        compose.waitForIdle()
        org.junit.Assert.assertEquals("the view underneath got touches", 0, viewTouches)
        // Both the tap and the swipe close it.
        org.junit.Assert.assertEquals(2, backdropTaps)
    }

    @Test
    fun compactPaletteDragsDownToCloseAndClosesOnAPageTap() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { c.editAddress() }
        compose.waitForIdle()
        fun sheet() = compose.onNodeWithTag("palette-sheet").fetchSemanticsNode().boundsInRoot
        val start = sheet()
        compose.onRoot().captureRoboImage("screenshots/compact-palette.png")
        // A short pull follows the finger and springs back.
        compose.onRoot().performTouchInput {
            down(androidx.compose.ui.geometry.Offset(start.center.x, start.top + 30f))
            repeat(4) { moveBy(androidx.compose.ui.geometry.Offset(0f, 20f), delayMillis = 100) }
        }
        compose.waitForIdle()
        org.junit.Assert.assertTrue("follows: ${sheet().top - start.top}", sheet().top - start.top > 30f)
        compose.onRoot().performTouchInput { up() }
        compose.waitForIdle()
        org.junit.Assert.assertNotNull(c.palette)
        org.junit.Assert.assertEquals(start.top, sheet().top, 2f)
        // A long pull closes it.
        compose.onRoot().performTouchInput {
            down(androidx.compose.ui.geometry.Offset(start.center.x, start.top + 30f))
            repeat(8) { moveBy(androidx.compose.ui.geometry.Offset(0f, start.height / 6f), delayMillis = 100) }
            up()
        }
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.palette)
        // A tap on the page around it closes it too.
        compose.runOnUiThread { c.editAddress() }
        compose.waitForIdle()
        compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(200f, 60f)) }
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.palette)
    }

    @Test
    fun aSheetDraggedClosedNeverComesBackBeforeItLeaves() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { c.editAddress() }
        compose.waitForIdle()
        fun top() = compose.onAllNodesWithTag("palette-sheet").fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.top
        val start = compose.onNodeWithTag("palette-sheet").fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        compose.onRoot().performTouchInput {
            down(androidx.compose.ui.geometry.Offset(start.center.x, start.top + 30f))
            repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(0f, start.height / 6f), delayMillis = 16) }
        }
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        val held = top()!!
        compose.onRoot().performTouchInput { up() }
        // Frame by frame until it's gone: it only ever moves down (it used to jump back to where it
        // opened, then slide away).
        val tops = mutableListOf(held)
        repeat(40) {
            compose.mainClock.advanceTimeByFrame()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            top()?.let { tops += it }
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.palette)
        org.junit.Assert.assertTrue("held at ${held - start.top} below its place", held - start.top > start.height * 0.3f)
        tops.zipWithNext().forEach { (a, b) -> org.junit.Assert.assertTrue("came back up: $tops", b >= a - 1f) }
        // Opened again, it is back in place.
        compose.runOnUiThread { c.editAddress() }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(start.top, top()!!, 2f)
    }

    @Test
    fun holdingATabOpensItsMenuBeforeLifting() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val row = compose.onAllNodesWithText("Android — Wikipedia").onFirst().fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput { down(row) }
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        // Still holding: the menu is already open.
        compose.onNodeWithText("Mute Tab").assertExists()
        // The menu is a popup (a second root): lift the finger on the window it went down in.
        compose.onAllNodes(androidx.compose.ui.test.isRoot()).onFirst().performTouchInput { up() }
        compose.waitForIdle()
        compose.onNodeWithText("Mute Tab").assertExists()
        compose.onNodeWithText("Mute Tab").performClick()
        compose.waitForIdle()
        // Holding and then moving closes the menu and drags instead.
        compose.onRoot().performTouchInput { down(row) }
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        compose.onNodeWithText("Unmute Tab").assertExists()
        compose.onAllNodes(androidx.compose.ui.test.isRoot()).onFirst().performTouchInput {
            repeat(4) { moveBy(androidx.compose.ui.geometry.Offset(0f, 15f), delayMillis = 50) }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("Unmute Tab").assertCountEquals(0)
        compose.onAllNodes(androidx.compose.ui.test.isRoot()).onFirst().performTouchInput { up() }
        compose.waitForIdle()
    }

    @Test
    fun mediaBarsSwipeAndStayUntilTheirTabsClose() {
        val c = seeded()
        val titles = listOf("The Verge", "Coroutines | Kotlin Documentation", "Android — Wikipedia")
        val tabs = titles.map { t -> c.store.current.tabs.first { it.title == t } }
        // Three tabs played with sound (newest first); the first is paused now.
        tabs.forEachIndexed { i, tab ->
            c.engine.session(tab.id).media = app.strata.browser.engine.MediaState(has = true, playing = i > 0, muted = false, title = "Video ${i + 1}")
        }
        c.engine.nowPlaying = tabs.map { it.id }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        // One bar at a time, the newest; dots say where it is.
        compose.onNodeWithText("Video 1").assertExists()
        compose.onAllNodesWithText("Video 2").assertCountEquals(0)
        compose.onNodeWithContentDescription("Media 1 of 3").assertExists()
        val bars = compose.onNodeWithTag("media-bars")
        val height = bars.fetchSemanticsNode().boundsInRoot.height
        compose.onRoot().captureRoboImage("screenshots/wide-media-bars.png")
        // Swipe to the next one.
        bars.performTouchInput { swipeLeft(startX = right - 10f, endX = left + 10f, durationMillis = 200) }
        compose.waitForIdle()
        compose.onNodeWithText("Video 2").assertExists()
        compose.onNodeWithContentDescription("Media 2 of 3").assertExists()
        org.junit.Assert.assertEquals("still one bar high", height, bars.fetchSemanticsNode().boundsInRoot.height, 1f)
        bars.performTouchInput { swipeLeft(startX = right - 10f, endX = left + 10f, durationMillis = 200) }
        compose.waitForIdle()
        compose.onNodeWithText("Video 3").assertExists()
        // Each bar closes on its own: the one before takes its place.
        compose.onAllNodesWithContentDescription("Close media bar").onFirst().performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(listOf(tabs[0].id, tabs[1].id), c.engine.nowPlaying)
        compose.onAllNodesWithText("Video 3").assertCountEquals(0)
        compose.onNodeWithContentDescription("Media 2 of 2").assertExists()
        compose.onNodeWithText("Video 2").assertExists()
        // Closing a tab removes its bar; with one left there are no dots.
        compose.runOnUiThread { c.close(tabs[1].id) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Video 2").assertCountEquals(0)
        compose.onNodeWithText("Video 1").assertExists()
        compose.onAllNodesWithContentDescription("Media 1 of 1").assertCountEquals(0)
        org.junit.Assert.assertEquals(listOf(tabs[0].id), c.engine.nowPlaying)
        // A tab that starts playing comes first and is shown.
        compose.runOnUiThread { c.engine.nowPlaying = listOf(tabs[2].id, tabs[0].id) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Media 1 of 2").assertExists()
    }

    @Test
    fun closingTabsInTheCompactTabViewerKeepsItOpen() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        val first = c.orderedTabs().first { it.kind == TabKind.TEMP }
        compose.runOnUiThread { c.select(first.id); c.tabViewer = true }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val temps = { c.store.current.tabsIn(c.currentSpace().id).count { it.kind == TabKind.TEMP } }
        val before = temps()
        // Close the shown tab, then the next (a Split View card), with their X buttons: the viewer stays
        // open each time.
        repeat(2) { i ->
            compose.onAllNodesWithContentDescription("Close tab").onFirst().performClick()
            compose.waitForIdle()
            org.junit.Assert.assertEquals(before - i - 1, temps())
            org.junit.Assert.assertTrue("the tab viewer stays open after closing tab ${i + 1}", c.tabViewer)
            compose.onNodeWithTag("tab-sheet").assertExists()
        }
        org.junit.Assert.assertNotEquals("the next tab is shown", first.id, c.selectedTabId())
        // Picking a tab still puts it away.
        val pick = c.orderedTabs().first { it.kind == TabKind.TEMP && it.id != c.selectedTabId() }
        compose.onAllNodesWithContentDescription(pick.displayTitle).onFirst().performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(pick.id, c.selectedTabId())
        org.junit.Assert.assertFalse(c.tabViewer)
    }

    @Test
    fun compactTabSheetShowsOneMediaBar() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        val tabs = c.store.current.tabs.filter { it.spaceId == c.currentSpace().id }.take(3)
        tabs.forEachIndexed { i, tab ->
            c.engine.session(tab.id).media = app.strata.browser.engine.MediaState(has = true, playing = true, muted = false, title = "Video ${i + 1}")
        }
        c.engine.nowPlaying = tabs.map { it.id }
        c.tabViewer = true
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithText("Video 1").assertExists()
        compose.onAllNodesWithText("Video 2").assertCountEquals(0)
        compose.onNodeWithContentDescription("Media 1 of 3").assertExists()
        compose.onRoot().captureRoboImage("screenshots/compact-media-bar.png")
    }

    @Test
    fun splitViewPanesRearrangeByDraggingTheirGrip() {
        val c = seeded()
        val a = c.store.current.tabs.first { it.title.startsWith("Jetpack Compose") }
        val group = c.store.current.split(a.splitGroupId)!!
        compose.runOnUiThread { c.select(a.id) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val grips = compose.onAllNodesWithContentDescription("Move pane").fetchSemanticsNodes().map { it.boundsInRoot }
        org.junit.Assert.assertEquals(2, grips.size)
        compose.onRoot().captureRoboImage("screenshots/wide-split-grips.png")
        // Drag the left pane past the right one.
        val from = grips[0].center
        compose.onRoot().performMouseInput {
            moveTo(from)
            press()
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset((grips[1].center.x - from.x) / 10f, 0f)) }
            release()
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(group.tabIds.reversed(), c.store.current.split(group.id)!!.tabIds)
    }

    @Test
    fun splitViewTabsRearrangeInTheSidebar() {
        val c = seeded()
        val a = c.store.current.tabs.first { it.title.startsWith("Jetpack Compose") }
        val group = c.store.current.split(a.splitGroupId)!!
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val first = c.store.current.tab(group.tabIds[0])!!
        val second = c.store.current.tab(group.tabIds[1])!!
        compose.onAllNodesWithText(first.displayTitle).onFirst().performScrollTo()
        compose.waitForIdle()
        val top = compose.onAllNodesWithContentDescription(first.displayTitle).onFirst().fetchSemanticsNode().boundsInRoot
        val below = compose.onAllNodesWithContentDescription(second.displayTitle).onFirst().fetchSemanticsNode().boundsInRoot
        val travel = below.center.y - top.center.y + 6f
        compose.onRoot().performMouseInput {
            moveTo(top.center)
            press()
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(0f, travel / 10f)) }
        }
        compose.waitForIdle()
        // Mid-drag the row sits exactly under the pointer (it once moved at a fraction of its speed).
        val mid = compose.onAllNodesWithContentDescription(first.displayTitle).onFirst().fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertEquals(top.top + travel, mid.top, 3f)
        compose.onRoot().performMouseInput { release() }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(group.tabIds.reversed(), c.store.current.split(group.id)!!.tabIds)
    }

    @Test
    fun splitViewLayoutsGridAndTopToBottom() {
        val c = seeded()
        val split = c.store.current.splits.first()
        val extra = c.store.current.tabs.first { it.title == "The Verge" }
        val more = c.store.current.tabs.first { it.title.startsWith("Coroutines") }
        // Three tabs open as a grid (two on top, one below), as in Zen.
        compose.runOnUiThread {
            val g = c.store.createSplit(split.tabIds + extra.id)!!
            c.select(g.tabIds.first())
        }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val group = c.store.current.split(c.store.current.tab(extra.id)!!.splitGroupId)!!
        org.junit.Assert.assertEquals(app.strata.browser.model.SplitLayout.GRID, group.layout)
        fun grips() = compose.onAllNodesWithContentDescription("Move pane").fetchSemanticsNodes().map { it.boundsInRoot }
        var g = grips()
        org.junit.Assert.assertEquals(3, g.size)
        org.junit.Assert.assertEquals("two on top", g[0].top, g[1].top, 1f)
        org.junit.Assert.assertTrue("one below", g[2].top > g[0].top + 100f)
        compose.onRoot().captureRoboImage("screenshots/wide-split-grid.png")
        // Dragging the bottom pane onto the middle of the top-left one swaps them.
        val middle = androidx.compose.ui.geometry.Offset(g[0].center.x, g[0].center.y + 200f)
        compose.onRoot().performMouseInput {
            moveTo(g[2].center); press()
            repeat(10) { moveBy((middle - g[2].center) / 10f) }
            release()
        }
        compose.waitForIdle()
        val swapped = c.store.current.split(group.id)!!.tabIds
        org.junit.Assert.assertEquals(listOf(group.tabIds[2], group.tabIds[1], group.tabIds[0]), swapped)
        // Stacked from the split's layout menu (on the focused pane, and in the sidebar).
        compose.onAllNodesWithContentDescription("Split layout").onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Stacked").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(app.strata.browser.model.SplitLayout.ROWS, c.store.current.split(group.id)!!.layout)
        g = grips()
        org.junit.Assert.assertEquals(g[0].left, g[1].left, 1f)
        org.junit.Assert.assertTrue(g[1].top > g[0].top && g[2].top > g[1].top)
        compose.onRoot().captureRoboImage("screenshots/wide-split-rows.png")
        // Four tabs make a 2x2 grid.
        compose.runOnUiThread { c.store.addToSplit(group.id, more.id); c.store.setSplitLayout(group.id, app.strata.browser.model.SplitLayout.GRID) }
        compose.waitForIdle()
        g = grips()
        org.junit.Assert.assertEquals(4, g.size)
        org.junit.Assert.assertEquals(g[2].top, g[3].top, 1f)
        org.junit.Assert.assertEquals(g[0].left, g[2].left, 1f)
    }

    @Test
    fun splitPanesDockBesideAboveOrBelowEachOther() {
        val c = seeded()
        val a = c.store.current.tabs.first { it.title.startsWith("Jetpack Compose") }
        val group = c.store.current.split(a.splitGroupId)!!
        compose.runOnUiThread { c.select(a.id) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun grips() = compose.onAllNodesWithContentDescription("Move pane").fetchSemanticsNodes().map { it.boundsInRoot }
        var g = grips()
        org.junit.Assert.assertEquals("side by side", g[0].top, g[1].top, 1f)
        // Drag the right pane's grip onto the bottom edge of the left one, and hold: the lower half lights up.
        val pageBottom = androidx.compose.ui.geometry.Offset(g[0].center.x, 760f)
        compose.onRoot().performMouseInput {
            moveTo(g[1].center); press()
            repeat(12) { moveBy((pageBottom - g[1].center) / 12f); advanceEventTime(16) }
        }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("screenshots/wide-split-dock.png")
        compose.onRoot().performMouseInput { release() }
        compose.waitForIdle()
        g = grips()
        org.junit.Assert.assertEquals("stacked", g[0].left, g[1].left, 1f)
        org.junit.Assert.assertTrue(g[1].top > g[0].top + 100f)
        org.junit.Assert.assertEquals(app.strata.browser.model.SplitLayout.ROWS, c.store.current.split(group.id)!!.layout)
        // And back side by side from the focused pane's layout button.
        compose.onAllNodesWithContentDescription("Split layout").onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Side by Side").performClick()
        compose.waitForIdle()
        g = grips()
        org.junit.Assert.assertEquals(g[0].top, g[1].top, 1f)
        // With a third tab: one beside two stacked (drag onto an edge of a pane in the grid).
        val third = c.store.current.tabs.first { it.title == "The Verge" }
        compose.runOnUiThread { c.store.addToSplit(group.id, third.id); c.store.setSplitLayout(group.id, app.strata.browser.model.SplitLayout.COLUMNS) }
        compose.waitForIdle()
        g = grips()
        org.junit.Assert.assertEquals(3, g.size)
        val belowMiddle = androidx.compose.ui.geometry.Offset(g[1].center.x, 760f)
        compose.onRoot().performMouseInput {
            moveTo(g[2].center); press()
            repeat(12) { moveBy((belowMiddle - g[2].center) / 12f); advanceEventTime(16) }
            release()
        }
        compose.waitForIdle()
        val tree = c.store.current.split(group.id)!!.tree!!
        org.junit.Assert.assertEquals(app.strata.browser.model.SplitLayout.GRID, app.strata.browser.model.SplitTree.kind(tree))
        g = grips()
        org.junit.Assert.assertEquals("the moved pane sits under the middle one", g[1].left, g[2].left, 1f)
        org.junit.Assert.assertTrue(g[2].top > g[1].top + 100f)
        org.junit.Assert.assertTrue("the first keeps the full height", g[0].top < g[2].top)
        compose.onRoot().captureRoboImage("screenshots/wide-split-one-beside-two.png")
        // Every divider resizes: there are two here (columns, and rows on the right).
        org.junit.Assert.assertEquals(1, compose.onAllNodesWithContentDescription("Resize columns").fetchSemanticsNodes().size)
        org.junit.Assert.assertEquals(1, compose.onAllNodesWithContentDescription("Resize rows").fetchSemanticsNodes().size)
    }

    @Test
    fun aSiteThatOnlyWorksOverHttpAsksFirst() {
        val c = seeded()
        val tab = c.store.current.tabs.first { it.title == "The Verge" }
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).error = app.strata.browser.engine.PageError.Insecure("http://old.example/page")
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithText("This site doesn't support a secure connection").assertExists()
        compose.onNodeWithText("old.example couldn't be opened over HTTPS", substring = true).assertExists()
        compose.onNodeWithText("Go back").assertExists()
        compose.onNodeWithText("Continue to http://old.example").assertExists()
        compose.onRoot().captureRoboImage("screenshots/wide-http-only.png")
        // Continuing opens the http:// page and remembers the choice for the site.
        compose.onNodeWithText("Continue to http://old.example").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.engine.session(tab.id).error)
        org.junit.Assert.assertEquals("allow", c.app.history.siteSettings(c.currentSpace().storageId, "old.example")[app.strata.browser.engine.TabEngine.SITE_HTTP])
    }

    @Test
    fun compactPage() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/compact-page.png")
    }

    @Test
    fun aCommittedAddressSwipeNeverShowsTheOldTabAgain() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        val tabs = c.orderedTabs()
        val tab = tabs[tabs.size - 2]
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        val host = app.strata.browser.util.Urls.displayHost(tab.url)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val next = c.neighbourTab(1)!!
        c.engine.session(next.id).url = next.url
        val nextHost = app.strata.browser.util.Urls.displayHost(next.url)
        val capsule = compose.onAllNodesWithText(host, useUnmergedTree = true).onFirst().fetchSemanticsNode().boundsInRoot
        val centre = capsule.left.toInt()
        // Address texts drawn inside the capsule (a text slid out of it has no width left). Each text on
        // its own: the capsule merges its contents into one accessibility node.
        fun shownLefts(t: String) = compose.onAllNodesWithText(t, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }.filter { it.width > 1f }.map { it.left.toInt() }
        compose.mainClock.autoAdvance = false
        compose.onRoot().performTouchInput {
            down(androidx.compose.ui.geometry.Offset(capsule.right - 4f, capsule.center.y))
            repeat(12) { moveBy(androidx.compose.ui.geometry.Offset(-25f, 0f), delayMillis = 16) }
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.onRoot().performTouchInput { up() }
        val frames = mutableListOf<String>()
        repeat(40) { i ->
            compose.mainClock.advanceTimeByFrame()
            // Each frame, the posted work a device would run between frames (store updates reaching composables).
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val old = shownLefts(host)
            frames += "f$i old=$old new=${shownLefts(nextHost)} selected=${c.selectedTabId() == next.id}"
            if (c.selectedTabId() == next.id) {
                org.junit.Assert.assertTrue("the old address came back after the swipe:\n${frames.joinToString("\n")}", old.none { kotlin.math.abs(it - centre) < 40 })
            }
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        org.junit.Assert.assertEquals(next.id, c.selectedTabId())
        org.junit.Assert.assertTrue("${frames.last()}", shownLefts(nextHost).any { kotlin.math.abs(it - centre) < 30 })
    }

    @Test
    fun closingATabShowsThePinItGoesBackTo() {
        val c = seeded()
        val github = c.store.current.tabs.first { it.title == "GitHub" }
        val child = c.store.openTab(c.currentSpace().id, "https://github.com/MarsInsanity/Browser", TabKind.TEMP, title = "Browser repo", openerId = github.id)
        compose.runOnUiThread { c.select(child.id) }
        c.engine.session(child.id).apply { url = child.url; canGoBack = true }
        c.engine.session(github.id).url = github.url
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithText("/MarsInsanity/Browser").assertExists()
        // Closed with its X: the pin that opened it is selected and highlighted, and the address field
        // follows it (it used to keep showing the closed tab).
        val row = compose.onAllNodesWithContentDescription("Browser repo").onFirst().fetchSemanticsNode().boundsInRoot
        compose.onRoot().performMouseInput { moveTo(row.center); advanceEventTime(50) }
        compose.onAllNodesWithContentDescription("Close tab").onFirst().performMouseInput { moveTo(center); advanceEventTime(50); click(center) }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(github.id, c.selectedTabId())
        compose.onAllNodesWithText("/MarsInsanity/Browser").assertCountEquals(0)
        val b = compose.onNodeWithContentDescription("GitHub").fetchSemanticsNode().boundsInRoot
        var inside = 0
        var outside = 0
        compose.runOnUiThread {
            val root = compose.activity.window.decorView
            val img = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
            root.draw(android.graphics.Canvas(img))
            inside = img.getPixel((b.left + 6).toInt(), b.center.y.toInt())
            outside = img.getPixel((b.left - 4).toInt(), b.center.y.toInt())
        }
        val paper = 0xFFFFFDF7.toInt()
        fun ch(c: Int, sh: Int) = (c shr sh) and 255
        val expected = listOf(16, 8, 0).map { sh -> (ch(paper, sh) * 0.8f + ch(outside, sh) * 0.2f).toInt() }
        val actual = listOf(16, 8, 0).map { sh -> ch(inside, sh) }
        org.junit.Assert.assertTrue("pin $actual vs selected $expected", expected.zip(actual).all { (e, a) -> kotlin.math.abs(e - a) <= 10 })
    }
}
