package app.strata.browser.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.AtomicFile
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.strata.browser.BrowserActivity
import app.strata.browser.BuildConfig
import app.strata.browser.R
import app.strata.browser.StrataApp
import app.strata.browser.data.HistoryItem
import app.strata.browser.model.SplitLayout
import app.strata.browser.model.Space
import app.strata.browser.model.TabKind
import app.strata.browser.ui.sync.deleteSignInProfile
import app.strata.browser.ui.theme.Palettes
import app.strata.browser.util.Urls
import app.strata.sync.BookmarkNode
import app.strata.sync.BookmarkType
import app.strata.sync.ClientInfo
import app.strata.sync.EngineStatus
import app.strata.sync.FxaAccount
import app.strata.sync.FxaAuth
import app.strata.sync.LocalData
import app.strata.sync.LocalTab
import app.strata.sync.LocalVisit
import app.strata.sync.OAuthFlow
import app.strata.sync.ReceivedTab
import app.strata.sync.RemoteClient
import app.strata.sync.SyncClient
import app.strata.sync.SyncException
import app.strata.sync.SyncOptions
import app.strata.sync.SyncResult
import app.strata.sync.WebChannelBridge
import app.strata.sync.ZenItem
import app.strata.sync.ZenSpaces
import app.strata.sync.ZenTab
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class SyncStatus(
    val running: Boolean = false,
    val lastSyncMs: Long = 0,
    val error: String? = null,
    val needsSignIn: Boolean = false,
    /** What the last pass, which otherwise worked, couldn't do. */
    val warning: String? = null,
)

@Serializable
data class SyncPrefs(
    val engines: Set<String> = setOf("clients", "tabs", "history", "bookmarks", "spaces"),
    /** Space whose history is uploaded and receives synced history; null = not chosen yet (the first Space is, on first use). */
    val historySpaceId: String? = null,
    val deviceName: String? = null,
    /** Zen space uuid → Strata Space id, so re-importing updates instead of duplicating. */
    val importedSpaces: Map<String, String> = emptyMap(),
    /** Zen tab id → Strata tab id, and Zen folder id → Strata folder id, for the same reason. */
    val importedTabs: Map<String, String> = emptyMap(),
    val importedFolders: Map<String, String> = emptyMap(),
    /** The "Zen Bookmarks" folder the bookmark import fills. */
    val bookmarksFolderId: String? = null,
    /** The history Space that got Zen's recent history; another one (picked in Settings) gets it on its next pass. */
    val historyDownloadedTo: String? = null,
)

/**
 * App side of Firefox Sync: keeps the Mozilla account, runs sync passes, polls for tabs sent
 * from Zen, and imports Zen spaces and bookmarks into Strata.
 */
class SyncController(private val app: StrataApp) {
    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
    val auth by lazy { FxaAuth(http) }
    private val client by lazy { SyncClient(http, auth) }
    private val secure = SecureStore(app, "fxa-account")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefsFile = app.getSharedPreferences("strata_sync", Context.MODE_PRIVATE)

    /** Null until [savedAccount] has read it (and while signed out). */
    private val _account = MutableStateFlow<FxaAccount?>(null)
    val account: StateFlow<FxaAccount?> = _account

    private val _status = MutableStateFlow(
        prefsFile.getBoolean(NEEDS_SIGN_IN, false).let { needs ->
            SyncStatus(lastSyncMs = prefsFile.getLong("last_sync", 0), needsSignIn = needs, error = if (needs) SIGN_IN_AGAIN else null)
        },
    )
    val status: StateFlow<SyncStatus> = _status

    private val _clients = MutableStateFlow<List<RemoteClient>>(emptyList())
    val remoteClients: StateFlow<List<RemoteClient>> = _clients

    private val _zen = MutableStateFlow<ZenSpaces?>(null)
    val zenSpaces: StateFlow<ZenSpaces?> = _zen

    private val _bookmarks = MutableStateFlow<BookmarkNode?>(null)
    val bookmarks: StateFlow<BookmarkNode?> = _bookmarks

    // The server sends spaces and bookmarks again only when they change, so the last download is kept
    // on disk: without it the imports would stay unavailable after every process restart.
    private val zenFile = AtomicFile(File(app.filesDir, "sync-zen-spaces.json"))
    private val bookmarksFile = AtomicFile(File(app.filesDir, "sync-zen-bookmarks.json"))
    private val savedDownloads = scope.launch {
        read(zenFile)?.let { t -> runCatching { ZenSpaces.fromRecords(json.parseToJsonElement(t).jsonArray.map { it.jsonObject }) }.getOrNull() }
            ?.let { _zen.compareAndSet(null, it) }
        read(bookmarksFile)?.let { runCatching { json.decodeFromString(BookmarkNode.serializer(), it) }.getOrNull() }
            ?.let { _bookmarks.compareAndSet(null, it) }
    }

    private val _prefs = MutableStateFlow(
        prefsFile.getString("prefs", null)?.let { runCatching { json.decodeFromString(SyncPrefs.serializer(), it) }.getOrNull() } ?: SyncPrefs(),
    )
    val prefs: StateFlow<SyncPrefs> = _prefs

    val signedIn: Boolean get() = _account.value != null

