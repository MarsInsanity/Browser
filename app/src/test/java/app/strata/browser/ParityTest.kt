package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.graphics.luminance
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.PinLayout
import app.strata.browser.engine.BrowserWebView
import app.strata.browser.input.Shortcuts
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.SidebarItem
import app.strata.browser.ui.Utility
import app.strata.browser.ui.command.PaletteItem
import app.strata.browser.ui.command.buildSections
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.settings.Page
import app.strata.browser.ui.settings.SettingsRoot
import app.strata.browser.ui.theme.SpaceColors
import app.strata.browser.ui.theme.SpaceThemes
import app.strata.browser.util.Urls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Behaviour the design reference asks for (docs/crest-parity-spec.md). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class ParityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun movingANestedFolderToSavedTabsKeepsItAndItsTabsInTheSidebar() {
        val store = app.store
        val space = store.createSpace("Folders", "📁", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-folders")
        c.switchSpace(space.id)
        val outer = store.createFolder(space.id, "Outer")
        store.updateFolder(outer.id) { it.copy(saved = false) }
        val inner = store.createFolder(space.id, "Inner", parentId = outer.id)
        store.updateFolder(inner.id) { it.copy(saved = false) }
        val tab = store.openTab(space.id, "https://inner.test/", TabKind.TEMP, title = "Inner page")
        store.moveTab(tab.id, TabKind.TEMP, inner.id)

        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithContentDescription("Inner").performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Move to Saved Tabs").performClick()
        compose.waitForIdle()

        val moved = store.current.folder(inner.id)!!
        assertTrue(moved.saved)
        assertNull("it leaves its parent, which stays in Current", moved.parentId)
        assertEquals(TabKind.SAVED, store.current.tab(tab.id)!!.kind)
        val items = c.sidebarItems(space.id, store.current, false)
        val divider = items.indexOf(SidebarItem.Divider)
        val folderRow = items.indexOfFirst { it is SidebarItem.FolderRow && it.folder.id == inner.id }
        val tabRow = items.indexOfFirst { it is SidebarItem.TabRow && it.tab.id == tab.id }
        assertTrue("folder row above the divider: $items", folderRow in 0 until divider)
        assertTrue("its tab is listed under it", tabRow in folderRow + 1 until divider)
    }

    @Test
    fun resettingAppearanceLeavesPrivacyBlockingAndTabSettingsAlone() {
        app.settings.update {
            it.copy(
                javascript = false, thirdPartyCookies = true, extraLists = listOf("easylist-cookies"), archiveRetentionDays = 7,
                privateSearchEngine = "brave", gettingStartedShown = true,
                cornerRadius = 0, pinLayout = PinLayout.LIST, sidebarWidthDp = 300, showFolderCounts = false,
            )
        }
        compose.setContent { SettingsRoot(app, Page.APPEARANCE) {} }
        compose.onNodeWithText("Reset All Appearance Settings").performScrollTo().performClick()
        compose.waitForIdle()
        // Nothing changes until the reset is confirmed.
        assertEquals(0, app.settings.current.cornerRadius)
        compose.onNodeWithText("Reset").performClick()
        compose.waitForIdle()
        val s = app.settings.current
        assertEquals(10, s.cornerRadius)
        assertEquals(PinLayout.GRID, s.pinLayout)
        assertEquals(240, s.sidebarWidthDp)
        assertTrue(s.showFolderCounts)
        assertEquals(false, s.javascript)
        assertEquals(true, s.thirdPartyCookies)
        assertEquals(listOf("easylist-cookies"), s.extraLists)
        assertEquals(7, s.archiveRetentionDays)
        assertEquals("brave", s.privateSearchEngine)
        assertTrue(s.gettingStartedShown)
    }

    @Test
    fun clearingHistoryOrTheArchiveFromThePanelAsksFirst() {
        val store = app.store
        val space = store.createSpace("Clears", "🧹", store.current.spaces.first().theme)
        val sub = store.createSpace("Clears Sub", "🧽", store.current.spaces.first().theme)
        store.setSharedStorage(sub.id, space.id)
        val c = WindowController(app, "parity-clears")
        c.switchSpace(space.id)
        app.history.recordVisit(space.storageId, "https://kept.test/", "Kept page")
        app.history.archiveTab(Tab(spaceId = space.id, url = "https://archived.test/", title = "Archived page"), space.storageId)
        app.history.awaitWrites()

        c.utility = Utility.HISTORY
        compose.setContent { BrowserScreen(c) }
        // The panels load their rows on a background thread.
        fun awaitText(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        awaitText("Clear History…")
        compose.onNodeWithText("Clear History…", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("This also clears it for Clears Sub", substring = true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        app.history.awaitWrites()
        assertEquals(1, app.history.recent(space.storageId).size)
        awaitText("Clear History…")
        compose.onNodeWithText("Clear History…", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Clear").performClick()
        compose.waitForIdle()
        app.history.awaitWrites()
        assertEquals(0, app.history.recent(space.storageId).size)

        compose.runOnUiThread { c.utility = Utility.ARCHIVE }
        compose.waitForIdle()
        awaitText("Clear Archive…")
        compose.onNodeWithText("Clear Archive…", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitForIdle()
        app.history.awaitWrites()
        assertEquals(1, app.history.archived(space.id).size)
        compose.onNodeWithText("Clear").performClick()
        compose.waitForIdle()
        app.history.awaitWrites()
        assertEquals(0, app.history.archived(space.id).size)
    }

    @Test
    fun clearingWebsiteDataFromTheStudioAsksFirst() {
        val store = app.store
        val space = store.createSpace("Clears", "🧹", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-studio-clear")
        c.switchSpace(space.id)
        app.history.recordVisit(space.storageId, "https://kept.test/", "Kept page")
        c.studioSpaceId = space.id
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Privacy").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Clear Website Data and History…").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Clear website data and history in Clears?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        app.history.awaitWrites()
        assertEquals(1, app.history.recent(space.storageId).size)
    }

    @Test
    fun eachSpaceListsItsOwnDownloads() {
        val store = app.store
        val work = store.createSpace("Office", "💼", store.current.spaces.first().theme)
        val home = store.createSpace("Home", "🏠", store.current.spaces.first().theme)
        val sub = store.createSpace("Home Sub", "🛋", store.current.spaces.first().theme, shareStorageWith = home.id)
        val private = app.privateSpace()
        val h = app.history
        h.recordDownload(8101, "https://work.test/report.pdf", "report.pdf", "application/pdf", work.storageId)
        h.recordDownload(8102, "https://home.test/photo.jpg", "photo.jpg", "image/jpeg", sub.storageId)
        h.recordDownload(8103, "https://private.test/secret.pdf", "secret.pdf", "application/pdf", private.storageId)
        h.awaitWrites()
        assertEquals(listOf(8101L), h.downloadIds(includePrivate = false, storageId = work.storageId))
        // A Sub-Space's downloads show in its group.
        assertEquals(listOf(8102L), h.downloadIds(includePrivate = false, storageId = home.storageId))
        // Private browsing lists only its own session's.
        assertEquals(listOf(8103L), h.downloadIds(includePrivate = true, storageId = private.storageId))
        // Deleting a Space forgets its download records (the files stay).
        assertTrue(app.deleteSpace(work.id))
        h.awaitWrites()
        assertEquals(emptyList<Long>(), h.downloadIds(includePrivate = false, storageId = work.storageId))
        assertTrue(8101L !in h.downloadIds())
    }

    @Test
    fun aTapOnAnUnfocusedSplitCardFocusesItAndReachesThePage() {
        val store = app.store
        val space = store.createSpace("Split", "🪟", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-split")
        c.switchSpace(space.id)
        val a = store.openTab(space.id, "https://left.test/", TabKind.TEMP, title = "Left")
        // A Start Page stands in for the web page (no WebView without a BrowserActivity).
        val b = store.openTab(space.id, Urls.NEW_TAB, TabKind.TEMP)
        c.select(a.id)
        c.splitWith(a.id, b.id)
        val group = store.current.split(store.current.tab(a.id)!!.splitGroupId)!!
        store.focusInSplit(group.id, a.id)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Search or enter address").performClick()
        compose.waitForIdle()
        assertEquals(b.id, c.focusedTabId())
        assertEquals("the page gets the tap too", PaletteMode.NEW_TAB, c.palette)
    }

    @Test
    fun lockingASpaceLocksItsSubSpaces() {
        val store = app.store
        val primary = store.createSpace("Personal", "🔒", store.current.spaces.first().theme)
        val sub = store.createSpace("Shopping", "🛍", store.current.spaces.first().theme, shareStorageWith = primary.id)
        store.updateSpaceSettings(primary.id) { it.copy(lockWithBiometrics = true) }
        assertTrue("a lock set on any member locks the group", app.isLocked(sub))
        val c = WindowController(app, "parity-lock-group")
        c.switchSpace(sub.id)
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Unlock to view your tabs.").assertExists()
        // One profile, one history: unlocking a member unlocks the group.
        compose.runOnUiThread { app.unlock(primary) }
        compose.waitForIdle()
        compose.onNodeWithText("Unlock to view your tabs.").assertDoesNotExist()
    }

    @Test
    fun theStudioLockSwitchLocksAndUnlocksTheWholeGroup() {
        val store = app.store
        val primary = store.createSpace("Personal", "🔒", store.current.spaces.first().theme)
        val sub = store.createSpace("Shopping", "🛍", store.current.spaces.first().theme, shareStorageWith = primary.id)
        store.updateSpaceSettings(primary.id) { it.copy(lockWithBiometrics = true) }
        app.unlock(primary)
        val c = WindowController(app, "parity-lock-studio")
        c.switchSpace(sub.id)
        c.studioSpaceId = sub.id
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Privacy").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Also locks Personal, which shares its sign-ins and history.").assertExists()
        compose.onNode(androidx.compose.ui.test.isToggleable()).assertIsOn().performClick()
        compose.waitForIdle()
        assertTrue(store.current.spaces.filter { it.storageId == primary.storageId }.none { it.settings.lockWithBiometrics })
        assertTrue(!app.lockRequired(primary) && !app.lockRequired(sub))
    }

    @Test
    fun aLockedSpaceStaysHiddenFromOtherSpaces() {
        val store = app.store
        val open = store.createSpace("Open", "📂", store.current.spaces.first().theme)
        val locked = store.createSpace("Vault", "🔐", store.current.spaces.first().theme)
        store.openTab(locked.id, "https://secret.test/inbox", TabKind.TEMP, title = "Secret inbox")
        store.updateSpaceSettings(locked.id) { it.copy(lockWithBiometrics = true) }
        val c = WindowController(app, "parity-lock-hidden")
        c.switchSpace(open.id)
        // The palette doesn't list its tabs.
        val found = buildSections(c, "secret", emptyList(), emptyList()).flatMap { it.items }
        assertTrue(found.none { it is PaletteItem.SwitchTab })
        compose.setContent { BrowserScreen(c) }
        // Its menu doesn't open the Studio without the device lock (none in tests).
        compose.onNodeWithContentDescription("Vault").performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Edit Space…").performClick()
        compose.waitForIdle()
        assertNull(c.studioSpaceId)
        // Its page in the Space pager shows only its name.
        compose.runOnUiThread { c.switchSpace(locked.id) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Unlock Vault").assertExists()
        compose.onAllNodesWithText("Secret inbox").assertCountEquals(0)
    }

    @Test
    fun pinningOrMovingASplitMemberTakesItOutOfTheSplit() {
        val store = app.store
        val space = store.createSpace("Splits", "🪟", store.current.spaces.first().theme)
        val other = store.createSpace("Elsewhere", "🧭", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-split-pin")
        c.switchSpace(space.id)
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "A")
        val b = store.openTab(space.id, "https://b.test/", TabKind.TEMP, title = "B")
        val d = store.openTab(space.id, "https://d.test/", TabKind.TEMP, title = "D")
        val group = store.createSplit(listOf(a.id, b.id, d.id))!!
        // Pinned: the other two stay split.
        c.pin(b.id)
        assertNull(store.current.tab(b.id)!!.splitGroupId)
        assertEquals(listOf(a.id, d.id), store.current.split(group.id)!!.tabIds)
        assertTrue(c.sidebarItems(space.id, store.current, false).any { it is SidebarItem.SplitRow && it.tabs.map { t -> t.id } == listOf(a.id, d.id) })
        // Moved to another Space: one left, so the split goes and A is a plain tab again.
        store.moveTab(d.id, TabKind.TEMP, null, spaceId = other.id)
        assertNull(store.current.split(group.id))
        assertNull(store.current.tab(a.id)!!.splitGroupId)
        assertNull(store.current.tab(d.id)!!.splitGroupId)
        val items = c.sidebarItems(space.id, store.current, false)
        assertTrue(items.none { it is SidebarItem.SplitRow })
        assertTrue(items.any { it is SidebarItem.TabRow && it.tab.id == a.id })
    }

    @Test
    fun closingTheFocusedSplitCardKeepsTheRestOfTheSplitOnScreen() {
        val store = app.store
        val space = store.createSpace("Close split", "🪟", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-split-close")
        c.switchSpace(space.id)
        val other = store.openTab(space.id, "https://unrelated.test/", TabKind.TEMP, title = "Unrelated")
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "A")
        val b = store.openTab(space.id, "https://b.test/", TabKind.TEMP, title = "B")
        val d = store.openTab(space.id, "https://d.test/", TabKind.TEMP, title = "D")
        val group = store.createSplit(listOf(a.id, b.id, d.id))!!
        c.select(b.id)
        c.close(b.id)
        assertEquals("the card that took its place", d.id, c.focusedTabId())
        assertEquals(listOf(a.id, d.id), store.current.split(group.id)!!.tabIds)
        // A saved card unloads and leaves the split; the other card stays.
        c.save(d.id)
        c.select(d.id)
        c.close(d.id)
        assertEquals(a.id, c.focusedTabId())
        assertNull(store.current.tab(d.id)!!.splitGroupId)
        assertTrue(store.current.tab(other.id) != null)
    }

    @Test
    fun theDividerOffersClearOnlyWhenThereAreOtherCurrentTabs() {
        val store = app.store
        val space = store.createSpace("Divider", "➖", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-divider")
        c.switchSpace(space.id)
        // A Custom Tab page (hidden) isn't one of this Space's tabs.
        store.openTab(space.id, "https://app-link.test/", TabKind.TEMP, hidden = true)
        compose.setContent { BrowserScreen(c) }
        compose.onAllNodesWithText("Clear").assertCountEquals(0)
        // Tabs opened later bring it (the row used to keep what it showed first).
        val a = compose.runOnUiThread { store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "A") }
        compose.waitForIdle()
        compose.onAllNodesWithText("Clear").assertCountEquals(1)
        // Only the open tab left: nothing to clear.
        compose.runOnUiThread { c.select(a.id) }
        compose.waitForIdle()
        compose.onAllNodesWithText("Clear").assertCountEquals(0)
    }

    @Test
    fun aSpaceThatLeadsSubSpacesCantJoinAnotherGroup() {
        val store = app.store
        val primary = store.createSpace("Personal", "🏠", store.current.spaces.first().theme)
        val sub = store.createSpace("Shopping", "🛍", store.current.spaces.first().theme, shareStorageWith = primary.id)
        val work = store.createSpace("Office", "💼", store.current.spaces.first().theme)
        store.setSharedStorage(primary.id, work.id)
        assertEquals("its Sub-Space would stay on the old profile", primary.id, store.current.space(primary.id)!!.storageId)
        // Once the Sub-Space has its own data again, it can.
        store.setSharedStorage(sub.id, null)
        store.setSharedStorage(primary.id, work.id)
        assertEquals(work.storageId, store.current.space(primary.id)!!.storageId)
    }

    @Test
    fun theStudioOffersALeaderNoOtherGroupAndNotItsOwnSubSpaces() {
        val store = app.store
        val primary = store.createSpace("Personal", "🏠", store.current.spaces.first().theme)
        store.createSpace("Shopping", "🛍", store.current.spaces.first().theme, shareStorageWith = primary.id)
        store.createSpace("Office", "💼", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-leader-studio")
        c.switchSpace(primary.id)
        c.studioSpaceId = primary.id
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Privacy").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Share with Shopping").assertCountEquals(0)
        compose.onNodeWithText("Share with Office").assertExists()
        compose.onNode(androidx.compose.ui.test.hasText("Share with Office").and(androidx.compose.ui.test.isEnabled())).assertDoesNotExist()
    }

    @Test
    fun aSubSpaceGroupKeepsHistoryAsLongAsItsPrimarySays() {
        val store = app.store
        val primary = store.createSpace("Personal", "🏠", store.current.spaces.first().theme)
        val sub = store.createSpace("Shopping", "🛍", store.current.spaces.first().theme, shareStorageWith = primary.id)
        // Set apart by an older build: the primary keeps history forever, its Sub-Space a day.
        store.updateSpaceSettings(sub.id) { it.copy(retentionDays = 1) }
        app.history.recordVisit(primary.storageId, "https://old.test/", "Old page")
        app.history.awaitWrites()
        app.history.writableDatabase.execSQL("UPDATE history SET last_visit=? WHERE storage_id=?", arrayOf<Any>(System.currentTimeMillis() - 3 * 86_400_000L, primary.storageId))
        app.runMaintenance()
        app.history.awaitWrites()
        assertEquals("the Sub-Space's setting didn't delete the group's history", 1, app.history.recent(primary.storageId).size)
        // Set from either member, it applies to the group.
        store.updateGroupSettings(sub.id) { it.copy(retentionDays = 1) }
        assertEquals(1, store.groupPrimary(sub).settings.retentionDays)
        assertEquals(1, store.current.space(primary.id)!!.settings.retentionDays)
        app.runMaintenance()
        app.history.awaitWrites()
        assertEquals(0, app.history.recent(primary.storageId).size)
    }

    @Test
    fun settingsCanBringBackGettingStarted() {
        app.settings.update { it.copy(gettingStartedShown = true) }
        compose.setContent { SettingsRoot(app, Page.ADVANCED) {} }
        compose.onNodeWithText("Show Getting Started Again").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(false, app.settings.current.gettingStartedShown)
    }

    @Test
    fun onTouchEveryRowShowsItsButtonAndADoubleTapOnUnloadNeverDeletes() {
        val store = app.store
        val space = store.createSpace("Rows", "📑", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-row-buttons")
        c.switchSpace(space.id)
        val saved = store.openTab(space.id, "https://saved.test/", TabKind.SAVED, title = "Saved page")
        store.openTab(space.id, "https://current.test/", TabKind.TEMP, title = "Current page")
        // Loaded in the background (a WebView with no window to show it).
        val session = c.engine.session(saved.id)
        session.webView = BrowserWebView(android.content.MutableContextWrapper(app), saved.id)
        compose.setContent { BrowserScreen(c) }
        // Neither row is selected or hovered: their buttons are there anyway.
        compose.onAllNodesWithContentDescription("Close tab").onFirst().assertExists()
        compose.mainClock.autoAdvance = false
        compose.onAllNodesWithContentDescription("Unload tab").onFirst().performClick()
        compose.mainClock.advanceTimeBy(100)
        assertTrue("unloaded", !session.loaded)
        // The second tap of a double tap lands on the same button: still Unload, nothing deleted.
        compose.onAllNodesWithContentDescription("Unload tab").onFirst().performClick()
        compose.mainClock.advanceTimeBy(100)
        assertTrue(store.current.tab(saved.id) != null)
        compose.onAllNodesWithContentDescription("Delete tab").assertCountEquals(0)
        compose.mainClock.advanceTimeBy(600)
        compose.onAllNodesWithContentDescription("Delete tab").onFirst().assertExists()
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun undoingADeleteBringsBackTheSavedTabAsItWas() {
        val store = app.store
        val space = store.createSpace("Undo", "↩️", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-undo-delete")
        c.switchSpace(space.id)
        val folder = store.createFolder(space.id, "Reading")
        store.openTab(space.id, "https://first.test/", TabKind.SAVED, folderId = folder.id)
        val saved = store.openTab(space.id, "https://saved.test/home", TabKind.SAVED, title = "Saved", folderId = folder.id)
        store.openTab(space.id, "https://last.test/", TabKind.SAVED, folderId = folder.id)
        val before = store.current.tab(saved.id)!!
        c.delete(saved.id)
        assertNull(store.current.tab(saved.id))
        c.notice!!.action!!.invoke()
        // Not a new open tab at the top of Current: the saved tab, in its folder and place.
        assertEquals(before, store.current.tab(saved.id))
        app.history.awaitWrites()
        assertTrue(app.history.archived(space.id).none { it.id == saved.id })
    }

    @Test
    fun anOldArchiveRowCanBeRestoredHoweverManyTabsWereArchivedSince() {
        val store = app.store
        val space = store.createSpace("Old archive", "🗄", store.current.spaces.first().theme)
        val busy = store.createSpace("Busy", "🐝", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-archive-restore")
        c.switchSpace(space.id)
        val old = Tab(spaceId = space.id, url = "https://old.test/", title = "Old page")
        app.history.archiveTab(old, space.storageId)
        app.history.awaitWrites()
        app.history.writableDatabase.execSQL("UPDATE archive SET closed_at=? WHERE id=?", arrayOf<Any>(System.currentTimeMillis() - 86_400_000L, old.id))
        // Another Space archived more since than the lookup used to search.
        repeat(510) { i -> app.history.archiveTab(Tab(spaceId = busy.id, url = "https://busy.test/$i", title = "Busy $i"), busy.storageId) }
        c.restoreArchived(old.id)
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + 10_000
        while (store.current.tabsIn(space.id).none { it.url == old.url } && System.currentTimeMillis() < deadline) { looper.idle(); Thread.sleep(10) }
        val back = store.current.tabsIn(space.id).single { it.url == old.url }
        assertEquals(back.id, c.selectedTabId(space.id))
    }

    @Test
    fun undoingClearPutsSplitsBackTogether() {
        val store = app.store
        val space = store.createSpace("Clear splits", "🪟", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-clear-splits")
        c.switchSpace(space.id)
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "A")
        val b = store.openTab(space.id, "https://b.test/", TabKind.TEMP, title = "B")
        val shown = store.openTab(space.id, "https://shown.test/", TabKind.TEMP, title = "Shown")
        val group = store.createSplit(listOf(a.id, b.id))!!
        c.select(shown.id)
        c.clearOtherTabs(space.id)
        assertNull(store.current.split(group.id))
        c.notice!!.action!!.invoke()
        assertEquals(listOf(a.id, b.id), store.current.split(group.id)?.tabIds)
        assertEquals(group.id, store.current.tab(a.id)!!.splitGroupId)
        assertEquals(group.id, store.current.tab(b.id)!!.splitGroupId)
        assertTrue(c.sidebarItems(space.id, store.current, false).any { it is SidebarItem.SplitRow && it.groupId == group.id })
    }

    @Test
    fun aFolderOfOpenTabsGoesWithItsLastTabAndUndoBringsItBack() {
        val store = app.store
        val space = store.createSpace("Folders go", "🗂", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-empty-folders")
        c.switchSpace(space.id)
        fun currentFolder(name: String, parent: String? = null) = store.createFolder(space.id, name, parentId = parent).also { f -> store.updateFolder(f.id) { it.copy(saved = false) } }
        val outer = currentFolder("Outer")
        val inner = currentFolder("Inner", outer.id)
        val untouched = currentFolder("Just made")
        val reading = store.createFolder(space.id, "Reading")
        val savedTab = store.openTab(space.id, "https://saved.test/", TabKind.SAVED, folderId = reading.id)
        val nested = store.openTab(space.id, "https://nested.test/", TabKind.TEMP, title = "Nested", folderId = inner.id)
        val shown = store.openTab(space.id, "https://shown.test/", TabKind.TEMP, title = "Shown")
        c.select(shown.id)
        // Closing the last tab: its folder goes, and the parent it leaves empty.
        c.close(nested.id)
        assertNull(store.current.folder(inner.id))
        assertNull(store.current.folder(outer.id))
        assertTrue("an empty folder that lost nothing stays", store.current.folder(untouched.id) != null)
        // Saved folders stay when emptied.
        c.delete(savedTab.id)
        assertTrue(store.current.folder(reading.id) != null)
        // Clear: the folder goes with its tabs, and Undo brings both back.
        val news = currentFolder("News")
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "A", folderId = news.id)
        val b = store.openTab(space.id, "https://b.test/", TabKind.TEMP, title = "B", folderId = news.id)
        c.clearOtherTabs(space.id)
        assertNull(store.current.folder(news.id))
        c.notice!!.action!!.invoke()
        assertTrue(store.current.folder(news.id) != null)
        assertEquals(news.id, store.current.tab(a.id)!!.folderId)
        assertEquals(news.id, store.current.tab(b.id)!!.folderId)
        val items = c.sidebarItems(space.id, store.current, false)
        val row = items.indexOfFirst { it is SidebarItem.FolderRow && it.folder.id == news.id }
        assertTrue(row >= 0 && items.any { it is SidebarItem.TabRow && it.tab.id == a.id })
    }

    @Test
    fun undoingACloseBringsTheTabBackIntoItsFolder() {
        val store = app.store
        val space = store.createSpace("Close undo", "↩️", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-close-undo")
        c.switchSpace(space.id)
        val folder = store.createFolder(space.id, "Research").also { f -> store.updateFolder(f.id) { it.copy(saved = false) } }
        store.openTab(space.id, "https://top.test/", TabKind.TEMP, title = "Top")
        val page = store.openTab(space.id, "https://page.test/", TabKind.TEMP, title = "Page", folderId = folder.id)
        c.select(page.id)
        val before = store.current.tab(page.id)!!
        c.close(page.id)
        // The folder of open tabs went with its last tab.
        assertNull(store.current.folder(folder.id))
        c.notice!!.action!!.invoke()
        // The same tab, in its folder and place (not a new tab at the top of Current), shown again.
        assertEquals(before.copy(lastActiveAt = 0), store.current.tab(page.id)!!.copy(lastActiveAt = 0))
        assertTrue(store.current.folder(folder.id) != null)
        assertEquals(page.id, c.selectedTabId(space.id))
        app.history.awaitWrites()
        assertTrue(app.history.archived(space.id).none { it.id == page.id })
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    fun escRejectsThePalettesCompletionSoReturnRunsWhatWasTyped() {
        val store = app.store
        val space = store.createSpace("Completion", "🔤", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-completion")
        c.switchSpace(space.id)
        app.history.recordVisit(space.storageId, "https://newsweek.test/", "Magazine")
        app.history.awaitWrites()
        // The window's shortcuts leave the palette's keys to it.
        c.palette = PaletteMode.NEW_TAB
        fun key(code: Int, ctrl: Boolean = false) =
            android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN, code, 0, if (ctrl) android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON else 0)
        for (k in listOf(key(android.view.KeyEvent.KEYCODE_ESCAPE), key(android.view.KeyEvent.KEYCODE_N, ctrl = true), key(android.view.KeyEvent.KEYCODE_P, ctrl = true))) {
            assertTrue("$k", !Shortcuts.handle(c, k))
        }
        assertEquals(PaletteMode.NEW_TAB, c.palette)
        compose.setContent { BrowserScreen(c) }
        val field = compose.onNode(androidx.compose.ui.test.hasSetTextAction())
        field.performTextInput("news")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("newsweek.test").fetchSemanticsNodes().isNotEmpty() }
        field.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Escape) }
        compose.waitForIdle()
        assertEquals("the first Esc only rejects the completion", PaletteMode.NEW_TAB, c.palette)
        field.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        compose.waitForIdle()
        val opened = store.current.tab(c.selectedTabId(space.id))!!
        assertTrue(opened.url, opened.url.contains("news") && !opened.url.contains("newsweek"))
    }

    @Test
    fun showLinkAddressesOnHoverCanBeTurnedOff() {
        val store = app.store
        val space = store.createSpace("Hover", "🖱", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-link-status")
        c.switchSpace(space.id)
        val tab = store.openTab(space.id, "https://page.test/", TabKind.TEMP, title = "Page")
        c.select(tab.id)
        app.settings.update { it.copy(linkStatus = false) }
        c.engine.session(tab.id).hoverUrl = "https://hover.test/link"
        compose.setContent { BrowserScreen(c) }
        compose.onAllNodesWithText("https://hover.test/link").assertCountEquals(0)
        compose.runOnUiThread { app.settings.update { it.copy(linkStatus = true) } }
        compose.waitForIdle()
        compose.onNodeWithText("https://hover.test/link").assertExists()
    }

    @Test
    fun openNewTabsAtBottomPutsThemUnderTheOthers() {
        val store = app.store
        val space = store.createSpace("Order", "⬇️", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-new-tab-order")
        c.switchSpace(space.id)
        fun current() = c.sidebarItems(space.id, store.current, false).filterIsInstance<SidebarItem.TabRow>().map { it.tab.id }
        app.settings.update { it.copy(newTabsAtTop = false) }
        val first = c.openNew("https://first.test/")
        val second = c.openNew("https://second.test/")
        assertEquals(listOf(first.id, second.id), current())
        app.settings.update { it.copy(newTabsAtTop = true) }
        val third = c.openNew("https://third.test/")
        assertEquals(listOf(third.id, first.id, second.id), current())
    }

    @Test
    fun startOnNewTabOpensEachWindowOnTheStartPageOncePerAppStart() {
        val store = app.store
        val first = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create()
        val c = first.get().controller
        val tab = store.openTab(c.currentSpace().id, "https://last.test/", TabKind.TEMP, title = "Last")
        c.select(tab.id)
        first.destroy()
        compose.setContent { SettingsRoot(app, Page.GENERAL) {} }
        compose.onNodeWithText("Start on new tab").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(false, app.settings.current.restoreSession)
        // Recreated in the same run (rotation, a resize): it stays on its tab.
        val again = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create()
        assertEquals(tab.id, again.get().controller.selectedTabId())
        again.destroy()
        // The next time the app starts it opens on the Start Page; the tab is still there.
        app.windowsShownThisRun.clear()
        val next = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create()
        assertNull(next.get().controller.selectedTabId())
        assertTrue(store.current.tab(tab.id) != null)
        next.destroy()
    }

    @Test
    fun openingInSplitViewSaysNothingAboutTheBackground() {
        val store = app.store
        val space = store.createSpace("Split open", "🪟", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-split-open")
        c.switchSpace(space.id)
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "A")
        c.select(a.id)
        c.open("https://b.test/", OpenIn.SPLIT)
        val group = store.current.split(store.current.tab(a.id)!!.splitGroupId)!!
        assertEquals(2, group.tabIds.size)
        assertNull(c.notice)
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    fun switchingToATabFromTheCompactNewTabPaletteDropsTheEmptyTab() {
        val store = app.store
        val space = store.createSpace("Compact", "📱", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-compact-switch")
        c.switchSpace(space.id)
        val other = store.openTab(space.id, "https://other.test/", TabKind.TEMP, title = "Other page")
        app.settings.update { it.copy(compactLayout = true) }
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.runOnUiThread { c.newTab() }
        compose.waitForIdle()
        val blank = c.selectedTabId(space.id)!!
        assertEquals(Urls.NEW_TAB, store.current.tab(blank)!!.url)
        val field = compose.onNode(androidx.compose.ui.test.hasSetTextAction())
        field.performTextInput("other")
        compose.waitForIdle()
        field.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        compose.waitForIdle()
        assertEquals(other.id, c.selectedTabId(space.id))
        assertNull("the empty Start Page tab is gone", store.current.tab(blank))
    }

    @Test
    fun theStudioUndoesShuffleAndNewSpacesAreNumbered() {
        val store = app.store
        val space = store.createSpace("Studio", "🎨", store.current.spaces.first().theme)
        val custom = space.theme.copy(background = listOf(0xFF123456, 0xFF654321), paletteId = null, readabilityFade = 0.3f)
        store.updateSpace(space.id) { it.copy(theme = custom) }
        val c = WindowController(app, "parity-studio-undo")
        c.switchSpace(space.id)
        c.studioSpaceId = space.id
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Shuffle").performClick()
        compose.waitForIdle()
        val shuffled = store.current.space(space.id)!!.theme
        assertTrue(shuffled != custom && shuffled.paletteId != null)
        compose.onNodeWithText("Shuffle").performClick()
        compose.waitForIdle()
        assertTrue("never the same color set again", store.current.space(space.id)!!.theme.paletteId != shuffled.paletteId)
        // Undo steps back through both.
        compose.onNodeWithText("Undo").performClick()
        compose.waitForIdle()
        assertEquals(shuffled, store.current.space(space.id)!!.theme)
        compose.onNodeWithText("Undo").performClick()
        compose.waitForIdle()
        assertEquals(custom, store.current.space(space.id)!!.theme)

        val before = store.current.spaces.map { it.id }.toSet()
        compose.runOnUiThread { c.studioSpaceId = null; c.newSpaceDialog = true }
        compose.waitForIdle()
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        val made = store.current.spaces.single { it.id !in before }
        assertEquals("Space ${before.size - store.current.spaces.count { it.isPrivate } + 1}", made.name)
    }

    @Test
    fun siteControlsSayWhenTheSpaceBlocksNothing() {
        val store = app.store
        val space = store.createSpace("No blocking", "🚫", store.current.spaces.first().theme)
        store.setSpaceBlocking(space.id, BlockingLevel.OFF)
        val c = WindowController(app, "parity-blocks-nothing")
        c.switchSpace(space.id)
        val tab = store.openTab(space.id, "https://news.test/", TabKind.TEMP, title = "News")
        c.select(tab.id)
        c.engine.session(tab.id).url = "https://news.test/"
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("This Space blocks nothing").assertExists()
        compose.onAllNodesWithText("Allowed on news.test").assertCountEquals(0)
        // No switch to flip, so no hidden per-site override is left behind.
        compose.onNodeWithText("Change").performClick()
        compose.waitForIdle()
        assertEquals(space.id, c.studioSpaceId)
        assertNull(app.history.siteSettings(space.storageId, "news.test")["blocking"])
    }

    @Test
    fun turningBlockingBackOnForASiteTakesItOffTheList() {
        val store = app.store
        val home = store.createSpace("Home", "🏠", store.current.spaces.first().theme)
        val work = store.createSpace("Office", "💼", store.current.spaces.first().theme)
        app.history.setSiteSetting(home.storageId, "video.test", "blocking", "off")
        app.history.setSiteSetting(work.storageId, "video.test", "blocking", "off")
        app.history.awaitWrites()
        compose.setContent { SettingsRoot(app, Page.BLOCKING) {} }
        // The same site in two Spaces: two rows, each naming its Space.
        compose.waitUntil(5_000) { compose.onAllNodesWithText("video.test").fetchSemanticsNodes().size == 2 }
        compose.onNodeWithText("Office").assertExists()
        compose.onAllNodesWithText("Turn On")[0].performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("video.test").fetchSemanticsNodes().size == 1 }
    }

    @Test
    fun beforeTypingThePaletteOffersThreeActions() {
        val c = WindowController(app, "parity-resting-actions")
        val actions = buildSections(c, "", emptyList(), emptyList()).single { it.title == "Actions" }.items
        assertEquals(listOf("New Window", "Reopen Closed Tab", "Show History"), actions.map { (it as PaletteItem.Action).name })
    }

    @Test
    fun aSplitCardsMenuMovesItLeftOrRight() {
        val store = app.store
        val space = store.createSpace("Split menu", "🪟", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-split-move")
        c.switchSpace(space.id)
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "Left card")
        val b = store.openTab(space.id, "https://b.test/", TabKind.TEMP, title = "Right card")
        val group = store.createSplit(listOf(a.id, b.id))!!
        c.select(a.id)
        compose.setContent { BrowserScreen(c) }
        compose.onAllNodesWithContentDescription("Right card").onFirst().performMouseInput { rightClick() }
        compose.waitForIdle()
        compose.onAllNodesWithText("Move Right").assertCountEquals(0)
        compose.onNodeWithText("Move Left").performClick()
        compose.waitForIdle()
        assertEquals(listOf(b.id, a.id), store.current.split(group.id)!!.tabIds)
    }

    @Test
    fun theReadabilityFadeIsDrawnUnderTheSidebarText() {
        val themes = SpaceThemes
        // Sunset: dark text at fade 0; at full fade the text turns light and the colors behind it darken.
        val sunset = app.store.current.spaces.first().theme.copy(background = listOf(0xFFF6886C, 0xFFF3AE58), paletteId = null, lightText = null)
        val plain = themes.resolve(sunset)
        assertEquals(sunset.background.map { androidx.compose.ui.graphics.Color(it) }, plain.background)
        val faded = themes.resolve(sunset.copy(readabilityFade = 1f))
        assertTrue(faded.lightContent)
        faded.background.zip(plain.background).forEach { (f, p) -> assertTrue("darker", f.luminance() < p.luminance()) }
        // The text is at least as readable on what is drawn as it was without the fade.
        val worst = { colors: SpaceColors -> colors.background.minOf { themes.contrast(colors.content, it) } }
        assertTrue("${worst(faded)} vs ${worst(plain)}", worst(faded) >= worst(plain))
    }

    @Config(qualifiers = "w640dp-h480dp-land-mdpi")
    @Test
    fun theSidebarFloatingOverANarrowWindowGoesWhenATabIsPicked() {
        val store = app.store
        val space = store.createSpace("Narrow", "📏", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-narrow-sidebar")
        c.switchSpace(space.id)
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "First page")
        store.openTab(space.id, "https://b.test/", TabKind.TEMP, title = "Second page")
        // 640 - 380 leaves the page under 320 dp: the sidebar floats over it.
        app.settings.update { it.copy(sidebarWidthDp = 380) }
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithContentDescription("First page").performClick()
        compose.waitForIdle()
        assertEquals(a.id, c.selectedTabId(space.id))
        compose.onAllNodesWithContentDescription("Second page").assertCountEquals(0)
        // The window's sidebar setting is unchanged, and Show Sidebar brings it back.
        assertTrue(store.current.window(c.windowId)!!.sidebarVisible)
        compose.runOnUiThread { c.toggleSidebar() }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Second page").assertExists()
    }

    @Test
    fun linkRoutesFollowTheSpaceOrder() {
        val store = app.store
        val older = store.createSpace("Older", "1️⃣", store.current.spaces.first().theme)
        val newer = store.createSpace("Newer", "2️⃣", store.current.spaces.first().theme)
        store.updateSpaceSettings(older.id) { it.copy(routedHosts = listOf("news.test")) }
        store.updateSpaceSettings(newer.id) { it.copy(routedHosts = listOf("news.test")) }
        // Moved above the other in the sidebar: it is the first match now.
        store.moveSpace(newer.id, 0)
        org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java, android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://news.test/story"))).create()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(newer.id, store.current.tabs.single { it.url == "https://news.test/story" }.spaceId)
    }

    @Test
    fun keepingArchivedTabsOrHistoryForLessTimeAsksFirst() {
        compose.setContent { SettingsRoot(app, Page.TABS) {} }
        compose.onNodeWithText("1 Day").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("nothing changes before it's confirmed", 0, app.settings.current.archiveRetentionDays)
        compose.onNodeWithText("Keep archived tabs for 1 day?").assertExists()
        compose.onNodeWithText("Keep for 1 day").performClick()
        compose.waitForIdle()
        assertEquals(1, app.settings.current.archiveRetentionDays)
        // Keeping them longer deletes nothing: no question.
        compose.onNodeWithText("1 Year").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(365, app.settings.current.archiveRetentionDays)
    }

    @Test
    fun theStudioAsksBeforeKeepingHistoryForLessTime() {
        val store = app.store
        val space = store.createSpace("Retention", "⏳", store.current.spaces.first().theme)
        val c = WindowController(app, "parity-studio-retention")
        c.switchSpace(space.id)
        c.studioSpaceId = space.id
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Browsing").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("1 Week").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(0, store.current.space(space.id)!!.settings.retentionDays)
        compose.onNodeWithText("Keep for 1 week").performClick()
        compose.waitForIdle()
        assertEquals(7, store.current.space(space.id)!!.settings.retentionDays)
    }
}
