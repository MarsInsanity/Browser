package app.strata.browser

import android.view.KeyEvent
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.input.Shortcuts
import app.strata.browser.model.TabKind
import app.strata.browser.sync.SyncController
import app.strata.browser.sync.SyncStatus
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.customtab.CustomTabConfig
import app.strata.browser.ui.sync.DevicesList
import app.strata.browser.ui.sync.SyncDialog
import app.strata.sync.BookmarkNode
import app.strata.sync.BookmarkType
import app.strata.sync.EngineSyncState
import app.strata.sync.FxaAccount
import app.strata.sync.FxaAuth
import app.strata.sync.ReceivedTab
import app.strata.sync.RemoteClient
import app.strata.sync.RemoteTab
import app.strata.sync.RemoteVisit
import app.strata.sync.ScopedKey
import app.strata.sync.SyncClient
import app.strata.sync.SyncException
import app.strata.sync.SyncResult
import app.strata.sync.SyncState
import app.strata.sync.WebChannelBridge
import app.strata.sync.ZenSpaces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** App side of Zen/Firefox Sync (SyncController and its UI). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SyncTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    /** The controller's private state, for showing the UI as a signed-in account would see it. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> SyncController.state(name: String) =
        SyncController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as MutableStateFlow<T>

    private fun signedInAccount() = FxaAccount("uid1", "user@example.com", "rt", ScopedKey("AAAA", "1-AAAA"))

    @Test
    fun theTabsRecordLeavesOutCustomTabPagesAndPrivateSpaces() {
        val store = app.store
        val space = store.current.orderedSpaces().first { !it.isPrivate }
        val private = store.createSpace("Private", "P", space.theme, isPrivate = true)
        store.openTab(space.id, "https://example.com/open", TabKind.TEMP)
        store.openTab(space.id, "https://example.com/reset?token=secret", TabKind.TEMP, hidden = true)
        store.openTab(private.id, "https://example.com/private", TabKind.TEMP)

        val urls = runBlocking { app.sync.localTabs() }.flatMap { it.urlHistory }
        assertTrue(urls.contains("https://example.com/open"))
        assertEquals(emptyList<String>(), urls.filter { "secret" in it || "private" in it })
    }

    @Test
    fun theTabsRecordHasOpenTabsNotTheSavedLibrary() {
        val store = app.store
        val space = store.current.orderedSpaces().first { !it.isPrivate }
        store.openTab(space.id, "https://example.com/open", TabKind.TEMP)
        // An imported library (bookmarks, Zen pins) is newer than the open tab but was never opened here.
        val bookmarks = (1..20).map { store.openTab(space.id, "https://example.com/bookmark$it", TabKind.SAVED) }
        store.openTab(space.id, "https://example.com/pin", TabKind.PIN)
        // A saved tab in use has left its home page.
        store.updateTab(bookmarks[0].id) { it.copy(url = "https://example.com/bookmark1/article") }

        val urls = runBlocking { app.sync.localTabs() }.flatMap { it.urlHistory }.toSet()
        assertEquals(setOf("https://example.com/open", "https://example.com/bookmark1/article"), urls.filter { "example.com" in it }.toSet())
    }

    @Test
    fun historyStaysWithItsSpaceWhenSpacesAreReorderedOrDeleted() {
        val store = app.store
        val first = store.current.orderedSpaces().first { !it.isPrivate }
        assertEquals(first.id, app.sync.historySpace()?.id)
        assertEquals("chosen once, then kept", first.id, app.sync.prefs.value.historySpaceId)

        val other = store.createSpace("Work", "W", first.theme)
        store.moveSpace(other.id, 0)
        assertEquals(other.id, store.current.orderedSpaces().first().id)
        assertEquals("another Space's history is never sent", first.id, app.sync.historySpace()?.id)

        store.deleteSpace(first.id)
        assertEquals(null, app.sync.historySpace())
    }

    @Test
    fun zensHistoryIsDownloadedAgainOnlyIntoANewlyPickedSpace() {
        val sync = SyncController(app)
        val first = app.store.current.orderedSpaces().first { !it.isPrivate }
        val other = app.store.createSpace("Work", "W", first.theme)
        assertTrue("a new sign-in's first pass downloads Zen's last 30 days", sync.isNewHistorySpace(signedInAccount(), first))

        // Updated from a version that didn't keep track: Zen's history is in the history Space already, and downloading it
        // again would bring back what was cleared here since.
        val synced = signedInAccount().copy(sync = SyncState(engines = mapOf("history" to EngineSyncState(lastSync = "1764288000.00"))))
        assertFalse(sync.isNewHistorySpace(synced, first))
        assertEquals(first.id, sync.prefs.value.historyDownloadedTo)

        // A Space picked for history in Settings gets it.
        assertTrue(sync.isNewHistorySpace(synced, other))
    }

    @Test
    fun nonWebTabsFromSyncAreNotPublished() {
        val sync = app.sync
        val good = RemoteTab("Good", "https://sync-tab-good.example.com/", null, lastUsed = 2)
        val bad = listOf(
            RemoteTab("JS", "javascript:alert(1)", null, lastUsed = 5),
            RemoteTab("Content", "content://settings/system", null, lastUsed = 4),
            RemoteTab("File", "file:///data/data/app.strata.browser/shared_prefs/private.xml", null, lastUsed = 3),
            RemoteTab("Data", "data:text/html,hello", null, lastUsed = 1),
        )
        sync.keepRemoteClients(listOf(
            RemoteClient("zen1", "Zen", "desktop", "fxa1", lastModified = 1, tabs = bad + good),
            RemoteClient("stale", "Stale", "desktop", "fxa2", lastModified = 1, tabs = listOf(good), isStale = true),
        ))
        val clients = sync.remoteClients.value
        assertEquals(listOf("zen1"), clients.map { it.id })
        assertEquals(listOf(good), clients.single().tabs)
    }

    @Test
    fun aDeviceWithTwoTabsOnOnePageIsListedWithoutCrashing() {
        val sync = app.sync
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        val tabs = listOf(
            RemoteTab("YouTube", "https://www.youtube.com/", null, lastUsed = 3),
            RemoteTab("YouTube", "https://www.youtube.com/", null, lastUsed = 2),
            RemoteTab("GitHub", "https://github.com/", null, lastUsed = 1),
        )
        sync.state<List<RemoteClient>>("_clients").value =
            listOf(RemoteClient("zen1", "Zen on Desktop", "desktop", "fxa1", lastModified = 1, tabs = tabs))
        val c = WindowController(app, "devices-window")
        compose.setContent { DevicesList(c) }
        compose.onNodeWithText("GitHub").assertExists()
        assertEquals(1, compose.onAllNodesWithText("YouTube").fetchSemanticsNodes().size)
    }

    @Test
    fun theDevicesPanelSaysWhySyncIsntWorking() {
        val sync = app.sync
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        val status = sync.state<SyncStatus>("_status")
        status.value = SyncStatus(running = true)
        val c = WindowController(app, "devices-status-window")
        compose.setContent { DevicesList(c) }
        compose.onNodeWithText("Syncing…").assertExists()

        // The sign-in was revoked: not "open Zen", but a way to sign in again.
        status.value = SyncStatus(needsSignIn = true, error = "Sign in again to keep syncing.")
        compose.onNodeWithText("No other devices yet. Open Zen with Sync turned on.").assertDoesNotExist()
        compose.onNodeWithText("Sign In Again").performClick()
        assertTrue(c.syncDialog)

        status.value = SyncStatus(error = "Couldn't reach the sync server.")
        compose.onNodeWithText("Couldn't reach the sync server.").assertExists()
        compose.onNodeWithText("Try Again").assertExists()
    }

    @Test
    fun syncAndSignInProblemsAreToldInPlainWords() {
        val sync = app.sync
        assertEquals(
            "Couldn't reach Mozilla to finish signing in. Check your connection and try again.",
            sync.signInFailureText(java.net.UnknownHostException("Unable to resolve host \"api.accounts.firefox.com\"")),
        )
        assertTrue(sync.signInFailureText(SyncException.SignInFailed("Sync keys were not released (keys_jwe missing); the account needs a password")).contains("no password"))
        assertEquals("Sign-in couldn't finish. Try again.", sync.signInFailureText(SyncException.SignInFailed("OAuth state mismatch")))

        // A pass that mostly worked says what it couldn't sync, without the server's wording.
        assertEquals(null, sync.partialSyncText(emptyList()))
        assertEquals("Couldn't sync history or bookmarks this time.", sync.partialSyncText(listOf("history: 2 record(s) rejected by the server", "bookmarks: HTTP 500", "history: x")))
        assertEquals("Zen hasn't synced open tabs yet. Open Zen and sync once.", sync.partialSyncText(listOf("tabs: not enabled in meta/global; open Zen and sync once")))
        assertTrue(sync.partialSyncText(listOf("device registration failed: /v1/account/device: HTTP 500"))!!.contains("sent tabs"))
    }

    @Test
    fun zenSpacesAndBookmarksAreStillThereAfterARestart() {
        // The server only sends them again once they change, so the copy from the last download must last.
        val zen = ZenSpaces.fromRecords(
            listOf(
                """{"id":"{aaaa}","kind":"space","data":{"uuid":"{aaaa}","name":"Work","icon":"💼","theme":{"type":"gradient"},"containerGuid":null,"children":["T1"]}}""",
                """{"id":"T1","kind":"tab","data":{"tabId":"T1","url":"https://zen-browser.app/","title":"Zen","pinned":true,"workspaceUuid":"{aaaa}","staticLabel":"Home"}}""",
                """{"id":"layout","kind":"layout","data":{"spaces":["{aaaa}"],"essentials":{}}}""",
            ).map { Json.parseToJsonElement(it).jsonObject },
        )
        val bookmarks = BookmarkNode(
            BookmarkNode.ROOT, BookmarkType.FOLDER, null, null, null,
            listOf(
                BookmarkNode(
                    BookmarkNode.TOOLBAR, BookmarkType.FOLDER, "Bookmarks Toolbar", null, BookmarkNode.ROOT,
                    listOf(BookmarkNode("bmk000000001", BookmarkType.BOOKMARK, "Mozilla", "https://www.mozilla.org/", BookmarkNode.TOOLBAR, tags = listOf("web"))),
                ),
            ),
        )
        app.sync.keepZenSpaces(zen)
        app.sync.keepBookmarks(bookmarks)

        val restarted = SyncController(app)
        runBlocking {
            withTimeout(5_000) {
                assertEquals(zen, restarted.zenSpaces.first { it != null })
                assertEquals(bookmarks, restarted.bookmarks.first { it != null })
            }
        }
    }

    @Test
    fun sentTabsArePolledForWhileStrataIsInFront() {
        val sync = SyncController(app)
        fun polls() = SyncController::class.java.getDeclaredField("foregroundPolls").apply { isAccessible = true }.get(sync) as Job?
        sync.onForeground()
        assertTrue("a foreground session keeps polling", polls()?.isActive == true)
        val first = polls()
        sync.onForeground()
        assertTrue("one loop at a time", first!!.isCancelled && polls()?.isActive == true)
        val second = polls()!!
        sync.onBackground()
        assertTrue(second.isCancelled)
        assertEquals(null, polls())
    }

    @Test
    fun aSyncStoppedByAndroidIsNotShownAsAFailure() {
        val sync = SyncController(app)
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        // The pass waits for the main thread (the tab list) and WorkManager stops the job meanwhile.
        val job = CoroutineScope(Dispatchers.IO).launch { sync.syncOnce(manual = false) }
        waitFor("the pass started") { sync.status.value.running }
        job.cancel()
        val end = System.currentTimeMillis() + 5_000
        while (!job.isCompleted && System.currentTimeMillis() < end) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(job.isCompleted)
        assertEquals(null, sync.status.value.error)
        assertFalse(sync.status.value.running)
    }

    @Test
    fun theBackgroundJobRunsOnlyWhileTheSignInWorks() {
        // (WorkManager isn't initialised under Robolectric: scheduleBackground enqueues or cancels by this.)
        val sync = SyncController(app)
        assertFalse("signed out at startup: no job", sync.backgroundWanted)
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        assertTrue(sync.backgroundWanted)

        // A pass finds the sign-in revoked: no job, also after a restart, until a new sign-in.
        SyncController::class.java.getDeclaredMethod("needsSignIn", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(sync, true)
        assertFalse(sync.backgroundWanted)
        val restarted = SyncController(app)
        restarted.state<FxaAccount?>("_account").value = signedInAccount()
        assertFalse(restarted.backgroundWanted)
        assertTrue("Settings offers Sign In Again from the start", restarted.status.value.needsSignIn)
        // (The lock keeps the remote clean-up from going online.)
        runBlocking { (SyncController::class.java.getDeclaredField("mutex").apply { isAccessible = true }.get(restarted) as Mutex).lock() }
        restarted.signOut()
        val next = SyncController(app)
        next.state<FxaAccount?>("_account").value = signedInAccount()
        assertTrue("a new sign-in starts over", next.backgroundWanted)
        assertFalse(next.status.value.needsSignIn)
    }

    @Test
    fun theBackgroundJobIsUpdatedOnceNotRescheduledOnEveryStart() {
        // A WorkManager for this test only (Robolectric has none), reset afterwards so other tests still see none. Off the
        // main thread, like WorkManager's own (its database refuses the main thread).
        var failure: Throwable? = null
        val direct = java.util.concurrent.Executor { it.run() }
        Thread {
            try {
                androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().setExecutor(direct).setTaskExecutor(direct).build())
                fun job() = androidx.work.WorkManager.getInstance(app).getWorkInfosForUniqueWork("firefox-sync").get().single()
                val sync = SyncController(app)
                sync.state<FxaAccount?>("_account").value = signedInAccount()
                assertEquals("the first time, a job from an older version takes the new constraints", androidx.work.ExistingPeriodicWorkPolicy.UPDATE, sync.periodicPolicy)
                sync.scheduleBackground()
                val scheduled = job()
                // Every start (StrataApp.onCreate, also when the job itself started the process) schedules it again.
                repeat(2) {
                    val restarted = SyncController(app)
                    restarted.state<FxaAccount?>("_account").value = signedInAccount()
                    restarted.scheduleBackground()
                }
                assertEquals(scheduled.id, job().id)
                assertEquals("the waiting job isn't replaced, which would cancel a run that is starting", scheduled.generation, job().generation)
            } catch (t: Throwable) {
                failure = t
            } finally {
                for (name in listOf("sDelegatedInstance", "sDefaultInstance")) {
                    androidx.work.impl.WorkManagerImpl::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null, null)
                }
            }
        }.apply { start(); join(10_000) }
        failure?.let { throw it }
    }

    @Test
    fun leavingStrataSyncsOnlyWhenZenWouldSeeOldTabs() {
        val sync = SyncController(app)
        assertFalse("signed out", runBlocking { sync.leavingNeedsSync() })
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        assertTrue("nothing sent yet", runBlocking { sync.leavingNeedsSync() })

        // A pass sent the tabs open now.
        val sent = runBlocking { sync.localTabs() }
        SyncController::class.java.getDeclaredField("sentTabs").apply { isAccessible = true }.set(sync, sent)
        assertFalse(runBlocking { sync.leavingNeedsSync() })

        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        app.store.openTab(space.id, "https://opened-later.example.com/", TabKind.TEMP)
        assertTrue(runBlocking { sync.leavingNeedsSync() })
        sync.updatePrefs { it.copy(engines = it.engines - "tabs") }
        assertFalse("open tabs aren't shared", runBlocking { sync.leavingNeedsSync() })
    }

    /** Keeps [sync] offline: every request fails, except the sent-tabs poll, which finds nothing and is counted. */
    private fun offline(sync: SyncController): java.util.concurrent.atomic.AtomicInteger {
        val polls = java.util.concurrent.atomic.AtomicInteger()
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (!req.url.encodedPath.endsWith("/v1/account/device/commands")) throw java.io.IOException("offline")
            polls.incrementAndGet()
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json").body(okhttp3.ResponseBody.create(null, """{"index":0,"last":true,"messages":[]}""")).build()
        }.build()
        for ((name, value) in listOf("http\$delegate" to lazyOf(http), "auth\$delegate" to lazyOf(FxaAuth(http)))) {
            SyncController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(sync, value)
        }
        return polls
    }

    @Test
    fun sentTabsStillArriveWhenSyncStorageIsUnavailable() {
        val sync = SyncController(app)
        val polls = offline(sync)
        // The storage server asked to back off: the pass stops before any request.
        val until = System.currentTimeMillis() + 3_600_000
        sync.state<FxaAccount?>("_account").value = signedInAccount().copy(sync = SyncState(backoffUntilMs = until))
        runBlocking { sync.syncOnce(manual = false) }
        assertEquals("The sync server asked to wait a while.", sync.status.value.error)
        assertEquals("sent tabs come from the account server: still polled", 1, polls.get())
    }

    @Test
    fun theForegroundPollWaitsForARunningPass() {
        val sync = SyncController(app)
        val polls = offline(sync)
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        sync.state<SyncStatus>("_status").value = SyncStatus(lastSyncMs = System.currentTimeMillis()) // synced a minute ago: just poll
        val mutex = SyncController::class.java.getDeclaredField("mutex").apply { isAccessible = true }.get(sync) as Mutex
        runBlocking { mutex.lock() } // a pass is running (it polls when it ends)
        sync.onForeground()
        Thread.sleep(300)
        assertEquals("never two polls at once, which would open a sent tab twice", 0, polls.get())
        mutex.unlock()
        sync.onForeground()
        waitFor("polled once the pass is over") { polls.get() == 1 }
        sync.onBackground()
    }

    @Test
    fun aRevokedSignInIsNotPolledEveryFewMinutes() {
        val sync = SyncController(app)
        val polls = offline(sync)
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        // The last pass found the sign-in revoked: a poll would only send the dead token again (and passes don't poll).
        sync.state<SyncStatus>("_status").value = SyncStatus(lastSyncMs = System.currentTimeMillis(), needsSignIn = true)
        sync.onForeground()
        Thread.sleep(300)
        assertEquals(0, polls.get())
        sync.onBackground()
    }

    @Test
    fun signingOutDuringASyncSignsOutAtOnceAndForGood() {
        val sync = SyncController(app)
        fun field(name: String) = SyncController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(sync)
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        // A pass is running (it holds the lock, so the remote clean-up waits and nothing here goes online).
        val passStartedAt = (field("generation") as java.util.concurrent.atomic.AtomicInteger).get()
        runBlocking { (field("mutex") as Mutex).lock() }

        sync.signOut()
        assertEquals("signed out without waiting for the network", null, sync.account.value)
        assertEquals(false, sync.signedIn)

        // The pass ends and tries to save its copy of the account: it must not sign the user back in.
        val save = SyncController::class.java.getDeclaredMethod("persistIfCurrent", Int::class.javaPrimitiveType, FxaAccount::class.java)
            .apply { isAccessible = true }
        assertEquals(false, save.invoke(sync, passStartedAt, signedInAccount()))
        assertEquals(null, sync.account.value)
    }

    @Test
    fun backAndKeysActOnTheSignInSheetNotOnTheTabBehindIt() {
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val opener = app.store.openTab(space.id, "https://example.com/list", TabKind.TEMP)
        val tab = app.store.openTab(space.id, "https://example.com/item", TabKind.TEMP, openerId = opener.id)
        val c = WindowController(app, "sync-sheet-window")
        c.switchSpace(space.id)
        c.select(tab.id)
        c.syncDialog = true
        c.syncPairingUrl = "https://accounts.firefox.com/pair#channel_id=abc"

        // Typing in the sheet: Ctrl+W and Ctrl+1 are the page's, not "close tab" / "select tab 1" behind the sheet.
        assertFalse(Shortcuts.handle(c, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, 0, KeyEvent.META_CTRL_ON)))
        assertFalse(Shortcuts.handle(c, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_1, 0, KeyEvent.META_CTRL_ON)))
        assertNotNull(app.store.current.tab(tab.id))
        assertEquals(tab.id, c.selectedTabId(space.id))

        // Escape closes the sheet.
        assertTrue(Shortcuts.handle(c, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
        assertFalse(c.syncDialog)
        assertEquals(null, c.syncPairingUrl)

        // So does Back, without closing the tab behind it (a TEMP tab with an opener would be archived).
        c.syncDialog = true
        assertTrue(c.handleBack())
        assertFalse(c.syncDialog)
        assertNotNull(app.store.current.tab(tab.id))
        assertEquals(tab.id, c.selectedTabId(space.id))
    }

    @Test
    fun aPairingLinkOpensTheSignInFromCustomTabsAndTheAddressBar() {
        val link = "https://accounts.firefox.com/pair#channel_id=abc123&channel_key=a2V5LWtleQ&v=2"
        // Scanners (Google Lens, the camera) may open the code's link as a Custom Tab.
        val customTab = androidx.browser.customtabs.CustomTabsIntent.Builder().build().intent
        assertFalse(CustomTabConfig.isCustomTab(customTab.setData(android.net.Uri.parse(link))))
        assertTrue(CustomTabConfig.isCustomTab(android.content.Intent(customTab).setData(android.net.Uri.parse("https://example.com/"))))

        // Pasted into the address bar.
        val c = WindowController(app, "pairing-window")
        val tabs = app.store.current.tabs.size
        c.open(link, OpenIn.NEW_TAB)
        assertTrue(c.syncDialog)
        assertEquals(link, c.syncPairingUrl)
        assertEquals(tabs, app.store.current.tabs.size)
    }

    @Test
    fun theSignInSheetOpensInAnEdgeToEdgeWindow() {
        val c = WindowController(app, "sheet-window")
        c.syncDialog = true
        compose.setContent { SyncDialog(c) }
        compose.onNodeWithText("Sync with Zen Browser").assertExists()
    }

    @Test
    fun finishingASignInDoesNotDependOnTheSheet() {
        // The exchange runs in the controller's scope and reports back on the main thread, so the sheet can be
        // closed while "Connecting…" (here there is no sheet at all). A state mismatch fails before any request.
        val sync = SyncController(app)
        val flow = sync.beginSignIn()
        var result: Result<Unit>? = null
        sync.finishSignIn(flow, WebChannelBridge.Outcome.OAuthCode("code", "not-" + flow.state, emptyList())) { result = it }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        assertTrue(result!!.isFailure)
        assertEquals(null, sync.account.value)
    }

    @Test
    fun signingInAgainKeepsTheOldRecordIdSoItsRecordsAreCleanedUp() {
        val sync = app.sync
        val old = signedInAccount().copy(deviceId = "olddevice", clientId = "olddevice")
        val fresh = FxaAccount("uid1", "user@example.com", "rt2", ScopedKey("AAAA", "1-AAAA"))
        // Same account: the first pass sees the old id as ours (deletes its records, never lists it as a device).
        assertEquals("olddevice", sync.replacing(old, fresh).clientId)
        assertEquals("olddevice", sync.replacing(old.copy(clientId = null), fresh).clientId)
        // Another account, or no earlier sign-in: nothing carries over.
        assertEquals(null, sync.replacing(old, fresh.copy(uid = "uid2")).clientId)
        assertEquals(null, sync.replacing(null, fresh).clientId)
    }

    private fun zen(vararg records: String) = ZenSpaces.fromRecords(records.map { Json.parseToJsonElement(it).jsonObject })

    private fun zenTab(id: String, url: String, extra: String = "") =
        """{"id":"$id","kind":"tab","data":{"tabId":"$id","url":"$url","title":"$id","pinned":true,"workspaceUuid":"{aaaa}"$extra}}"""

    @Test
    fun importingZenSpacesAgainAddsOnlyWhatIsMissing() {
        val records = arrayOf(
            """{"id":"{aaaa}","kind":"space","data":{"uuid":"{aaaa}","name":"Work","icon":"W","children":["T1","F1","S1"]}}""",
            """{"id":"E1","kind":"tab","data":{"tabId":"E1","url":"https://mail.example.com/","title":"Mail","essential":true,"pinned":true}}""",
            zenTab("T1", "https://news.example.com/"),
            """{"id":"F1","kind":"folder","data":{"folderId":"F1","name":"","workspaceUuid":"{aaaa}","children":["T2"]}}""",
            zenTab("T2", "https://docs.example.com/", ",\"folderId\":\"F1\""),
            """{"id":"S1","kind":"split","data":{"splitId":"S1","pinned":true,"tabs":["T3","T4"],"workspaceUuid":"{aaaa}"}}""",
            zenTab("T3", "https://left.example.com/"),
            zenTab("T4", "https://right.example.com/"),
            """{"id":"layout","kind":"layout","data":{"spaces":["{aaaa}"],"essentials":{"default":["E1"]}}}""",
        )
        val sync = app.sync
        val store = app.store
        sync.keepZenSpaces(zen(*records))
        assertEquals(5, sync.importZenSpaces())
        val space = store.current.space(sync.prefs.value.importedSpaces["{aaaa}"])!!
        fun tabs() = store.current.tabsIn(space.id)
        fun folders() = store.current.folders.filter { it.spaceId == space.id }
        assertEquals(1, folders().size)

        // The pages were used: the pin and a saved tab left their home pages; a page is open in an ordinary tab.
        val mail = tabs().first { it.kind == TabKind.PIN && it.homeUrl == "https://mail.example.com/" }
        store.updateTab(mail.id) { it.copy(url = "https://mail.example.com/inbox") }
        val news = tabs().first { it.homeUrl == "https://news.example.com/" }
        store.updateTab(news.id) { it.copy(url = "https://news.example.com/today") }
        store.openTab(space.id, "https://new.example.com/", TabKind.TEMP)
        // Zen gained a pinned tab on that page.
        sync.keepZenSpaces(zen(*records, zenTab("T5", "https://new.example.com/")))
        assertEquals("only the new pinned tab", 1, sync.importZenSpaces())
        assertEquals(1, tabs().count { it.kind == TabKind.PIN })
        assertEquals(1, tabs().count { it.kind == TabKind.SAVED && it.url == "https://new.example.com/" })
        assertEquals("the blank-named folder isn't made again", 1, folders().size)

        // The folder is deleted (its tab moves out): importing again doesn't bring it back empty.
        store.deleteFolder(folders().single().id)
        assertEquals(0, sync.importZenSpaces())
        assertEquals(0, folders().size)
    }

    @Test
    fun importingBookmarksAgainFillsTheSameFolder() {
        val sync = app.sync
        val store = app.store
        val space = store.current.orderedSpaces().first { !it.isPrivate }
        fun toolbar(vararg urls: String) = BookmarkNode(
            BookmarkNode.ROOT, BookmarkType.FOLDER, null, null, null,
            listOf(
                BookmarkNode(
                    BookmarkNode.TOOLBAR, BookmarkType.FOLDER, "Bookmarks Toolbar", null, BookmarkNode.ROOT,
                    urls.mapIndexed { i, u -> BookmarkNode("bmk00000000$i", BookmarkType.BOOKMARK, "B$i", u, BookmarkNode.TOOLBAR) },
                ),
            ),
        )
        fun zenFolders() = store.current.folders.filter { it.spaceId == space.id && it.name == "Zen Bookmarks" }
        sync.keepBookmarks(toolbar())
        assertEquals(0, sync.importBookmarks(space.id))
        assertEquals("no bookmarks: no empty folder", 0, zenFolders().size)

        sync.keepBookmarks(toolbar("https://a.example.com/", "https://b.example.com/"))
        assertEquals(2, sync.importBookmarks(space.id))
        sync.keepBookmarks(toolbar("https://a.example.com/", "https://b.example.com/", "https://c.example.com/"))
        assertEquals(1, sync.importBookmarks(space.id))
        assertEquals(1, zenFolders().size)
        assertEquals(1, store.current.folders.count { it.spaceId == space.id && it.name == "Bookmarks Toolbar" })
        assertEquals(3, store.current.tabs.count { it.spaceId == space.id && it.kind == TabKind.SAVED && it.url.contains(".example.com/") && it.folderId != null })
    }

    @Test
    fun importsKeepZenOrderAndSurviveFolderCycles() {
        val sync = app.sync
        val store = app.store
        sync.keepZenSpaces(
            zen(
                """{"id":"{aaaa}","kind":"space","data":{"uuid":"{aaaa}","name":"Work","icon":"W","children":["T1","T2","F1","T3","FA"]}}""",
                zenTab("T1", "https://one.example.com/", ",\"staticLabel\":\"One\""),
                zenTab("T2", "https://two.example.com/"),
                """{"id":"F1","kind":"folder","data":{"folderId":"F1","name":"Docs","workspaceUuid":"{aaaa}","children":["T4"]}}""",
                zenTab("T4", "https://four.example.com/", ",\"folderId\":\"F1\""),
                zenTab("T3", "https://three.example.com/"),
                // Two devices moved these folders into each other before syncing.
                """{"id":"FA","kind":"folder","data":{"folderId":"FA","name":"A","workspaceUuid":"{aaaa}","parentFolderId":"FB","children":["FB","T5"]}}""",
                """{"id":"FB","kind":"folder","data":{"folderId":"FB","name":"B","workspaceUuid":"{aaaa}","parentFolderId":"FA","children":["FA"]}}""",
                zenTab("T5", "https://five.example.com/", ",\"folderId\":\"FA\""),
                """{"id":"layout","kind":"layout","data":{"spaces":["{aaaa}"],"essentials":{}}}""",
            ),
        )
        assertEquals(5, sync.importZenSpaces())
        val space = store.current.space(sync.prefs.value.importedSpaces["{aaaa}"])!!
        val top = store.current.tabsIn(space.id).filter { it.folderId == null }.map { it.url to it.order } +
            store.current.folders.filter { it.spaceId == space.id && it.parentId == null }.map { it.name to it.order }
        assertEquals(
            listOf("https://one.example.com/", "https://two.example.com/", "Docs", "https://three.example.com/", "A"),
            top.sortedBy { it.second }.map { it.first },
        )

        sync.keepBookmarks(
            BookmarkNode(
                BookmarkNode.ROOT, BookmarkType.FOLDER, null, null, null,
                listOf(
                    BookmarkNode(
                        BookmarkNode.TOOLBAR, BookmarkType.FOLDER, "Bookmarks Toolbar", null, BookmarkNode.ROOT,
                        listOf(
                            BookmarkNode("bmk000000001", BookmarkType.BOOKMARK, "First", "https://first.example.com/", BookmarkNode.TOOLBAR),
                            BookmarkNode(
                                "bmk000000002", BookmarkType.FOLDER, "News", null, BookmarkNode.TOOLBAR,
                                listOf(BookmarkNode("bmk000000003", BookmarkType.BOOKMARK, "Paper", "https://paper.example.com/", "bmk000000002")),
                            ),
                            BookmarkNode("bmk000000004", BookmarkType.BOOKMARK, "Last", "https://last.example.com/", BookmarkNode.TOOLBAR),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(3, sync.importBookmarks(space.id))
        // Names the user gave (a Zen label, a bookmark's name) are custom titles, which page loads don't replace.
        store.current.tabs.filter { it.url == "https://first.example.com/" || it.url == "https://one.example.com/" }.forEach { t ->
            store.updateTab(t.id) { it.copy(title = "Loaded page") }
        }
        assertEquals("First", store.current.tabs.single { it.url == "https://first.example.com/" }.displayTitle)
        assertEquals("One", store.current.tabs.single { it.url == "https://one.example.com/" }.displayTitle)
        val toolbar = store.current.folders.first { it.spaceId == space.id && it.name == "Bookmarks Toolbar" }
        val inToolbar = store.current.tabs.filter { it.folderId == toolbar.id }.map { it.url to it.order } +
            store.current.folders.filter { it.parentId == toolbar.id }.map { it.name to it.order }
        assertEquals(listOf("https://first.example.com/", "News", "https://last.example.com/"), inToolbar.sortedBy { it.second }.map { it.first })
    }

    @Test
    fun tabsReceivedInTheBackgroundAreNotArchivedBeforeTheyAreSeen() {
        val sync = app.sync
        val store = app.store
        val space = store.current.orderedSpaces().first { !it.isPrivate }
        // The background job delivered a tab the evening before; Strata wasn't in front.
        sync.openReceived(listOf(ReceivedTab("https://sent.example.com/", "Sent", "zen1", "Zen on Desktop")))
        val sent = store.current.tabs.single { it.url == "https://sent.example.com/" }
        val old = store.openTab(space.id, "https://old.example.com/", TabKind.TEMP)
        val evening = System.currentTimeMillis() - 20 * 3600_000L
        store.updateTab(sent.id) { it.copy(lastActiveAt = evening) }
        store.updateTab(old.id) { it.copy(lastActiveAt = evening) }

        app.runMaintenance() // every 15 minutes, and first thing when Strata is opened
        assertEquals("an ordinary old tab is archived", null, store.current.tab(old.id))
        assertNotNull("the received one waits for the user", store.current.tab(sent.id))

        sync.onForeground() // Strata is in front: the tab counts as used from now
        sync.onBackground()
        assertTrue(store.current.tab(sent.id)!!.lastActiveAt > System.currentTimeMillis() - 60_000)
        assertEquals(emptySet<String>(), sync.unseenReceivedTabs())
    }

    @Test
    fun aTabReceivedInTheBackgroundIsAnnouncedInANotification() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        // Strata isn't in front (the background job): a toast would go unseen.
        app.sync.openReceived(listOf(ReceivedTab("https://sent.example.com/", "Sent page", "zen1", "Zen on Desktop")))
        val sent = app.store.current.tabs.single { it.url == "https://sent.example.com/" }
        val n = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.single()
        assertEquals("Tab received from Zen on Desktop", n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertEquals("Sent page", n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        // Tapping it shows the tab.
        val open = shadowOf(n.contentIntent).savedIntent
        assertEquals(BrowserActivity.ACTION_SHOW_TAB, open.action)
        assertEquals(sent.id, open.getStringExtra(BrowserActivity.EXTRA_TAB))
        assertEquals(null, org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aVisitDuringASyncPassIsUploadedByTheNextOne() {
        val db = app.history
        val sid = app.store.current.orderedSpaces().first { !it.isPrivate }.storageId
        fun unsynced() = db.unsyncedHistory(sid).map { it.first }.filter { it.url.contains(".example.com/") }
        fun waitFor(what: String, cond: () -> Boolean) {
            val end = System.currentTimeMillis() + 5_000
            while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10)
            assertTrue(what, cond())
        }
        db.recordVisit(sid, "https://a.example.com/", "A")
        db.recordVisit(sid, "https://b.example.com/", "B")
        waitFor("both recorded") { unsynced().size == 2 }
        val read = unsynced() // a pass starts: these are uploaded
        db.recordVisit(sid, "https://a.example.com/", "A") // visited again while the pass runs
        waitFor("second visit recorded") { unsynced().first { it.url == "https://a.example.com/" }.visits == 2 }

        db.markSynced(read.associate { it.id to it.visits }) // the pass ends
        waitFor("b is synced") { unsynced().none { it.url == "https://b.example.com/" } }
        assertEquals("a's new visit still goes up", listOf("https://a.example.com/"), unsynced().map { it.url })
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue(what, cond())
    }

    private fun passResult(history: List<RemoteVisit> = emptyList(), deletedAt: Map<String, Long> = emptyMap()) =
        SyncResult(signedInAccount(), emptyList(), null, history, emptyList(), null, emptyList(), deletedHistoryIds = deletedAt.keys.toList(), deletedHistoryAtMs = deletedAt)

    @Test
    fun visitsHereGoIntoTheHistoryRecordZenAlreadyHas() {
        val db = app.history
        val sid = app.store.current.orderedSpaces().first { !it.isPrivate }.storageId
        val zen = "https://zen.example.com/"
        val ours = "https://ours.example.com/"
        fun row(url: String) = db.unsyncedHistory(sid).map { it.first }.firstOrNull { it.url == url }
        // A pass brings Zen's record for one page and, for another, one Strata wrote (its GUID comes from the URL).
        app.sync.applyHistory(sid, passResult(listOf(RemoteVisit(zen, "Zen", 1000, id = "zenGuid00001"), RemoteVisit(ours, "Ours", 1000, id = SyncClient.historyGuidForUrl(ours)))), emptyList())
        // A later pass also sees a record Strata wrote for Zen's page: Zen's GUID stays.
        app.sync.applyHistory(sid, passResult(listOf(RemoteVisit(zen, "Zen", 2000, id = SyncClient.historyGuidForUrl(zen)))), emptyList())
        db.recordVisit(sid, zen, "Zen")
        db.recordVisit(sid, ours, "Ours")
        waitFor("both visited here") { row(zen) != null && row(ours) != null }
        assertEquals("uploaded into Zen's record", "zenGuid00001", row(zen)!!.syncGuid)
        assertEquals("derived from the URL again", null, row(ours)!!.syncGuid)
    }

    @Test
    fun nonWebAddressesFromSyncNeverEnterHistory() {
        val db = app.history
        val sid = app.store.current.orderedSpaces().first { !it.isPrivate }.storageId
        val good = "https://sync-good.example.com/"
        val bad = listOf(
            "javascript:alert(1)",
            "content://settings/system",
            "file:///data/data/app.strata.browser/shared_prefs/private.xml",
            "data:text/html,<script>alert(1)</script>",
        )
        val remote = bad.map { RemoteVisit(it, "Bad", 1000) } + RemoteVisit(good, "Good", 1000)
        app.sync.applyHistory(sid, passResult(remote), emptyList())
        db.awaitWrites()
        val urls = db.recent(sid).map { it.url }
        assertTrue(good in urls)
        assertTrue(bad.none { it in urls })
    }

    @Test
    fun pagesDeletedInZenAreDeletedHereToo() {
        val db = app.history
        val sid = app.store.current.orderedSpaces().first { !it.isPrivate }.storageId
        val fromZen = "https://from-zen.example.com/" // came from Zen's record
        val ours = "https://ours.example.com/" // uploaded from here before GUIDs were kept: matched by the derived one
        val since = "https://visited-since.example.com/"
        val kept = "https://kept.example.com/"
        fun all() = db.recent(sid).map { it.url }.toSet()
        app.sync.applyHistory(sid, passResult(listOf(RemoteVisit(fromZen, "Zen", 1000, id = "zenGuid00002"))), emptyList())
        listOf(ours, since, kept).forEach { db.recordVisit(sid, it, "Page") }
        waitFor("all there") { all().containsAll(listOf(fromZen, ours, since, kept)) }

        val now = System.currentTimeMillis()
        val deleted = mapOf(
            "zenGuid00002" to now,
            SyncClient.historyGuidForUrl(ours) to now,
            SyncClient.historyGuidForUrl(since) to now - 3_600_000, // deleted in Zen before the visit here
        )
        app.sync.applyHistory(sid, passResult(deletedAt = deleted), emptyList())
        waitFor("deleted pages are gone") { fromZen !in all() && ours !in all() }
        assertTrue("a page visited here since stays", since in all())
        assertTrue(kept in all())
        assertEquals(emptyList<String>(), db.search(sid, "from-zen").map { it.url })
    }

    @Test
    fun aRemoteHistoryWipeClearsOnlyTheSyncedSpace() = runBlocking {
        val sync = app.sync
        val space = sync.historySpace()!!
        val other = app.store.createSpace("Other", "O", space.theme)
        app.history.recordVisit(space.storageId, "https://synced.example/", "Synced")
        app.history.recordVisit(other.storageId, "https://local.example/", "Local")
        app.history.awaitWrites()
        assertEquals(listOf("https://synced.example/"), app.history.recent(space.storageId).map { it.url })
        assertEquals(listOf("https://local.example/"), app.history.recent(other.storageId).map { it.url })
        sync.updatePrefs { it.copy(historyDownloadedTo = space.id) }

        assertTrue(sync.wipeEngine("history"))

        assertEquals(emptyList<String>(), app.history.recent(space.storageId).map { it.url })
        assertEquals(listOf("https://local.example/"), app.history.recent(other.storageId).map { it.url })
        assertNull(sync.prefs.value.historyDownloadedTo)
    }

    @Test
    fun remoteWipesClearSyncCachesButKeepTheUserLibrary() = runBlocking {
        val sync = app.sync
        val space = sync.historySpace()!!
        val saved = app.store.openTab(space.id, "https://saved.example/", TabKind.SAVED)
        val zen = zen("""{"id":"{aaaa}","kind":"space","data":{"uuid":"{aaaa}","name":"Work","icon":null,"theme":null,"containerGuid":null,"children":[]}}""")
        val bookmarks = BookmarkNode(BookmarkNode.ROOT, BookmarkType.FOLDER, null, null, null)
        val zenFile = File(app.filesDir, "sync-zen-spaces.json")
        val bookmarksFile = File(app.filesDir, "sync-zen-bookmarks.json")
        sync.keepZenSpaces(zen)
        sync.keepBookmarks(bookmarks)
        val remote = RemoteClient("zen1", "Zen", "desktop", "fxa1", lastModified = 1,
            tabs = listOf(RemoteTab("Page", "https://remote.example/", null, 1)))
        sync.keepRemoteClients(listOf(remote))
        assertTrue(zenFile.exists())
        assertTrue(bookmarksFile.exists())

        assertTrue(sync.wipeEngine("tabs"))
        assertTrue(sync.remoteClients.value.single().tabs.isEmpty())
        assertTrue(sync.remoteClients.value.single().tabGroups.isEmpty())
        assertNotNull(app.store.current.tab(saved.id))
        assertTrue(sync.wipeEngine("clients"))
        assertTrue(sync.remoteClients.value.isEmpty())
        sync.keepRemoteClients(listOf(remote))
        assertEquals(1, sync.remoteClients.value.size)
        sync.keepRemoteClients(listOf(remote), setOf("clients"))
        assertTrue(sync.remoteClients.value.isEmpty())
        assertTrue(sync.wipeEngine("bookmarks"))
        assertTrue(sync.wipeEngine("spaces"))

        assertNull(sync.bookmarks.value)
        assertNull(sync.zenSpaces.value)
        assertFalse(bookmarksFile.exists())
        assertFalse(zenFile.exists())
        assertNotNull(app.store.current.tab(saved.id))
        assertNotNull(app.store.current.space(space.id))
        assertTrue(sync.wipeEngine("passwords"))
        assertFalse(sync.wipeEngine("future"))
    }

    @Test
    fun aFailedCacheDeleteIsNotAcknowledged() = runBlocking {
        val file = File(app.filesDir, "sync-zen-spaces.json")
        file.deleteRecursively()
        assertTrue(file.mkdirs())
        File(file, "child").writeText("x")
        val sync = SyncController(app)

        assertFalse(sync.wipeEngine("spaces"))
        assertTrue(file.exists())
        assertTrue(file.deleteRecursively())
    }

    @Test
    fun updatingTheHistoryDatabaseKeepsItsHistory() {
        val db = android.database.sqlite.SQLiteDatabase.create(null)
        db.execSQL(
            """CREATE TABLE history(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                storage_id TEXT NOT NULL, url TEXT NOT NULL, title TEXT NOT NULL DEFAULT '',
                visits INTEGER NOT NULL DEFAULT 1, last_visit INTEGER NOT NULL, typed INTEGER NOT NULL DEFAULT 0,
                synced INTEGER NOT NULL DEFAULT 0, UNIQUE(storage_id, url))""",
        )
        db.execSQL("INSERT INTO history(storage_id, url, title, last_visit) VALUES('s', 'https://kept.example.com/', 'Kept', 1)")
        app.history.onUpgrade(db, 3, 4)
        db.rawQuery("SELECT url, sync_guid FROM history", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("https://kept.example.com/", c.getString(0))
            assertTrue(c.isNull(1))
        }
        db.close()
    }
}
