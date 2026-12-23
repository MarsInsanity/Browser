package app.strata.browser

import android.content.ContextWrapper
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.BrowserStore
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.Folder
import app.strata.browser.model.SessionState
import app.strata.browser.model.SplitGroup
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/** session.json is the only copy of the user's Spaces, pins, saved tabs, folders and windows. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class BrowserStoreTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()
    private val dir = File(app.cacheDir, "store-test-${System.nanoTime()}").apply { mkdirs() }
    /** A files dir of its own, so the app's own store never writes over these files. */
    private val ctx = object : ContextWrapper(app) { override fun getFilesDir() = dir }
    private val session = File(dir, "session.json")
    private fun newStore() = BrowserStore(ctx, app.history)

    private fun written(store: BrowserStore): String {
        // Fields that default to the current time are left out when they equal it at write time.
        Thread.sleep(5)
        store.flush()
        repeat(500) {
            if (session.exists()) return session.readText()
            Thread.sleep(10)
        }
        fail("session.json was never written")
        error("unreachable")
    }

    @Test
    fun everythingButPrivateBrowsingSurvivesARestart() {
        val store = newStore()
        val home = store.current.orderedSpaces().first()
        val work = store.createSpace("Work notes", "📝", home.theme, shareStorageWith = home.id)
        store.setSpaceBlocking(work.id, BlockingLevel.STRICT)
        val private = store.createSpace("Private", "🕶️", home.theme, isPrivate = true)
        store.openTab(home.id, "https://mail.example.com/", TabKind.PIN, title = "Mail")
        val projects = store.createFolder(work.id, "Projects")
        val saved = store.openTab(work.id, "https://docs.example.com/", TabKind.SAVED, title = "Docs", folderId = projects.id)
        store.updateTab(saved.id) { it.copy(url = "https://docs.example.com/page", customTitle = "Team docs", zoom = 125, keepLoaded = true) }
        val a = store.openTab(work.id, "https://a.example.com/", TabKind.TEMP)
        val b = store.openTab(work.id, "https://b.example.com/", TabKind.TEMP)
        store.createSplit(listOf(a.id, b.id))
        val p1 = store.openTab(private.id, "https://secret-one.example.com/", TabKind.TEMP)
        val p2 = store.openTab(private.id, "https://secret-two.example.com/", TabKind.SAVED)
        store.createFolder(private.id, "Secret folder")
        store.createSplit(listOf(p1.id, p2.id))
        store.ensureWindow("main", work.id)
        store.selectTab("main", a.id)
        store.ensureWindow("closed", home.id)
        store.updateWindow("closed") { it.copy(closedAt = 1_764_000_000_000L, sidebarVisible = false) }

        val text = written(store)
        for (secret in listOf("secret-one", "secret-two", "Secret folder", p1.id, p2.id)) {
            assertFalse("$secret was written to disk", text.contains(secret))
        }

        val before = store.current
        val after = newStore().current
        assertEquals(before.spaces, after.spaces)
        assertEquals(before.tabs.filter { it.spaceId != private.id }, after.tabs)
        assertEquals(before.folders.filter { it.spaceId != private.id }, after.folders)
        assertEquals(before.splits.filter { it.spaceId != private.id }, after.splits)
        assertEquals(before.windows, after.windows)
    }

    @Test
    fun referencesThatNoLongerResolveAreDroppedOnLoad() {
        val store = newStore()
        val space = store.current.orderedSpaces().first()
        val kept = Tab(id = "kept", spaceId = space.id, url = "https://kept.example.com/", folderId = "gone-folder", splitGroupId = "solo")
        val partner = Tab(id = "partner", spaceId = space.id, url = "https://partner.example.com/", splitGroupId = "solo")
        val orphan = Tab(id = "orphan", spaceId = "gone-space", url = "https://orphan.example.com/")
        val state = store.current.copy(
            tabs = listOf(kept, partner, orphan),
            folders = listOf(Folder(id = "child", spaceId = space.id, parentId = "gone-parent", name = "Child"), Folder(id = "lost", spaceId = "gone-space", name = "Lost")),
            // Its other tab was deleted in a crash mid-edit: a split of one isn't a split.
            splits = listOf(SplitGroup(id = "solo", spaceId = space.id, tabIds = listOf("partner", "deleted"))),
        )
        session.writeText(Json.encodeToString(SessionState.serializer(), state))

        val loaded = newStore().current
        assertEquals(listOf("kept", "partner"), loaded.tabs.map { it.id })
        assertNull(loaded.tab("kept")!!.folderId)
        assertTrue(loaded.tabs.all { it.splitGroupId == null })
        assertEquals(emptyList<SplitGroup>(), loaded.splits)
        assertEquals(listOf(Folder(id = "child", spaceId = space.id, parentId = null, name = "Child")), loaded.folders)
    }

    @Test
    fun aSessionFileFromAnEarlierReleaseStillLoads() {
        // As written by 0.1.x releases (November 2026). A model change that can't read it loses every
        // Space and tab on update: give new fields defaults instead of changing or removing old ones.
        session.writeText(
            """
            {"spaces":[
             {"id":"s-home","name":"Personal","icon":"🏠","theme":{"background":[4294967295,4293848814],"accent":[4280391411],"paletteId":"material"},"order":0.0,"createdAt":1764000000000},
             {"id":"s-work","name":"Work","icon":"sym:briefcase","theme":{"background":[4278190080],"accent":[4294198070],"texture":0.2,"pattern":"dots","angle":45.0,"readabilityFade":0.3,"lightText":true},
              "settings":{"blocking":"STRICT","searchEngine":"duckduckgo","desktopMode":true,"routedHosts":["github.com"],"lockWithBiometrics":true,"cleanupHours":24,"retentionDays":30},"order":1.0,"createdAt":1764000000001},
             {"id":"s-notes","name":"Work notes","theme":{"background":[4278190080],"accent":[4294198070]},"storageId":"s-work","order":2.0,"createdAt":1764000000002}],
            "tabs":[
             {"id":"t-pin","spaceId":"s-home","kind":"PIN","url":"https://mail.example.com/","title":"Mail","homeUrl":"https://mail.example.com/","lastActiveAt":1764000000000,"createdAt":1764000000000},
             {"id":"t-saved","spaceId":"s-work","kind":"SAVED","url":"https://docs.example.com/page","title":"Docs","homeUrl":"https://docs.example.com/","customTitle":"Team docs","folderId":"f-projects","order":1.0,"keepLoaded":true,"zoom":125,"lastActiveAt":1764000000003,"createdAt":1764000000003},
             {"id":"t-a","spaceId":"s-work","url":"https://a.example.com/","title":"A","splitGroupId":"g-1","openerId":"t-saved","order":-1.0,"lastActiveAt":1764000000004,"createdAt":1764000000004},
             {"id":"t-b","spaceId":"s-work","url":"https://b.example.com/","title":"B","folderId":"f-today","splitGroupId":"g-1","order":-2.0,"lastActiveAt":1764000000005,"createdAt":1764000000005},
             {"id":"t-hidden","spaceId":"s-home","url":"https://login.example.com/?code=1","hidden":true,"lastActiveAt":1764000000006,"createdAt":1764000000006}],
            "folders":[
             {"id":"f-projects","spaceId":"s-work","name":"Projects","color":4294198070,"icon":"📁"},
             {"id":"f-old","spaceId":"s-work","parentId":"f-projects","name":"Old","order":1.0,"expanded":false},
             {"id":"f-today","spaceId":"s-work","name":"Today","saved":false}],
            "splits":[{"id":"g-1","spaceId":"s-work","tabIds":["t-a","t-b"],"weights":[1.0,2.0],"focusedTabId":"t-b"}],
            "windows":[
             {"id":"main","spaceId":"s-work","selectedTabs":{"s-work":"t-a","s-home":"t-pin"},"sidebarVisible":false},
             {"id":"w2","spaceId":"s-home","isBlank":true,"beforePrivateSpaceId":"s-work","closedAt":1764000000500},
             {"id":"ct","spaceId":"s-home","customTab":true}],
            "onboarded":true}
            """.trimIndent(),
        )
        val s = newStore().current
        assertEquals(listOf("s-home", "s-work", "s-notes"), s.orderedSpaces().map { it.id })
        val work = s.space("s-work")!!
        assertEquals(BlockingLevel.STRICT, work.settings.blocking)
        assertEquals(listOf("github.com"), work.settings.routedHosts)
        assertEquals(24, work.settings.cleanupHours)
        assertEquals(true, work.theme.lightText)
        assertEquals("s-work", s.space("s-notes")!!.storageId)
        assertEquals("s-home", s.space("s-home")!!.storageId)
        assertEquals(listOf("t-pin", "t-saved", "t-a", "t-b", "t-hidden"), s.tabs.map { it.id })
        val saved = s.tab("t-saved")!!
        assertEquals(TabKind.SAVED, saved.kind)
        assertEquals("https://docs.example.com/", saved.homeUrl)
        assertEquals("Team docs", saved.displayTitle)
        assertEquals(125, saved.zoom)
        assertEquals("f-projects", saved.folderId)
        assertTrue(s.tab("t-hidden")!!.hidden)
        assertEquals("f-projects", s.folder("f-old")!!.parentId)
        assertFalse(s.folder("f-today")!!.saved)
        assertEquals(listOf(1f, 2f), s.split("g-1")!!.weights)
        assertEquals("g-1", s.tab("t-b")!!.splitGroupId)
        assertEquals(mapOf("s-work" to "t-a", "s-home" to "t-pin"), s.window("main")!!.selectedTabs)
        assertEquals(1764000000500, s.window("w2")!!.closedAt)
        assertTrue(s.window("ct")!!.customTab)
        assertTrue(s.onboarded)
    }

    @Test
    fun anUnreadableSessionFileIsKeptBeforeTheSeedReplacesIt() {
        val broken = """{"spaces":[{"id":"s-1","name":"Mine","theme":{"background":[1],"accent":[2]}}],"tabs":[{"id":"t","spaceId":"s-1","kind":"SOMETHING_NEW","url":"https://a/"}]}"""
        session.writeText(broken)
        val store = newStore()
        assertEquals(listOf("Personal", "Work"), store.current.orderedSpaces().map { it.name })
        session.delete()
        assertTrue(written(store).contains("Personal"))
        val copies = dir.listFiles()!!.filter { it.name.startsWith("session.json.broken-") }
        assertEquals(1, copies.size)
        assertEquals(broken, copies.single().readText())
    }

    @Test
    fun privateTabsLeaveNoPageStateOnDisk() {
        val host = object : WindowHost {
            override val windowId = "store-test-window"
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
        app.engine.registerHost(host)
        ShadowLooper.idleMainLooper() // the start-up clean-up of private tabs runs first
        val normal = app.store.openTab(app.store.current.orderedSpaces().first { !it.isPrivate }.id, "https://news.example.com/", TabKind.TEMP)
        val private = app.store.openTab(app.privateSpace().id, "https://secret.example.com/", TabKind.TEMP)
        for (t in listOf(normal, private)) app.engine.attach(t.id, FrameLayout(app), host)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)

        for (t in listOf(normal, private)) shadowOf(app.engine.session(t.id).webView!!).pushEntryToHistory(t.url)

        app.engine.persistStates()
        app.engine.awaitStateWrites()
        val states = File(app.filesDir, "tabstate")
        assertTrue("a normal tab's history is kept", File(states, "${normal.id}.bin").exists())
        assertFalse("a private tab's history is never written", File(states, "${private.id}.bin").exists())
        for (t in listOf(normal, private)) app.engine.close(t.id)
        app.engine.unregisterHost(host)
    }
}
