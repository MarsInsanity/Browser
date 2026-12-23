package app.strata.browser

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.strata.browser.ui.theme.SystemPalette
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.WindowHost
import app.strata.browser.input.Shortcuts
import app.strata.browser.model.TabKind
import app.strata.browser.model.newId
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.NoKeyboardLearningWhenPrivate
import app.strata.browser.ui.Notice
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.customtab.CustomTabAction
import app.strata.browser.ui.customtab.CustomTabConfig
import app.strata.browser.ui.customtab.SheetMode
import app.strata.browser.model.Space
import app.strata.browser.ui.settings.SettingsActivity
import app.strata.browser.util.AppIcons
import app.strata.browser.util.Urls
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * One browser window. Additional windows are separate document tasks, so Android's multitasking
 * (split screen, freeform, desktop windowing, Recents) treats each like Chrome's windows.
 */
open class BrowserActivity : ComponentActivity(), WindowHost {
    private val app get() = application as StrataApp
    lateinit var controller: WindowController
        private set

    final override lateinit var windowId: String
        private set
    override val activityContext: Context get() = this
    override val isCompact: Boolean get() = controller.compact
    override val isPhoneSized: Boolean get() = controller.phoneSized
    override val isCustomTab: Boolean get() = ::controller.isInitialized && controller.customTab != null

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var captureUri: Uri? = null
    private var captureFile: java.io.File? = null
    private var permissionCallback: ((Boolean) -> Unit)? = null
    private val pendingPermissions = ArrayDeque<Pair<Array<String>, (Boolean) -> Unit>>()
    private var immersive = false
    /** Off screen (or not shown yet): still true in onNewIntent when the new intent is what brought the window forward. */
    private var wasStopped = true

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val picked = pickedFiles(result.resultCode, result.data, captureUri, captureFile)
        // An unused capture file (the camera wasn't chosen, or wrote nothing) isn't kept.
        captureFile?.takeIf { f -> picked?.contains(captureUri) != true && f.length() == 0L }?.delete()
        fileCallback?.onReceiveValue(picked)
        fileCallback = null
        captureUri = null
        captureFile = null
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        // A page asking for camera and microphone only gets them if both were granted.
        permissionCallback?.invoke(grants.isNotEmpty() && grants.values.all { it })
        permissionCallback = null
        pendingPermissions.removeFirstOrNull()?.let { (perms, cb) -> requestAndroidPermissions(perms, cb) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        dropWindowExtrasFromOtherApps(intent)
        if (this is CustomTabActivity) { createCustomTab(savedInstanceState); return }
        if (savedInstanceState == null && CustomTabConfig.isCustomTab(intent)) {
            // Another app opened a link as a Custom Tab: show the compact view in that app's task
            // (or in a task of its own when we were started in one, or on top of Settings in the main
            // window's) instead of the full browser.
            val own = isTaskRoot || intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0
            runCatching { startActivity(if (own) customTabInOwnTask(intent) else Intent(intent).setClass(this, CustomTabActivity::class.java)) }
            finish()
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
            return
        }
        // Shares, text selections and links can launch us inside another app's task (or above
        // Settings). Hand those to the existing main window instead of creating a duplicate.
        if (!isTaskRoot && namedWindow(intent) == null && savedInstanceState == null) {
            startActivity(toMainWindow(intent))
            finish()
            return
        }
        if (savedInstanceState == null && isAnotherLauncherInstance()) {
            // Its task would share the main window's affinity, and Recents drops one of two such
            // tasks whenever the other comes to the front: open it as a WindowActivity instead.
            // A link or share that only came with those flags (apps still add CLEAR_WHEN_TASK_RESET,
            // the same bit as NEW_DOCUMENT) is for the main window, not an empty new one.
            if (intent.data == null && (intent.action == null || intent.action == Intent.ACTION_MAIN)) {
                // With every window open, the main window says so instead (as for New Window in the app).
                val next = if (windowSlot(this, app) == null) toMainWindow(Intent(ACTION_NEW_WINDOW))
                else windowIntent(this, app, app.store.current.window(mainWindowId())?.spaceId).putExtra(EXTRA_NEW, true)
                runCatching { startActivity(next) }
            } else {
                runCatching { startActivity(toMainWindow(intent)) }
            }
            finishAndRemoveTask()
            return
        }
        val id = savedInstanceState?.getString(EXTRA_WINDOW)
            ?: namedWindow(intent)
            ?: launcherWindowId()
        if (this is WindowActivity && isMainWindow(id)) {
            // The main window has its own activity. Here it would be a second copy of it: one page
            // between two windows, each switching the other's tabs.
            runCatching { startActivity(toMainWindow(Intent(Intent.ACTION_MAIN))) }
            finishAndRemoveTask()
            return
        }
        windowId = id
        val blank = intent.getBooleanExtra(EXTRA_BLANK, false)
        app.store.ensureWindow(windowId, isBlank = blank)
        controller = WindowController(app, windowId).also { it.activity = this }
        updateWindowShape()
        app.engine.registerHost(this)
        app.store.updateWindow(windowId) { it.copy(closedAt = null) }
        pruneWindows()
        // A closed window reopened from Recents relaunches with its original intent: restore the
        // window as it was instead of repeating what that intent asked for.
        val fresh = savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        // Start on new tab: a window's first showing since the app started is the Start Page (its tabs
        // stay). Not when the system brings back a window it closed in the background (saved state).
        val firstShowing = app.windowsShownThisRun.add(windowId)
        if (firstShowing && savedInstanceState == null && !app.settings.current.restoreSession) {
            app.store.clearSelection(windowId, controller.currentSpace().id)
        }
        if (fresh && intent.getBooleanExtra(EXTRA_NEW, false) && !isInMultiWindowMode) {
            // Full screen: the new window replaces the old one on screen, so say what happened.
            controller.notice = Notice("New window", "All Windows") { controller.windowsDialog = true }
        }
        if (fresh && intent.getBooleanExtra(EXTRA_PRIVATE, false) && !controller.isPrivate()) {
            controller.togglePrivate()
        }
        if (fresh) intent.getStringExtra(EXTRA_TAB)?.let { tabId ->
            app.store.current.tab(tabId)?.let { t ->
                app.store.updateWindow(windowId) { it.copy(spaceId = t.spaceId) }
                controller.select(tabId)
            }
        }
        if (fresh) handleIntent(intent)
        if (app.store.current.window(windowId)?.selectedTabs.isNullOrEmpty() && app.store.current.tabs.isEmpty() && !app.store.current.onboarded) {
            onboard()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!controller.handleBack()) moveTaskToBack(true)
            }
        })

        setContent { NoKeyboardLearningWhenPrivate(controller) { BrowserScreen(controller) } }
        findViewById<android.view.ViewGroup>(android.R.id.content)?.addView(
            holder, 0, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT),
        )
        // The system keeps a screenshot of each task for Recents, on disk: none of a private or locked Space.
        lifecycleScope.launch {
            app.store.state.map { s -> controller.currentSpace(s).let { it.isPrivate || app.lockRequired(it, s) } }
                .distinctUntilChanged().collect { hideFromRecents(it) }
        }
    }

    /** Whether this window is kept out of Recents screenshots (it shows a private or locked Space). */
    var hiddenFromRecents = false
        private set

    private fun hideFromRecents(hide: Boolean) {
        hiddenFromRecents = hide
        if (Build.VERSION.SDK_INT >= 33) runCatching { setRecentsScreenshotEnabled(!hide) }
        // Older systems leave a window out of Recents only by keeping it out of every capture.
        else if (hide) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }

    // ---- Custom Tabs ----------------------------------------------------------------------

    /**
     * A Custom Tab: a compact browser view for a link another app opened, living in that app's
     * task. Its pages are hidden tabs (never listed) in the Space links from other apps go to;
     * "Open in Strata" turns them into ordinary tabs in the main window.
     */
    private fun createCustomTab(saved: Bundle?) {
        val url = intent.dataString?.takeIf { Urls.isHttp(it) }
        windowId = saved?.getString(EXTRA_WINDOW) ?: newId()
        val space = spaceForExternalLink(url.orEmpty())
        app.store.ensureWindow(windowId, space.id)
        app.store.updateWindow(windowId) { it.copy(customTab = true, closedAt = null) }
        controller = WindowController(app, windowId).also { it.activity = this }
        controller.customTab = CustomTabConfig.from(intent, resources)
        app.engine.registerHost(this)
        val restored = saved?.getStringArrayList(EXTRA_CT_STACK).orEmpty().filter { app.store.current.tab(it) != null }
        if (restored.isNotEmpty()) controller.customTabStack.addAll(restored)
        else {
            // The process ended meanwhile, and its hidden tabs with it: the pages it was on, else the link.
            val pages = saved?.getStringArrayList(EXTRA_CT_PAGES).orEmpty().filter { Urls.isHttp(it) }.ifEmpty { listOfNotNull(url) }
            for (page in pages) controller.customTabStack += app.store.openTab(space.id, page, TabKind.TEMP, hidden = true).id
        }
        val top = controller.customTabStack.lastOrNull() ?: run { finish(); return }
        controller.select(top)
        controller.customTabExpanded = saved?.getBoolean(EXTRA_CT_EXPANDED) ?: false
        applyCustomTabWindow()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!controller.handleBack()) finish()
            }
        })
        setContent { NoKeyboardLearningWhenPrivate(controller) { BrowserScreen(controller) } }
        findViewById<android.view.ViewGroup>(android.R.id.content)?.addView(
            holder, 0, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    /** Sizes the window: the whole screen, or the bottom/side sheet the calling app asked for. */
    private fun applyCustomTabWindow() {
        val cfg = controller.customTab ?: return
        val full = !cfg.partial || controller.customTabExpanded
        val metrics = resources.displayMetrics
        val w = window
        if (full) {
            w.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            if (Build.VERSION.SDK_INT >= 30) setTranslucent(false)
            return
        }
        when (cfg.mode) {
            SheetMode.SIDE -> {
                // At least a third of the screen, like Chrome's side sheets.
                val width = cfg.widthPx.coerceIn(metrics.widthPixels / 3, metrics.widthPixels)
                w.setLayout(width, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                w.setGravity(if (cfg.sideAtStart) android.view.Gravity.START else android.view.Gravity.END)
            }
            else -> {
                // At least half the screen, like Chrome's bottom sheets.
                val height = cfg.heightPx.coerceIn(metrics.heightPixels / 2, metrics.heightPixels)
                w.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, height)
                w.setGravity(android.view.Gravity.BOTTOM)
            }
        }
        w.setDimAmount(0f)
        // The app behind stays usable unless it asked otherwise.
        if (cfg.backgroundInteraction) w.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
    }

    /** A sheet Custom Tab dragged up to the full window, or back down. */
    fun setCustomTabExpanded(expanded: Boolean) {
        if (!::controller.isInitialized || controller.customTab?.partial != true) return
        controller.customTabExpanded = expanded
        if (!expanded && Build.VERSION.SDK_INT >= 30) setTranslucent(true)
        applyCustomTabWindow()
    }

    /** The screen was rotated or resized: a side sheet needs room beside it, a bottom sheet at least half of this height. */
    private fun refitCustomTab() {
        val cfg = controller.customTab ?: return
        val now = cfg.inWindow(resources.configuration.screenWidthDp)
        // Not in picture-in-picture: the window is tiny there, and gets its size back.
        if ((!cfg.partial && !now.partial) || controller.inPictureInPicture || isInPictureInPictureMode) return
        controller.customTab = now
        if (now.partial && !controller.customTabExpanded && Build.VERSION.SDK_INT >= 30) setTranslucent(true)
        applyCustomTabWindow()
    }

    /** Sends a calling app's button or menu item, with the page URL, back to that app. */
    fun sendCustomTabAction(action: CustomTabAction, url: String) {
        val fill = Intent().setData(Uri.parse(url))
        val options = if (Build.VERSION.SDK_INT >= 34) {
            @Suppress("DEPRECATION")
            android.app.ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle()
        } else null
        runCatching { action.intent.send(this, 0, fill, null, null, null, options) }
    }

    /** "Open in Strata": show the tab in the main window and leave the Custom Tab. */
    fun showTabInMainWindow(tabId: String) {
        runCatching {
            startActivity(
                Intent(this, BrowserActivity::class.java).setAction(ACTION_SHOW_TAB).putExtra(EXTRA_TAB, tabId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        finish()
    }

    /** The Space a link from another app opens in: a host route, the chosen Space, or the current one. */
    private fun spaceForExternalLink(url: String): Space {
        val s = app.store.current
        val host = Urls.host(url)
        // The first matching Space in the sidebar's order wins (as Settings > Links says), not the oldest.
        val routed = host?.let { h -> s.orderedSpaces().firstOrNull { sp -> !sp.isPrivate && sp.settings.routedHosts.any { h == it || h.endsWith(".$it") } } }
        val mainSpace = mainWindowIdOrNull()?.let { s.window(it) }?.spaceId?.let { s.space(it) }
        val current = if (::controller.isInitialized && controller.customTab == null) controller.currentSpace() else mainSpace
        // Not a Space locked with biometrics either, unless the user routes links there: another app's
        // link would ask to unlock, then load with that Space's cookies and go into its history.
        val open = { sp: Space -> !sp.isPrivate && !app.lockRequired(sp, s) }
        return routed ?: app.settings.current.openExternalInSpace?.let { s.space(it) } ?: current?.takeIf(open)
            ?: s.orderedSpaces().firstOrNull(open) ?: s.orderedSpaces().first { !it.isPrivate }
    }

    private val holder by lazy { MediaHolder(this) }
    override val mediaHolder: android.view.ViewGroup? get() = if (::controller.isInitialized) holder else null

    /**
     * The system's own "New Window" (taskbar, desktop window header) starts another copy of the
     * launcher activity while the main window is open.
     */
    private fun isAnotherLauncherInstance(): Boolean {
        if (this is WindowActivity || intent.getStringExtra(EXTRA_WINDOW) != null) return false
        val multi = intent.flags and (Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0 &&
            intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK == 0
        val open = (app.engine.host(mainWindowId()) as? BrowserActivity)?.takeIf { it !== this && !it.isFinishing && !it.isDestroyed }
        return multi && open != null
    }

    /**
     * [intent] handed to the open main window. With the caller's own task flags dropped: a
     * MULTIPLE_TASK or NEW_DOCUMENT would start another task instead, which then showed an empty window.
     */
    private fun toMainWindow(intent: Intent): Intent = Intent(intent).setClass(this, BrowserActivity::class.java)
        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION))

    /**
     * [intent] as a Custom Tab in a new task. Without MULTIPLE_TASK Android puts it on top of an older
     * Custom Tab that another app opened this way, or only brings that one forward (Chrome does the same).
     * The caller's other task flags (adjacent, clear top, ...) were for the activity it started.
     */
    private fun customTabInOwnTask(intent: Intent): Intent = Intent(intent).setClass(this, CustomTabActivity::class.java)
        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)

    /** A launch without a window id is the main window (a WindowActivity always gets one). */
    private fun launcherWindowId(): String = if (this is WindowActivity) newId() else mainWindowId()

    /**
     * Marks windows whose task is gone (closed, swiped away, or dropped by the system) as closed.
     * Closed windows stay listed in All Windows, where they can be reopened, until they're among
     * the oldest or forgotten.
     */
    private fun pruneWindows() {
        val inRecents = recentWindowIds()
        val main = mainWindowIdOrNull()
        val now = System.currentTimeMillis()
        for (w in app.store.current.windows) {
            if (w.id == windowId || w.closedAt != null || w.customTab) continue
            if (app.engine.host(w.id) == null && w.id !in inRecents) app.store.updateWindow(w.id) { it.copy(closedAt = now) }
        }
        val closed = app.store.current.windows.filter { it.id != main && !it.customTab }.mapNotNull { w -> w.closedAt?.let { w.id to it } }
        closedWindowsToForget(closed, now).forEach { app.store.removeWindow(it) }
    }

    /** Window ids of this app's tasks in Recents (from their launch intents). */
    private fun recentWindowIds(): Set<String> = runCatching {
        getSystemService(ActivityManager::class.java).appTasks.mapNotNull { t ->
            runCatching { windowInTask(t.taskInfo.baseIntent) }.getOrNull()
        }.toSet()
    }.getOrDefault(emptySet())

    /**
     * The window a task of this app shows, from the intent that started it. The main window's names
     * none: it comes from a launcher entry or a link (not from a Custom Tab link, which is passed on).
     */
    private fun windowInTask(base: Intent): String? {
        namedWindow(base)?.let { return it }
        val cls = base.component?.className
        val main = cls == BrowserActivity::class.java.name || AppIcons.Choice.entries.any { it.alias == cls }
        return if (main && !CustomTabConfig.isCustomTab(base)) mainWindowIdOrNull() else null
    }

    private fun taskIdOf(info: ActivityManager.RecentTaskInfo): Int =
        if (Build.VERSION.SDK_INT >= 29) info.taskId else @Suppress("DEPRECATION") info.persistentId

    /** Brings another window to the front: its live task, its task in Recents, or a reopened one. */
    fun switchToWindow(id: String) {
        if (id == windowId) return
        val host = app.engine.host(id) as? BrowserActivity
        val task = runCatching {
            getSystemService(ActivityManager::class.java).appTasks.firstOrNull { t ->
                val info = t.taskInfo
                (host != null && taskIdOf(info) == host.taskId) || windowInTask(info.baseIntent) == id
            }
        }.getOrNull()
        if (task != null && runCatching { task.moveToFront() }.isSuccess) return
        if (isMainWindow(id)) { launchWindow(toMainWindow(Intent(Intent.ACTION_MAIN))); return }
        if (!checkWindowLimit()) return
        launchWindow(windowIntent(this, app, null, windowId = id))
    }

    /** Closes another window (and forgets it, unless it is the main window: the launcher opens that one again). */
    fun closeWindow(id: String) {
        if (id == windowId) return
        (app.engine.host(id) as? BrowserActivity)?.let { runCatching { it.finishAndRemoveTask() } }
        runCatching {
            getSystemService(ActivityManager::class.java).appTasks
                .filter { windowInTask(it.taskInfo.baseIntent) == id }
                .forEach { it.finishAndRemoveTask() }
        }
        if (isMainWindow(id)) app.store.updateWindow(id) { it.copy(closedAt = System.currentTimeMillis()) } else app.store.removeWindow(id)
    }

    private fun mainWindowId(): String {
        val prefs = getSharedPreferences("strata_windows", MODE_PRIVATE)
        prefs.getString("main", null)?.let { return it }
        // Not a window with a task already: an extra one opened first (New Window from the launcher), or a Custom Tab.
        val inRecents = recentWindowIds()
        val id = app.store.current.windows.firstOrNull { !it.customTab && app.engine.host(it.id) == null && it.id !in inRecents }?.id ?: newId()
        prefs.edit().putString("main", id).apply()
        return id
    }

    /** First run: a few starter pins so the sidebar isn't empty. */
    private fun onboard() {
        val space = controller.currentSpace()
        listOf("https://www.youtube.com" to "YouTube", "https://www.wikipedia.org" to "Wikipedia", "https://www.google.com/maps" to "Google Maps")
            .forEach { (url, title) -> app.store.openTab(space.id, url, TabKind.PIN, title = title) }
        app.store.markOnboarded()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (this::windowId.isInitialized) outState.putString(EXTRA_WINDOW, windowId)
        if (::controller.isInitialized && controller.customTab != null) {
            outState.putStringArrayList(EXTRA_CT_STACK, ArrayList(controller.customTabStack))
            outState.putBoolean(EXTRA_CT_EXPANDED, controller.customTabExpanded)
            // A few, and none as long as a data-carrying address can get: the system limits this bundle's size.
            val pages = controller.customTabStack.mapNotNull { app.engine.peekSession(it)?.url ?: app.store.current.tab(it)?.url }
                .filter { Urls.isHttp(it) && it.length <= 8_000 }.takeLast(5)
            if (!controller.isPrivate()) outState.putStringArrayList(EXTRA_CT_PAGES, ArrayList(pages))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        dropWindowExtrasFromOtherApps(intent)
        // A copy that handed its launch to the main window in onCreate (and is finishing): the system
        // can route that hand-off back to it, as its own task matches first. Pass it on again.
        if (!::controller.isInitialized) {
            if (isFinishing) runCatching { startActivity(toMainWindow(intent)) }
            return
        }
        val target = namedWindow(intent)
        if (target != null && ::windowId.isInitialized && target != windowId) {
            onMisdeliveredWindow(intent, target)
            return
        }
        handleIntent(intent)
    }

    /**
     * The main window's activity is exported (links, shares, the launcher), but Strata only ever
     * sends window extras to its own window activities, which aren't. From another app or a page's
     * intent: link they would open a whole browser window inside that app's task, or another window.
     */
    private fun dropWindowExtrasFromOtherApps(intent: Intent) {
        if (javaClass != BrowserActivity::class.java) return
        runCatching { listOf(EXTRA_WINDOW, EXTRA_BLANK, EXTRA_PRIVATE, EXTRA_NEW, EXTRA_RETRY).forEach { intent.removeExtra(it) } }
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        if (CustomTabConfig.isCustomTab(intent) && this !is CustomTabActivity) {
            // Started with NEW_TASK, so it reached a running window: give it a task of its own.
            val opened = runCatching { startActivity(customTabInOwnTask(intent)) }.isSuccess
            // Only this link brought the window forward: closing the Custom Tab shows the app it came from, not this.
            if (opened && wasStopped) moveTaskToBack(true)
            return
        }
        when (intent.action) {
            ACTION_SHOW_TAB -> intent.getStringExtra(EXTRA_TAB)?.let { id ->
                // Shown in another open window (the media notification of a tab playing there): go there.
                // Not to a Custom Tab handing its page over with "Open in Strata": it is closing.
                val shownIn = app.engine.openWindowShowing(id, except = windowId)
                if (shownIn != null) switchToWindow(shownIn)
                else app.store.current.tab(id)?.let { t -> controller.closeOverlays(); controller.switchSpace(t.spaceId); controller.select(id) }
                    ?: intent.getStringExtra(EXTRA_PRIVATE_URL)?.takeIf { Urls.isHttp(it) }?.let { openPrivately(it) }
            }
            // Web addresses only, as the intent filters say: an app's own content:// page or a file:// one
            // has no business in a tab (with the page bridge and a Space's cookies).
            Intent.ACTION_VIEW -> intent.dataString?.takeIf { Urls.isHttp(it) }?.let { openExternalLink(it) }
            Intent.ACTION_WEB_SEARCH -> intent.getStringExtra("query")?.let { openExternalText(it) }
            // Some apps share styled text, which getStringExtra doesn't return.
            Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let { text ->
                linkIn(text)?.let { openExternalLink(it) } ?: openExternalText(text)
            }
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.let { openExternalText(it) }
            ACTION_NEW_TAB -> { controller.closeOverlays(); controller.newTab() }
            ACTION_NEW_WINDOW -> openWindow(null)
            ACTION_PRIVATE -> if (!controller.isPrivate()) { controller.closeOverlays(); controller.togglePrivate() }
            ACTION_SYNC_SIGNIN -> controller.syncDialog = true
        }
    }

    /** Links from other apps: routed Space (by host rule), else the configured or current Space. */
    private fun openExternalLink(url: String) {
        // "Connect another device" QR codes from Zen/Firefox open the pairing sign-in.
        if (isPairingLink(url)) {
            controller.syncPairingUrl = url
            controller.syncDialog = true
            return
        }
        controller.closeOverlays()
        val space = spaceForExternalLink(url)
        if (space.id != controller.currentSpace().id) controller.switchSpace(space.id)
        controller.openNew(url, space, select = true)
    }

    /** A tab sent from a private window that went with the process before it was opened (private tabs are never saved). */
    private fun openPrivately(url: String) {
        controller.closeOverlays()
        if (!controller.isPrivate()) controller.togglePrivate(openStartPage = false)
        controller.openNew(url, app.privateSpace(), select = true)
    }

    /** Text from another app: shared, selected or searched for. */
    private fun openExternalText(text: String) {
        // Words with a dot (node.js, 3.14) are searched, as in the address field.
        val address = text.takeIf { Urls.isAddress(it) }?.let { Urls.address(it) }?.takeIf { a -> Urls.isHttp(a) && a.none { it.isWhitespace() } }
        if (address != null) { openExternalLink(address); return }
        controller.closeOverlays()
        // A search doesn't belong in the private or locked Space the window was left in, as a link doesn't.
        val space = controller.currentSpace()
        if (space.isPrivate || app.lockRequired(space)) controller.switchSpace(spaceForExternalLink("").id)
        controller.open(text, OpenIn.NEW_TAB)
    }

    /**
     * Opens another window: its own window in freeform and desktop windowing, the other side in
     * split screen, and a full-screen task (switch with Recents or the taskbar) otherwise.
     *
     * Only an app already in multi-window mode launches adjacent: from full screen, an adjacent
     * launch of the same app is refused by split screen on most devices and the new window never
     * shows up.
     */
    fun openWindow(tabId: String?, blank: Boolean = false, privateWindow: Boolean = false) {
        if (!checkWindowLimit()) return
        val space = tabId?.let { app.store.current.tab(it)?.spaceId } ?: controller.currentSpace().id
        launchWindow(windowIntent(this, app, space, tabId, blank, privateWindow).putExtra(EXTRA_NEW, true))
    }

    private fun checkWindowLimit(): Boolean {
        if (windowSlot(this, app) != null) return true
        controller.notice = Notice("Strata can show up to ${WINDOW_SLOTS.size + 1} windows. Close one to open another.", "All Windows") {
            controller.windowsDialog = true
        }
        return false
    }

    private fun launchWindow(intent: Intent) {
        if (isInMultiWindowMode) intent.addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        runCatching { startActivity(intent) }.onFailure {
            android.widget.Toast.makeText(this, "Couldn't open a new window", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * A window launch that arrived here instead of starting a task of its own: the system put it
     * into this window's task. Try once more from a separate task (the shortcut trampoline),
     * then explain.
     */
    private fun onMisdeliveredWindow(intent: Intent, id: String) {
        if (!intent.getBooleanExtra(EXTRA_RETRY, false)) {
            val retry = Intent(this, ShortcutActivity::class.java)
                .setAction(ACTION_NEW_WINDOW)
                .putExtras(intent)
                .putExtra(EXTRA_RETRY, true)
                .putExtra(EXTRA_TOKEN, TOKEN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            if (runCatching { startActivity(retry) }.isSuccess) return
        }
        app.store.removeWindow(id)
        controller.notice = Notice("Android kept Strata to one window here. Open it in a floating or split window and try again.", "All Windows") {
            controller.windowsDialog = true
        }
    }

    fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    fun addToHomeScreen(session: TabSession) {
        if (app.engine.isPrivate(session.tabId)) return
        val icon = session.favicon?.let { IconCompat.createWithBitmap(it) } ?: IconCompat.createWithResource(this, R.mipmap.ic_launcher)
        val info = ShortcutInfoCompat.Builder(this, "site-" + session.url.hashCode())
            .setShortLabel(session.title.ifBlank { Urls.displayHost(session.url) }.take(24))
            .setIcon(icon)
            .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse(session.url), this, BrowserActivity::class.java))
            .build()
        ShortcutManagerCompat.requestPinShortcut(this, info, null)
    }

    fun setFullscreenMode(on: Boolean) {
        if (immersive == on) return
        immersive = on
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** Asks for the device lock (fingerprint, face or screen lock) before showing a locked Space. */
    fun authenticate(title: String, onSuccess: () -> Unit) {
        // Without a screen lock there is nothing to verify against.
        if (!getSystemService(KeyguardManager::class.java).isDeviceSecure) { onSuccess(); return }
        if (Build.VERSION.SDK_INT >= 30) {
            val prompt = android.hardware.biometrics.BiometricPrompt.Builder(this)
                .setTitle(title)
                .setAllowedAuthenticators(
                    android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
                .build()
            prompt.authenticate(android.os.CancellationSignal(), ContextCompat.getMainExecutor(this),
                object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult) = onSuccess()
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {}
                })
        } else {
            val km = getSystemService(KeyguardManager::class.java)
            if (!km.isDeviceSecure) { onSuccess(); return }
            @Suppress("DEPRECATION")
            val intent = km.createConfirmDeviceCredentialIntent(title, null) ?: run { onSuccess(); return }
            pendingAuth = onSuccess
            authLauncher.launch(intent)
        }
    }

    private var pendingAuth: (() -> Unit)? = null
    private val authLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) pendingAuth?.invoke()
        pendingAuth = null
    }

    // ---- WindowHost ---------------------------------------------------------------------

    override fun showContextMenu(session: TabSession, info: ContextInfo) {
        controller.contextMenu = session to info
    }

    override fun showFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
        fileCallback?.onReceiveValue(null)
        fileCallback = callback
        return try {
            // WebView's own intent passes only the first accept entry, raw (".pdf" matches nothing).
            val types = acceptedMimeTypes(params.acceptTypes)
            val intent = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).apply {
                type = types.singleOrNull() ?: "*/*"
                if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            val media = types.any { it.startsWith("image/") || it.startsWith("video/") }
            val cameraAllowed = ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            // The camera is offered for photo and video fields (asking for it then), and for fields
            // that take anything once it is allowed: a generic upload never asks for the camera.
            if (!media && !(types.isEmpty() && cameraAllowed)) {
                fileChooser.launch(intent)
                return true
            }
            // Offer the camera next to the file picker; it needs the CAMERA permission and an output file.
            requestAndroidPermissions(arrayOf(android.Manifest.permission.CAMERA)) { granted ->
                val chooser = Intent.createChooser(intent, null)
                val capture = if (granted) runCatching {
                    val video = types.any { it.startsWith("video/") } && types.none { it.startsWith("image/") }
                    // A private window's go with its session (StrataApp.closePrivateTabs).
                    val dir = java.io.File(cacheDir, if (controller.isPrivate()) "captures/private" else "captures").apply { mkdirs() }
                    val file = java.io.File(dir, "capture-${System.currentTimeMillis()}.${if (video) "mp4" else "jpg"}")
                    val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
                    captureUri = uri
                    captureFile = file
                    Intent(if (video) android.provider.MediaStore.ACTION_VIDEO_CAPTURE else android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                        .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
                        .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }.getOrNull() else null
                capture?.let { chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(it)) }
                // <input capture>: straight to the camera, as in Chrome.
                val direct = capture?.takeIf { params.isCaptureEnabled && media }
                runCatching { fileChooser.launch(direct ?: chooser) }
                    .recoverCatching { if (direct != null) fileChooser.launch(chooser) else throw it }
                    .onFailure {
                        fileCallback?.onReceiveValue(null)
                        fileCallback = null
                    }
            }
            true
        } catch (t: Throwable) {
            fileCallback = null
            false
        }
    }

    override fun onTabOpenedFromPage(tabId: String, background: Boolean) = controller.onTabOpenedFromPage(tabId, background)

    override fun peek(url: String, source: TabSession) = controller.peekUrl(url, source)

    override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) {
        val missing = permissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) { onResult(true); return }
        if (permissionCallback != null) {
            // One system dialog at a time; later requests wait their turn.
            pendingPermissions.addLast(permissions to onResult)
            return
        }
        permissionCallback = onResult
        permissionLauncher.launch(missing.toTypedArray())
    }

    override fun print(session: TabSession) = controller.print(session.tabId)

    override fun printDocument(session: TabSession, html: String, baseUrl: String?, title: String) =
        controller.printDocument(session.tabId, html, baseUrl, title)

    override fun onPageClosedItself(tabId: String): Boolean {
        controller.onPageClosedItself(tabId)
        return true
    }

    override fun onSwipeNavigate(session: TabSession, back: Boolean) {
        // Back, as the toolbar's: through the page's history, then to the tab that opened it.
        if (back) controller.back(session.tabId) else app.engine.goForward(session.tabId)
    }

    override fun returnsToOpener(session: TabSession): Boolean = controller.returnsToOpener(session.tabId)

    override fun onElementPicked(session: TabSession, selector: String, host: String) = controller.onElementPicked(selector, host, session.tabId)

    override fun openLinkFromPage(session: TabSession, url: String, background: Boolean) {
        val s = app.store.current
        // A Peek's page has no tab: its Space is the Peek's.
        val peek = controller.peek?.takeIf { it.session === session }
        val space = s.space(s.tab(session.tabId)?.spaceId ?: peek?.spaceId) ?: controller.currentSpace()
        controller.openNew(url, space, select = !background, opener = s.tab(session.tabId)?.id ?: peek?.session?.tabId)
    }

    // ---- Input & lifecycle ----------------------------------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::controller.isInitialized && Shortcuts.handle(controller, event)) return true
        if (::controller.isInitialized && controller.heldKeys.active) {
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ESCAPE) { controller.palette = null; return true }
            if (holdKey(event)) return true
        }
        if (super.dispatchKeyEvent(event)) return true
        // The page had this shortcut first and answered at once that it has no use for it.
        if (::controller.isInitialized && controller.takeBack(event)) return Shortcuts.handle(controller, event, pageFirst = false)
        // Esc the palette's field didn't get (focus was elsewhere) still closes it.
        return ::controller.isInitialized && controller.palette != null && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_ESCAPE && controller.handleBack()
    }

    override fun holdKey(event: KeyEvent): Boolean = controller.heldKeys.hold(event)

    /** Hands a held key to whatever has the keyboard now: the palette's field. */
    fun deliverKey(event: KeyEvent): Boolean = super.dispatchKeyEvent(event)

    override fun onKeyUnusedByPage(session: TabSession, event: KeyEvent): Boolean {
        if (!controller.takeBack(event)) return false
        // After WebView's callback: the shortcut may close the page. Not for a page left meanwhile.
        window.decorView.post { if (controller.pageForKeys() === session) Shortcuts.handle(controller, event, pageFirst = false) }
        return true
    }

    // Touch or pointer: buttons that only show on hover with a mouse or trackpad are always there after a touch.
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN && ::controller.isInitialized) {
            val pointer = ev.isFromSource(android.view.InputDevice.SOURCE_MOUSE)
            if (controller.pointerInUse != pointer) controller.pointerInUse = pointer
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_HOVER_MOVE && ev.isFromSource(android.view.InputDevice.SOURCE_MOUSE) &&
            ::controller.isInitialized && !controller.pointerInUse
        ) controller.pointerInUse = true
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        data.addAll(Shortcuts.groups())
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!::controller.isInitialized) return
        val s = controller.fullscreenSession() ?: return
        if (s.fullscreenView != null && s.media.playing && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) }
        }
    }

    /** Freeform / floating window: smaller than the screen in both directions (split screen isn't). */
    private fun isFloatingWindow(): Boolean {
        if (!isInMultiWindowMode || Build.VERSION.SDK_INT < 30) return false
        val bounds = windowManager.currentWindowMetrics.bounds
        val max = windowManager.maximumWindowMetrics.bounds
        return bounds.width() < max.width() - 2 && bounds.height() < max.height() - 2
    }

    private fun updateWindowShape() {
        if (!::controller.isInitialized) return
        // A picture-in-picture window is a few hundred dp wide: it is not a phone-sized window.
        if (controller.inPictureInPicture) return
        controller.floatingWindow = controller.customTab == null && isFloatingWindow()
        // Known before the first composition, so a restored page loads in the right mode first time.
        // A side sheet Custom Tab is narrower than its screen (the width applyCustomTabWindow gave it).
        val sheet = window.attributes.width.takeIf { it > 0 && controller.customTab?.mode == SheetMode.SIDE && !controller.customTabExpanded }
        controller.phoneSized = (sheet?.let { it / resources.displayMetrics.density } ?: resources.configuration.screenWidthDp.toFloat()) < 600
        controller.compact = app.settings.current.compactLayout || controller.phoneSized
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // New Material You colors reach an open window here.
        SystemPalette.refresh(this)
        if (::controller.isInitialized) refitCustomTab()
        updateWindowShape()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (!::controller.isInitialized) return
        controller.inPictureInPicture = isInPictureInPictureMode
        refitCustomTab()
        updateWindowShape()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        updateWindowShape()
    }

    override fun onResume() {
        super.onResume()
        wasStopped = false
        // The device's Material You colors may have changed (new wallpaper) while away.
        SystemPalette.refresh(this)
        updateWindowShape()
        if (::controller.isInitialized) {
            app.engine.registerHost(this)
            app.engine.syncWindowPages(windowId)
        }
    }

    override fun onStop() {
        super.onStop()
        wasStopped = true
        app.store.flush()
    }

    override fun onDestroy() {
        if (!::controller.isInitialized) { super.onDestroy(); return }
        app.engine.unregisterHost(this)
        if (controller.customTab != null) {
            // A closed Custom Tab leaves nothing behind (pages handed to the browser are no longer hidden).
            if (isFinishing && !isChangingConfigurations) {
                val pages = controller.customTabStack.filter { app.store.current.tab(it)?.hidden == true }
                pages.forEach { app.engine.close(it) }
                if (pages.isNotEmpty()) app.store.removeTabs(pages.toSet())
                app.store.removeWindow(windowId)
            }
        } else if (isFinishing && !isChangingConfigurations && app.engine.host(windowId) == null) {
            // A closed window is kept (listed in All Windows) so it can be reopened. Not one that is already open again.
            app.store.current.window(windowId)?.let { app.store.updateWindow(windowId) { it.copy(closedAt = System.currentTimeMillis()) } }
        }
        controller.dispose()
        controller.activity = null
        super.onDestroy()
    }

    private fun mainWindowIdOrNull() = getSharedPreferences("strata_windows", MODE_PRIVATE).getString("main", null)

    /** The window the launcher and links from other apps open: [BrowserActivity] itself, never a [WindowActivity]. */
    fun isMainWindow(id: String): Boolean = id == mainWindowIdOrNull()

    companion object {
        const val EXTRA_WINDOW = "app.strata.browser.WINDOW"
        /** The data of a window's intent: its id again (see [namedWindow]). */
        private const val WINDOW_SCHEME = "strata-window"
        const val EXTRA_TAB = "app.strata.browser.TAB"
        /** The address of a tab sent from a private window, for when that tab is gone. */
        const val EXTRA_PRIVATE_URL = "app.strata.browser.PRIVATE_URL"
        const val EXTRA_BLANK = "app.strata.browser.BLANK"
        const val EXTRA_PRIVATE = "app.strata.browser.PRIVATE_WINDOW"
        const val EXTRA_NEW = "app.strata.browser.NEW_WINDOW_OPENED"
        const val EXTRA_RETRY = "app.strata.browser.WINDOW_RETRY"
        const val ACTION_SHOW_TAB = "app.strata.browser.SHOW_TAB"
        /** With [TOKEN]: an intent this process sent itself ([ShortcutActivity] is exported). */
        const val EXTRA_TOKEN = "app.strata.browser.TOKEN"
        val TOKEN: String = app.strata.browser.engine.JsBridge.token("w")
        private const val EXTRA_CT_STACK = "app.strata.browser.CUSTOM_TAB_STACK"
        private const val EXTRA_CT_PAGES = "app.strata.browser.CUSTOM_TAB_PAGES"
        private const val EXTRA_CT_EXPANDED = "app.strata.browser.CUSTOM_TAB_EXPANDED"
        private const val MAX_CLOSED_WINDOWS = 8
        private const val CLOSED_WINDOW_DAYS = 14
        const val ACTION_NEW_TAB = "app.strata.browser.NEW_TAB"
        const val ACTION_NEW_WINDOW = "app.strata.browser.NEW_WINDOW"
        const val ACTION_PRIVATE = "app.strata.browser.PRIVATE"
        const val ACTION_SYNC_SIGNIN = "app.strata.browser.SYNC_SIGNIN"

        /** Window activities, one per concurrent extra window (main window + these = the window limit). */
        val WINDOW_SLOTS: List<Class<out WindowActivity>> = listOf(
            WindowActivity::class.java, WindowActivity2::class.java, WindowActivity3::class.java, WindowActivity4::class.java, WindowActivity5::class.java, WindowActivity6::class.java,
        )

        /**
         * The window activity for a new window: one no task uses, else the one whose (closed) task
         * was used longest ago; null when every slot has an open window.
         *
         * Some systems (HyperOS) drop a task from Recents whenever another task with the same
         * affinity comes to the front, even when both were launched as separate instances, so
         * windows must not share an activity.
         */
        fun windowSlot(context: Context, app: StrataApp): Class<out WindowActivity>? {
            val recent = runCatching {
                context.getSystemService(ActivityManager::class.java).appTasks.mapNotNull { t ->
                    runCatching { t.taskInfo.baseIntent.component?.className }.getOrNull()
                }
            }.getOrDefault(emptyList())
            val i = pickWindowSlot(WINDOW_SLOTS.map { it.name }, recent, app.engine.hostClassNames()) ?: return null
            return WINDOW_SLOTS[i]
        }

        /** [recent]: components of this app's tasks, most recent first; [open]: components with a live window. */
        fun pickWindowSlot(slots: List<String>, recent: List<String>, open: Set<String>): Int? {
            slots.indexOfFirst { it !in recent }.takeIf { it >= 0 }?.let { return it }
            val reusable = slots.filter { it !in open }
            if (reusable.isEmpty()) return null
            return slots.indexOf(reusable.maxBy { recent.indexOf(it) })
        }

        /** Closed windows to forget: beyond the most recent few, or closed long ago. */
        fun closedWindowsToForget(closed: List<Pair<String, Long>>, now: Long): List<String> {
            val sorted = closed.sortedByDescending { it.second }
            val old = now - CLOSED_WINDOW_DAYS * 86_400_000L
            return sorted.filterIndexed { i, (_, at) -> i >= MAX_CLOSED_WINDOWS || at < old }.map { it.first }
        }

        /**
         * An intent for a window in a task of its own, showing [spaceId] or [tabId]; with an
         * existing [windowId] it reopens that window.
         *
         * NEW_TASK + MULTIPLE_TASK is the standard multi-instance launch. Document launches
         * (NEW_DOCUMENT) aren't honoured everywhere: some systems put them into the current task,
         * where a singleTop activity just receives the intent and no window appears.
         *
         * Windows are [WindowActivity] tasks, with their own affinity: when a task comes to the front,
         * Recents removes other tasks of the same affinity unless the front one was launched with
         * MULTIPLE_TASK, which the launcher's main window never is. Sharing the main window's
         * affinity, a window vanished from Recents whenever the main window was resized or reopened.
         */
        fun windowIntent(
            context: Context, app: StrataApp, spaceId: String?, tabId: String? = null, blank: Boolean = false,
            privateWindow: Boolean = false, windowId: String = newId(),
        ): Intent {
            val id = windowId
            app.store.ensureWindow(id, spaceId, blank)
            return Intent(context, windowSlot(context, app) ?: WINDOW_SLOTS.first())
                .putExtra(EXTRA_WINDOW, id)
                .setData(Uri.fromParts(WINDOW_SCHEME, id, null))
                .putExtra(EXTRA_BLANK, blank)
                .putExtra(EXTRA_PRIVATE, privateWindow)
                .apply { tabId?.let { putExtra(EXTRA_TAB, it) } }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }

        /**
         * The window an intent of [windowIntent] is for. Android keeps the tasks in Recents over a
         * restart, but not their intents' extras: then the data still says it. Only for the window
         * activities, which no other app can start.
         */
        private fun namedWindow(intent: Intent): String? =
            if (WINDOW_SLOTS.none { it.name == intent.component?.className }) null
            else intent.getStringExtra(EXTRA_WINDOW) ?: intent.data?.takeIf { it.scheme == WINDOW_SCHEME }?.schemeSpecificPart

        /** The web address in shared text, without the punctuation of the sentence around it (Wikipedia's end in a bracket of their own). */
        private fun linkIn(text: String): String? {
            var url = Regex("https?://\\S+").find(text)?.value ?: return null
            fun unmatched(open: Char, close: Char) = url.endsWith(close) && url.count { it == close } > url.count { it == open }
            while (url.last() in ".,;:!?\"'>”’»" || unmatched('(', ')') || unmatched('[', ']')) url = url.dropLast(1)
            return url.takeIf { !Urls.host(it).isNullOrEmpty() }
        }

        /** MIME types an upload field accepts (".pdf" → application/pdf); empty means anything. */
        fun acceptedMimeTypes(accept: Array<String>): List<String> {
            val types = accept.flatMap { it.split(',') }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.map { t ->
                if (t.startsWith('.')) android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(t.removePrefix(".")) ?: "*/*" else t
            }.distinct()
            return if ("*/*" in types) emptyList() else types
        }

        /**
         * The files a picker or the camera returned. Several picked files come back only as ClipData
         * (WebView's FileChooserParams.parseResult reads just the data URI); a camera capture writes to
         * the file we provided and returns no data, so it counts only once something was written.
         */
        fun pickedFiles(resultCode: Int, data: Intent?, captureUri: Uri?, captureFile: java.io.File?): Array<Uri>? {
            if (resultCode != android.app.Activity.RESULT_OK) return null
            val uris = buildList {
                val clip = data?.clipData
                if (clip != null) for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { add(it) }
                if (isEmpty()) data?.data?.let { add(it) }
            }
            if (uris.isNotEmpty()) return uris.toTypedArray()
            if (captureUri != null && captureFile != null && captureFile.length() > 0) return arrayOf(captureUri)
            return null
        }

        fun isPairingLink(url: String): Boolean {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
            return uri.scheme == "https" && uri.host == "accounts.firefox.com" && uri.path?.startsWith("/pair") == true &&
                uri.fragment?.contains("channel_id=") == true
        }

        @Suppress("unused")
        private fun unusedIcon(context: Context) = Icon.createWithResource(context, R.mipmap.ic_launcher)
    }
}

