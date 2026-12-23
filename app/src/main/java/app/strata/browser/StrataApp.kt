package app.strata.browser

import android.app.Application
import android.app.UiModeManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.strata.browser.adblock.ContentBlocker
import app.strata.browser.adblock.FilterUpdateWorker
import app.strata.browser.data.BrowserStore
import app.strata.browser.data.HistoryDb
import app.strata.browser.data.Settings
import app.strata.browser.data.ThemeMode
import app.strata.browser.engine.Downloads
import app.strata.browser.engine.Favicons
import app.strata.browser.engine.Profiles
import app.strata.browser.engine.TabEngine
import app.strata.browser.engine.UserAgents
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.Space
import app.strata.browser.model.TabKind
import app.strata.browser.model.newId
import app.strata.browser.sync.SyncController
import app.strata.browser.ui.theme.Palettes
import app.strata.browser.util.Urls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

open class StrataApp : Application() {
    lateinit var settings: Settings
        private set
    lateinit var history: HistoryDb
        private set
    lateinit var store: BrowserStore
        private set
    lateinit var blocker: ContentBlocker
        private set
    lateinit var favicons: Favicons
        private set
    lateinit var downloads: Downloads
        private set
    lateinit var engine: TabEngine
        private set
    lateinit var sync: SyncController
        private set

    private val main = Handler(Looper.getMainLooper())

    /** Tidy's model shipped with this build (scripts/fetch-filters.sh can leave it out). */
    val tidyAvailable: Boolean by lazy { runCatching { assets.list("tidy")?.contains("model.bin") == true }.getOrDefault(false) }

    /**
     * Tidy's embedding model, read from the APK for each Tidy (7.5 MB, a few tens of ms) and not
     * kept afterwards. Call off the main thread.
     */
    fun tidyModel(): app.strata.browser.tidy.TidyModel? =
        app.strata.browser.tidy.TidyModel.load { name -> runCatching { assets.open(name) }.getOrNull() }

    /** Saves state when the app leaves the foreground. Unit tests remove it after each test (TestStrataApp). */
    internal lateinit var processObserver: DefaultLifecycleObserver
        private set

    /**
     * Storage ids of the locked Spaces unlocked during this foreground session; cleared when the app
     * leaves. Unlocking one member of a Sub-Space group unlocks the group (one profile, one history).
     */
    val unlockedSpaces = androidx.compose.runtime.mutableStateListOf<String>()

    /** Windows shown since the app started (Settings > Startup > Start on new tab applies to each once). */
    internal val windowsShownThisRun = mutableSetOf<String>()

    /**
     * A lock covers the whole Sub-Space group: set on any member, it locks every member. Private
     * browsing locks with Settings > Privacy > Lock private browsing.
     */
    fun lockRequired(space: Space, s: app.strata.browser.model.SessionState = store.current): Boolean =
        if (space.isPrivate) settings.current.lockPrivate
        else s.spaces.any { it.storageId == space.storageId && it.settings.lockWithBiometrics }

    /** Locked and not unlocked since Strata last went to the background. */
    fun isLocked(space: Space, s: app.strata.browser.model.SessionState = store.current): Boolean =
        lockRequired(space, s) && space.storageId !in unlockedSpaces

    fun unlock(space: Space) {
        if (space.storageId !in unlockedSpaces) unlockedSpaces.add(space.storageId)
    }

    override fun onCreate() {
        super.onCreate()
        // Kept on the device: Settings > About shows them for copying into a bug report.
        app.strata.browser.util.CrashReports.install(this)
        // Password managers (Bitwarden, …) fill web pages through the Android autofill framework.
        // Compose's own autofill reports the browser's text fields as virtual children of its host
        // view, and Android then skips the host's real children: the page WebViews. Off, autofill
        // services see the pages (and no longer offer to fill the address field).
        @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
        androidx.compose.ui.ComposeUiFlags.isSemanticAutofillEnabled = false
        instance = this
        app.strata.browser.ui.theme.SystemPalette.refresh(this)
        settings = Settings(this)
        applyThemeMode()
        history = HistoryDb(this)
        store = BrowserStore(this, history)
        blocker = ContentBlocker(this, settings)
        favicons = Favicons(this)
        downloads = Downloads(this, history)
        engine = TabEngine(this)
        sync = SyncController(this)

        // Start compiling/loading the blocker right away; it is ready long before the first page.
        levelsInUse().forEach { blocker.prepare(it) }
        runCatching { FilterUpdateWorker.schedule(this) }

        if (settings.current.remoteDebugging || BuildConfig.DEBUG) runCatching { WebView.setWebContentsDebuggingEnabled(true) }

        processObserver = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                unlockedSpaces.clear()
                store.flush()
                engine.persistStates()
                blocker.persistStats()
                sync.onBackground()
            }

            override fun onStart(owner: LifecycleOwner) {
                refreshIdentity()
                runMaintenance()
                sync.onForeground()
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(processObserver)

        // Pages already open follow the settings that change how pages behave.
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            settings.state.map { listOf(it.javascript, it.autoplay, it.safeBrowsing, it.forceDarkPages, it.thirdPartyCookies, it.trackpadSwipeNavigation) }
                .distinctUntilChanged().drop(1).collect { engine.refreshPageSettings() }
        }

