package app.strata.browser

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.BrowserStore
import app.strata.browser.data.HistoryDb
import app.strata.browser.data.SessionFile
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.Folder
import app.strata.browser.model.SessionState
import app.strata.browser.model.Space
import app.strata.browser.model.SplitGroup
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.model.WindowState
import app.strata.browser.sync.SecureStore
import app.strata.browser.sync.SyncController
import app.strata.browser.ui.SidebarItem
import app.strata.browser.ui.WindowController
import app.strata.sync.EngineSyncState
import app.strata.sync.FxaAccount
import app.strata.sync.ReceivedTab
import app.strata.sync.ScopedKey
import app.strata.sync.SyncState
import app.strata.sync.TabHistoryEntry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** What the user would lose or see go wrong: the saved session, history, the Archive, import and export, and sync's app side. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SavedDataTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()
    private val dir = File(app.cacheDir, "saved-data-${System.nanoTime()}").apply { mkdirs() }

    /** Files and databases of its own, so the app's own store never writes over them. */
    private val ctx = object : ContextWrapper(app) {
        override fun getFilesDir() = dir
        override fun getDatabasePath(name: String) = File(dir, name)
    }
    private val session = File(dir, "session.json")

    /** Whether this host can replace a file by rename, as AtomicFile requires. */
    private fun replacesOnRename(): Boolean {
        val base = File(dir, "rename-probe").apply { writeText("old") }
        return runCatching {
            File(dir, "rename-probe.new").apply { writeText("new") }.renameTo(base)
        }.getOrDefault(false)
    }

    private fun waitFor(what: String, ms: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(what, cond())
    }

    /** What reached the default handler while [block] ran: on a device, each of these closes the app. */
    private fun uncaught(block: () -> Unit): List<Throwable> {
        val seen = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> seen += e }
        try {
            block()
            Thread.sleep(300) // a dying thread reports after its queue moved on
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        return seen
    }

    private fun newSpace(name: String): Space = app.store.createSpace(name, "S", app.store.current.spaces.first().theme)

    private fun window(id: String, space: Space) = WindowController(app, id).also { it.switchSpace(space.id) }

    private fun pick(c: WindowController, vararg ids: String) {
        WindowController::class.java.getDeclaredMethod("setMultiSelection", Set::class.java).apply { isAccessible = true }.invoke(c, ids.toSet())
    }

    /** The sidebar's rows from top to bottom: folder names and tab titles, a folder's contents after it. */
    private fun rows(c: WindowController, space: Space, saved: Boolean): List<String> {
        val items = c.sidebarItems(space.id, app.store.current, false)
        val divider = items.indexOf(SidebarItem.Divider)
        return (if (saved) items.take(divider) else items.drop(divider + 2)).flatMap {
            when (it) {
                is SidebarItem.TabRow -> listOf(it.tab.title)
                is SidebarItem.FolderRow -> listOf(it.folder.name)
                is SidebarItem.SplitRow -> it.tabs.map { t -> t.title }
                else -> emptyList()
            }
        }
    }

    // ---- Storage full -----------------------------------------------------------------------

    /** No page may be added to the database file: what every write runs into with the storage full. */
    private fun setFull(db: HistoryDb, full: Boolean) {
        val w = db.writableDatabase
        w.beginTransaction() // so the limit is set on the connection that writes
        try {
            w.setMaximumSize(if (full) w.pageSize else 1L shl 30)
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
    }

    @Test
    fun aHistoryWriteWithTheStorageFullDoesNotCloseTheApp() {
        val db = HistoryDb(ctx)
        db.recordVisit("s", "https://before.test/", "Before")
        db.awaitWrites()
        setFull(db, true)
        val beforeFailures = db.failedWrites
        val crashes = uncaught {
            db.archiveTab(Tab(spaceId = "s", url = "https://closed.test/", title = "x".repeat(300_000)), "s")
            db.recordVisit("s", "https://full.test/" + "y".repeat(300_000), "Full")
            db.setSiteSetting("s", "z".repeat(300_000), "zoom", "125")
            db.recordDownload(-1L, "https://download.test/" + "y".repeat(300_000), "file.bin", "application/octet-stream", "s")
            db.awaitWrites()
        }
        assertEquals(emptyList<Throwable>(), crashes)
        assertEquals("every failed insert is counted", beforeFailures + 4, db.failedWrites)
        // A page downloaded by a sync pass: the pass has to hear that it wasn't kept, or it is never downloaded again.
        val failed = db.failedWrites
        db.mergeRemoteVisit("s", "https://zen.test/" + "w".repeat(300_000), "Zen", 1)
        db.awaitWrites()
        assertEquals(failed + 1, db.failedWrites)
        setFull(db, false)
        db.recordVisit("s", "https://after.test/", "After")
        db.awaitWrites()
        assertEquals("works again once there is room", setOf("https://before.test/", "https://after.test/"), db.recent("s").map { it.url }.toSet())
        val failures = db.failedWrites
        db.recordDownload(-1L, "content://media/external/downloads/1", "file.bin", "application/octet-stream", "s")
        db.awaitWrites()
        assertEquals("a successful MediaStore id of -1 is not a failure", failures, db.failedWrites)
        assertEquals(listOf(-1L), db.downloadIds(storageId = "s"))
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM visits WHERE history_id NOT IN (SELECT id FROM history)", null).use {
            assertTrue(it.moveToFirst())
            assertEquals("no orphan visits", 0, it.getInt(0))
        }
    }

    @Test
    fun aSessionSaveThatFailsIsTriedAgainAndDoesNotCloseTheApp() {
        val store = BrowserStore(ctx, app.history).apply { saveRetryMs = 400 }
        val space = store.current.orderedSpaces().first()
        // The new file can't be created, as with the storage full.
        val inTheWay = File(dir, "session.json.new").apply { mkdirs() }
        val crashes = uncaught {
            store.openTab(space.id, "https://kept.test/")
            Thread.sleep(1_000)
        }
        assertEquals(emptyList<Throwable>(), crashes)
        assertFalse(session.exists())
        waitFor("the user is told") { ShadowToast.getTextOfLatestToast()?.contains("save your tabs") == true }
        assertEquals("once, not at every attempt", 1, ShadowToast.shownToastCount())
        // There is room again: saved without another change.
        inTheWay.delete()
        waitFor("saved later") { session.exists() && "kept.test" in session.readText() }
    }

    // ---- Pages that keep changing their title -------------------------------------------------

    @Test
    fun aPageThatKeepsChangingItsTitleDoesNotHoldBackTheSave() {
        val store = BrowserStore(ctx, app.history)
        val space = store.current.orderedSpaces().first()
        val blinking = store.openTab(space.id, "https://chat.test/", title = "Chat")
        store.openTab(space.id, "https://opened-meanwhile.test/")
        val end = System.currentTimeMillis() + 3_500
        var i = 0
        while (System.currentTimeMillis() < end) {
            store.updateTab(blinking.id) { it.copy(title = "New message ${i++}") }
            Thread.sleep(100)
        }
        assertTrue("saved while the title kept changing", session.exists() && "opened-meanwhile" in session.readText())
        assumeTrue("the host can't replace a file by rename, so no save after the first is readable", replacesOnRename())

        // A change that changes nothing doesn't write the whole session again.
        waitFor("the last title is saved") { "New message ${i - 1}" in session.readText() }
        session.delete()
        store.updateTab(blinking.id) { it }
        Thread.sleep(800)
        assertFalse(session.exists())
    }

    private fun host(id: String) = object : WindowHost {
        override val windowId = id
        override val activityContext: Context = app
        override val isCompact = false
        override fun showContextMenu(session: TabSession, info: ContextInfo) {}
        override fun showFileChooser(callback: android.webkit.ValueCallback<Array<Uri>>, params: android.webkit.WebChromeClient.FileChooserParams) = false
        override fun onTabOpenedFromPage(tabId: String, background: Boolean) {}
        override fun peek(url: String, source: TabSession) {}
        override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) {}
        override fun onSwipeNavigate(session: TabSession, back: Boolean) {}
        override fun onElementPicked(session: TabSession, selector: String, host: String) {}
        override fun openLinkFromPage(session: TabSession, url: String, background: Boolean) {}
    }

    @Test
    fun aBlinkingTitleIsWrittenDownNowAndThenNotAtEveryBlink() {
        val space = newSpace("Titles")
        val tab = app.store.openTab(space.id, "https://chat.test/", TabKind.TEMP)
        val host = host("titles-window")
        app.engine.registerHost(host)
        app.engine.attach(tab.id, FrameLayout(app), host)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        val s = app.engine.session(tab.id)
        val chrome = shadowOf(s.webView).webChromeClient
        fun title(t: String) = chrome.onReceivedTitle(s.webView, t)
        fun stored() = app.store.current.tab(tab.id)!!.title
        fun inHistory(url: String): String? { app.history.awaitWrites(); return app.history.recent(space.storageId).firstOrNull { it.url == url }?.title }
        app.history.recordVisit(space.storageId, "https://chat.test/", "")

        title("Chat")
        assertEquals("a page's title is there at once", "Chat", stored())
        assertEquals("Chat", inHistory("https://chat.test/"))
        repeat(10) { title("New message $it") }
        assertEquals("the sidebar shows it live", "New message 9", s.title)
        assertEquals("a page may settle its title in a few steps, but not go on", "New message 2", stored())
        ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS)
        assertEquals("the last one is kept", "New message 9", stored())
        assertEquals("New message 9", inHistory("https://chat.test/"))

        // Another page in the tab: its title doesn't wait, and the one still waiting stays with its own page.
        app.history.recordVisit(space.storageId, "https://next.test/", "")
        title("Chat (left)")
        s.url = "https://next.test/"
        title("Next")
        assertEquals("Next", stored())
        assertEquals("Next", inHistory("https://next.test/"))
        assertEquals("Chat (left)", inHistory("https://chat.test/"))
        ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS)
        assertEquals("Next", stored())
        assertEquals("Next", inHistory("https://next.test/"))
        app.engine.unregisterHost(host)
    }

    // ---- Undo for several tabs ----------------------------------------------------------------

    @Test
    fun deletingPickedTabsCanBeUndone() {
        val store = app.store
        val space = newSpace("Picked delete")
        val c = window("picked-delete", space)
        val folder = store.createFolder(space.id, "Reading")
        val a = store.openTab(space.id, "https://a.test/home", TabKind.SAVED, title = "A", folderId = folder.id)
        val b = store.openTab(space.id, "https://b.test/home", TabKind.SAVED, title = "B", folderId = folder.id)
        val pin = store.openTab(space.id, "https://pin.test/", TabKind.PIN, title = "Pin")
        val stays = store.openTab(space.id, "https://stays.test/", TabKind.SAVED, title = "Stays", folderId = folder.id)
        store.renameTab(a.id, "My A")
        store.updateTab(b.id) { it.copy(url = "https://b.test/page") }
        c.select(b.id)
        val before = store.current.tabsIn(space.id).associateBy { it.id }
        pick(c, a.id, b.id, pin.id)
        c.deletePicked()
        assertEquals(listOf(stays.id), store.current.tabsIn(space.id).map { it.id })
        assertEquals("3 tabs deleted", c.notice!!.text)
        assertTrue("Ctrl+Shift+T runs it too", c.notice!!.restoresTabs)

        c.notice!!.action!!.invoke()
        val after = store.current.tabsIn(space.id).associateBy { it.id }
        assertEquals("kind, folder, home address, name and place", before.mapValues { it.value.copy(lastActiveAt = 0) }, after.mapValues { it.value.copy(lastActiveAt = 0) })
        assertEquals("shown again", b.id, c.selectedTabId(space.id))
        app.history.awaitWrites()
        assertEquals(emptyList<String>(), app.history.archived(space.id).map { it.id })
    }

    @Test
    fun closingPickedTabsCanBeUndone() {
        val store = app.store
        val space = newSpace("Picked close")
        val c = window("picked-close", space)
        val folder = store.createFolder(space.id, "Research").also { f -> store.updateFolder(f.id) { it.copy(saved = false) } }
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "A", folderId = folder.id)
        val b = store.openTab(space.id, "https://b.test/", TabKind.TEMP, title = "B", folderId = folder.id)
        val left = store.openTab(space.id, "https://left.test/", TabKind.TEMP, title = "Left")
        val right = store.openTab(space.id, "https://right.test/", TabKind.TEMP, title = "Right")
        val saved = store.openTab(space.id, "https://saved.test/", TabKind.SAVED, title = "Saved")
        val group = store.createSplit(listOf(left.id, right.id))!!
        c.select(left.id)
        val before = store.current.tabsIn(space.id).associateBy { it.id }
        pick(c, a.id, b.id, left.id, saved.id)
        c.closePicked()
        assertEquals("a saved tab only unloads", setOf(right.id, saved.id), store.current.tabsIn(space.id).map { it.id }.toSet())
        assertEquals("4 tabs closed", c.notice!!.text)

        c.notice!!.action!!.invoke()
        assertEquals(before.mapValues { it.value.copy(lastActiveAt = 0) }, store.current.tabsIn(space.id).associate { it.id to it.copy(lastActiveAt = 0) })
        assertNotNull("the folder that went with its last tab", store.current.folder(folder.id))
        assertEquals(listOf(left.id, right.id), store.current.split(group.id)?.tabIds)
        assertEquals(left.id, c.selectedTabId(space.id))
        app.history.awaitWrites()
        assertEquals(emptyList<String>(), app.history.archived(space.id).map { it.id })
    }

    @Test
    fun archivingAFoldersTabsCanBeUndone() {
        val store = app.store
        val space = newSpace("Folder archive")
        val c = window("folder-archive", space)
        val folder = store.createFolder(space.id, "Trip")
        val nested = store.createFolder(space.id, "Hotels", parentId = folder.id)
        val tabs = listOf("one" to folder, "two" to folder, "three" to nested).map { (n, f) ->
            store.openTab(space.id, "https://$n.test/", TabKind.SAVED, title = n, folderId = f.id)
        }
        val before = store.current.tabsIn(space.id).toSet()
        c.archiveFolder(folder.id)
        assertEquals(emptyList<Tab>(), store.current.tabsIn(space.id))
        assertEquals("3 tabs archived", c.notice!!.text)
        app.history.awaitWrites()
        assertEquals(tabs.map { it.id }.toSet(), app.history.archived(space.id).map { it.id }.toSet())

        c.notice!!.action!!.invoke()
        assertEquals(before, store.current.tabsIn(space.id).toSet())
        app.history.awaitWrites()
        assertEquals(emptyList<String>(), app.history.archived(space.id).map { it.id })

        // Undo after the Space itself was deleted: nothing comes back into a Space that isn't there.
        c.archiveFolder(folder.id)
        val undo = c.notice!!.action!!
        app.store.deleteSpace(space.id)
        undo()
        assertTrue(store.current.tabs.none { it.spaceId == space.id } && store.current.folders.none { it.spaceId == space.id })
    }

    // ---- Order in the sidebar -----------------------------------------------------------------

    @Test
    fun aTabDroppedBetweenAFolderAndASavedTabLandsThere() {
        val store = app.store
        val space = newSpace("Order")
        val c = window("order-window", space)
        val a = store.openTab(space.id, "https://a.test/", TabKind.TEMP, title = "A")
        val b = store.openTab(space.id, "https://b.test/", TabKind.TEMP, title = "B")
        c.save(a.id)
        c.save(b.id)
        val f = c.newFolder(saved = true)
        assertEquals("a new folder goes last", listOf("A", "B", "New Folder"), rows(c, space, saved = true))
        val d = store.openTab(space.id, "https://d.test/", TabKind.TEMP, title = "D")
        c.save(d.id)
        assertEquals("a saved tab goes last, after folders too", listOf("A", "B", "New Folder", "D"), rows(c, space, saved = true))

        // Positions from earlier releases: the folder and tabs share numbers.
        store.updateFolder(f.id) { it.copy(order = 1.0) }
        store.updateTab(a.id) { it.copy(order = 0.0) }
        store.updateTab(b.id) { it.copy(order = 1.0) }
        store.updateTab(d.id) { it.copy(order = 1.0) }
        assertEquals(listOf("A", "New Folder", "B", "D"), rows(c, space, saved = true))
        val x = store.openTab(space.id, "https://x.test/", TabKind.TEMP, title = "X")
        store.placeTab(x.id, saved = true, folderId = null, anchorId = b.id, after = false)
        assertEquals(listOf("A", "New Folder", "X", "B", "D"), rows(c, space, saved = true))
        val y = store.openTab(space.id, "https://y.test/", TabKind.TEMP, title = "Y")
        store.placeTab(y.id, saved = true, folderId = null, anchorId = f.id, after = true)
        assertEquals(listOf("A", "New Folder", "Y", "X", "B", "D"), rows(c, space, saved = true))
        // Dropping into the same gap over and over never runs out of room.
        repeat(80) { i ->
            val t = store.openTab(space.id, "https://t$i.test/", TabKind.TEMP, title = "T$i")
            store.placeTab(t.id, saved = true, folderId = null, anchorId = x.id, after = false)
        }
        assertEquals(listOf("A", "New Folder", "Y") + List(80) { "T$it" } + listOf("X", "B", "D"), rows(c, space, saved = true))
        // Folders too.
        val g = c.newFolder(saved = true)
        store.updateFolder(g.id) { it.copy(name = "G") }
        store.updateTab(d.id) { it.copy(order = store.current.tab(b.id)!!.order) }
        store.placeFolder(g.id, saved = true, parentId = null, anchorId = d.id, after = false)
        assertEquals(listOf("X", "B", "G", "D"), rows(c, space, saved = true).takeLast(4))
    }

    @Test
    fun deletingAFolderButKeepingItsTabsLeavesThemWhereItWas() {
        val store = app.store
        val space = newSpace("Keep tabs")
        val c = window("keep-window", space)
        fun saved(title: String, folder: Folder? = null) = store.openTab(space.id, "https://$title.test/", TabKind.TEMP, title = title).also { c.save(it.id, folder?.id) }
        saved("A"); saved("B")
        val f = c.newFolder(saved = true)
        saved("C")
        saved("X", f); saved("Y", f)
        store.createFolder(space.id, "Inner", parentId = f.id)
        saved("Z", f)
        store.deleteFolder(f.id)
        assertEquals(listOf("A", "B", "X", "Y", "Inner", "Z", "C"), rows(c, space, saved = true))

        // In Current, where new tabs go to the top.
        val current = c.newFolder(saved = false)
        listOf("cx", "cy").forEach { n -> store.moveTab(store.openTab(space.id, "https://$n.test/", TabKind.TEMP, title = n).id, TabKind.TEMP, current.id) }
        store.openTab(space.id, "https://top.test/", TabKind.TEMP, title = "Top")
        store.placeTab(store.openTab(space.id, "https://last.test/", TabKind.TEMP, title = "Last").id, saved = false, folderId = null, anchorId = null, after = true)
        store.placeFolder(current.id, saved = false, parentId = null, anchorId = store.current.tabs.first { it.title == "Top" }.id, after = true)
        assertEquals(listOf("Top", "New Folder", "cx", "cy", "Last"), rows(c, space, saved = false))
        store.deleteFolder(current.id)
        assertEquals(listOf("Top", "cx", "cy", "Last"), rows(c, space, saved = false))
    }

    // ---- Spaces and windows -------------------------------------------------------------------

    @Test
    fun deletingASpaceNeverLeadsIntoPrivateBrowsing() {
        val store = BrowserStore(ctx, app.history)
        val (personal, work) = store.current.orderedSpaces()
        val private = store.createSpace("Private", "P", personal.theme, isPrivate = true)
        val mine = store.createSpace("Mine", "M", personal.theme)
        val t = store.openTab(work.id, "https://work.test/")
        store.ensureWindow("w", work.id)
        store.selectTab("w", t.id)
        store.ensureWindow("p", private.id)
        store.updateWindow("p") { it.copy(beforePrivateSpaceId = work.id) }
        store.deleteSpace(personal.id)
        store.deleteSpace(work.id)
        assertEquals(mine.id, store.current.window("w")!!.spaceId)
        assertEquals(emptyMap<String, String>(), store.current.window("w")!!.selectedTabs)
        assertEquals("still private, with nowhere gone to return to", private.id to null, store.current.window("p")!!.let { it.spaceId to it.beforePrivateSpaceId })
    }

    @Test
    fun moveRightMovesASpacePastTheHiddenPrivateOne() {
        val store = BrowserStore(ctx, app.history)
        val (personal, work) = store.current.orderedSpaces()
        store.createSpace("Private", "P", personal.theme, isPrivate = true)
        val mine = store.createSpace("Mine", "M", personal.theme)
        fun shown() = store.current.orderedSpaces().filter { !it.isPrivate }.map { it.id }
        // As the Space menu and Settings call it: the index among the Spaces they list.
        store.moveSpace(work.id, shown().indexOf(work.id) + 1)
        assertEquals(listOf(personal.id, mine.id, work.id), shown())
        store.moveSpace(work.id, shown().indexOf(work.id) - 1)
        assertEquals(listOf(personal.id, work.id, mine.id), shown())
        store.moveSpace(personal.id, 0)
        assertEquals(listOf(personal.id, work.id, mine.id), shown())
    }

    @Test
    fun aRestartNeverReopensAnEmptyPrivateWindow() {
        val seed = BrowserStore(ctx, app.history).current
        val (personal, work) = seed.orderedSpaces()
        val private = Space(id = "private", name = "Private", theme = personal.theme, isPrivate = true, order = -1.0)
        session.writeText(
            Json.encodeToString(
                SessionState.serializer(),
                seed.copy(
                    spaces = seed.spaces + private,
                    tabs = listOf(Tab(id = "t", spaceId = work.id, url = "https://work.test/")),
                    windows = listOf(
                        WindowState(id = "back", spaceId = private.id, beforePrivateSpaceId = work.id, selectedTabs = mapOf(work.id to "t", private.id to "secret")),
                        WindowState(id = "gone", spaceId = private.id, beforePrivateSpaceId = "deleted"),
                        WindowState(id = "normal", spaceId = work.id, selectedTabs = mapOf(work.id to "t")),
                    ),
                ),
            ),
        )
        val s = BrowserStore(ctx, app.history).current
        assertEquals(WindowState(id = "back", spaceId = work.id, selectedTabs = mapOf(work.id to "t")), s.window("back"))
        assertEquals("the first Space, never a private one", personal.id, s.window("gone")!!.spaceId)
        assertEquals(WindowState(id = "normal", spaceId = work.id, selectedTabs = mapOf(work.id to "t")), s.window("normal"))
    }

    @Test
    fun aTabMovedToAnotherSpaceLeavesEveryWindowThatShowedItInTheOldOne() {
        val store = app.store
        val work = newSpace("Move from")
        val home = newSpace("Move to")
        val tab = store.openTab(work.id, "https://moved.test/", TabKind.TEMP)
        val one = window("move-one", work)
        val two = window("move-two", work)
        one.select(tab.id)
        two.select(tab.id)
        one.moveToSpace(tab.id, home.id)
        assertEquals("this window follows the tab", home.id to tab.id, one.currentSpace().id to one.selectedTabId(home.id))
        assertNull("the other one still shows the old Space", two.selectedTabId(work.id))
        assertTrue(store.current.window("move-two")!!.selectedTabs.isEmpty())
        // A selection an earlier release left behind isn't followed either.
        store.updateWindow("move-two") { it.copy(selectedTabs = mapOf(work.id to tab.id)) }
        assertNull(two.selectedTabId(work.id))
    }

    @Test
    fun aFolderOfOpenTabsGoesWhenItsLastTabIsPinnedSavedOrMoved() {
        val store = app.store
        val space = newSpace("Emptied")
        val other = newSpace("Elsewhere")
        val c = window("emptied-window", space)
        fun folderOf(vararg titles: String, parent: String? = null): Folder {
            val f = store.createFolder(space.id, titles.first(), parentId = parent).also { f -> store.updateFolder(f.id) { it.copy(saved = false) } }
            titles.forEach { store.openTab(space.id, "https://$it.test/", TabKind.TEMP, title = it, folderId = f.id) }
            return f
        }
        fun id(title: String) = store.current.tabs.single { it.title == title }.id

        val tidied = folderOf("a", "b")
        c.pin(id("a"))
        assertNotNull("one tab is left", store.current.folder(tidied.id))
        c.save(id("b"))
        assertNull(store.current.folder(tidied.id))

        val dragged = folderOf("d")
        store.placeTab(id("d"), saved = false, folderId = null, anchorId = null, after = false)
        assertNull("dragged out", store.current.folder(dragged.id))

        val moved = folderOf("m")
        c.moveToSpace(id("m"), other.id)
        assertNull("moved to another Space", store.current.folder(moved.id))

        // Dropped on another tab (SidebarDrag): the folder of both is made inside, so nothing goes too early.
        val outer = folderOf("o1", "o2")
        val inner = store.createFolder(space.id, "Inner", outer.id)
        store.updateFolder(inner.id) { it.copy(saved = false) }
        store.placeTab(id("o1"), false, inner.id, null, after = true)
        store.placeTab(id("o2"), false, inner.id, null, after = true)
        assertNotNull(store.current.folder(outer.id))
        assertEquals(inner.id, store.current.tab(id("o1"))!!.folderId)
        // Its last folder dragged out: the outer one is empty now.
        store.placeFolder(inner.id, saved = false, parentId = null, anchorId = null, after = false)
        assertNull(store.current.folder(outer.id))
        assertNotNull(store.current.folder(inner.id))

        // Saved folders stay when emptied, and moving within a folder keeps it.
        val saved = store.createFolder(space.id, "Saved")
        c.save(id("o1"), saved.id)
        c.unsave(id("o1"))
        assertNotNull(store.current.folder(saved.id))
        store.placeTab(id("o2"), false, inner.id, null, after = false)
        assertNotNull(store.current.folder(inner.id))
    }

    // ---- Import and export --------------------------------------------------------------------

    /** A document provider over real files, opened as Android's own file provider does. */
    class BackupProvider : ContentProvider() {
        var refuse = emptySet<String>()
        lateinit var file: File
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (mode in refuse) throw IllegalArgumentException("Unsupported mode: $mode")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?) = null
        override fun getType(uri: Uri) = "application/json"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    private fun run(job: kotlinx.coroutines.Job) = waitFor("finished") { job.isCompleted }

    @Test
    fun exportingOverALongerFileLeavesAGoodBackup() {
        val space = newSpace("Exported")
        app.store.openTab(space.id, "https://exported.test/", TabKind.TEMP)
        val provider = Robolectric.buildContentProvider(BackupProvider::class.java).create("backup.test").get()
        val uri = Uri.parse("content://backup.test/strata-spaces.json")
        val file = File(dir, "strata-spaces.json").also { provider.file = it }
        // Files that only take some of the modes that replace what is there, too.
        for (refused in listOf(emptySet(), setOf("wt"), setOf("wt", "rwt"))) {
            provider.refuse = refused
            file.writeText("""{"tabs":[${"0".repeat(200_000)}]}""")
            ShadowToast.reset()
            run(SessionFile.export(app, uri))
            val back = runCatching { Json.decodeFromString(SessionState.serializer(), file.readText()) }.getOrNull()
            assertEquals("refusing $refused", listOf("https://exported.test/"), back?.tabs?.filter { it.spaceId == space.id }?.map { it.url })
            assertTrue(ShadowToast.getTextOfLatestToast()?.startsWith("Exported ") == true)
        }
    }

    @Test
    fun anExportOrImportThatFailsSaysSoAndWorksOffTheMainThread() {
        val resolver = shadowOf(app.contentResolver)
        val threads = CopyOnWriteArrayList<Thread>()
        fun input(text: String): Uri {
            val uri = Uri.parse("content://cloud.test/${System.nanoTime()}")
            val bytes = ByteArrayInputStream(text.toByteArray())
            resolver.registerInputStream(uri, object : InputStream() {
                override fun read(): Int { threads += Thread.currentThread(); return bytes.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int { threads += Thread.currentThread(); return bytes.read(b, off, len) }
            })
            return uri
        }
        val main = Looper.getMainLooper().thread
        val spaces = app.store.current.spaces.size

        for (wrong in listOf("not json", """{"name":"some other app's file"}""", """{"spaces":[{"id":1}]}""")) {
            ShadowToast.reset()
            run(SessionFile.import(app, input(wrong)))
            assertEquals("This file isn't a Strata export", ShadowToast.getTextOfLatestToast())
        }
        assertEquals("nothing came in", spaces, app.store.current.spaces.size)

        val theme = app.store.current.spaces.first().theme
        val good = SessionState(spaces = listOf(Space(id = "cloud", name = "Cloud", theme = theme)), tabs = listOf(Tab(id = "c1", spaceId = "cloud", url = "https://c1.test/")))
        val text = Json.encodeToString(SessionState.serializer(), good)
        ShadowToast.reset()
        run(SessionFile.import(app, input(text)))
        assertEquals("Imported 1 Space and 1 tab", ShadowToast.getTextOfLatestToast())
        assertNotNull(app.store.current.tab("c1"))
        ShadowToast.reset()
        run(SessionFile.import(app, input(text)))
        assertEquals("Everything in this file is already here", ShadowToast.getTextOfLatestToast())
        assertEquals(1, app.store.current.tabs.count { it.id == "c1" })

        val out = Uri.parse("content://cloud.test/out")
        resolver.registerOutputStream(out, object : OutputStream() {
            override fun write(b: Int) { threads += Thread.currentThread(); throw java.io.IOException("No space left on device") }
        })
        ShadowToast.reset()
        run(SessionFile.export(app, out))
        assertEquals("Couldn't write the file. Nothing was exported.", ShadowToast.getTextOfLatestToast())
        assertTrue(threads.isNotEmpty())
        assertTrue("a slow provider must not freeze Settings", threads.none { it === main })
    }

    @Test
    fun importedOpenTabsAndSplitsStay() {
        val store = app.store
        val here = newSpace("Already here")
        val known = store.openTab(here.id, "https://known.test/", TabKind.TEMP, title = "Known")
        val twoDaysAgo = System.currentTimeMillis() - 48 * 3600_000L
        fun tab(id: String, space: String, used: Long, folder: String? = null, split: String? = null) =
            Tab(id = id, spaceId = space, url = "https://$id.test/", title = id, lastActiveAt = used, folderId = folder, splitGroupId = split)
        val imported = SessionState(
            spaces = listOf(Space(id = "new", name = "New", theme = here.theme), here, Space(id = "p", name = "Private", theme = here.theme, isPrivate = true)),
            tabs = listOf(
                tab("older", "new", twoDaysAgo - 1000), tab("newer", "new", twoDaysAgo),
                tab("s1", "new", twoDaysAgo - 2000, split = "g1"), tab("s2", "new", twoDaysAgo - 3000, split = "g1"),
                tab("filed", "new", twoDaysAgo - 4000, folder = "f1"), tab("lost", "new", twoDaysAgo - 5000, folder = "not in the file"),
                // Its split partner is here already, so there is no split to put it in.
                known.copy(splitGroupId = "g2"), tab("single", here.id, twoDaysAgo, split = "g2"),
                tab("secret", "p", twoDaysAgo),
            ),
            folders = listOf(Folder(id = "f1", spaceId = "new", name = "Filed", saved = false)),
            splits = listOf(SplitGroup(id = "g1", spaceId = "new", tabIds = listOf("s1", "s2")), SplitGroup(id = "g2", spaceId = here.id, tabIds = listOf(known.id, "single"))),
        )
        val result = store.importSession(imported)

        app.runMaintenance()
        val s = store.current
        assertEquals("not archived at the next cleanup", setOf("older", "newer", "s1", "s2", "filed", "lost"), s.tabsIn("new").map { it.id }.toSet())
        assertEquals("the order they were used in is kept", listOf("newer", "older", "s1", "s2", "filed", "lost"), s.tabsIn("new").sortedByDescending { it.lastActiveAt }.map { it.id })
        assertEquals(listOf("s1", "s2"), s.split("g1")?.tabIds)
        assertEquals("g1", s.tab("s1")!!.splitGroupId)
        assertEquals("f1", s.tab("filed")!!.folderId)
        assertNull("listed at the top level, not lost in a folder that isn't there", s.tab("lost")!!.folderId)
        assertNull(s.split("g2"))
        assertNull(s.tab("single")!!.splitGroupId)
        assertNull(s.tab("secret"))
        assertEquals("a tab that was here isn't touched", known, s.tab(known.id))
        assertEquals(BrowserStore.Imported(spaces = 1, tabs = 7), result)
    }

    // ---- Sync ---------------------------------------------------------------------------------

    private fun account() = FxaAccount("uid1", "user@example.com", "rt", ScopedKey("AAAA", "1-AAAA"))

    private fun listedTabs() = runBlocking { app.sync.localTabs() }.flatMap { it.urlHistory }

    @Test
    fun aTabSentFromAPrivateWindowOpensPrivately() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        fun sent(url: String, title: String, private: Boolean) = ReceivedTab(url, title, "zen1", "Zen", entries = listOf(TabHistoryEntry(title, url, private)))
        fun text(n: android.app.Notification) = listOf(android.app.Notification.EXTRA_TITLE, android.app.Notification.EXTRA_TEXT).map { n.extras.getCharSequence(it)?.toString() }
        fun tab(url: String) = app.store.current.tabs.single { it.url == url }

        app.sync.openReceived(listOf(sent("https://secret.test/page", "Secret page", private = true)))
        assertTrue("not in history, on disk or in the tabs list", app.store.current.space(tab("https://secret.test/page").spaceId)!!.isPrivate)
        assertEquals(emptyList<String>(), listedTabs().filter { "secret.test" in it })
        assertEquals(listOf("Private tab received from Zen", null), text(nm.allNotifications.single()))
        assertEquals(tab("https://secret.test/page").id, shadowOf(nm.allNotifications.single().contentIntent).savedIntent.getStringExtra(BrowserActivity.EXTRA_TAB))
        nm.setNotificationsEnabled(true)
        app.getSystemService(android.app.NotificationManager::class.java).cancelAll()

        // Sent together with an ordinary one: only that one is named, and shown by a tap.
        app.sync.openReceived(listOf(sent("https://secret2.test/", "Secret two", private = true), sent("https://open.test/", "Open page", private = false)))
        assertTrue(app.store.current.space(tab("https://secret2.test/").spaceId)!!.isPrivate)
        assertFalse(app.store.current.space(tab("https://open.test/").spaceId)!!.isPrivate)
        assertEquals(setOf(listOf("Tab received from Zen", "Open page"), listOf("Private tab received from Zen", null)), nm.allNotifications.map(::text).toSet())
        fun opens(title: String) = shadowOf(nm.allNotifications.single { text(it).first() == title }.contentIntent).savedIntent
        assertEquals(tab("https://open.test/").id, opens("Tab received from Zen").getStringExtra(BrowserActivity.EXTRA_TAB))
        assertNull(opens("Tab received from Zen").getStringExtra(BrowserActivity.EXTRA_PRIVATE_URL))
        assertEquals(tab("https://secret2.test/").id, opens("Private tab received from Zen").getStringExtra(BrowserActivity.EXTRA_TAB))
        assertEquals("nothing about private tabs is kept", setOf(tab("https://open.test/").id), app.sync.unseenReceivedTabs())

        // Android ended Strata before it was looked at, and private tabs are never saved: the notification still opens it.
        val open = opens("Private tab received from Zen")
        app.store.removeTabs(setOf(tab("https://secret2.test/").id))
        val main = org.robolectric.Robolectric.buildActivity(BrowserActivity::class.java).create()
        main.newIntent(open)
        val c = main.get().controller
        assertTrue(c.isPrivate())
        assertEquals("https://secret2.test/", app.store.current.tab(c.focusedTabId())!!.url)
        assertEquals("opened once", tab("https://secret2.test/").id, c.focusedTabId())
    }

    @Test
    fun theSavedTabLeftOnScreenIsStillListedWhenTheBackgroundJobStartsStrata() {
        val store = app.store
        val space = newSpace("Listed")
        val elsewhere = newSpace("Looked at long ago")
        fun saved(name: String, sp: Space = space) = store.openTab(sp.id, "https://$name.test/", TabKind.SAVED, title = name)
        val article = saved("article")
        val beside = saved("beside")
        saved("unopened")
        val old = saved("old", elsewhere)
        store.createSplit(listOf(article.id, beside.id))
        // No page is loaded: the process was just started by the job. The windows are as the user left them.
        store.ensureWindow("left", space.id)
        store.updateWindow("left") { it.copy(selectedTabs = mapOf(space.id to article.id, elsewhere.id to old.id)) }
        val closed = saved("closed")
        store.ensureWindow("closed", space.id)
        store.updateWindow("closed") { it.copy(selectedTabs = mapOf(space.id to closed.id), closedAt = 1L) }
        val ours = store.current.tabs.filter { it.spaceId == space.id || it.spaceId == elsewhere.id }.map { it.url }.toSet()
        assertEquals(setOf("https://article.test/", "https://beside.test/"), listedTabs().filter { it in ours }.toSet())
    }

    @Test
    fun tabsOfALockedSpaceAreNotListedOnOtherDevices() {
        val store = app.store
        val locked = newSpace("Locked")
        val sub = store.createSpace("Sub-Space", "S", locked.theme, shareStorageWith = locked.id)
        store.openTab(locked.id, "https://locked.test/", TabKind.TEMP)
        store.openTab(sub.id, "https://sub.test/", TabKind.TEMP)
        assertTrue("https://locked.test/" in listedTabs())
        store.updateGroupSettings(locked.id) { it.copy(lockWithBiometrics = true) }
        assertEquals(emptyList<String>(), listedTabs().filter { "locked.test" in it || "sub.test" in it })
        app.unlock(locked)
        assertEquals("the list doesn't change with each unlock", emptyList<String>(), listedTabs().filter { "locked.test" in it })
    }

    @Test
    fun signingInAgainDoesNotBringBackClearedHistory() {
        val cursors = mapOf("history" to EngineSyncState("h", "1764288000.00"), "bookmarks" to EngineSyncState("b", "1764280000.00"))
        val old = account().copy(
            deviceId = "olddevice",
            sync = SyncState(apiEndpoint = "https://node/", globalSyncId = "g", metaGlobalPayload = "{}", metaGlobalModified = "1", cryptoKeysModified = "1",
                engines = cursors, lastClientsUploadMs = 5, lastTabsUploadMs = 5, lastTabsDigest = "d", backoffUntilMs = 5, lastSyncedAtMs = 7),
        )
        val fresh = account().copy(refreshToken = "rt2")
        val again = app.sync.replacing(old, fresh)
        assertEquals("what was downloaded before isn't downloaded again", cursors, again.sync.engines)
        assertEquals("not a first sync", 7L, again.sync.lastSyncedAtMs)
        assertEquals("the new device uploads its own records, with the server's keys read afresh",
            SyncState(apiEndpoint = "https://node/", globalSyncId = "g", engines = cursors, lastSyncedAtMs = 7), again.sync)
        // The password was reset, not changed: the server's data is new, so everything is read again.
        val reset = app.sync.replacing(old, fresh.copy(syncKey = ScopedKey("BBBB", "2-BBBB")))
        assertEquals(emptyMap<String, EngineSyncState>(), reset.sync.engines)
        // Another account, or a first sign-in.
        assertEquals(SyncState(), app.sync.replacing(old, fresh.copy(uid = "uid2")).sync)
        assertEquals(SyncState(), app.sync.replacing(null, fresh).sync)
    }

    /** Stands in for the Android Keystore, which Robolectric lacks: one key, and the threads that asked for it. */
    class FakeKeyStore : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key { threads += Thread.currentThread(); return key }
        override fun engineLoad(stream: InputStream?, password: CharArray?) {}
        override fun engineStore(stream: OutputStream?, password: CharArray?) {}
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) {}
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) {}
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) {}
        override fun engineDeleteEntry(alias: String?) {}
        override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
        override fun engineContainsAlias(alias: String?) = true
        override fun engineSize() = 1
        override fun engineIsKeyEntry(alias: String?) = true
        override fun engineIsCertificateEntry(alias: String?) = false
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null

        companion object {
            val key: Key = javax.crypto.spec.SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            val threads = CopyOnWriteArrayList<Thread>()
        }
    }

    private class FakeKeyStoreProvider : Provider("AndroidKeyStore", 1.0, "test") {
        init { put("KeyStore.AndroidKeyStore", FakeKeyStore::class.java.name) }
    }

    @Test
    fun startingSignedInNeverWaitsForTheKeystoreAndKeepsTheBackgroundJob() {
        val account = account()
        val main = Looper.getMainLooper().thread
        Security.addProvider(FakeKeyStoreProvider())
        try {
            SecureStore(app, "fxa-account").write(account.toJson())
            FakeKeyStore.threads.clear()
            val sync = SyncController(app)
            waitFor("signed in once the account is read") { sync.account.value != null }
            assertEquals(account, sync.account.value)
            assertTrue(FakeKeyStore.threads.isNotEmpty())
            assertTrue("the first frame waited for it", FakeKeyStore.threads.none { it === main })

            // App start: the periodic job stays, although the account isn't known yet when it is scheduled.
            var failure: Throwable? = null
            val direct = java.util.concurrent.Executor { it.run() }
            Thread {
                try {
                    androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().setExecutor(direct).setTaskExecutor(direct).build())
                    fun jobs() = androidx.work.WorkManager.getInstance(app).getWorkInfosForUniqueWork("firefox-sync").get().filter { !it.state.isFinished }
                    SyncController(app).scheduleBackgroundOnStart()
                    val end = System.currentTimeMillis() + 5_000
                    while (jobs().isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
                    assertEquals(1, jobs().size)
                    // Signed out: it goes.
                    SecureStore(app, "fxa-account").write(null)
                    SyncController(app).scheduleBackgroundOnStart()
                    while (jobs().isNotEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
                    assertEquals(0, jobs().size)
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    for (name in listOf("sDelegatedInstance", "sDefaultInstance")) {
                        androidx.work.impl.WorkManagerImpl::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null, null)
                    }
                }
            }.apply { start(); join(15_000) }
            failure?.let { throw it }
        } finally {
            Security.removeProvider("AndroidKeyStore")
        }
    }
}
