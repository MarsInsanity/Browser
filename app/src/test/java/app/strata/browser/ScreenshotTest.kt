package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.WindowController
import com.github.takahirom.roborazzi.captureRoboImage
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
    fun wideSidebar() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-sidebar.png")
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
        compose.onAllNodes(androidx.compose.ui.test.hasScrollToNodeAction())[0]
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
        // The sidebar's "+ New Tab" row and the bottom bar's + button both offer the menu.
        for (i in 0..1) {
            compose.onAllNodesWithContentDescription("New Tab")[i].performTouchInput { longClick() }
            compose.waitForIdle()
            compose.onNodeWithText("New Window").assertExists()
            compose.onNodeWithText("New Private Window").assertExists()
            androidx.test.espresso.Espresso.pressBack()
            compose.waitForIdle()
            compose.onNodeWithText("New Private Window").assertDoesNotExist()
        }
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
        // Forgetting a closed window removes it.
        compose.onAllNodesWithContentDescription("Close window").onFirst().assertExists()
        c.store.removeWindow("other"); c.store.removeWindow("closed")
    }

    @Test
    fun customTab() {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val intent = androidx.browser.customtabs.CustomTabsIntent.Builder()
            .setDefaultColorSchemeParams(androidx.browser.customtabs.CustomTabColorSchemeParams.Builder().setToolbarColor(0xFF1F6FEB.toInt()).build())
            .setShowTitle(true)
            .build().intent.setData(android.net.Uri.parse("https://github.com/explore")).setPackage(app.packageName)
        val activity = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup().get()
        app.engine.session(activity.controller.customTabStack.single()).title = "Explore GitHub"
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        activity.window.decorView.captureRoboImage("screenshots/custom-tab.png")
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
    }

    @Test
    fun darkStartPage() {
        RuntimeEnvironment.setQualifiers("+night")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-start-dark.png")
    }

    @Test
    fun compactTabViewer() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        c.tabViewer = true
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/compact-tabs.png")
    }

    @Test
    fun compactPage() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/compact-page.png")
    }
}