        migrateDefaults()
        main.post {
            UserAgents.init(this)
            // Nothing private survives a restart: no WebView exists yet, so every private profile can go.
            Profiles.purgePrivate(emptySet())
            Profiles.purgeDeleted(this, store.current.spaces)
            // Private browsing never survives a restart.
            store.current.spaces.filter { it.isPrivate }.forEach { sp ->
                store.removeTabs(store.current.tabsIn(sp.id).map { it.id }.toSet())
                // Site settings left on disk by older builds.
                history.wipeStorage(sp.storageId)
            }
        }
        // Photos and videos taken for uploads (private tabs' too): no page of an earlier process can use them.
        Thread({
            runCatching { java.io.File(cacheDir, "captures").deleteRecursively() }
            // Web archives on their way to Downloads when the process ended, and the second copy of every one that
            // earlier builds kept where no file manager shows it (before Android 10 that was the only copy).
            runCatching { java.io.File(cacheDir, ARCHIVES).deleteRecursively() }
            if (android.os.Build.VERSION.SDK_INT >= 29) runCatching {
                getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)?.listFiles { f -> f.name.endsWith(".mht") }?.forEach { it.delete() }
            }
        }, CAPTURE_CLEANUP).apply { priority = Thread.MIN_PRIORITY }.start()
        // Custom Tabs don't survive the process: their pages and windows go (a recreated Custom
        // Tab opens the addresses it was on again, from its saved state).
        store.current.tabs.filter { it.hidden }.map { it.id }.toSet().takeIf { it.isNotEmpty() }?.let { store.removeTabs(it) }
        store.current.windows.filter { it.customTab }.forEach { store.removeWindow(it.id) }
        scheduleMaintenance()
        sync.scheduleBackgroundOnStart() // or removes it, when signed out
    }

    /**
     * Passes Settings > Appearance on to the system (Android 12+): pages take their color scheme, and Dark
     * pages whether to darken, from the app's night mode. The system remembers it, so System is set too.
     */
    fun applyThemeMode() {
        if (Build.VERSION.SDK_INT < 31) return
        val mode = when (settings.current.themeMode) {
            ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
            ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
            ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
        }
        runCatching { getSystemService(UiModeManager::class.java).setApplicationNightMode(mode) }
    }

    /** One-time cleanups of earlier defaults. */
    private fun migrateDefaults() {
        val prefs = getSharedPreferences("strata_migrations", MODE_PRIVATE)
        if (!prefs.getBoolean("drop_default_hn_pin", false)) {
            // Hacker News was a starter pin in early builds; the defaults are now broad sites.
            val ids = store.current.tabs.filter {
                it.kind == TabKind.PIN && it.homeUrl == "https://news.ycombinator.com" && Urls.host(it.url) == "news.ycombinator.com"
            }.map { it.id }.toSet()
            if (ids.isNotEmpty()) store.removeTabs(ids)
            prefs.edit().putBoolean("drop_default_hn_pin", true).apply()
        }
    }

    /** Keeps the reported Chrome version current (Google's public version history, cached). */
    fun refreshIdentity(force: Boolean = false) {
        // Turning the setting on or off changes the version every open tab reports, too.
        val switched = UserAgents.followStable != settings.current.followChromeStable
        UserAgents.followStable = settings.current.followChromeStable
        if (!settings.current.followChromeStable) {
            if (switched) main.post { engine.refreshIdentity() }
            return
        }
        Thread {
            UserAgents.init(this)
            if (runCatching { UserAgents.refresh(this, force) }.getOrDefault(false) || switched) main.post { engine.refreshIdentity() }
        }.apply { name = "strata-identity"; priority = Thread.MIN_PRIORITY }.start()
    }

    fun levelsInUse(): Set<BlockingLevel> =
        (store.current.spaces.mapNotNull { it.settings.blocking } + settings.current.blocking).filter { it != BlockingLevel.OFF }.toSet()

    fun newTabId(): String = newId()

    /** Closes a tab the way the sidebar's close button does (current tabs → Archive). */
    fun closeTab(tabId: String) {
        val tab = store.current.tab(tabId) ?: run { engine.close(tabId); return }
        if (tab.hidden) {
            // A Custom Tab page (e.g. a sign-in pop-up closing itself): gone, not archived.
            engine.close(tabId)
            store.removeTabs(setOf(tabId))
            return
        }
        if (tab.kind == TabKind.TEMP) {
            engine.close(tabId)
        } else {
            store.updateTab(tabId) { it.copy(url = it.homeUrl ?: it.url) }
            engine.resetToHome(tabId)
            return
        }
        store.closeTab(tabId)
    }

    /** A Space can go unless it's the private one or the last one left. */
    fun canDeleteSpace(spaceId: String): Boolean {
        val s = store.current
        val space = s.space(spaceId) ?: return false
        return !space.isPrivate && s.spaces.count { !it.isPrivate } > 1
    }

    /**
     * Deletes a Space with its tabs, pins, folders and Archive, and, unless a Sub-Space shares them,
     * its history and website data. Windows on it move to another Space.
     */
    fun deleteSpace(spaceId: String): Boolean {
        if (!canDeleteSpace(spaceId)) return false
        val s = store.current
        val space = s.space(spaceId) ?: return false
        val shared = s.spaces.any { it.id != space.id && it.storageId == space.storageId }
        s.tabs.filter { it.spaceId == space.id }.forEach { engine.close(it.id) }
        store.deleteSpace(space.id)
        if (!shared) {
            history.wipeStorage(space.storageId)
            Profiles.clearData(space)
            Profiles.deleteAtNextStart(this, space)
        }
        history.clearArchive(space.id)
        // What a Sub-Space had of its own before it shared another's: nothing else could list or clear it.
        if (space.storageId != space.id && store.current.spaces.none { it.storageId == space.id }) {
            history.wipeStorage(space.id)
            val own = space.copy(storageId = space.id)
            if (Profiles.exists(own)) {
                Profiles.clearData(own)
                Profiles.deleteAtNextStart(this, own)
            }
        }
        return true
    }

    fun deleteTab(tabId: String) {
        engine.close(tabId)
        store.deleteTab(tabId)
    }

    /** Deletes a folder: its tabs move up a level, or with [deleteContents] go to the Archive and their pages close. */
    fun deleteFolder(folderId: String, deleteContents: Boolean = false) {
        if (deleteContents) {
            val all = store.descendantFolders(folderId) + folderId
            store.current.tabs.filter { it.folderId in all }.forEach { engine.close(it.id) }
        }
        store.deleteFolder(folderId, deleteContents)
    }

    /** Finds or creates the private browsing Space. */
    fun privateSpace(): Space {
        store.current.spaces.firstOrNull { it.isPrivate }?.let { return it }
        val sp = store.createSpace("Private", "🕶️", Palettes.themeFor(Palettes.private), isPrivate = true)
        // The search engine comes from Settings > Search > Private browsing (DuckDuckGo by default).
        store.updateSpaceSettings(sp.id) { it.copy(cleanupHours = 0) }
        return store.current.space(sp.id) ?: sp
    }

    /** Closes every private tab and wipes the private profile. */
    fun closePrivateTabs() {
        val sp = store.current.spaces.firstOrNull { it.isPrivate } ?: return
        val ids = store.current.tabsIn(sp.id).map { it.id }
        ids.forEach { engine.close(it) }
        store.removeTabs(ids.toSet())
        // The session's site settings (permission answers, blocking off...) go with it.
        history.wipeStorage(sp.storageId)
        // So do the photos and videos its pages took for uploads.
        Thread({ runCatching { java.io.File(cacheDir, "captures/private").deleteRecursively() } }, CAPTURE_CLEANUP).start()
        main.postDelayed({ Profiles.clearData(sp); Profiles.delete(sp) }, 500)
    }

    private fun scheduleMaintenance() {
        main.postDelayed({
            runMaintenance()
            scheduleMaintenance()
        }, 15 * 60 * 1000L)
    }

    /** Archives inactive current tabs and applies retention, per Space. */
    fun runMaintenance() {
        // Shown somewhere, or playing in the background (an overnight sleep-sound video, a radio stream), or sent
        // from another device while Strata was in the background.
        val visible = store.current.windows.flatMap { it.selectedTabs.values }.toSet() +
            store.current.tabs.filter { engine.peekSession(it.id)?.let { s -> s.hostWindowId != null || s.media.playing } == true }.map { it.id } +
            sync.unseenReceivedTabs()
        for (space in store.current.spaces) {
            if (space.isPrivate) continue
            val hours = space.settings.cleanupHours
            if (hours > 0) {
                val ids = store.current.tabsIn(space.id).filter { it.kind == TabKind.TEMP }.map { it.id }.toSet()
                val before = ids.filter { store.current.tab(it) != null }
                store.cleanupInactive(hours * 3600_000L, visible + (store.current.tabs.map { it.id }.toSet() - ids))
                before.filter { store.current.tab(it) == null }.forEach { engine.close(it) }
            }
        }
        // History is kept per storage id, so a Sub-Space group has one retention: its primary's.
        for (space in store.current.spaces.filter { !it.isPrivate }.distinctBy { it.storageId }) {
            val days = store.groupPrimary(space).settings.retentionDays
            if (days > 0) {
                history.clearHistoryOlderThan(space.storageId, System.currentTimeMillis() - days * 86_400_000L)
            }
        }
        val archiveDays = settings.current.archiveRetentionDays
        if (archiveDays > 0) history.pruneArchive(archiveDays * 86_400_000L)
    }

    companion object {
        lateinit var instance: StrataApp
            private set

        /** The threads that delete upload camera captures. */
        internal const val CAPTURE_CLEANUP = "strata-capture-cleanup"

        /** Where a page's web archive is written on its way to Downloads (in the cache folder). */
        internal const val ARCHIVES = "archives"
    }
}