/**
 * Additional browser windows: each slot is its own activity with its own task affinity (see
 * [BrowserActivity.windowIntent]), so the system never treats two windows as duplicates.
 */
open class WindowActivity : BrowserActivity()
class WindowActivity2 : WindowActivity()
class WindowActivity3 : WindowActivity()
class WindowActivity4 : WindowActivity()
class WindowActivity5 : WindowActivity()
class WindowActivity6 : WindowActivity()

/**
 * Keeps playing pages attached to the window after their tab is switched away (WebView hides,
 * and Chromium pauses, pages that leave the window). Behind the browser UI, clipped to nothing,
 * and never receives input or focus.
 */
private class MediaHolder(context: Context) : android.widget.FrameLayout(context) {
    init {
        clipBounds = android.graphics.Rect(0, 0, 1, 1)
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isClickable = false
        isFocusable = false
    }

    override fun onInterceptTouchEvent(ev: android.view.MotionEvent) = true
    override fun onTouchEvent(event: android.view.MotionEvent) = false
    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent) = false
    override fun dispatchKeyEvent(event: KeyEvent) = false
    // A parked WebView still accepts text and link drops: a drag from another app must not land in a hidden page.
    override fun dispatchDragEvent(event: android.view.DragEvent) = false
}

/** An in-app browser view (Custom Tab) for a link another app opened; lives in that app's task. */
class CustomTabActivity : BrowserActivity()
