package app.strata.browser

import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.Downloads
import app.strata.browser.engine.MediaState
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.input.Shortcuts
import app.strata.browser.model.SplitLayout
import app.strata.browser.model.SplitNode
import app.strata.browser.model.SplitTree
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.Utility
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.customtab.CustomTabConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** The sidebar, its gestures, Split View and the compact layout, driven through the real window. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class SidebarGestureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    /** A window on its own Space with [titles] as open tabs, top to bottom, the first one selected. */
    private fun window(vararg titles: String): WindowController {
        val space = app.store.createSpace("Gestures", "G", app.store.current.spaces.first().theme)
        val c = WindowController(app, "gesture-window")
        c.switchSpace(space.id)
        titles.forEach { app.store.openTab(space.id, "https://${it.lowercase().replace(' ', '-')}.test/", TabKind.TEMP, title = it, nextToOpener = false, atTop = false) }
        if (titles.isNotEmpty()) c.select(tab(titles[0]).id)
        return c
    }

    private fun tab(title: String): Tab = app.store.current.tabs.first { it.title == title }
    private fun WindowController.titles() = orderedTabs().map { it.title }
    private fun row(title: String): SemanticsNodeInteraction = compose.onAllNodesWithContentDescription(title).onFirst()
    private fun bounds(title: String): Rect = row(title).fetchSemanticsNode().boundsInRoot
    /** The window itself: an open menu or dialog is a root of its own. */
    private fun main(): SemanticsNodeInteraction = compose.onAllNodes(isRoot()).onFirst()
    private fun shown(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun ctrl(code: Int, shift: Boolean = false) =
        KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, KeyEvent.META_CTRL_ON or if (shift) KeyEvent.META_SHIFT_ON else 0)

    // ---- Spaces ------------------------------------------------------------------------------

    @Test
    fun leavingPrivateBrowsingComesBackToTheSpaceItWasOn() {
        val c = window("Kept page")
        val here = c.currentSpace().id
        assertNotEquals("not the first Space", app.store.current.orderedSpaces().first().id, here)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { c.togglePrivate(openStartPage = false) }
        compose.waitForIdle()
        assertTrue(c.isPrivate())
        compose.runOnUiThread { c.togglePrivate() }
        compose.waitForIdle()
        assertEquals(here, c.currentSpace().id)
    }

    @Test
    fun aSpaceMadeWithTheNewSpaceButtonOpens() {
        val c = window("Page")
        val first = app.store.current.orderedSpaces().first().id
        compose.runOnUiThread { c.switchSpace(first) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val before = app.store.current.spaces.map { it.id }.toSet()
        compose.onAllNodesWithContentDescription("New Space").onFirst().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        val made = app.store.current.spaces.single { it.id !in before }
        assertEquals(made.id, c.currentSpace().id)
        assertFalse(c.newSpaceDialog)
    }

    @Test
    fun deletingTheLastSpaceShowsAnotherOneAndNoDialog() {
        val c = window("Page")
        val last = c.currentSpace().id
        assertEquals(last, app.store.current.orderedSpaces().last { !it.isPrivate }.id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { assertTrue(app.deleteSpace(last)) }
        val next = c.currentSpace().id
        compose.waitForIdle()
        assertFalse("New Space opened by itself", c.newSpaceDialog)
        assertEquals(next, c.currentSpace().id)
    }

    // ---- Split View --------------------------------------------------------------------------

    private fun panes(vararg sizes: Float) = SplitNode.Box(false, sizes.indices.map { SplitNode.Pane("p$it") }, sizes.toList())

    @Test
    fun aDividerBesideANarrowPairMovesInsteadOfCrashing() {
        // A pane docked beside a narrow one shares its little space.
        val docked = SplitTree.resize(panes(0.3f, 0.3f, 2.4f), emptyList(), 0, 0.001f) as SplitNode.Box
        assertEquals(0.6f, docked.sizes[0] + docked.sizes[1], 0.001f)
        assertTrue(docked.sizes.all { it > 0f })
        // Both dividers dragged all the way right: the pair is a rounding error short of two minimums.
        val pushed = SplitTree.resize(panes(2.28f, 0.3599999f, 0.36f), emptyList(), 1, 0.001f) as SplitNode.Box
        assertEquals(0.72f, pushed.sizes[1] + pushed.sizes[2], 0.001f)
    }

    @Test
    fun aPaneGripActsOnTheArrangementOnScreen() {
        val c = window("Left page", "Right page")
        val group = app.store.createSplit(listOf(tab("Left page").id, tab("Right page").id))!!
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun grips() = compose.onAllNodesWithContentDescription("Move pane").fetchSemanticsNodes().map { it.boundsInRoot }
        fun drag(from: Offset, to: Offset) {
            compose.onRoot().performMouseInput {
                moveTo(from); press()
                repeat(10) { moveBy((to - from) / 10f) }
                release()
            }
            compose.waitForIdle()
        }
        // The left pane onto the right one's middle: they swap, and it is now the second pane.
        var g = grips()
        drag(g[0].center, Offset(g[1].center.x, 420f))
        assertEquals(group.tabIds.reversed(), app.store.current.split(group.id)!!.tabIds)
        // Stacked, then the same grip again: a swap, still stacked.
        compose.runOnUiThread { app.store.setSplitLayout(group.id, SplitLayout.ROWS) }
        compose.waitForIdle()
        g = grips()
        drag(g[1].center, Offset(g[0].center.x, g[0].center.y + (g[1].top - g[0].top) / 2f))
        val now = app.store.current.split(group.id)!!
        assertEquals(group.tabIds, now.tabIds)
        assertEquals("the layout chosen in between stays", SplitLayout.ROWS, now.layout)
    }

    @Test
    fun aFifthTabLeavesAFullSplitAlone() {
        val c = window("One", "Two", "Three", "Four", "Five")
        val four = listOf("One", "Two", "Three", "Four").map { tab(it).id }
        val group = app.store.createSplit(four)!!
        val before = app.store.current.split(group.id)
        c.splitWith(four[0], tab("Five").id)
        assertEquals(before!!.tabIds, app.store.current.split(group.id)?.tabIds)
        assertEquals(1, app.store.current.splits.count { it.spaceId == c.currentSpace().id })
        assertNull(tab("Five").splitGroupId)
        assertEquals("Split View holds up to four tabs", c.notice?.text)
        // A tab that is already in it is only focused.
        c.splitWith(four[0], four[2])
        assertEquals(four, app.store.current.split(group.id)?.tabIds)
        assertEquals(four[2], c.focusedTabId())
        // A link opened in Split View opens as a normal tab.
        c.open("https://six.test/", OpenIn.SPLIT)
        assertEquals(four, app.store.current.split(group.id)?.tabIds)
        val six = app.store.current.tabs.single { it.url == "https://six.test/" }
        assertNull(six.splitGroupId)
        assertEquals(six.id, c.selectedTabId())
    }

    // ---- Holds, clicks and drags -------------------------------------------------------------

    @Test
    fun holdingATabByItsCloseButtonOnlyOpensTheMenu() {
        val c = window("First page", "Second page")
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val button = compose.onAllNodesWithContentDescription("Close tab").onFirst().fetchSemanticsNode().boundsInRoot.center
        val open = c.titles()
        compose.onRoot().performTouchInput { down(button) }
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        compose.onNodeWithText("Mute Tab").assertExists()
        main().performTouchInput { up() }
        compose.waitForIdle()
        assertEquals("lifting the finger closed the tab", open, c.titles())
        compose.onNodeWithText("Mute Tab").assertExists()
    }

    @Test
    fun holdingAButtonInTheCompactAddressBarOnlyOpensANewTab() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = window("First page")
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val button = bounds("Page actions").center
        compose.onRoot().performTouchInput { down(button) }
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        assertEquals(PaletteMode.NEW_TAB, c.palette)
        main().performTouchInput { up() }
        compose.waitForIdle()
        assertFalse("the button under the finger was pressed too", c.siteControls)
    }

    @Test
    fun rightClickingATabsCloseButtonOpensTheTabsMenu() {
        val c = window("First page", "Second page")
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Close tab").onFirst().performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Duplicate Tab").assertExists()
        assertEquals(listOf("First page", "Second page"), c.titles())
    }

    @Test
    fun aDragTheSystemCancelsChangesNothing() {
        val c = window("One", "Two", "Three", "Four")
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val order = c.titles()
        val from = bounds("One").center
        compose.onRoot().performTouchInput { down(from); advanceEventTime(800); repeat(4) { moveBy(Offset(0f, 10f), delayMillis = 16) } }
        compose.waitForIdle()
        // Over the last tab's lower edge (the list moved down when the drag began, to offer the pins).
        val to = bounds("Four").let { Offset(it.center.x, it.bottom - 4f) }
        compose.onRoot().performTouchInput { moveTo(to) }
        compose.waitForIdle()
        compose.onRoot().performTouchInput { cancel() }
        compose.waitForIdle()
        assertEquals(order, c.titles())
        assertTrue("filed into a folder", app.store.current.folders.none { it.spaceId == c.currentSpace().id })
    }

    @Test
    fun aDraggedTabWhoseSidebarGoesAwayStaysWhereItWas() {
        val c = window("One", "Two", "Three", "Four")
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val order = c.titles()
        val from = bounds("One").center
        compose.onRoot().performMouseInput { moveTo(from); press(); repeat(4) { moveBy(Offset(0f, 10f)) } }
        compose.waitForIdle()
        val to = bounds("Four").let { Offset(it.center.x, it.bottom - 4f) }
        compose.onRoot().performMouseInput { moveTo(to) }
        compose.waitForIdle()
        compose.runOnUiThread { c.toggleSidebar() }
        compose.waitForIdle()
        compose.onRoot().performMouseInput { release() }
        compose.waitForIdle()
        assertEquals(order, c.titles())
    }

    /** What Android's touchpad driver sends: a finger's pointer from a mouse source, with the button it clicked. */
    private fun trackpad(action: Int, at: Offset, time: Long, buttons: Int = MotionEvent.BUTTON_PRIMARY) {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = at.x; y = at.y; pressure = 1f; size = 1f })
        val down = 10_000L
        val e = MotionEvent.obtain(down, down + time, action, 1, props, coords, 0, buttons, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0)
        compose.runOnUiThread { compose.activity.window.decorView.dispatchTouchEvent(e) }
        compose.waitForIdle()
    }

    @Test
    fun pressingATabWithTheTrackpadAndMovingDragsIt() {
        val c = window("One", "Two", "Three", "Four")
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val from = row("One").fetchSemanticsNode().boundsInWindow.center
        trackpad(MotionEvent.ACTION_DOWN, from, 0)
        repeat(4) { trackpad(MotionEvent.ACTION_MOVE, from + Offset(0f, 10f * (it + 1)), 16L * (it + 1)) }
        val to = row("Three").fetchSemanticsNode().boundsInWindow.let { Offset(it.center.x, it.bottom - 4f) }
        trackpad(MotionEvent.ACTION_MOVE, to, 100)
        trackpad(MotionEvent.ACTION_UP, to, 200, buttons = 0)
        assertEquals(listOf("Two", "Three", "One", "Four"), c.titles())
    }

    @Test
    fun clickingTheSpeakerBadgeWithTheTrackpadMutesTheTab() {
        val c = window("Quiet page", "Radio")
        val radio = tab("Radio")
        app.engine.session(radio.id).media = MediaState(has = true, playing = true, muted = false)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val badge = compose.onNodeWithContentDescription("Mute tab", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        fun click(at: Offset) {
            trackpad(MotionEvent.ACTION_DOWN, at, 0)
            trackpad(MotionEvent.ACTION_UP, at, 60, buttons = 0)
        }
        click(badge.center)
        assertTrue(app.engine.session(radio.id).audioMuted)
        assertNotEquals("the click went to the row", radio.id, c.selectedTabId())
        // Beside the 13dp badge, within the 48dp Compose widens it to: the row's.
        click(Offset(badge.right + 10f, badge.center.y))
        assertTrue(app.engine.session(radio.id).audioMuted)
        assertEquals(radio.id, c.selectedTabId())
    }

    // ---- The sidebar revealed by hovering ----------------------------------------------------

    private fun hoverRevealed(c: WindowController) {
        app.store.updateWindow(c.windowId) { it.copy(sidebarVisible = false) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { c.showFloatingSidebar(sticky = false) }
        compose.waitForIdle()
    }

    @Test
    fun aTabDraggedOutOfARevealedSidebarIsDroppedOnlyWhenLetGo() {
        val c = window("On screen", "Beside it")
        hoverRevealed(c)
        val from = bounds("Beside it").center
        compose.onRoot().performMouseInput {
            moveTo(from); press()
            repeat(10) { moveBy(Offset(40f, 0f), delayMillis = 16) }
        }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        assertTrue("the sidebar left with the drag still going", c.floatingSidebar)
        assertNull("dropped while the button was still down", tab("Beside it").splitGroupId)
        assertTrue(c.splitDropHint)
        compose.onRoot().performMouseInput { release() }
        compose.waitForIdle()
        assertNotNull(tab("Beside it").splitGroupId)
        assertEquals(tab("On screen").splitGroupId, tab("Beside it").splitGroupId)
        assertFalse("the pointer is over the page: the sidebar goes", c.floatingSidebar)
    }

    @Test
    fun aMenuOpenedInARevealedSidebarKeepsIt() {
        val c = window("On screen", "Other page")
        hoverRevealed(c)
        val at = bounds("Other page").center
        compose.onRoot().performMouseInput { moveTo(at); rightClick(at) }
        compose.waitForIdle()
        compose.onNodeWithText("Mute Tab").assertExists()
        // On its way to the menu, a window of its own, the pointer leaves the card.
        main().performMouseInput { moveTo(at + Offset(2f, 0f)); moveTo(Offset(700f, 400f)) }
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        assertTrue("the sidebar left, and its menu with it", c.floatingSidebar)
        // An entry picked with the pointer back over the card: the menu goes, the sidebar stays.
        main().performMouseInput { moveTo(at) }
        compose.onNodeWithText("Mute Tab").performClick()
        compose.waitForIdle()
        assertTrue(app.engine.session(tab("Other page").id).audioMuted)
        assertTrue(c.floatingSidebar)
        // Picked with the pointer over the page: both go.
        compose.onRoot().performMouseInput { rightClick(at) }
        compose.waitForIdle()
        main().performMouseInput { moveTo(at + Offset(2f, 0f)); moveTo(Offset(700f, 400f)) }
        compose.waitForIdle()
        assertTrue(c.floatingSidebar)
        compose.onNodeWithText("Unmute Tab").performClick()
        compose.waitForIdle()
        compose.onRoot().performMouseInput { moveTo(Offset(700f, 420f)) }
        compose.waitForIdle()
        assertFalse(c.floatingSidebar)
    }

    // ---- Archive, History, Downloads ---------------------------------------------------------

    @Test
    fun listsOpenWithTheSidebarHidden() {
        val c = window("Page")
        app.store.updateWindow(c.windowId) { it.copy(sidebarVisible = false) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { assertTrue(Shortcuts.handle(c, ctrl(KeyEvent.KEYCODE_Y))) }
        compose.waitForIdle()
        assertTrue(shown("Search History…"))
        // A tap on the page puts the sidebar and the list away: the next Back and Escape aren't the list's.
        compose.onRoot().performTouchInput { down(Offset(900f, 400f)); up() }
        compose.waitForIdle()
        assertFalse(shown("Search History…"))
        assertNull(c.utility)
        // A download's notice, there because no button shows where it went.
        compose.runOnUiThread { c.onDownloadStarted(Downloads.Started("photo.jpg", "image/jpeg", null)) }
        compose.waitForIdle()
        compose.onNodeWithText("Show").performClick()
        compose.waitForIdle()
        assertTrue(shown("Search Downloads…"))
    }

    @Test
    fun aListHiddenWithTheSidebarDoesntTakeEscape() {
        val c = window("Page")
        compose.setContent { BrowserScreen(c) }
        compose.runOnUiThread { c.utility = Utility.HISTORY; c.toggleSidebar() }
        compose.waitForIdle()
        assertFalse(shown("Search History…"))
        compose.runOnUiThread {
            assertFalse(Shortcuts.handle(c, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0)))
            assertFalse(c.handleBack())
        }
    }

    @Test
    fun aCustomTabsDownloadNoticeOffersNoListItCantShow() {
        val c = window("Page")
        c.customTab = CustomTabConfig()
        compose.runOnUiThread { c.onDownloadStarted(Downloads.Started("photo.jpg", "image/jpeg", null)) }
        assertEquals("Downloading photo.jpg", c.notice?.text)
        assertNull(c.notice?.action)
        compose.runOnUiThread { Shortcuts.handle(c, ctrl(KeyEvent.KEYCODE_J, shift = true)) }
        assertNull(c.utility)
    }

    @Test
    fun compactListsOpenInTheTabViewerAndGoWithIt() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = window("Page")
        app.history.recordVisit(c.currentSpace().storageId, "https://visited.test/", "Visited page")
        app.history.awaitWrites()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { Shortcuts.handle(c, ctrl(KeyEvent.KEYCODE_Y)) }
        compose.waitForIdle()
        compose.waitUntil(5_000) { shown("Visited page") }
        compose.onNodeWithText("Visited page").performClick()
        compose.waitForIdle()
        assertFalse(c.tabViewer)
        assertEquals("https://visited.test/", app.store.current.tab(c.selectedTabId())!!.url)
        assertNull("the list closed with the viewer", c.utility)
        // Tabs shows the tabs again.
        compose.onNodeWithContentDescription("Tabs").performClick()
        compose.waitForIdle()
        assertFalse(shown("Search History…"))
        compose.onAllNodesWithContentDescription("New Tab").onFirst().assertExists()
    }

    @Test
    fun aDownloadSeenArrivingInTheOpenListLeavesNoBadge() {
        val c = window("Page")
        compose.setContent { BrowserScreen(c) }
        compose.runOnUiThread { c.utility = Utility.DOWNLOADS }
        compose.waitForIdle()
        fun download() {
            compose.mainClock.autoAdvance = false
            compose.runOnUiThread { c.onDownloadStarted(Downloads.Started("report.pdf", "application/pdf", null)) }
            repeat(7) { compose.mainClock.advanceTimeBy(64); compose.waitForIdle() }
            assertEquals(1, c.downloadFlights.size)
            compose.mainClock.advanceTimeBy(1500)
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            assertEquals("landed", 0, c.downloadFlights.size)
        }
        download()
        assertEquals(0, c.newDownloads)
        // With the list closed it counts, as before.
        compose.runOnUiThread { c.utility = null }
        compose.waitForIdle()
        download()
        assertEquals(1, c.newDownloads)
    }

    // ---- Compact layout ----------------------------------------------------------------------

    @Test
    fun backLeavesTheAppFromATabsFirstPageInCompact() {
        val c = window("Opened from another app")
        c.compact = true
        c.phoneSized = true
        assertFalse(c.handleBack())
        assertFalse(c.tabViewer)
        // With the viewer open, Back still closes it.
        c.tabViewer = true
        assertTrue(c.handleBack())
        assertFalse(c.tabViewer)
    }

    @Test
    fun twoQuickSwipesOnTheAddressBarMoveTwoTabs() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = window("One", "Two", "Three", "Four")
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val capsule = bounds("Page actions").let { Offset(it.right + 150f, it.center.y) }
        fun flick() = compose.onRoot().performTouchInput {
            down(capsule)
            repeat(6) { moveBy(Offset(-24f, 0f), delayMillis = 12) }
            up()
        }
        compose.mainClock.autoAdvance = false
        flick()
        repeat(6) { compose.mainClock.advanceTimeByFrame() }
        assertEquals("still sliding", tab("One").id, c.selectedTabId())
        flick()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("Three", app.store.current.tab(c.selectedTabId())?.title)
    }

    @Test
    fun aMouseWheelAtTheTopOfTheTabListLeavesTheSheetInPlace() {
        RuntimeEnvironment.setQualifiers("w411dp-h500dp-port")
        val c = window(*Array(24) { "Page $it" })
        c.tabViewer = true
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun top() = compose.onNodeWithTag("tab-sheet").fetchSemanticsNode().boundsInRoot.top
        assertEquals(0f, top(), 1f)
        compose.onRoot().performMouseInput { moveTo(Offset(200f, 300f)); repeat(4) { scroll(1f); advanceEventTime(200) } }
        compose.waitForIdle()
        assertTrue("the list scrolled", bounds("Page 5").top < 300f)
        repeat(10) { compose.onRoot().performMouseInput { scroll(-1.3f); advanceEventTime(200) }; compose.waitForIdle() }
        assertEquals("the sheet slid down with the wheel", 0f, top(), 1f)
        compose.runOnUiThread { c.select(tab("Page 3").id) }
        compose.waitForIdle()
        compose.onAllNodesWithTag("tab-sheet").assertCountEquals(0)
    }

    @Test
    fun aMouseWheelLeavesTheCompactPaletteInPlace() {
        RuntimeEnvironment.setQualifiers("w411dp-h500dp-port")
        val c = window(*Array(24) { "Page $it" })
        c.paletteText = "page"
        c.palette = PaletteMode.EDIT
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun top() = compose.onNodeWithTag("palette-sheet").fetchSemanticsNode().boundsInRoot
        compose.waitUntil(5_000) { top().height > 250f }
        compose.waitForIdle()
        val at = top()
        compose.onRoot().performMouseInput { moveTo(Offset(at.center.x, at.bottom - 60f)); repeat(4) { scroll(1f); advanceEventTime(200) } }
        compose.waitForIdle()
        repeat(10) { compose.onRoot().performMouseInput { scroll(-1.3f); advanceEventTime(200) }; compose.waitForIdle() }
        assertEquals(at.top, top().top, 1f)
    }

    @Test
    fun swipingTowardsAPrivateTabFetchesNoIconForIt() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        // Unit tests never fetch icons: allowed here, for addresses on this machine where nothing answers.
        fun <T> field(name: String) = app.favicons.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field<Boolean>("offline").setBoolean(app.favicons, false)
        @Suppress("UNCHECKED_CAST") val fetched = field<Set<String>>("fetchedHosts").get(app.favicons) as Set<String>
        val c = window("Shown page")
        app.store.openTab(c.currentSpace().id, "https://127.0.0.1:9/", TabKind.TEMP, title = "Normal neighbour", nextToOpener = false, atTop = false)
        val space = app.privateSpace()
        app.unlock(space)
        val shown = app.store.openTab(space.id, "https://shown.test/", TabKind.TEMP, title = "Private page", nextToOpener = false, atTop = false)
        app.store.openTab(space.id, "https://localhost:9/", TabKind.TEMP, title = "Private neighbour", nextToOpener = false, atTop = false)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun towardsTheNext(title: String) {
            val capsule = bounds("Page actions").let { Offset(it.right + 150f, it.center.y) }
            compose.onRoot().performTouchInput { down(capsule); repeat(5) { moveBy(Offset(-20f, 0f), delayMillis = 40) } }
            compose.waitForIdle()
            assertTrue(shown(title))
            compose.onRoot().performTouchInput { repeat(5) { moveBy(Offset(19f, 0f), delayMillis = 60) }; up() }
            compose.waitForIdle()
        }
        towardsTheNext("Normal neighbour")
        compose.waitUntil(5_000) { "127.0.0.1" in fetched }
        compose.runOnUiThread { c.switchSpace(space.id); c.select(shown.id) }
        compose.waitForIdle()
        towardsTheNext("Private neighbour")
        // The lookups run one after another: a later one having finished, the private one has too.
        app.favicons.ensureLoaded("https://127.0.0.2:9/", allowNetwork = true)
        compose.waitUntil(5_000) { "127.0.0.2" in fetched }
        assertFalse("$fetched", "localhost" in fetched)
    }

    // ---- The address field and direction -----------------------------------------------------

    private fun pixels(points: List<Offset>): List<Int> {
        var out = emptyList<Int>()
        compose.runOnUiThread {
            val root = compose.activity.window.decorView
            val img = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
            root.draw(android.graphics.Canvas(img))
            out = points.map { img.getPixel(it.x.toInt(), it.y.toInt()) }
        }
        return out
    }

    private fun changed(a: Int, b: Int) = listOf(16, 8, 0).sumOf { abs(((a shr it) and 255) - ((b shr it) and 255)) }

    /** The address field's tint reaches as far as the page has loaded: 30% here. */
    private fun checkLoadingFill(c: WindowController, field: () -> Rect) {
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val r = field()
        // Along its top edge, clear of the text.
        val points = listOf(0.2f, 0.45f, 0.8f).map { Offset(r.left + r.width * it, r.top + 5f) }
        val idle = pixels(points)
        compose.runOnUiThread { c.focusedSession()!!.apply { progress = 30; loading = true } }
        compose.waitForIdle()
        val at30 = pixels(points)
        assertTrue("tinted where it has loaded", changed(idle[0], at30[0]) > 12)
        assertTrue("not beyond", changed(idle[1], at30[1]) <= 6 && changed(idle[2], at30[2]) <= 6)
        compose.runOnUiThread { c.focusedSession()!!.progress = 60 }
        compose.waitForIdle()
        val at60 = pixels(points)
        assertTrue("further on", changed(idle[1], at60[1]) > 12)
        assertTrue(changed(idle[2], at60[2]) <= 6)
        compose.runOnUiThread { c.focusedSession()!!.loading = false }
        compose.waitForIdle()
        assertTrue("gone when done", changed(idle[0], pixels(points)[0]) <= 6)
    }

    @Test
    fun theAddressFieldFillsAsThePageLoads() {
        val c = window("Slow page")
        checkLoadingFill(c) { bounds("Address") }
    }

    @Test
    fun theCompactAddressBarFillsAsThePageLoads() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = window("Slow page")
        // The capsule runs from its Page actions button (8dp in) to Reload (8dp from its end).
        checkLoadingFill(c) {
            val more = bounds("Page actions")
            val reload = compose.onAllNodesWithContentDescription("Reload").fetchSemanticsNodes().ifEmpty { compose.onAllNodesWithContentDescription("Stop").fetchSemanticsNodes() }.first().boundsInRoot
            Rect(more.left - 8f, more.center.y - 25f, reload.right + 8f, more.center.y + 25f)
        }
    }

    @Test
    fun dragsFollowThePointerInARightToLeftLanguage() {
        val c = window("Left page", "Right page")
        app.store.createSplit(listOf(tab("Left page").id, tab("Right page").id))
        compose.setContent { CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { BrowserScreen(c) } }
        compose.waitForIdle()
        // The sidebar's edge, dragged away from the sidebar: wider.
        val field = bounds("Address")
        val onLeft = field.center.x < 640f
        val width = app.settings.current.sidebarWidthDp
        compose.onRoot().performMouseInput {
            moveTo(Offset(if (onLeft) field.right + 4f else field.left - 4f, 420f)); press()
            repeat(6) { moveBy(Offset(if (onLeft) 5f else -5f, 0f)) }
            release()
        }
        compose.waitForIdle()
        assertEquals((width + 30).toFloat(), app.settings.current.sidebarWidthDp.toFloat(), 3f)
        // The divider between two panes goes where it is dragged.
        fun divider() = bounds("Resize columns").center
        val from = divider()
        compose.onRoot().performMouseInput { moveTo(from); press(); repeat(6) { moveBy(Offset(10f, 0f)) }; release() }
        compose.waitForIdle()
        assertEquals(from.x + 60f, divider().x, 4f)
    }

    // ---- Folders -----------------------------------------------------------------------------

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

    @Test
    fun deletingAFolderWithEverythingInItClosesItsPages() {
        val c = window("Outside")
        val space = c.currentSpace()
        val folder = app.store.createFolder(space.id, "Trip")
        val nested = app.store.createFolder(space.id, "Hotels", parentId = folder.id)
        val radio = app.store.openTab(space.id, "https://radio.test/", TabKind.SAVED, title = "Radio", folderId = folder.id)
        val hotel = app.store.openTab(space.id, "https://hotel.test/", TabKind.SAVED, title = "Hotel", folderId = nested.id)
        val host = host("folder-window")
        app.engine.registerHost(host)
        for (t in listOf(radio, hotel)) {
            val box = FrameLayout(app)
            app.engine.attach(t.id, box, host)
            ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
            if (t == radio) app.engine.session(t.id).media = MediaState(has = true, playing = true)
            app.engine.detach(t.id, box)
        }
        assertTrue(app.engine.isLoaded(radio.id) && app.engine.isLoaded(hotel.id))
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        row("Trip").performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Delete Folder…").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Delete Everything").performClick()
        compose.waitForIdle()
        assertNull(app.store.current.tab(radio.id))
        assertTrue(app.store.current.folders.none { it.id == folder.id || it.id == nested.id })
        assertFalse("the radio plays on with no tab", app.engine.isLoaded(radio.id))
        assertFalse(app.engine.isLoaded(hotel.id))
        assertNull(app.engine.peekSession(radio.id))
        app.engine.unregisterHost(host)
    }
}