    fun updatePrefs(transform: (SyncPrefs) -> SyncPrefs) {
        _prefs.value = transform(_prefs.value)
        prefsFile.edit().putString("prefs", json.encodeToString(SyncPrefs.serializer(), _prefs.value)).apply()
    }

    private fun persist(account: FxaAccount?) {
        _account.value = account
        runCatching { secure.write(account?.toJson()) }.onFailure { Log.e(TAG, "Could not store account", it) }
    }

    // Bumped (under [accountLock]) whenever the account is signed out or replaced, so a pass or poll that
    // started before can't save its older copy over it and sign the user back in.
    private val accountLock = Any()
    private val generation = AtomicInteger()

    // Reading it asks the Android Keystore, which can take a while: never on the main thread, where the first frame
    // would wait for it. Whatever acts on being signed out waits for this first.
    private val savedAccount = scope.launch {
        val saved = runCatching { secure.read()?.let { FxaAccount.fromJson(it) } }.getOrNull() ?: return@launch
        synchronized(accountLock) { _account.compareAndSet(null, saved) }
    }

    private fun currentAccount(): Pair<Int, FxaAccount?> = synchronized(accountLock) { generation.get() to _account.value }

    /** Saves [account] from work that started at [gen]; false (and nothing saved) if the account changed since. */
    private fun persistIfCurrent(gen: Int, account: FxaAccount): Boolean = synchronized(accountLock) {
        if (generation.get() != gen) return false
        persist(account)
        true
    }

    private fun read(file: AtomicFile): String? = runCatching { if (file.baseFile.exists()) String(file.readFully()) else null }.getOrNull()

    private fun write(file: AtomicFile, text: String?): Boolean {
        if (text == null) {
            file.delete()
            return !file.baseFile.exists()
        }
        return runCatching {
            val out = file.startWrite()
            try {
                out.write(text.toByteArray())
                file.finishWrite(out)
            } catch (t: Throwable) {
                file.failWrite(out)
                throw t
            }
        }.onFailure { Log.w(TAG, "Could not save ${file.baseFile.name}", it) }.isSuccess
    }

    internal fun keepZenSpaces(zen: ZenSpaces) {
        _zen.value = zen
        write(zenFile, JsonArray(zen.buildUploadRecords()).toString())
    }

    internal fun keepBookmarks(root: BookmarkNode) {
        _bookmarks.value = root
        write(bookmarksFile, json.encodeToString(BookmarkNode.serializer(), root))
    }

    internal fun keepRemoteClients(clients: List<RemoteClient>, wipedEngines: Set<String> = emptySet()) {
        if ("clients" in wipedEngines) {
            _clients.value = emptyList()
            return
        }
        // Remote tabs are untrusted: the palette opens them through the typed-address path.
        _clients.value = clients.filter { !it.isStale }.map { client ->
            client.copy(tabs = client.tabs.filter { Urls.isHttp(it.url) })
        }
    }

    private fun forgetZenSpaces(): Boolean {
        _zen.value = null
        return write(zenFile, null)
    }

    private fun forgetBookmarks(): Boolean {
        _bookmarks.value = null
        return write(bookmarksFile, null)
    }

    private fun forgetDownloads() {
        forgetZenSpaces()
        forgetBookmarks()
    }

    val deviceName: String
        get() = _prefs.value.deviceName ?: "Strata on ${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"

    // ---- Sign-in --------------------------------------------------------------------------

    fun beginSignIn(pairingUrl: String? = null): OAuthFlow =
        if (pairingUrl != null) auth.beginPairingFlow(pairingUrl) else auth.beginOAuthFlow(entrypoint = "strata", email = _account.value?.email)

    fun bridgeFor(flow: OAuthFlow) = WebChannelBridge(flow, supportedEngines = listOf("tabs", "history", "bookmarks", "passwords"), signedInAccount = _account.value)

    suspend fun completeSignIn(flow: OAuthFlow, outcome: WebChannelBridge.Outcome.OAuthCode): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val fresh = auth.completeOAuthFlow(flow, outcome)
            savedDownloads.join()
            savedAccount.join()
            val old = _account.value
            // Signing in again (an expired session) keeps the account; another one never replaces it.
            if (old != null) check(old.uid == fresh.uid) { "That's a different Mozilla account. Sign out in Settings > Sync first." }
            if (old?.uid != fresh.uid) forgetDownloads()
            var acct = replacing(old, fresh)
            val gen = synchronized(accountLock) { persist(acct); generation.incrementAndGet() }
            acct = runCatching { auth.registerOrUpdateDevice(acct, deviceName, "tablet") }.getOrElse { acct }
            if (!persistIfCurrent(gen, acct)) return@runCatching // signed out meanwhile
            // The sign-in this replaced (Sign In Again, or a pairing code scanned while signed in) would stay on the
            // account as a second Strata device that sent tabs go to and nobody sees: remove its device and token,
            // and its records when they are in another account (in this one, the first pass deletes them).
            if (old != null && old.refreshToken != acct.refreshToken) {
                scope.launch { runCatching { if (old.uid == acct.uid) auth.signOut(old) else client.signOut(old) } }
            }
            updatePrefs { p -> p.copy(engines = p.engines - outcome.declinedEngines.toSet()) }
            _status.value = _status.value.copy(needsSignIn = false, error = null)
            needsSignIn(false) // and schedules the background job
            syncNow(manual = true)
        }.onFailure { Log.w(TAG, "Sign-in failed", it) }
    }

    /** What to tell the user when a sign-in couldn't finish (the details are in the log). */
    fun signInFailureText(t: Throwable): String = when {
        t is java.io.IOException || t is SyncException.Network -> "Couldn't reach Mozilla to finish signing in. Check your connection and try again."
        t is SyncException.SignInFailed && t.message?.contains("keys_jwe missing") == true ->
            "Your Mozilla account has no password, so it can't sync. Set one in your account settings, then try again."
        t is SyncException.Backoff -> "Mozilla's servers are busy. Try again in a few minutes."
        else -> "Sign-in couldn't finish. Try again."
    }

    /**
     * The account to keep when [fresh] replaces [old]. Same Mozilla account: keep our old record id, so the
     * first pass deletes the clients and tabs records written under it (and hides them meanwhile) instead of
     * listing this tablet's own old record as another device for a week. Keep where our downloads were, too: from the
     * start again, they would bring back the history cleared here. (After a password reset, with a new sync key, the
     * server holds new data.) What only the old sign-in's device sent, and the server's keys, are done afresh.
     */
    internal fun replacing(old: FxaAccount?, fresh: FxaAccount): FxaAccount {
        if (old == null || old.uid != fresh.uid) return fresh
        return fresh.copy(
            clientId = fresh.clientId ?: old.clientId ?: old.deviceId,
            sync = old.sync.copy(
                metaGlobalModified = null, metaGlobalPayload = null, cryptoKeysModified = null, cryptoKeys = null,
                engines = if (old.syncKey.kid == fresh.syncKey.kid) old.sync.engines else emptyMap(),
                lastClientsUploadMs = 0, lastTabsUploadMs = 0, lastTabsDigest = null, backoffUntilMs = 0,
            ),
        )
    }

    /**
     * Finishes a sign-in in the app's scope, so closing the sheet (or its window) while "Connecting…" can't
     * cancel the code exchange halfway: the code is single-use, and a refresh token minted by then would be
     * neither kept nor destroyed. [done] runs on the main thread.
     */
    fun finishSignIn(flow: OAuthFlow, outcome: WebChannelBridge.Outcome.OAuthCode, done: (Result<Unit>) -> Unit) {
        scope.launch {
            val result = completeSignIn(flow, outcome)
            withContext(Dispatchers.Main) { done(result) }
        }
    }

    /** Signs out here at once; removing our records and device from the account follows in the background. */
    fun signOut() {
        val acct = _account.value ?: return
        val gen = synchronized(accountLock) { persist(null); generation.incrementAndGet() }
        _clients.value = emptyList()
        _status.value = SyncStatus()
        prefsFile.edit().remove(NEEDS_SIGN_IN).apply()
        deleteSignInProfile() // in case the sign-in sheet's session outlived it
        scope.launch {
            // Wait for a pass or poll still running: it drops what it got, and can't upload our records again
            // after they are deleted.
            mutex.withLock {
                if (generation.get() == gen) {
                    _clients.value = emptyList()
                    forgetDownloads()
                    _status.value = SyncStatus()
                    runCatching { WorkManager.getInstance(app).cancelUniqueWork(WORK) }
                }
            }
            runCatching { client.signOut(acct) }
        }
    }

    // ---- Sync -----------------------------------------------------------------------------

    fun syncNow(manual: Boolean = false) {
        if (_account.value == null) return
        scope.launch { syncOnce(manual) }
    }

    /** Runs a pass, then polls for sent tabs. False if the sync server couldn't be reached (the background job retries soon). */
    suspend fun syncOnce(manual: Boolean): Boolean {
        savedAccount.join()
        if (_account.value == null || !mutex.tryLock()) return true
        try {
            val (gen, acct) = currentAccount()
            if (acct == null) return true
            val reached = runPass(acct, gen, manual)
            // Sent tabs come from the account server, not Sync storage: a failed pass (backoff, storage
            // errors, setup) must not stop them. Only a dead sign-in does.
            if (!_status.value.needsSignIn) pollCommands()
            return reached
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun runPass(acct: FxaAccount, gen: Int, manual: Boolean): Boolean {
        try {
            _status.value = _status.value.copy(running = true, error = null)
            savedDownloads.join()
            val historySpace = historySpace()
            val newHistorySpace = isNewHistorySpace(acct, historySpace)
            val unsynced = historySpace?.let { app.history.unsyncedHistory(it.storageId, 400) }.orEmpty()
            val local = LocalData(
                deviceName = deviceName,
                openTabs = localTabs(),
                historyToUpload = unsynced.map { (item, visits) -> LocalVisit(item.id, item.url, item.title, visits, item.syncGuid) },
                historySince = System.currentTimeMillis() - 30L * 86_400_000,
                // No history Space (it was deleted): leave history alone until one is picked in Settings.
                engines = _prefs.value.engines.let { if (historySpace == null) it - "history" else it },
                clientInfo = ClientInfo(appPackage = app.packageName, device = Build.MODEL, version = BuildConfig.VERSION_NAME),
                // No copy (e.g. saved by an older version): download again even though the server's is unchanged.
                forceDownload = buildSet {
                    if (_zen.value == null) add(ZenSpaces.COLLECTION)
                    if (_bookmarks.value == null) add("bookmarks")
                    if (newHistorySpace) add("history") // Zen's last 30 days, as on the first sync
                },
                onWipeEngine = ::wipeEngine,
            )
            val sync = SyncClient(http, auth, SyncOptions(ignoreBackoff = manual))
            val result = sync.sync(acct, local)
            if (generation.get() != gen) return true // signed out (or in again) during the pass: drop it
            if (result.engineStatus["tabs"] == EngineStatus.SYNCED) sentTabs = local.openTabs
            keepRemoteClients(result.remoteClients, result.wipedEngines)
            if (result.engineStatus["spaces"] != EngineStatus.UNCHANGED) result.zenSpaces?.let { keepZenSpaces(it) }
            if (result.engineStatus["bookmarks"] != EngineStatus.UNCHANGED) result.bookmarks?.let { keepBookmarks(it) }
            if ("history" !in result.wipedEngines) historySpace?.let { sp ->
                val failed = app.history.failedWrites
                applyHistory(sp.storageId, result, unsynced.map { (item, _) -> item })
                app.history.awaitWrites()
                // Not saved (the storage is full): keep the account as it was, so the next pass downloads it again.
                check(app.history.failedWrites == failed) { "the downloaded history could not be saved" }
                if (newHistorySpace && result.engineStatus["history"] == EngineStatus.SYNCED) updatePrefs { it.copy(historyDownloadedTo = sp.id) }
            }
            // Last: its cursors say that everything above is saved, so a pass cut off before this comes again.
            if (!persistIfCurrent(gen, result.account)) return true
            for (cmd in result.clientCommands) {
                if (cmd.command == "logout") { signOut(); return true } // disconnected from another device
            }
            val now = System.currentTimeMillis()
            prefsFile.edit().putLong("last_sync", now).apply()
            val signInWorksAgain = _status.value.needsSignIn
            result.errors.forEach { Log.w(TAG, it) }
            _status.value = SyncStatus(lastSyncMs = now, warning = partialSyncText(result.errors))
            if (signInWorksAgain) needsSignIn(false)
        } catch (e: SyncException) {
            if (e.account?.let { persistIfCurrent(gen, it) } == false) return true
            // A dead sign-in stays dead (across restarts too) until a pass works again or the user signs in again.
            if (e is SyncException.AuthRequired) needsSignIn(true)
            _status.value = _status.value.copy(
                running = false,
                needsSignIn = e is SyncException.AuthRequired || _status.value.needsSignIn,
                error = when (e) {
                    is SyncException.AuthRequired -> SIGN_IN_AGAIN
                    is SyncException.SetupRequired -> "Open Zen and turn on Sync to finish setting up."
                    is SyncException.Backoff -> "The sync server asked to wait a while."
                    is SyncException.Network -> "Couldn't reach the sync server."
                    is SyncException.UpgradeRequired -> e.message ?: "Update Strata to keep syncing."
                    is SyncException.WipeFailed -> "Couldn't wipe this device's synced data. Sync will retry."
                    else -> "Sync failed. Strata will try again later."
                },
            )
            return e !is SyncException.Network
        } catch (e: CancellationException) {
            throw e // stopped (Android ended the background job): not a failure to show
        } catch (t: Throwable) {
            Log.e(TAG, "Sync failed", t)
            _status.value = _status.value.copy(running = false, error = "Sync failed. Strata will try again later.")
        } finally {
            _status.value = _status.value.copy(running = false)
        }
        return true
    }

    /** Applies a remote engine wipe to local sync state, not the user's tabs, Spaces or saved library. */
    internal suspend fun wipeEngine(name: String): Boolean = when (name) {
        "clients" -> { _clients.value = emptyList(); true }
        "tabs" -> {
            // Only the remote mirror is engine data; the user's open tabs stay.
            _clients.value = _clients.value.map { it.copy(tabs = emptyList(), tabGroups = emptyMap()) }
            true
        }
        "history" -> {
            val space = historySpace()
            val failed = app.history.failedWrites
            if (space != null) {
                app.history.clearHistory(space.storageId)
                app.history.awaitWrites()
            }
            if (app.history.failedWrites != failed) false
            else {
                updatePrefs { it.copy(historyDownloadedTo = null) }
                true
            }
        }
        "bookmarks" -> forgetBookmarks()
        "spaces" -> forgetZenSpaces()
        "passwords" -> true // Strata keeps no local logins.
        else -> false
    }

    /**
     * True when [space] hasn't had Zen's recent history yet (picked for history in Settings): the pass downloads it.
     * An account that downloaded history before Strata kept track of this has it in its history Space already, and
     * downloading it again would bring back history cleared here.
     */
    internal fun isNewHistorySpace(acct: FxaAccount, space: Space?): Boolean {
        if (space == null) return false
        if (_prefs.value.historyDownloadedTo == null && acct.sync.engines["history"]?.lastSync != null) {
            updatePrefs { it.copy(historyDownloadedTo = space.id) }
        }
        return space.id != _prefs.value.historyDownloadedTo
    }

    /** A short line for the engines a pass that otherwise worked couldn't sync (its errors are for the log). */
    internal fun partialSyncText(errors: List<String>): String? {
        val first = errors.firstOrNull() ?: return null
        if ("not enabled in meta/global" in first) return "Zen hasn't synced open tabs yet. Open Zen and sync once."
        if (first.startsWith("device registration failed")) return "This tablet couldn't register with your account yet, so sent tabs may not arrive."
        val labels = mapOf("clients" to "devices", "tabs" to "open tabs", "history" to "history", "bookmarks" to "bookmarks", "spaces" to "Zen spaces", "passwords" to "passwords")
        val what = errors.mapNotNull { labels[it.substringBefore(':')] }.distinct()
        return if (what.isEmpty()) "Some items didn't sync. Strata will try again." else "Couldn't sync ${what.joinToString(" or ")} this time."
    }

    /** Saves what a pass brought for the history Space's [storageId]; [uploaded] are the rows it was given to upload. */
    internal fun applyHistory(storageId: String, result: SyncResult, uploaded: List<HistoryItem>) {
        for (v in result.remoteHistory) {
            // Sync records are untrusted: never import a non-web address into local history.
            if (!Urls.isHttp(v.url)) continue
            // Another device's GUID for the page, so its visits from here update that record (not a derived one: we wrote it).
            val guid = v.id.takeIf { it.isNotEmpty() && it != SyncClient.historyGuidForUrl(v.url) }
            app.history.mergeRemoteVisit(storageId, v.url, v.title, v.lastVisitMs, guid)
        }
        val readVisits = uploaded.associate { it.id to it.visits }
        app.history.markSynced(result.uploadedHistoryIds.associateWith { readVisits[it] ?: 0 })
        // Deleted in Zen: gone here too (suggestions included), and never sent back up with its old visits.
        app.history.applySyncDeletions(storageId, result.deletedHistoryAtMs) { SyncClient.historyGuidForUrl(it) }
    }

    /**
     * Opens tabs sent from Zen ("Send tab to device"). Only with [mutex] held: two polls, or a poll and a
     * pass that saves an older copy of the account, would otherwise handle the same command twice.
     */
    private suspend fun pollCommands() {
        val (gen, acct) = currentAccount()
        if (acct == null) return
        val (tabs, updated) = runCatching { auth.pollDeviceCommands(acct) }.getOrNull() ?: return
        if (!persistIfCurrent(gen, updated)) return
        if (tabs.isEmpty()) return
        withContext(Dispatchers.Main) { openReceived(tabs) }
    }

    internal fun openReceived(tabs: List<ReceivedTab>) {
        val space = historySpace() ?: app.store.current.orderedSpaces().firstOrNull { !it.isPrivate } ?: return
        // Sent from a private window: opened in private browsing, so out of history, off the disk and unnamed here.
        val (fromPrivate, normal) = tabs.filter { Urls.isHttp(it.url) }.partition { it.entries.lastOrNull()?.private == true }
        val ids = normal.map { t -> app.store.openTab(space.id, t.url, TabKind.TEMP, title = t.title, nextToOpener = false).id }
        val privateIds = fromPrivate.map { t -> app.store.openTab(app.privateSpace().id, t.url, TabKind.TEMP, title = t.title, nextToOpener = false).id }
        if (ids.isEmpty() && privateIds.isEmpty()) return
        val from = tabs.mapNotNull { it.senderName }.distinct().singleOrNull() ?: "another device"
        fun received(what: String, count: Int) = if (count == 1) "${what.replaceFirstChar { it.uppercase() }} received from $from" else "$count ${what}s received from $from"
        if (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            // Nobody saw them arrive (the background job): keep them for when Strata is opened again.
            prefsFile.edit().putStringSet(UNSEEN_RECEIVED, unseenReceivedTabs() + ids).apply()
            // A toast from the background goes unseen: say it in a notification, which shows the tab when tapped.
            // One for each private tab: they are never saved, so once Android has ended Strata only its notification
            // still knows the address.
            var shown = ids.isEmpty() || notifyReceived(received("tab", normal.size), normal.first().let { it.title.ifBlank { it.url } }, ids.first())
            fromPrivate.zip(privateIds).forEach { (t, id) -> shown = notifyReceived(received("private tab", 1), null, id, privateUrl = t.url) && shown }
            if (shown) return
        }
        Toast.makeText(app, received(if (normal.isEmpty()) "private tab" else "tab", ids.size + privateIds.size), Toast.LENGTH_LONG).show()
    }

    /** [page]: what the page is, none for a private tab. False when notifications are off (or not allowed): the caller shows a toast instead. */
    private fun notifyReceived(text: String, page: String?, tab: String, privateUrl: String? = null): Boolean {
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return false
        val nm = app.getSystemService(NotificationManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(RECEIVED_CHANNEL, "Tabs from other devices", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val show = Intent(app, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(BrowserActivity.ACTION_SHOW_TAB).putExtra(BrowserActivity.EXTRA_TAB, tab)
        if (privateUrl != null) show.putExtra(BrowserActivity.EXTRA_PRIVATE_URL, privateUrl)
        val open = PendingIntent.getActivity(app, tab.hashCode(), show, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(app, RECEIVED_CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(text)
            .setContentText(page)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return runCatching { nm.notify(tab.hashCode(), n) }.isSuccess
    }

    /**
     * Tabs received while Strata was in the background. The inactive-tab cleanup leaves them alone until Strata is
     * opened again, and they count as used from then: a tab sent the evening before must not be archived the moment
     * Strata is opened the next morning, before the user has seen it.
     */
    fun unseenReceivedTabs(): Set<String> = prefsFile.getStringSet(UNSEEN_RECEIVED, null).orEmpty()

    private fun markReceivedSeen() {
        val ids = unseenReceivedTabs()
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis()
        ids.forEach { id -> app.store.updateTab(id) { it.copy(lastActiveAt = now) } }
        prefsFile.edit().remove(UNSEEN_RECEIVED).apply()
    }

    private var foregroundPolls: Job? = null

    fun onForeground() {
        markReceivedSeen()
        // Nothing can push sent tabs to us, so keep looking for them while Strata is in front.
        foregroundPolls?.cancel()
        foregroundPolls = scope.launch {
            while (true) {
                delay(FOREGROUND_POLL_MS)
                if (_account.value != null) pollIfIdle()
            }
        }
        scope.launch {
            savedAccount.join()
            if (_account.value == null) return@launch
            val last = _status.value.lastSyncMs
            if (System.currentTimeMillis() - last > 10 * 60_000) syncOnce(manual = false) else pollIfIdle()
        }
    }

    fun onBackground() {
        foregroundPolls?.cancel()
        foregroundPolls = null
        // Zen lists our tabs as of the last sync: send the ones open when the user left. Through WorkManager, so the
        // pass finishes even once the process is cached or frozen.
        scope.launch {
            savedAccount.join()
            if (!leavingNeedsSync()) return@launch
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(5, TimeUnit.SECONDS)
                .build()
            runCatching { WorkManager.getInstance(app).enqueueUniqueWork(LEAVE_WORK, ExistingWorkPolicy.REPLACE, req) }
        }
    }

    /** The open tabs the last pass sent (null: none yet this run). */
    @Volatile private var sentTabs: List<LocalTab>? = null

    /** True when the tabs Zen sees from us are not the ones open now. */
    internal suspend fun leavingNeedsSync(): Boolean = backgroundWanted && "tabs" in _prefs.value.engines && localTabs() != sentTabs

    /** Polls for sent tabs unless a pass is running (it polls when it ends) or the sign-in was revoked (as a pass does). */
    private suspend fun pollIfIdle() {
        if (_status.value.needsSignIn || !mutex.tryLock()) return
        try {
            pollCommands()
        } finally {
            mutex.unlock()
        }
    }

    /**
     * The Space whose history is synced. The first Space is chosen once and then kept, so reordering Spaces
     * doesn't start sending another Space's history; null once the chosen Space is deleted.
     */
    internal fun historySpace(): Space? {
        val s = app.store.current
        val id = _prefs.value.historySpaceId
            ?: s.orderedSpaces().firstOrNull { !it.isPrivate }?.id?.also { first -> updatePrefs { it.copy(historySpaceId = first) } }
        return s.space(id)?.takeIf { !it.isPrivate }
    }

    /**
     * This tablet's open tabs for the tabs record: never private Spaces or (hidden) Custom Tab pages, and pins and
     * saved tabs only while open (loaded, away from their home page, or the tab a window shows: the background job can
     * start Strata with no page loaded). An unopened saved tab is a bookmark, not an open tab, and imported bookmarks or
     * Zen pins would otherwise push the real open tabs out of the record. None of a Space with a lock either, unlocked
     * or not: on the other device anyone could read them.
     */
    internal suspend fun localTabs(): List<LocalTab> = withContext(Dispatchers.Main.immediate) { // the engine is main-thread state
        val s = app.store.current
        val unlisted = s.spaces.filter { it.isPrivate || app.lockRequired(it, s) }.map { it.id }.toSet()
        val shown = s.windows.filter { it.closedAt == null && !it.customTab }
            .mapNotNull { w -> s.tab(w.spaceId?.let { w.selectedTabs[it] }) }
            .flatMap { t -> s.split(t.splitGroupId)?.tabIds ?: listOf(t.id) }.toSet()
        s.tabs.asSequence()
            .filter { !it.hidden && it.spaceId !in unlisted && Urls.isHttp(it.url) }
            .filter { it.kind == TabKind.TEMP || it.url != (it.homeUrl ?: it.url) || it.id in shown || app.engine.isLoaded(it.id) }
            .sortedByDescending { it.lastActiveAt }
            .take(200)
            .map { LocalTab(title = it.displayTitle.take(200), urlHistory = listOf(it.url), icon = null, lastUsedMs = it.lastActiveAt, pinned = it.kind == TabKind.PIN) }
            .toList()
    }

    /** The background job is wanted while signed in with a sign-in that still works. */
    internal val backgroundWanted: Boolean get() = _account.value != null && !prefsFile.getBoolean(NEEDS_SIGN_IN, false)

    /** [scheduleBackground] at app start: only once the account is known, or it would remove the job every time. */
    fun scheduleBackgroundOnStart() {
        scope.launch {
            savedAccount.join()
            scheduleBackground()
        }
    }

    /** Schedules the background job when [backgroundWanted]; otherwise removes it. */
    fun scheduleBackground() {
        if (!backgroundWanted) {
            // Signed out, or the sign-in was revoked: waking up every half hour can't do anything until the next sign-in.
            runCatching { WorkManager.getInstance(app).cancelUniqueWork(WORK) }
            return
        }
        val req = PeriodicWorkRequestBuilder<SyncWorker>(30, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
            .build()
        runCatching {
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(WORK, periodicPolicy, req)
            prefsFile.edit().putInt(JOB_SPEC, JOB_SPEC_VERSION).apply()
        }
    }

    /**
     * UPDATE once, so a job scheduled by an older version takes the current constraints (keeping its schedule), then
     * KEEP. UPDATE on every start reschedules the waiting job each time, and in a process the job itself started (this
     * runs in StrataApp.onCreate) WorkManager can then refuse the run that woke it as out of date.
     */
    internal val periodicPolicy: ExistingPeriodicWorkPolicy
        get() = if (prefsFile.getInt(JOB_SPEC, 0) < JOB_SPEC_VERSION) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP

    /** Remembers (across restarts) that the sign-in stopped working, or works again, and schedules the job to match. */
    private fun needsSignIn(needed: Boolean) {
        prefsFile.edit().putBoolean(NEEDS_SIGN_IN, needed).apply()
        scheduleBackground()
    }

    // ---- Imports --------------------------------------------------------------------------

    /**
     * Mirrors Zen's spaces into Strata: each Zen space becomes a Space (spaces in the same Zen
     * container share website data, like Sub-Spaces), pinned tabs become saved tabs (with folders
     * and splits), and essentials become pins. Re-importing adds what's missing.
     */
    fun importZenSpaces(): Int {
        val zen = _zen.value ?: return 0
        val store = app.store
        val order = zen.layout?.spaces.orEmpty()
        val spaces = zen.spaces.sortedBy { order.indexOf(it.uuid).let { i -> if (i < 0) Int.MAX_VALUE else i } }
        val containerStorage = mutableMapOf<String, String>()
        val tabIds = mutableMapOf<String, String>()
        val folderIds = mutableMapOf<String, String>()
        var imported = 0
        spaces.forEachIndexed { index, zs ->
            val existingId = _prefs.value.importedSpaces[zs.uuid]?.takeIf { store.current.space(it) != null }
            val space = existingId?.let { store.current.space(it) } ?: run {
                val icon = zs.icon?.takeIf { it.isNotBlank() && !it.startsWith("chrome:") && !it.contains("/") } ?: "✦"
                val sharedWith = zs.containerGuid?.let { containerStorage[it] }
                store.createSpace(zs.name.ifBlank { "Zen Space" }, icon, Palettes.themeFor(Palettes.all[(index + 3) % Palettes.all.size]), shareStorageWith = sharedWith)
                    .also { sp -> updatePrefs { p -> p.copy(importedSpaces = p.importedSpaces + (zs.uuid to sp.id)) } }
            }
            zs.containerGuid?.let { containerStorage.putIfAbsent(it, space.id) }
            // Skip what an earlier import brought over while it is still here (by id; tabs imported before ids were
            // kept are matched by their home page, against tabs of the same kind only).
            val here = store.current.tabsIn(space.id)
            val pinUrls = here.filter { it.kind == TabKind.PIN }.mapTo(mutableSetOf()) { it.homeUrl ?: it.url }
            val savedUrls = here.filter { it.kind == TabKind.SAVED }.mapTo(mutableSetOf()) { it.homeUrl ?: it.url }
            val openUrls = here.filter { it.kind == TabKind.TEMP }.mapTo(mutableSetOf()) { it.url }
            fun add(t: ZenTab, kind: TabKind, urls: MutableSet<String>, folderId: () -> String?): String? {
                if (!Urls.isHttp(t.url) || store.current.tab(_prefs.value.importedTabs[t.tabId]) != null || !urls.add(t.url)) return null
                val parent = folderId()
                val id = store.openTab(space.id, t.url, kind, title = t.title, folderId = parent).id
                // A name the user gave it in Zen is a custom title: the page's own title replaces `title` on load.
                t.staticLabel?.let { store.renameTab(id, it) }
                // After everything placed before it, folders included (they count their order apart from tabs).
                if (kind == TabKind.SAVED) store.placeTab(id, saved = true, folderId = parent, anchorId = null, after = true)
                tabIds[t.tabId] = id
                imported++
                return id
            }
            for (t in zen.essentials(zs.containerGuid)) add(t, TabKind.PIN, pinUrls) { null }
            // A folder is made (or found) only once something is added to it, so a folder whose tabs are all here
            // already, or that the user deleted after moving its tabs out, doesn't come back empty.
            // [seen]: the folders above, so folders that are each other's parent on the server can't recurse forever.
            fun addItems(items: List<ZenItem>, seen: Set<String>, folderId: () -> String?) {
                for (item in items) when (item) {
                    is ZenItem.Tab -> add(item.tab, TabKind.SAVED, savedUrls, folderId)
                    is ZenItem.Folder -> if (item.folder.folderId !in seen) {
                        val zf = item.folder
                        val name = zf.name.ifBlank { "Folder" }
                        var id: String? = null
                        addItems(zen.folderItems(zf.folderId), seen + zf.folderId) {
                            id ?: run {
                                val parentId = folderId()
                                // Saved folders only: saved tabs put in a folder of open tabs are never listed.
                                val known = store.current.folder(_prefs.value.importedFolders[zf.folderId] ?: folderIds[zf.folderId])
                                    ?.takeIf { it.spaceId == space.id && it.saved }
                                (known ?: store.current.folders.firstOrNull { it.spaceId == space.id && it.saved && it.name == name && it.parentId == parentId }
                                    ?: store.createFolder(space.id, name, parentId).also { store.placeFolder(it.id, saved = true, parentId, anchorId = null, after = true) }).id
                                    .also { id = it; folderIds[zf.folderId] = it }
                            }
                        }
                    }
                    is ZenItem.Split -> {
                        val ids = item.split.tabs.mapNotNull { zen.tab(it) }.mapNotNull { add(it, TabKind.SAVED, savedUrls, folderId) }
                        val layout = when (item.split.gridType) {
                            "vsep" -> SplitLayout.COLUMNS
                            "hsep" -> SplitLayout.ROWS
                            else -> if (ids.size >= 3) SplitLayout.GRID else SplitLayout.COLUMNS
                        }
                        if (ids.size >= 2) store.createSplit(ids, layout)
                    }
                }
            }
            addItems(zen.pinnedItems(zs.uuid), emptySet()) { null }
            for (t in zen.normalTabs(zs.uuid)) add(t, TabKind.TEMP, openUrls) { null }
        }
        val now = store.current
        updatePrefs { p ->
            p.copy(
                importedTabs = p.importedTabs.filterValues { now.tab(it) != null } + tabIds,
                importedFolders = p.importedFolders.filterValues { now.folder(it) != null } + folderIds,
            )
        }
        return imported
    }

    /**
     * Copies Zen/Firefox bookmarks into a saved "Zen Bookmarks" folder of [spaceId]. Importing again fills the same
     * folder with the bookmarks it doesn't have yet; folders are made only for bookmarks that are added.
     */
    fun importBookmarks(spaceId: String): Int {
        val root = _bookmarks.value ?: return 0
        val store = app.store
        var count = 0
        val previous = store.current.folder(_prefs.value.bookmarksFolderId)?.takeIf { it.spaceId == spaceId && it.saved }
        val inPrevious = previous?.let { store.descendantFolders(it.id) + it.id }.orEmpty()
        val have = store.current.tabs.filter { it.folderId != null && it.folderId in inPrevious }.map { it.homeUrl ?: it.url }.toSet()
        var topId = previous?.id
        val top = {
            topId ?: store.createFolder(spaceId, "Zen Bookmarks").id.also { id ->
                topId = id
                store.placeFolder(id, saved = true, parentId = null, anchorId = null, after = true)
                updatePrefs { it.copy(bookmarksFolderId = id) }
            }
        }
        fun walk(node: BookmarkNode, folderId: () -> String) {
            for (child in node.children) {
                if (count >= 2000) return
                when (child.type) {
                    BookmarkType.BOOKMARK -> child.url?.takeIf { Urls.isHttp(it) && it !in have }?.let { url ->
                        val parent = folderId()
                        val id = store.openTab(spaceId, url, TabKind.SAVED, title = child.title ?: url, folderId = parent).id
                        store.renameTab(id, child.title) // the bookmark's name stays once the page loads
                        store.placeTab(id, saved = true, folderId = parent, anchorId = null, after = true) // keep the bookmarks' order
                        count++
                    }
                    BookmarkType.FOLDER -> if (child.children.isNotEmpty()) {
                        val name = child.title?.ifBlank { null } ?: folderName(child.guid)
                        var id: String? = null
                        walk(child) {
                            id ?: run {
                                val parentId = folderId()
                                (store.current.folders.firstOrNull { it.id in inPrevious && it.parentId == parentId && it.name == name }?.id
                                    ?: store.createFolder(spaceId, name, parentId).id.also { f ->
                                        store.updateFolder(f) { it.copy(expanded = false) }
                                        store.placeFolder(f, saved = true, parentId, anchorId = null, after = true)
                                    })
                                    .also { id = it }
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
        walk(root, top)
        return count
    }

    private fun folderName(guid: String) = when {
        guid.startsWith("toolbar") -> "Bookmarks Toolbar"
        guid.startsWith("menu") -> "Bookmarks Menu"
        guid.startsWith("unfiled") -> "Other Bookmarks"
        guid.startsWith("mobile") -> "Mobile Bookmarks"
        else -> "Folder"
    }

    class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result {
            val app = applicationContext as StrataApp
            // Couldn't reach the server: try again soon (with backoff) instead of in half an hour.
            return if (app.sync.syncOnce(manual = false)) Result.success() else Result.retry()
        }
    }

    companion object {
        private const val TAG = "StrataSync"
        private const val WORK = "firefox-sync"
        private const val LEAVE_WORK = "firefox-sync-leave"
        private const val FOREGROUND_POLL_MS = 3 * 60_000L
        private const val UNSEEN_RECEIVED = "unseen_received_tabs"
        private const val NEEDS_SIGN_IN = "needs_sign_in"
        private const val JOB_SPEC = "job_spec"
        private const val JOB_SPEC_VERSION = 2 // 2: waits for the battery not to be low
        private const val RECEIVED_CHANNEL = "received-tabs"
        private const val SIGN_IN_AGAIN = "Sign in again to keep syncing."
    }
}
