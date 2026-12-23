package app.strata.browser.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Parcel
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.webkit.NavigationListener
import androidx.webkit.Navigation
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.strata.browser.data.ThemeMode
import app.strata.browser.StrataApp
import app.strata.browser.adblock.AdblockNative
import app.strata.browser.data.DesktopMode
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.Space
import app.strata.browser.model.TabKind
import app.strata.browser.util.Urls
import java.io.ByteArrayInputStream
import java.io.File

/** What a window offers the engine: UI that only an Activity can show. */
interface WindowHost {
    val windowId: String
    val activityContext: Context
    val isCompact: Boolean
    /** The window itself is phone-sized (under 600dp wide), whatever layout it uses: sites get the phone identity. */
    val isPhoneSized: Boolean get() = isCompact
    fun showContextMenu(session: TabSession, info: ContextInfo)
    fun showFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean
    fun onTabOpenedFromPage(tabId: String, background: Boolean)
    fun peek(url: String, source: TabSession)
    fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit)
    /**
     * Like [requestAndroidPermissions], but one granted permission is enough: location asks for
     * precise and approximate, and Android's "Approximate" choice grants only the latter.
     */
    fun requestAnyAndroidPermission(permissions: Array<String>, onResult: (Boolean) -> Unit) {
        val ctx = activityContext
        val anyGranted = { permissions.any { ContextCompat.checkSelfPermission(ctx, it) == android.content.pm.PackageManager.PERMISSION_GRANTED } }
        if (anyGranted()) return onResult(true)
        requestAndroidPermissions(permissions) { ok -> onResult(ok || anyGranted()) }
    }
    fun onSwipeNavigate(session: TabSession, back: Boolean)
    /** Back on the tab's first page returns to the tab that opened it (so a swipe back may start there). */
    fun returnsToOpener(session: TabSession): Boolean = false
    fun onElementPicked(session: TabSession, selector: String, host: String)
    fun openLinkFromPage(session: TabSession, url: String, background: Boolean)
    /** A page asked to print itself (its own Print button). */
    fun print(session: TabSession) {}
    /** A page's Print button that prints a document of its own: a frame, or one written into a pop-up. */
    fun printDocument(session: TabSession, html: String, baseUrl: String?, title: String) {}
    /** An in-app browser view (Custom Tab) in another app's task. */
    val isCustomTab: Boolean get() = false
    /** A key on its way to the page that is meant for the palette, which just opened. */
    fun holdKey(event: android.view.KeyEvent): Boolean = false
    /** A key the page didn't use. Returns true when it is one of the window's shortcuts, which the page got first. */
    fun onKeyUnusedByPage(session: TabSession, event: android.view.KeyEvent): Boolean = false
    /** A page closed itself (window.close). Returns false when the window doesn't handle it. */
    fun onPageClosedItself(tabId: String): Boolean = false
    /** A container that stays attached to the window but is never drawn or touched (background playback). */
    val mediaHolder: ViewGroup? get() = null
}

/** What was right-clicked or long-pressed. [x]/[y] are window coordinates for placing the menu. */
data class ContextInfo(
    val linkUrl: String?,
    val linkTitle: String?,
    val imageUrl: String?,
    val x: Float,
    val y: Float,
    val fromMouse: Boolean,
    val selection: String? = null,
    val editable: Boolean = false,
)

class TabEngine(private val app: StrataApp) : ComponentCallbacks2 {
    private val main = Handler(Looper.getMainLooper())
    private val sessions = HashMap<String, TabSession>()
    private val hosts = LinkedHashMap<String, WindowHost>()
    private val loadedOrder = LinkedHashSet<String>()
    /** Unloaded tabs' back/forward history: private tabs', and others' until it is on disk ([storeState]). */
    private val savedStates = HashMap<String, Bundle>()
    private val stateDir = File(app.filesDir, "tabstate").apply { mkdirs() }
    private val stateIo by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    /** Each tab's latest write, and the size and hash of what its file holds. Guarded by [stateWrites]. */
    private val stateWrites = HashMap<String, Any>()
    private val stateOnDisk = HashMap<String, Long>()
    private val stateSavesDue = HashSet<String>()

    private val docStartSupported by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }
    private val navListenerSupported by lazy { runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.NAVIGATION_LISTENER) }.getOrDefault(false) }
    /** content.js with `__BRIDGE__` still to fill in with each WebView's own bridge name ([contentScript]). */
    private val contentTemplate: String by lazy {
        app.assets.open("js/content.js").bufferedReader().use { it.readText() }
    }

    private fun contentScript(bridge: JsBridge) = contentTemplate.replace("__BRIDGE__", bridge.name)

    private fun bridgeOf(wv: WebView?) = wv?.getTag(BRIDGE_TAG) as? JsBridge
    private var swHeaderCleared = false
    private val transparentPoster: Bitmap by lazy { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) }

    /** Downscaled pictures of recently shown pages, for the compact layout's tab swipe. Main thread. */
    private val snapshots = object : LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?) = size > MAX_SNAPSHOTS
    }

    fun snapshot(tabId: String): Bitmap? = snapshots[tabId]

    /** Draws the visible part of a tab's page into a half-size bitmap (WebView supports software draws). */
    fun captureSnapshot(tabId: String) {
        val wv = sessions[tabId]?.webView ?: return
        if (wv.width <= 0 || wv.height <= 0) return
        runCatching {
            val scale = 0.5f
            val bmp = Bitmap.createBitmap((wv.width * scale).toInt().coerceAtLeast(1), (wv.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            canvas.scale(scale, scale)
            canvas.translate(-wv.scrollX.toFloat(), -wv.scrollY.toFloat())
            wv.draw(canvas)
            snapshots[tabId] = bmp
        }
    }

    val maxLive: Int
        get() {
            val configured = app.settings.current.maxLiveTabs
            if (configured > 0) return configured
            val am = app.getSystemService(ActivityManager::class.java)
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val gb = info.totalMem / (1024.0 * 1024 * 1024)
            return when {
                am.isLowRamDevice -> 2
                gb >= 11 -> 12
                gb >= 7.5 -> 9
                gb >= 5.5 -> 6
                gb >= 3.5 -> 4
                else -> 3
            }
        }

    init {
        app.registerComponentCallbacks(this)
    }

    // ---- Sessions & hosts -----------------------------------------------------------------

    fun session(tabId: String): TabSession = sessions.getOrPut(tabId) {
        TabSession(tabId).also { s ->
            app.store.current.tab(tabId)?.let { t ->
                s.url = t.url
                s.title = t.displayTitle
                s.favicon = app.favicons.memory(t.url)
                s.zoom = if (Urls.isHttp(t.url)) siteZoom(s, t.url) else t.zoom ?: app.settings.current.defaultZoom
            }
        }
    }

    fun peekSession(tabId: String): TabSession? = sessions[tabId]

    /** Classes of the activities hosting windows right now. */
    fun hostClassNames(): Set<String> = hosts.values.map { it.javaClass.name }.toSet()

    /** Called again whenever a window comes to the front: the last one is the window used last. */
    fun registerHost(host: WindowHost) {
        hosts.remove(host.windowId)
        hosts[host.windowId] = host
    }

    fun host(windowId: String): WindowHost? = hosts[windowId]

    fun unregisterHost(host: WindowHost) {
        val owner = hosts[host.windowId] === host
        if (owner) hosts.remove(host.windowId)
        for (s in sessions.values) {
            val wv = s.webView ?: continue
            val inThisActivity = (wv.context as? MutableContextWrapper)?.baseContext === host.activityContext
            val parkedHere = host.mediaHolder != null && wv.parent === host.mediaHolder
            if (inThisActivity || parkedHere) {
                // Never keep a destroyed Activity as a WebView's context (leaks, bad window tokens).
                (wv.parent as? ViewGroup)?.removeView(wv)
                if (s.hostWindowId == host.windowId) s.hostWindowId = null
                wv.setBaseContext(app)
                // Closing one window doesn't stop background playback while another is open.
                if (parkedHere && keepsPlaying(s)) holdForMedia(s, wv, null)
            } else if (owner && s.hostWindowId == host.windowId && wv.parent == null) {
                s.hostWindowId = null
            }
        }
    }

    /** The window a tab is shown in; for one not on screen, the window it was opened or last shown in, else the one used last. */
    private fun hostFor(s: TabSession): WindowHost? {
        s.hostWindowId?.let { hosts[it] }?.let { return it }
        val context = (s.webView?.context as? MutableContextWrapper)?.baseContext
        return hosts.values.lastOrNull { it.activityContext === context } ?: hosts.values.lastOrNull()
    }

    /**
     * On screen in a window, or about to be: a tab a window has selected, before it is drawn. Of a split,
     * a narrow window draws only the focused card (PageArea).
     */
    private fun isShown(s: TabSession): Boolean {
        if (s.hostWindowId != null || peekSpaces.containsKey(s.tabId)) return true
        val st = app.store.current
        return st.windows.any { w ->
            val host = hosts[w.id] ?: return@any false
            val selected = w.selectedTabs[w.spaceId] ?: return@any false
            val split = st.split(st.tab(selected)?.splitGroupId)
            when {
                split == null -> selected == s.tabId
                host.isCompact -> (split.focusedTabId?.takeIf { it in split.tabIds } ?: selected) == s.tabId
                else -> selected == s.tabId || s.tabId in split.tabIds
            }
        }
    }

    private fun spaceOf(tabId: String): Space? {
        val st = app.store.current
        return st.space(st.tab(tabId)?.spaceId) ?: peekSpaces[tabId]?.let { st.space(it) }
    }

    /** Peek and Quick Window pages have no Tab yet; remember which Space they belong to. Read from network threads. */
    private val peekSpaces = java.util.concurrent.ConcurrentHashMap<String, String>()

    // ---- Attaching ------------------------------------------------------------------------

    fun attach(tabId: String, container: FrameLayout, host: WindowHost) =
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { attachInternal(tabId, container, host) }

    private fun attachInternal(tabId: String, container: FrameLayout, host: WindowHost) {
        val s = session(tabId)
        // A crashed page waits for the Reload button instead of being recreated (and crashing again).
        if (s.webView == null && s.error is PageError.Crashed) return
        // Chromium binds a WebView's autofill (password managers) and passkey plumbing to the Activity
        // it was built in, and never moves it. A page whose Activity is gone (a Custom Tab after
        // "Open in Strata", a closed window, a recreated Activity) is rebuilt here, history restored.
        if (s.webView != null && s.fullscreenView == null && !s.media.playing) {
            val built = s.webViewActivity?.get() as? android.app.Activity
            if (built !== host.activityContext && host.activityContext is android.app.Activity && (built == null || built.isFinishing || built.isDestroyed)) unload(tabId)
        }
        val existing = s.webView
        val wv = existing ?: create(s, host)
        val moved = wv.parent !== container || s.hostWindowId != host.windowId
        if (wv.parent !== container) {
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.setBaseContext(host.activityContext)
            container.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        s.hostWindowId = host.windowId
        wv.onResume()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.OFF_SCREEN_PRERASTER)) {
            WebSettingsCompat.setOffscreenPreRaster(wv.settings, true)
        }
        markUsed(tabId)
        // Shown again: the address field shows what this page shows (see syncFromPage).
        if (existing != null) syncFromPage(s, wv)
        // PageSlot also calls this when a notice comes or goes over a page that is already here. Its mode
        // is the site's that was asked for: matching it to the page underneath would reload that one.
        if (moved) updateDesktopMode(s, host)
        enforceLimit()
    }

    /**
     * The address field, title and Back/Forward follow what the page itself reports. The page
     * callbacks normally keep them current; this catches anything they missed (a restored page,
     * a page moved between windows) whenever a page is shown, finishes loading or its window
     * comes back, so the address field never names a page other than the one on screen.
     */
    private fun syncFromPage(s: TabSession, wv: WebView) {
        if (s.webView !== wv) return
        updateBackForward(s, wv)
        if (s.loading || s.error != null) return
        // The committed entry: getUrl() already names an address the user typed while it loads.
        val entry = runCatching { wv.copyBackForwardList().currentItem }.getOrNull() ?: return
        val shown = entry.url ?: return
        if (!Urls.isHttp(shown)) return
        val stored = app.store.current.tab(s.tabId)?.url
        if (shown == s.url && (stored == null || stored == shown)) return
        s.url = shown
        (entry.title?.takeIf { it.isNotBlank() } ?: wv.title?.takeIf { it.isNotBlank() })?.let { s.title = it }
        s.favicon = app.favicons.memory(shown) ?: s.favicon
        app.store.updateTab(s.tabId) { it.copy(url = shown, title = s.title) }
    }

    /** A window came back to the front: its pages' addresses are checked against the pages (see [syncFromPage]). */
    fun syncWindowPages(windowId: String) {
        for (s in sessions.values) {
            if (s.hostWindowId != windowId) continue
            s.webView?.let { syncFromPage(s, it) }
        }
    }

    /**
     * The open window showing [tabId] other than [except], if any: never a window that is closing
     * (a Custom Tab that just handed its page to the browser) or a Custom Tab.
     */
    fun openWindowShowing(tabId: String, except: String): String? {
        val id = sessions[tabId]?.hostWindowId?.takeIf { it != except } ?: return null
        val host = hosts[id] ?: return null
        if (host.isCustomTab) return null
        val activity = host.activityContext as? android.app.Activity
        if (activity != null && (activity.isFinishing || activity.isDestroyed)) return null
        return id
    }

    fun detach(tabId: String, container: FrameLayout) {
        val s = sessions[tabId] ?: return
        val wv = s.webView ?: return
        if (wv.parent === container) {
            val host = s.hostWindowId?.let { hosts[it] }
            if (host?.isCompact == true) captureSnapshot(tabId)
            container.removeView(wv)
            s.hostWindowId = null
            s.lastHiddenAt = System.currentTimeMillis()
            if (WebViewFeature.isFeatureSupported(WebViewFeature.OFF_SCREEN_PRERASTER)) {
                WebSettingsCompat.setOffscreenPreRaster(wv.settings, false)
            }
            if (keepsPlaying(s)) holdForMedia(s, wv, host)
            else if (!s.media.playing || s.audioMuted) wv.onPause()
        }
    }

    // ---- Background playback --------------------------------------------------------------

    /**
     * Media plays with sound (or did moments ago: the next video may be about to start). A muted
     * autoplay loop or a tab the user muted doesn't count: nothing to hear, nothing to keep alive.
     */
    private fun playsAudibly(s: TabSession): Boolean =
        !s.audioMuted && (s.media.playing || (s.media.has && SystemClock.uptimeMillis() - s.lastPlayingAt < MEDIA_GRACE_MS))

    /** Audible media that may continue while the page is hidden. */
    private fun keepsPlaying(s: TabSession): Boolean = app.settings.current.backgroundPlayback && playsAudibly(s)

    /**
     * A page taken out of the window is hidden, and Chromium pauses hidden video: a playing tab
     * that's switched away from waits in the window's media holder instead.
     */
    private fun holdForMedia(s: TabSession, wv: BrowserWebView, preferred: WindowHost?) {
        if (wv.parent != null) return
        val target = preferred ?: hosts.values.lastOrNull { it.mediaHolder != null } ?: return
        val holder = target.mediaHolder ?: return
        wv.clearFocus()
        // The holder's window is the WebView's window now: never keep another (soon destroyed) Activity as its context.
        wv.setBaseContext(target.activityContext)
        holder.addView(wv, FrameLayout.LayoutParams(wv.width.coerceAtLeast(1), wv.height.coerceAtLeast(1)))
    }

    private fun isInMediaHolder(wv: View): Boolean {
        val parent = wv.parent ?: return false
        return hosts.values.any { it.mediaHolder === parent }
    }

    /** Media stopped: once the grace period has passed, the page goes back to normal hidden behaviour. */
    /**
     * The tabs the sidebar's media bars show, newest first: each tab that started playing with sound.
     * A bar stays (playing or paused) until its tab is closed or the bar is dismissed.
     */
    var nowPlaying by androidx.compose.runtime.mutableStateOf<List<String>>(emptyList())

    /** A media bar's close button: pauses the tab if it's still playing and hides its bar. */
    fun dismissNowPlaying(tabId: String) {
        if (sessions[tabId]?.media?.playing == true) mediaCommand(tabId, "pause")
        forgetNowPlaying(tabId)
    }

    fun forgetNowPlaying(tabId: String) {
        if (tabId in nowPlaying) nowPlaying = nowPlaying - tabId
    }

    private fun onMediaStateChanged(s: TabSession, prev: MediaState) {
        // Starting to play with sound puts its bar on top of the stack.
        if (s.media.playing && !prev.playing && !s.audioMuted) nowPlaying = listOf(s.tabId) + (nowPlaying - s.tabId)
        val wv = s.webView ?: return
        // The grace period counts from when playback stops: the next track starts a moment later.
        if (s.media.playing || prev.playing) s.lastPlayingAt = SystemClock.uptimeMillis()
        if (s.media.playing && !prev.playing) s.playStartedAt = SystemClock.uptimeMillis()
        wv.syncMediaVisibility()
        if (s.media.playing && !s.audioMuted) return
        scheduleMediaRelease(s)
    }

    /**
     * The tab the media notification and headset buttons are for: the one that most recently
     * started playing with sound, else [current] while it still has (paused) media. A private
     * tab's paused media keeps it only through the grace period.
     */
    fun mediaOwner(current: String?): TabSession? {
        val withMedia = sessions.values.filter { it.webView != null && it.media.has }
        withMedia.filter { it.media.playing && !it.audioMuted }.maxByOrNull { it.playStartedAt }?.let { return it }
        return withMedia.firstOrNull { it.tabId == current }?.takeIf {
            spaceOf(it.tabId)?.isPrivate != true || SystemClock.uptimeMillis() - it.lastPlayingAt < MEDIA_GRACE_MS
        }
    }

    /** Whether a tab (or Peek page) belongs to a private Space. */
    fun isPrivate(tabId: String): Boolean = spaceOf(tabId)?.isPrivate == true

    /** Whether a tab (or Peek page) belongs to a Space with a lock. */
    fun hasLock(tabId: String): Boolean = spaceOf(tabId)?.let { app.lockRequired(it) } == true

    /** The notification's Stop: pauses [tabId] and anything else that can be heard. */
    fun pauseAudibleMedia(tabId: String?) {
        val ids = sessions.values.filter { it.webView != null && it.media.playing }.map { it.tabId } + listOfNotNull(tabId)
        ids.distinct().forEach { mediaCommand(it, "pause") }
    }

    private fun syncMediaService(appInForeground: Boolean = isAppInForeground()) = MediaService.sync(app, this, appInForeground)

    private fun isAppInForeground() =
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)

    /** Unless something plays again by then, the page goes back to normal hidden behaviour after the grace period. */
    private fun scheduleMediaRelease(s: TabSession) {
        main.postDelayed({
            val v = s.webView ?: return@postDelayed
            if (keepsPlaying(s)) return@postDelayed
            v.syncMediaVisibility()
            if (isInMediaHolder(v)) {
                (v.parent as? ViewGroup)?.removeView(v)
                v.onPause()
            }
        }, MEDIA_GRACE_MS + 500)
    }

    private fun markUsed(tabId: String) {
        loadedOrder.remove(tabId)
        loadedOrder.add(tabId)
    }

    /** Loaded tabs nobody sees or hears, the ones used longest ago first; those with something typed in them last. */
    private fun hiddenTabs(): List<String> = loadedOrder.filter { id ->
        val s = sessions[id] ?: return@filter false
        val tab = app.store.current.tab(id)
        !isShown(s) && !playsAudibly(s) && s.fullscreenView == null && tab?.keepLoaded != true && tab != null
    }.sortedBy { sessions[it]?.edited == true }

    /** Short of memory: up to [count] of [hidden], none with something typed in it (the page would come back without it). */
    private fun sparable(hidden: List<String>, count: Int) = hidden.filter { sessions[it]?.edited != true }.take(count)

    private fun memoryInfo() = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }

    private fun enforceLimit() {
        val excess = loadedOrder.size - maxLive
        // Android 14 and later don't tell an app in front that memory runs low (TRIM_MEMORY_RUNNING_LOW):
        // looked up whenever a page is shown. The tab just left stays, being the one used last.
        val low = memoryInfo().lowMemory
        if (excess <= 0 && !low) return
        val hidden = hiddenTabs()
        (hidden.take(maxOf(excess, 0)) + if (low) sparable(hidden, hidden.size / 2) else emptyList()).distinct().forEach { unload(it) }
    }

    // ---- Creating -------------------------------------------------------------------------

    /** [navigateTo]: an explicit navigation that goes on from the restored history instead of showing the old page. */
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun create(s: TabSession, host: WindowHost?, loadInitial: Boolean = true, navigateTo: String? = null): BrowserWebView {
        val space = spaceOf(s.tabId)
        val ctx = MutableContextWrapper(host?.activityContext ?: app)
        val wv = BrowserWebView(ctx, s.tabId)
        s.webViewActivity = java.lang.ref.WeakReference(host?.activityContext ?: app)
        if (space != null) Profiles.apply(wv, space)
        filterServiceWorkers(space)
        configure(wv, s, space, host)
        if (s.audioMuted && WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) WebViewCompat.setAudioMuted(wv, true)
        s.webView = wv
        s.lastLoadedAt = SystemClock.uptimeMillis()
        markUsed(s.tabId)
        if (loadInitial) {
            val url = s.url.ifEmpty { app.store.current.tab(s.tabId)?.url ?: Urls.NEW_TAB }
            // The first page waits (briefly) for the blocker: a page that loads before it is ready
            // gets no network blocking and no scriptlets, and a single-page app like YouTube
            // never loads another document to pick them up.
            s.firstLoadPending = true
            whenBlockerReady(levelFor(s.tabId, url)) {
                if (s.webView !== wv) return@whenBlockerReady
                s.firstLoadPending = false
                // Restoring navigates right away: register the scriptlets first.
                prepareScriptlets(s, url)
                s.pageUrlForBlocking = url
                s.levelCache = levelFor(s.tabId, url)
                val fromDisk = s.tabId !in savedStates
                val restored = restoreState(s.tabId)?.let { runCatching { wv.restoreState(it) }.getOrNull() }
                val pending = s.pendingUrl
                if (restored == null || restored.size == 0) {
                    s.pendingUrl = null
                    val first = pending ?: url
                    if (first != Urls.NEW_TAB) load(s, first, host)
                } else {
                    // Nothing is in the back/forward cache after a restore: the neighbouring entries
                    // (also reached by page-initiated history.back()) load as fresh documents.
                    prepareHistory(s, restored, (0 until restored.size).sortedBy { kotlin.math.abs(it - restored.currentIndex) }.take(RESTORED_ENTRIES))
                    // An address given while the tab was unloaded goes on from the restored pages.
                    // Otherwise the restored page is what shows, and the address field follows it
                    // (never an older or newer address over it).
                    s.pendingUrl = null
                    // The copy on disk is from the last time the app was left; the tab's address is kept
                    // up to date. If the app died in use, go on to the page it showed last.
                    val newer = app.store.current.tab(s.tabId)?.url
                        ?.takeIf { fromDisk && Urls.isHttp(it) && !sameAddress(it, restored.currentItem?.url) }
                    val next = (pending ?: navigateTo ?: newer)?.takeIf { it != Urls.NEW_TAB }
                    if (next != null) load(s, next, host)
                    else restored.currentItem?.let { item ->
                        item.title?.takeIf { it.isNotBlank() }?.let { s.title = it }
                        item.url?.takeIf { Urls.isHttp(it) && it != s.url }?.let { shown ->
                            s.url = shown
                            app.store.updateTab(s.tabId) { it.copy(url = shown, title = s.title) }
                        }
                    }
                    s.canGoBack = restored.currentIndex > 0 || next != null
                    s.canGoForward = restored.currentIndex < restored.size - 1 && next == null
                }
            }
        }
        return wv
    }

    /** Whether a first page can load. Tests stand in for a blocker still loading its lists: the JVM has none to wait for. */
    internal var blockerReady: (BlockingLevel) -> Boolean = { app.blocker.isReady(it) }

    private fun whenBlockerReady(level: BlockingLevel, block: () -> Unit) {
        if (blockerReady(level)) return block()
        app.blocker.prepare(level)
        val deadline = SystemClock.uptimeMillis() + BLOCKER_WAIT_MS
        main.postDelayed(object : Runnable {
            override fun run() {
                if (blockerReady(level) || SystemClock.uptimeMillis() >= deadline) block()
                else main.postDelayed(this, 40)
            }
        }, 40)
    }

    /** The settings pages follow that a tab can change without loading again (see [refreshPageSettings]). */
    @SuppressLint("SetJavaScriptEnabled")
    private fun applyPageSettings(wv: BrowserWebView, isPrivate: Boolean, cookies: CookieManager) {
        val prefs = app.settings.current
        wv.settings.javaScriptEnabled = prefs.javascript
        wv.settings.mediaPlaybackRequiresUserGesture = !prefs.autoplay
        wv.settings.safeBrowsingEnabled = prefs.safeBrowsing
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching { WebSettingsCompat.setAlgorithmicDarkeningAllowed(wv.settings, prefs.forceDarkPages) }
        }
        cookies.setAcceptThirdPartyCookies(wv, prefs.thirdPartyCookies && !isPrivate)
        wv.swipeEnabled = prefs.trackpadSwipeNavigation
    }

    /** One of them changed in Settings: tabs already open follow, instead of only ones opened later. */
    fun refreshPageSettings() {
        for (s in sessions.values.toList()) {
            val wv = s.webView ?: continue
            val space = spaceOf(s.tabId) ?: continue
            applyPageSettings(wv, space.isPrivate, Profiles.cookieManager(space))
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface", "RequiresFeature")
    private fun configure(wv: BrowserWebView, s: TabSession, space: Space?, host: WindowHost?) {
        UserAgents.init(app) // never apply the identity before the versions are known
        val isPrivate = space?.isPrivate == true
        with(wv.settings) {
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            // Pop-ups reach onCreateWindow, which blocks those without a tap unless the site is allowed
            // them (with this off, Blink blocked them before the per-site setting could apply).
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setGeolocationEnabled(true)
            textZoom = 100
            cacheMode = if (isPrivate) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        }
        // Sign-in forms are filled by the system autofill service (Bitwarden, …); passkeys go through
        // Credential Manager on behalf of the page's origin, as in a browser.
        wv.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            runCatching { WebSettingsCompat.setWebAuthenticationSupport(wv.settings, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER) }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE)) {
            runCatching { WebSettingsCompat.setBackForwardCacheEnabled(wv.settings, true) }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST) && !swHeaderCleared) {
            swHeaderCleared = true
            runCatching {
                androidx.webkit.ServiceWorkerControllerCompat.getInstance().serviceWorkerWebSettings
                    .setRequestedWithHeaderOriginAllowList(emptySet<String>())
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(wv.settings, emptySet())
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            runCatching { WebSettingsCompat.setWebAuthenticationSupport(wv.settings, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER) }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PAYMENT_REQUEST)) {
            runCatching { WebSettingsCompat.setPaymentRequestEnabled(wv.settings, true) }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.HYPERLINK_CONTEXT_MENU_ITEMS)) {
            runCatching { WebSettingsCompat.setHyperlinkContextMenuItems(wv.settings, WebSettingsCompat.HYPERLINK_CONTEXT_MENU_DISABLED) }
        }
        val cookies = space?.let { Profiles.cookieManager(it) } ?: CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        applyPageSettings(wv, isPrivate, cookies)

        s.desktop = desktopFor(s, host)
        s.nativeIdentity = Urls.isHttp(s.url) && wantsNativeIdentity(s, s.url)
        applyIdentity(wv, s, host)

        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        wv.setBackgroundColor(android.graphics.Color.WHITE)
        wv.incognito = isPrivate

        val bridge = JsBridge(s, app.blocker, levelFor = { url -> levelFor(s.tabId, url) }, zoomFor = { url -> siteZoom(s, url) }, events = bridgeEvents,
            backgroundPlayback = { app.settings.current.backgroundPlayback })
        wv.addJavascriptInterface(bridge, bridge.name)
        wv.setTag(BRIDGE_TAG, bridge)
        if (docStartSupported) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(wv, contentScript(bridge), setOf("*")) }
        }
        if (navListenerSupported) {
            runCatching {
                WebViewCompat.addNavigationListener(wv, ContextCompat.getMainExecutor(app), object : NavigationListener {
                    override fun onNavigationStarted(navigation: Navigation) {
                        if (!navigation.isSameDocument) prepareScriptlets(s, navigation.url)
                    }

                    override fun onNavigationRedirected(navigation: Navigation) {
                        prepareScriptlets(s, navigation.url)
                        if (s.pageUrlForBlocking != navigation.url) beginDocument(s, navigation.url, resetCount = false)
                    }

                    override fun onNavigationCompleted(navigation: Navigation) {
                        // A download or a 204 doesn't replace the page: back to the one that is shown.
                        if (navigation.isSameDocument || navigation.didCommit()) return
                        if (sameAddress(s.openingUrl, navigation.url)) s.openingUrl = null
                        if (s.pageUrlForBlocking != navigation.url) return
                        val shown = s.webView?.url ?: s.url
                        if (Urls.isHttp(shown) && shown != navigation.url) beginDocument(s, shown, resetCount = false)
                    }
                })
            }
        }

        wv.webViewClient = Client(s)
        wv.webChromeClient = Chrome(s)
        wv.input = InputBridge(s)
        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            s.upgradedFrom = null // it answered over HTTPS (watchUpgrade)
            // A new tab opened just for a download would stay empty: it goes, and the download is its opener's.
            val from = handOffFreshPopup(s) ?: s
            val save: () -> Unit = {
                if (url.startsWith("blob:")) {
                    downloadBlob(from, url, contentDisposition, mimetype)
                } else {
                    // (A pop-up opened for the download is gone by the time a prompt is answered.)
                    val sp = spaceOf(from.tabId)
                    app.downloads.start(url, userAgent, contentDisposition, mimetype, cookies, from.url, sp?.storageId, from.tabId, bridgeOf(from.webView)?.downloadNameFor(url))
                }
            }
            val start = { withDownloadPermission(hostFor(from), save) }
            // Automatic downloads: a page's first download goes through, and so do tapped ones; a page
            // starting more by itself (download loops, .apk spam) asks first.
            val site = Urls.host(from.url)
            val space = spaceOf(from.tabId) ?: spaceOf(s.tabId)
            val saved = if (site != null && space != null) app.history.siteSettings(space.storageId, site)["downloads"] else null
            val tappedAt = from.webView?.lastInputAt ?: 0L
            val tapped = tappedAt > 0 && SystemClock.uptimeMillis() - tappedAt < 2000
            when {
                from.downloadsThisPage++ == 0 || tapped || saved == "allow" -> start()
                saved == "deny" -> Unit
                else -> from.prompt = PagePrompt.Permission(Urls.originOf(from.url) ?: from.url, listOf("downloads")) { allow, remember ->
                    from.prompt = null
                    if (remember && site != null && space != null) app.history.setSiteSetting(space.storageId, site, "downloads", if (allow) "allow" else "deny")
                    if (allow) start()
                }
            }
        }
        wv.setOnLongClickListener { handleLongPress(s, wv) }
        wv.setFindListener { active, total, done ->
            s.find = (s.find ?: FindState()).copy(active = if (total == 0) 0 else active + 1, total = total, done = done)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
            // Renderer hangs: offer to reload rather than freezing the whole browser.
            WebViewCompat.setWebViewRenderProcessClient(wv, object : androidx.webkit.WebViewRenderProcessClient() {
                override fun onRenderProcessUnresponsive(view: WebView, renderer: androidx.webkit.WebViewRenderProcess?) {
                    Log.w(TAG, "Renderer unresponsive for ${s.url}")
                }

                override fun onRenderProcessResponsive(view: WebView, renderer: androidx.webkit.WebViewRenderProcess?) {}
            })
        }
    }

    /**
     * A pop-up or target=_blank tab whose first navigation became a download or an app link never
     * shows a page: close it (unarchived, its opener shown again) and return the opener's session,
     * which takes over. Null when [s] isn't such a tab.
     */
    private fun handOffFreshPopup(s: TabSession): TabSession? {
        if (s.freshPopup == null) return null
        val openerId = app.store.current.tab(s.tabId)?.openerId?.takeIf { app.store.current.tab(it) != null } ?: return null
        s.freshPopup = null
        // Not from inside the WebView's own callback.
        main.post { if (hostFor(s)?.onPageClosedItself(s.tabId) != true) app.closeTab(s.tabId) }
        return session(openerId)
    }

    /**
     * Android 9 and older let an app save to the shared Downloads folder only with the storage permission: asked for
     * with the first download. Newer versions need none (and would refuse it).
     */
    fun withDownloadPermission(host: WindowHost?, save: () -> Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 29 || host == null) return save()
        host.requestAndroidPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) { ok ->
            if (ok) save()
            else android.widget.Toast.makeText(app, "Strata needs storage access to save downloads", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private val blobIo by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    // ---- Developer tools ------------------------------------------------------------------
    // Eruda (bundled in assets/js, MIT): Elements, Console, Network, Resources, Sources and Info
    // inside the page. Desktop Chrome's DevTools reach pages through Remote debugging instead.

    @Volatile private var devToolsSource: String? = null

    private fun withDevToolsSource(done: (String) -> Unit) {
        devToolsSource?.let { done(it); return }
        blobIo.execute {
            val src = runCatching { app.assets.open("js/eruda.js").bufferedReader().use { it.readText() } }.getOrNull() ?: return@execute
            devToolsSource = src
            main.post { done(src) }
        }
    }

    private fun devToolsDark(): Boolean = when (app.settings.current.themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        else -> (app.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    /**
     * Opens (or, with [open] false, removes) the developer tools in a tab. [panel]: "elements",
     * "console", "network", "resources", "sources" or "info". [inspect]: select the element under
     * the last right click or long press in Elements.
     */
    fun setDevTools(tabId: String, open: Boolean, panel: String? = null, inspect: Boolean = false) {
        val s = session(tabId)
        s.devTools = open
        if (!open) {
            evaluate(tabId, DEVTOOLS_CLOSE)
            return
        }
        val at = if (inspect) s.webView?.let { it.lastSecondaryX to it.lastSecondaryY } else null
        withDevToolsSource { src -> evaluate(tabId, devToolsScript(src, show = true, panel = panel, selectAt = at, dark = devToolsDark())) }
    }

    /** After a page load in a tab with developer tools on: their button is back (tap it to open them). */
    private fun restoreDevTools(s: TabSession) {
        if (!s.devTools) return
        withDevToolsSource { src -> if (s.devTools) evaluate(s.tabId, devToolsScript(src, show = false, panel = null, selectAt = null, dark = devToolsDark())) }
    }

    private val bridgeEvents = object : JsBridge.Events {
        override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {
            session.themeColor = themeColor
            val private = spaceOf(session.tabId)?.isPrivate == true
            // Fetched outside the page, so the lists never saw it: an icon they'd block isn't fetched.
            val blocked = iconUrl != null && app.blocker.match(levelFor(session.tabId, session.url), iconUrl, session.url, AdblockNative.TYPE_IMAGE)
                ?.let { it[0] == 'B' || it[0] == 'R' } == true
            if (iconUrl != null && !blocked) app.favicons.fetchHighRes(session.url, iconUrl, iconSize, !private) {
                app.favicons.get(session.url)?.let { session.favicon = it }
            }
        }

        override fun onElementPicked(session: TabSession, selector: String, host: String) {
            hostFor(session)?.onElementPicked(session, selector, host)
        }

        override fun onMediaChanged(session: TabSession, prev: MediaState) {
            onMediaStateChanged(session, prev)
            syncMediaService()
        }

        override fun onContextMenuRequest(session: TabSession, link: String?, linkText: String?, image: String?, selection: String?, editable: Boolean) {
            val wv = session.webView ?: return
            val host = hostFor(session) ?: return
            session.lastJsMenuAt = SystemClock.uptimeMillis()
            val (x, y) = wv.toWindow(wv.lastSecondaryX, wv.lastSecondaryY)
            host.showContextMenu(session, ContextInfo(link, linkText, image, x, y, fromMouse = true, selection = selection, editable = editable))
        }

        override fun onLinkAction(session: TabSession, action: String, url: String) {
            val host = hostFor(session) ?: return
            when (action) {
                "peek" -> host.peek(url, session)
                "background" -> host.openLinkFromPage(session, url, background = true)
                "foreground" -> host.openLinkFromPage(session, url, background = false)
            }
        }

        override fun onPrintRequest(session: TabSession) {
            hostFor(session)?.print(session)
        }

        override fun onPrintDocument(session: TabSession, html: String, baseUrl: String?, title: String) {
            if (html.length > MAX_PRINT_CHARS) {
                android.widget.Toast.makeText(app, "This document is too large to print from the page", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            hostFor(session)?.printDocument(session, html, baseUrl, title)
        }

        override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {
            // Decoding and writing a large file would freeze the browser: in the background.
            val storageId = spaceOf(session.tabId)?.storageId
            blobIo.execute { runCatching { app.downloads.saveBytes(Base64.decode(base64, Base64.DEFAULT), fileName, mime, session.tabId, storageId) } }
        }

        override fun onBlobFailed(session: TabSession, tooLarge: Boolean) {
            android.widget.Toast.makeText(
                app, if (tooLarge) "This file is too large to download from the page" else "Couldn't download this file", android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    // ---- Blocking -------------------------------------------------------------------------

    fun levelFor(tabId: String, url: String?): BlockingLevel = levelIn(spaceOf(tabId), url)

    /**
     * The global or a Space's blocking level changed: open pages block requests at the new level
     * right away, as their cosmetics and Site Controls already do (single-page apps never load
     * another document to pick it up). Scriptlets follow on the next navigation or reload.
     */
    fun refreshBlockingLevels() {
        for (s in sessions.values) if (s.webView != null) s.levelCache = levelFor(s.tabId, s.pageUrlForBlocking.ifEmpty { s.url })
    }

    private fun levelIn(space: Space?, url: String?): BlockingLevel {
        val base = space?.settings?.blocking ?: app.settings.current.blocking
        if (base == BlockingLevel.OFF) return base
        // No real host is longer than 253 characters (a page's frames can pass any address).
        val host = Urls.host(url)?.takeIf { it.length <= 253 } ?: return base
        val storage = space?.storageId ?: return base
        val site = app.history.siteSettings(storage, host)["blocking"]
        return if (site == "off") BlockingLevel.OFF else base
    }

    /**
     * Registers the uBO scriptlets for [url]'s origin, and its www./m. siblings (the usual
     * redirect targets, e.g. youtube.com to m.youtube.com), as document-start scripts.
     *
     * Chromium hands document-start scripts to a frame when the frame is created, so a script
     * added once a navigation is under way can miss the new document. Registrations are therefore
     * made before navigations start and kept per origin (each one only runs on its own origin);
     * one is replaced when the blocking level or the blocker changes.
     *
     * Returns true when [url]'s own origin got scriptlets it didn't have: a navigation already
     * under way (a redirect) would start its document without them. [navigation] is false when
     * [url] is only a history entry that may be shown later.
     */
    private fun prepareScriptlets(s: TabSession, url: String?, navigation: Boolean = true): Boolean {
        // Every main-frame navigation passes here before it starts (history entries don't).
        if (navigation && url != null) {
            s.pendingMainUrl = url
            s.openingUrl = url
        }
        if (!docStartSupported || url == null || !Urls.isHttp(url)) return false
        val wv = s.webView ?: return false
        if (levelFor(s.tabId, url) == BlockingLevel.OFF) {
            if (!navigation) return false
            // Registrations apply to every frame of their origin: on a page with blocking off, the
            // ones made for earlier pages (youtube.com, ...) must not run in its embedded frames.
            // Pages with blocking on register theirs again.
            for (entry in s.scriptlets.values) entry.second?.let { runCatching { it.remove() } }
            s.scriptlets.clear()
            return false
        }
        val bridge = bridgeOf(wv) ?: return false
        val own = Urls.originOf(url)
        var added = false
        for (origin in scriptletOrigins(url)) {
            val level = levelFor(s.tabId, "$origin/")
            if (!app.blocker.isReady(level)) continue
            val key = "$level|${app.blocker.generation}"
            val existing = s.scriptlets.remove(origin)
            if (existing?.first == key) { s.scriptlets[origin] = existing; continue }
            existing?.second?.let { runCatching { it.remove() } }
            // Labelled with the generation the bundle really came from (a list update may be installing).
            val (code, generation) = app.blocker.scriptletBundle(level, "$origin/")
            val handler = if (code.isEmpty()) null else runCatching { WebViewCompat.addDocumentStartJavaScript(wv, runOnce(code, bridge.name), setOf(origin)) }.getOrNull()
            if (code.isNotEmpty() && handler == null) continue // failed: try again on the next navigation
            s.scriptlets[origin] = "$level|$generation" to handler // an empty bundle is remembered too
            if (handler != null && origin == own) added = true
        }
        // Least recently used first. Only live registrations count toward the cap: the many origins
        // with empty bundles (siblings, mostly) must not push out the scriptlets of a site in the history.
        while (s.scriptlets.values.count { it.second != null } > MAX_SCRIPTLET_ORIGINS) {
            val oldest = s.scriptlets.entries.first { it.value.second != null }.key
            s.scriptlets.remove(oldest)?.second?.let { runCatching { it.remove() } }
        }
        while (s.scriptlets.size > MAX_SCRIPTLET_ENTRIES) {
            s.scriptlets.remove(s.scriptlets.keys.first())?.second?.let { runCatching { it.remove() } }
        }
        return added
    }

    /** Registers scriptlets for the history entries at [indices], once per origin. */
    private fun prepareHistory(s: TabSession, list: android.webkit.WebBackForwardList, indices: Iterable<Int>) {
        val seen = HashSet<String>()
        for (i in indices) {
            val url = list.getItemAtIndex(i)?.url ?: continue
            if (seen.add(Urls.originOf(url) ?: continue)) prepareScriptlets(s, url, navigation = false)
        }
    }

    /**
     * Switches a tab's blocking context (the page subresources are matched against, its level and
     * the blocked count) to a new top-level document. Called for the main-frame request itself, on
     * the network thread, so it happens before any subresource of the new document is requested;
     * the posted page callbacks arrive after the renderer has started on them.
     */
    private fun beginDocument(s: TabSession, url: String, resetCount: Boolean = true) {
        s.levelCache = levelFor(s.tabId, url)
        s.pageUrlForBlocking = url
        if (resetCount) s.blockedCounter.set(0)
        if (s.allowedDocumentHost != null && Urls.host(url) != s.allowedDocumentHost) s.allowedDocumentHost = null
    }

    /** The lists' verdict on [url] as a top-level page (`$document` rules, `$removeparam`). */
    private fun documentVerdict(level: BlockingLevel, url: String): String? =
        if (level == BlockingLevel.OFF || !Urls.isHttp(url)) null else app.blocker.match(level, url, url, AdblockNative.TYPE_DOCUMENT)

    /** Scam, malware and ad landing pages the lists block outright, unless "Continue once" let this site through. */
    private fun blocksDocument(s: TabSession, url: String, verdict: String?): Boolean =
        verdict != null && (verdict[0] == 'B' || verdict[0] == 'R') && Urls.host(url) != s.allowedDocumentHost

    /**
     * The notice stands in for an address that never opened (a bad certificate, a redirect back to
     * http, a blocked link): the page the user was on is still there, underneath. A refused
     * connection does open something, WebView's error page.
     */
    private fun coversPage(s: TabSession): Boolean {
        val wv = s.webView ?: return false
        val shown = runCatching { wv.copyBackForwardList().currentItem?.url }.getOrNull()?.takeIf { Urls.isHttp(it) } ?: return false
        if (sameAddress(shown, s.failedMainUrl)) return false
        return when (val e = s.error) {
            is PageError.Insecure -> true
            is PageError.Blocked -> !sameAddress(shown, e.url)
            else -> false
        }
    }

    private fun showNotice(s: TabSession, notice: PageError) {
        s.error = notice
        s.webView?.let { updateBackForward(s, it) }
    }

    /** Back from a notice over a page that is still there shows that page again. False: there is none. */
    private fun dismissNotice(s: TabSession): Boolean {
        val wv = s.webView ?: return false
        if (!coversPage(s)) return false
        s.error = null
        // The mode and identity are those of the site that didn't open.
        prepareIdentity(s, wv, wv.copyBackForwardList().currentItem?.url)
        syncFromPage(s, wv)
        return true
    }

    /** "Go back" on a blocked page: to the page before it, or just away from the notice when it never loaded. */
    /** "Go back" on a blocked page, or on a site that only works over HTTP (PageError.Insecure). */
    fun leaveBlocked(tabId: String) {
        val s = sessions[tabId] ?: return
        if (dismissNotice(s)) return
        when (val e = s.error) {
            is PageError.Blocked -> {
                s.error = null
                val wv = s.webView ?: return
                if (wv.url == e.url && wv.canGoBack()) goBack(tabId)
            }
            is PageError.Insecure -> {
                s.error = null
                if (s.webView != null && canGoBack(tabId)) { goBack(tabId); return }
                // Opened straight at it, nothing to go back to: a temporary tab becomes a new tab.
                val tab = app.store.current.tab(tabId) ?: return
                if (tab.kind != TabKind.TEMP) return
                unloadAndForget(tabId)
                s.url = Urls.NEW_TAB
                s.title = ""
                app.store.updateTab(tabId) { it.copy(url = Urls.NEW_TAB, title = "") }
            }
            else -> {}
        }
    }

    /**
     * "Continue once" on a blocked page; "Continue to the http:// site" on one that only works over
     * HTTP, which is remembered for that site in this Space (Settings > Privacy > Site permissions).
     */
    fun continueBlocked(tabId: String) {
        val s = sessions[tabId] ?: return
        when (val e = s.error) {
            is PageError.Blocked -> {
                s.allowedDocumentHost = Urls.host(e.url)
                s.error = null
                val wv = s.webView ?: return
                if (wv.url == e.url) reload(tabId) else load(s, e.url)
            }
            is PageError.Insecure -> {
                Urls.host(e.url)?.let { host ->
                    s.httpOnlyHosts += host
                    spaceOf(tabId)?.let { app.history.setSiteSetting(it.storageId, host, SITE_HTTP, "allow") }
                }
                s.error = null
                load(s, e.url)
            }
            else -> {}
        }
    }

    private fun intercept(s: TabSession, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (!url.startsWith("http")) return null
        if (request.isForMainFrame) {
            beginDocument(s, url)
            main.post { watchUpgrade(s, url) }
            // Navigations the browser starts itself (restores, back/forward, reloads) only show up here.
            if (!blocksDocument(s, url, documentVerdict(s.levelCache, url))) return null
            countBlocked(s)
            main.post { s.error = PageError.Blocked(url) }
            return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(BLOCKED_PAGE))
        }
        noteChallenge(s, url)
        val page = s.pageUrlForBlocking
        val level = s.levelCache
        if (level == BlockingLevel.OFF) return null
        val type = requestType(request, url)
        val verdict = verdictFor(level, url, page.ifEmpty { url }, type) ?: return null
        return blockedResponse(verdict, type)?.also { countBlocked(s) }
    }

    /** What a blocked ("B") or redirected ("R") request gets instead; null lets it through. */
    private fun blockedResponse(verdict: String, type: Int): WebResourceResponse? = when (verdict[0]) {
        'B' -> {
            if (type == AdblockNative.TYPE_SUBDOCUMENT) {
                WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(ByteArray(0)))
            } else {
                WebResourceResponse("text/plain", "utf-8", 204, "Blocked", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(ByteArray(0)))
            }
        }
        'R' -> {
            val data = verdict.substring(1)
            val mime = data.removePrefix("data:").substringBefore(';')
            val bytes = runCatching { Base64.decode(data.substringAfter("base64,"), Base64.DEFAULT) }.getOrDefault(ByteArray(0))
            WebResourceResponse(mime, "utf-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
        }
        else -> null
    }

    /** Service worker controllers that already filter their requests (one per WebView profile). Main thread. */
    private val swFiltered = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())

    /**
     * Requests made from service workers (their scripts and importScripts, fetches a worker makes
     * itself or re-issues for the pages it controls) go to the profile's ServiceWorkerClient, never
     * to a tab's WebViewClient: filter them there, in the Space the profile belongs to.
     */
    private fun filterServiceWorkers(space: Space?) {
        space ?: return
        val spaceId = space.id
        runCatching {
            if (Profiles.supported) {
                val controller = Profiles.profile(space)?.serviceWorkerController ?: return
                if (!swFiltered.add(controller)) return
                controller.setServiceWorkerClient(object : android.webkit.ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                        try { interceptWorker(spaceId, request) } catch (t: Throwable) { null }
                })
            } else if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
            ) {
                val controller = androidx.webkit.ServiceWorkerControllerCompat.getInstance()
                if (!swFiltered.add(controller)) return
                controller.setServiceWorkerClient(object : androidx.webkit.ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                        try { interceptWorker(spaceId, request) } catch (t: Throwable) { null }
                })
            }
        }.onFailure { Log.w(TAG, "Service worker filtering unavailable", it) }
    }

    /** A service worker request (worker thread). The page it is made for is its Referer, when it has one. */
    private fun interceptWorker(spaceId: String, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (!url.startsWith("http")) return null
        noteWorkerChallenge(spaceId, url)
        val headers = request.requestHeaders
        val page = (headers["Referer"] ?: headers["referer"])?.takeIf { Urls.isHttp(it) } ?: url
        val level = levelIn(app.store.current.space(spaceId), page)
        if (level == BlockingLevel.OFF) return null
        val type = requestType(request, url)
        val verdict = verdictFor(level, url, page, type) ?: return null
        return blockedResponse(verdict, type)?.also { app.blocker.countBlocked() }
    }

    private fun countBlocked(s: TabSession) {
        s.blockedCounter.incrementAndGet()
        app.blocker.countBlocked()
        // Coalesced: every block shows within a moment (ads lazy-loaded after the page), one post at a time.
        if (s.blockedPostPending.compareAndSet(false, true)) {
            main.postDelayed({ s.blockedPostPending.set(false); s.blocked = s.blockedCounter.get() }, BLOCKED_BADGE_DELAY_MS)
        }
    }

    private fun requestType(request: WebResourceRequest, url: String): Int {
        val headers = request.requestHeaders
        when (headers["Sec-Fetch-Dest"] ?: headers["sec-fetch-dest"]) {
            "script", "worker", "sharedworker", "serviceworker" -> return AdblockNative.TYPE_SCRIPT
            "style" -> return AdblockNative.TYPE_STYLESHEET
            "image" -> return AdblockNative.TYPE_IMAGE
            "font" -> return AdblockNative.TYPE_FONT
            "iframe", "frame", "fencedframe" -> return AdblockNative.TYPE_SUBDOCUMENT
            "audio", "video", "track" -> return AdblockNative.TYPE_MEDIA
            "empty" -> return AdblockNative.TYPE_XHR
            "object", "embed" -> return AdblockNative.TYPE_OBJECT
            "report" -> return AdblockNative.TYPE_PING
        }
        val accept = headers["Accept"] ?: headers["accept"] ?: ""
        when {
            accept.startsWith("text/css") -> return AdblockNative.TYPE_STYLESHEET
            accept.startsWith("image/") -> return AdblockNative.TYPE_IMAGE
            accept.startsWith("text/html") || accept.startsWith("application/xhtml") -> return AdblockNative.TYPE_SUBDOCUMENT
            accept.startsWith("application/json") || accept.startsWith("text/event-stream") ||
                accept.substringBefore(',').substringBefore(';').trim().let { it.startsWith("application/") && it.endsWith("+json") } -> return AdblockNative.TYPE_XHR
        }
        // Only fetch and XHR (sendBeacon included) send other methods; form posts into frames ask for HTML.
        if (!request.method.equals("GET", ignoreCase = true) && !request.method.equals("HEAD", ignoreCase = true)) return AdblockNative.TYPE_XHR
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val ext = path.substringAfterLast('/').substringAfterLast('.', "")
        return when (ext) {
            "js", "mjs", "jsx" -> AdblockNative.TYPE_SCRIPT
            "css" -> AdblockNative.TYPE_STYLESHEET
            "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp" -> AdblockNative.TYPE_IMAGE
            "woff", "woff2", "ttf", "otf", "eot" -> AdblockNative.TYPE_FONT
            "mp4", "webm", "m3u8", "mp3", "m4a", "ogg", "ts", "m4s", "mpd", "aac" -> AdblockNative.TYPE_MEDIA
            "json" -> AdblockNative.TYPE_XHR
            "html", "htm" -> AdblockNative.TYPE_SUBDOCUMENT
            else -> if (accept.isEmpty() || accept.startsWith("*/*")) TYPE_AMBIGUOUS else AdblockNative.TYPE_OTHER
        }
    }

    /**
     * The lists' verdict on a subresource. A [TYPE_AMBIGUOUS] one (a GET for anything from an
     * address that doesn't tell: fetch/XHR, or a script served from .php or an extensionless URL)
     * is matched as both XHR and script, so exceptions scoped to either apply: it is let through if
     * either is, and otherwise blocked (or redirected) as before.
     */
    private fun verdictFor(level: BlockingLevel, url: String, page: String, type: Int): String? {
        if (type != TYPE_AMBIGUOUS) return app.blocker.match(level, url, page, type)
        val xhr = app.blocker.match(level, url, page, AdblockNative.TYPE_XHR) ?: return null
        val script = app.blocker.match(level, url, page, AdblockNative.TYPE_SCRIPT) ?: return null
        return if (script[0] == 'R') script else xhr
    }

    // ---- Sign-in compatibility ------------------------------------------------------------

    private fun isSignInHost(url: String?): Boolean = Urls.host(url) in SIGN_IN_HOSTS

    /** Google sign-in for this Space was refused once before: go straight to the fallback identity. */
    private fun wantsCompatIdentity(s: TabSession, url: String): Boolean {
        if (!isSignInHost(url)) return false
        if (s.compatIdentity) return true
        val storage = spaceOf(s.tabId)?.storageId ?: return false
        return app.history.siteSettings(storage, "accounts.google.com")["identity"] == "compat"
    }

    /**
     * Google refuses sign-in from browsers it considers embedded ("This browser or app may not
     * be secure"). When that page appears, retry the sign-in once with the Firefox identity, which
     * Google accepts, and remember the choice for this Space.
     */
    private fun handleSignInRejection(s: TabSession, view: WebView, url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        if (uri.host != "accounts.google.com" || uri.path?.contains("/signin/rejected") != true) return false
        if (s.compatIdentity) return false
        s.compatIdentity = true
        spaceOf(s.tabId)?.let { app.history.setSiteSetting(it.storageId, "accounts.google.com", "identity", "compat") }
        applyIdentity(view, s, hostFor(s), true)
        val next = uri.getQueryParameter("continue")?.takeIf { Urls.isHttp(it) }
        val retry = if (next != null) "https://accounts.google.com/ServiceLogin?continue=" + Uri.encode(next) else "https://accounts.google.com/"
        main.post { view.loadUrl(retry, extraHeaders()) }
        return true
    }

    /** Applies the identity for the tab's mode and [host]'s window size (phone or tablet when not desktop). */
    private fun applyIdentity(wv: WebView, s: TabSession, host: WindowHost?, compat: Boolean = s.compatIdentity) {
        s.phoneIdentity = host?.isPhoneSized == true
        UserAgents.apply(wv, s.desktop, s.phoneIdentity, compat, native = s.nativeIdentity && !compat)
    }

    // ---- Bot checks (Cloudflare) ------------------------------------------------------------

    /** The site a per-site identity is kept for: cf_clearance belongs to the whole domain. */
    private fun identitySite(url: String?): String? = Urls.host(url)?.let { Urls.baseDomain(it) ?: it }

    /** The site is set to WebView's own identity in the tab's Space (automatically or from Site Controls). */
    private fun wantsNativeIdentity(s: TabSession, url: String): Boolean {
        val site = identitySite(url) ?: return false
        val storage = spaceOf(s.tabId)?.storageId ?: return false
        return app.history.siteSettings(storage, site)[SITE_IDENTITY] == IDENTITY_WEBVIEW
    }

    fun nativeIdentityOn(tabId: String): Boolean = sessions[tabId]?.nativeIdentity == true

    /**
     * Site Controls: identify as WebView ([on]) or as Chrome on the tab's site, remembered for the
     * Space, and reload in it. The other identity's clearance cookie doesn't carry over, so the
     * site may check once more.
     */
    fun setNativeIdentity(tabId: String, on: Boolean) {
        val s = sessions[tabId] ?: return
        val site = identitySite(s.url) ?: return
        val storage = spaceOf(tabId)?.storageId ?: return
        app.history.setSiteSetting(storage, site, SITE_IDENTITY, if (on) IDENTITY_WEBVIEW else null)
        // The site's other tabs in the Space too, but not one that plays or holds typed text.
        for (t in sessions.values.toList()) {
            if (identitySite(t.url) != site || spaceOf(t.tabId)?.storageId != storage) continue
            if (t === s || !holdsWork(t)) reloadWithIdentity(t)
        }
    }

    /** A reload would cut off what plays or lose what the user typed: the tab switches when it next loads a page. */
    private fun holdsWork(s: TabSession): Boolean = s.media.playing || s.edited

    /** Applies the identity a tab's site is set to, and reloads the tab in it. Main thread. */
    private fun reloadWithIdentity(s: TabSession) {
        val wv = s.webView ?: return
        val want = wantsNativeIdentity(s, s.url)
        if (want == s.nativeIdentity) return
        s.nativeIdentity = want
        applyIdentity(wv, s, hostFor(s))
        s.challengeSite = null
        load(s, wv.url?.takeIf { Urls.isHttp(it) } ?: s.url)
    }

    /**
     * A request for a Cloudflare challenge page's own script (network or service worker thread).
     * A page is challenged once and then let in; when the same site challenges the tab again
     * minutes after a solve, the Chrome identity didn't add up for it (often because the site's
     * service worker sends its requests with WebView's own user agent, which no setting changes).
     * The site then gets WebView's own identity, which is consistent everywhere, and the tab reloads.
     * The site's other tabs are left as they are: they switch when they next load a page.
     */
    private fun noteChallenge(s: TabSession, url: String) {
        if (!isChallengeScript(url)) return
        val site = identitySite(url) ?: return
        // The page's own script: a captcha embedded from another site (Turnstile on a sign-in form) doesn't count.
        if (identitySite(s.pageUrlForBlocking.ifEmpty { s.url }) != site) return
        val now = System.currentTimeMillis()
        val previous = if (s.challengeSite == site) s.challengeAt else 0L
        s.challengeSite = site
        s.challengeAt = now
        val gap = now - previous
        if (previous == 0L || gap < CHALLENGE_SAME_PAGE_MS || gap > CHALLENGE_LOOP_MS) return
        main.post {
            if (s.nativeIdentity || s.compatIdentity || !sessions.containsKey(s.tabId)) return@post
            val storage = spaceOf(s.tabId)?.storageId ?: return@post
            Log.i(TAG, "Challenged again by $site: using WebView's own identity there")
            app.history.setSiteSetting(storage, site, SITE_IDENTITY, IDENTITY_WEBVIEW)
            // A service worker's challenge is noted for every tab of the site.
            if (!holdsWork(s)) reloadWithIdentity(s)
        }
    }

    /** A challenge script requested by a service worker: the tabs of its Space showing that site (looked up on the main thread). */
    private fun noteWorkerChallenge(spaceId: String, url: String) {
        if (!isChallengeScript(url)) return
        val site = identitySite(url) ?: return
        main.post {
            for (t in sessions.values.toList()) {
                if (spaceOf(t.tabId)?.id == spaceId && identitySite(t.pageUrlForBlocking.ifEmpty { t.url }) == site) noteChallenge(t, url)
            }
        }
    }

    private fun isChallengeScript(url: String) = url.contains("/cdn-cgi/challenge-platform/") && CHALLENGE_SCRIPT.containsMatchIn(url)

    /** Re-applies identity after the Chrome version changed (takes effect on the next navigation). */
    fun refreshIdentity() {
        for (s in sessions.values) {
            val wv = s.webView ?: continue
            applyIdentity(wv, s, hostFor(s))
        }
    }

    // ---- Navigation API -------------------------------------------------------------------

    fun load(s: TabSession, url: String, referrer: String? = null) = load(s, url, hostFor(s), referrer)

    private fun load(s: TabSession, url: String, host: WindowHost?, referrer: String? = null) {
        val wv = s.webView
        // Unloaded, or its first page is still waiting for the blocker and would replace this one.
        if (wv == null || (s.firstLoadPending && !url.startsWith("javascript:"))) {
            s.url = url
            s.pendingUrl = url
            app.store.updateTab(s.tabId) { it.copy(url = url) }
            return
        }
        if (url.startsWith("javascript:")) {
            wv.evaluateJavascript(Uri.decode(url.removePrefix("javascript:")), null)
            return
        }
        // HTTPS-First: an http:// address (a link from another app, a restored tab, history) opens over
        // HTTPS; if that fails, the page asks before going to the http:// one (offerHttp).
        val upgraded = httpsFirst(s, url)
        val wanted = upgraded ?: url
        val level = levelFor(s.tabId, wanted)
        val verdict = documentVerdict(level, wanted)
        if (blocksDocument(s, wanted, verdict)) {
            showNotice(s, PageError.Blocked(wanted))
            return
        }
        // Links from other apps, Custom Tabs, shares, new and background tabs, Peek and typed
        // addresses never pass through shouldOverrideUrlLoading: strip their tracking parameters here.
        val target = strippedUrl(verdict)?.also { s.lastStrippedUrl = it } ?: wanted
        // The site's own Desktop/Mobile choice, or the default for a site without one.
        val desktop = desktopFor(s, host, target)
        val native = wantsNativeIdentity(s, target)
        if (desktop != s.desktop || native != s.nativeIdentity) {
            s.desktop = desktop
            s.nativeIdentity = native
            applyIdentity(wv, s, host)
        }
        s.modeSwitchedInChain = false
        s.externalAllowedChain = true
        s.upgradedFrom = null // an address the user gave is never swapped for an older http:// one
        s.upgradedInChain.clear()
        if (upgraded != null) {
            s.upgradedFrom = url
            Urls.host(wanted)?.let { s.upgradedInChain += it }
        }
        prepareScriptlets(s, target)
        s.levelCache = level
        if (Urls.isHttp(target)) s.pageUrlForBlocking = target
        wv.loadUrl(target, if (referrer == null) extraHeaders() else extraHeaders() + ("Referer" to referrer))
    }

    /**
     * HTTPS-First (Settings > Privacy > HTTPS-First, on by default): the https:// address to open
     * instead of [url], or null to open [url] as it is (not http://, the setting off, a host on the
     * local network, or a site that only works over HTTP and that the user chose to open anyway).
     */
    private fun httpsFirst(s: TabSession, url: String): String? {
        if (!app.settings.current.httpsUpgrade || !url.startsWith("http://", ignoreCase = true)) return null
        val host = Urls.host(url) ?: return null
        if (isLocalHost(host) || host in s.httpOnlyHosts || allowsHttp(s, host)) return null
        return "https://" + url.substring("http://".length)
    }

    /**
     * An upgraded address was just requested. A firewall that drops port 443 never answers, and
     * WebView would wait for minutes: after [UPGRADE_WAIT_MS] without an answer the page asks about
     * its http:// original, as when HTTPS fails.
     */
    private fun watchUpgrade(s: TabSession, requested: String) {
        val original = s.upgradedFrom ?: return
        val wv = s.webView ?: return
        if (!requested.startsWith("https://") || Urls.host(requested) != Urls.host(original)) return
        stopUpgradeWatch(s)
        val watch = Runnable {
            // Opened, failed or replaced by another address meanwhile.
            if (s.webView !== wv || s.upgradedFrom != original) return@Runnable
            s.upgradedFrom = null
            wv.stopLoading()
            showNotice(s, PageError.Insecure(original))
            s.loading = false
        }
        s.upgradeWatch = watch
        main.postDelayed(watch, UPGRADE_WAIT_MS)
    }

    /** The user goes elsewhere while an upgraded address is still waited for: nothing asks about it any more. */
    private fun giveUpOpening(s: TabSession) {
        s.upgradedFrom = null
        stopUpgradeWatch(s)
    }

    /** The upgraded address answered without opening a page yet (a redirect, a sign-in, a 204). */
    private fun stopUpgradeWatch(s: TabSession) {
        s.upgradeWatch?.let { main.removeCallbacks(it) }
        s.upgradeWatch = null
    }

    /** "Continue to the http:// site" was chosen for [host] in this tab's Space (remembered per site). */
    private fun allowsHttp(s: TabSession, host: String): Boolean {
        val space = spaceOf(s.tabId) ?: return false
        return app.history.siteSettings(space.storageId, host)[SITE_HTTP] == "allow"
    }

    /**
     * Restarts a navigation at [target] from shouldOverrideUrlLoading (clean address, HTTPS, other
     * identity), keeping the redirect chain's state: scriptlets registered first, DNT/GPC sent.
     */
    private fun restartNavigation(s: TabSession, wv: WebView, target: String, referrer: String? = null) {
        prepareScriptlets(s, target)
        s.levelCache = levelFor(s.tabId, target)
        if (Urls.isHttp(target)) s.pageUrlForBlocking = target
        wv.loadUrl(target, if (referrer == null) extraHeaders() else extraHeaders() + ("Referer" to referrer))
    }

    /**
     * The identity and Desktop/Mobile choice of [url]'s site, before a navigation that never passes
     * through [load] or shouldOverrideUrlLoading (Back, Forward, a reload): without this, a site
     * would be asked for with whatever the page before it needed.
     */
    private fun prepareIdentity(s: TabSession, wv: WebView, url: String?) {
        if (url == null || !Urls.isHttp(url)) return
        val host = hostFor(s)
        val desktop = desktopFor(s, host, url)
        val native = wantsNativeIdentity(s, url)
        val compat = wantsCompatIdentity(s, url)
        // A phone's or a tablet's, when not desktop: a page the user typed into kept the one from before a resize.
        val phone = if (desktop || host == null) s.phoneIdentity else host.isPhoneSized
        if (desktop == s.desktop && native == s.nativeIdentity && compat == s.compatIdentity && phone == s.phoneIdentity) return
        s.desktop = desktop
        s.nativeIdentity = native
        s.compatIdentity = compat
        applyIdentity(wv, s, host)
    }

    /** The address without its tracking parameters, when the lists remove some and stripping is on. */
    private fun strippedUrl(verdict: String?): String? =
        if (verdict != null && verdict.startsWith("W") && app.settings.current.stripTrackingParams) verdict.substring(1) else null

    /** Loads [url] in a tab; an unloaded tab's page is created for [host], the window the user typed in. */
    fun load(tabId: String, url: String, host: WindowHost? = null) {
        val s = session(tabId)
        if (s.webView == null) {
            s.error = null
            s.url = url
            s.pendingUrl = null
            app.store.updateTab(tabId) { it.copy(url = url) }
            create(s, host ?: s.hostWindowId?.let { hosts[it] } ?: hosts.values.lastOrNull(), navigateTo = url)
        } else {
            load(s, url)
        }
    }

    private fun extraHeaders(): Map<String, String> =
        if (app.settings.current.doNotTrack) mapOf("DNT" to "1", "Sec-GPC" to "1") else emptyMap()

    /** Back has somewhere to go in this tab: the page under a notice, or an earlier one. */
    fun canGoBack(tabId: String): Boolean {
        val s = sessions[tabId] ?: return false
        val wv = s.webView ?: return s.canGoBack
        return coversPage(s) || historySteps(s, wv, -1) != 0
    }

    private fun updateBackForward(s: TabSession, wv: WebView) {
        s.canGoBack = coversPage(s) || historySteps(s, wv, -1) != 0
        s.canGoForward = historySteps(s, wv, 1) != 0
    }

    /**
     * How far Back ([direction] -1) or Forward (1) goes in the back/forward list, 0 when there is
     * nothing there. The https:// address of a site that only works over HTTP left an error page in
     * the list: after "Continue to http://" it is not a page to go back to.
     */
    private fun historySteps(s: TabSession, wv: WebView, direction: Int): Int {
        if (!(if (direction < 0) wv.canGoBack() else wv.canGoForward())) return 0
        if (s.failedUpgrades.isEmpty()) return direction
        val list = wv.copyBackForwardList()
        var i = list.currentIndex + direction
        while (i in 0 until list.size && addressKey(list.getItemAtIndex(i)?.url) in s.failedUpgrades) i += direction
        return if (i in 0 until list.size) i - list.currentIndex else 0
    }

    /** One step goes through WebView's own Back and Forward, which pass a page's redirectors. */
    private fun step(s: TabSession, wv: WebView, direction: Int) {
        val steps = historySteps(s, wv, direction)
        if (steps == 0) return
        giveUpOpening(s)
        val list = wv.copyBackForwardList()
        prepareIdentity(s, wv, runCatching { list.getItemAtIndex(list.currentIndex + steps)?.url }.getOrNull())
        when (steps) {
            -1 -> wv.goBack()
            1 -> wv.goForward()
            else -> wv.goBackOrForward(steps)
        }
    }

    // Chromium skips entries added without a user gesture (client-side redirectors such as t.co), so
    // the page Back or Forward shows can be a few entries away: register the next few.
    fun goBack(tabId: String) {
        if (sessions[tabId]?.let { dismissNotice(it) } == true) return
        val wv = sessions[tabId]?.webView ?: return
        val list = wv.copyBackForwardList()
        prepareHistory(session(tabId), list, (list.currentIndex - 1 downTo maxOf(0, list.currentIndex - HISTORY_STEP_ENTRIES)))
        step(session(tabId), wv, -1)
    }

    fun goForward(tabId: String) {
        val wv = sessions[tabId]?.webView ?: return
        val list = wv.copyBackForwardList()
        prepareHistory(session(tabId), list, (list.currentIndex + 1..minOf(list.size - 1, list.currentIndex + HISTORY_STEP_ENTRIES)))
        step(session(tabId), wv, 1)
    }

    fun reload(tabId: String, bypassCache: Boolean = false) {
        val s = session(tabId)
        val wv = s.webView
        if (wv == null || s.error is PageError.Crashed) {
            if (wv != null) destroyWebView(s)
            // Clearing the error makes the page slot showing this tab attach a fresh WebView;
            // a tab that isn't on screen simply loads the next time it is shown.
            s.error = null
            return
        }
        // The address of a notice, which never opened: not the page underneath, or none in a new tab.
        val asked = when (val e = s.error) {
            is PageError.Insecure -> e.url
            is PageError.Blocked -> e.url.takeIf { !sameAddress(it, wv.url) }
            else -> null
        }
        s.error = null
        if (bypassCache) wv.clearCache(false)
        if (asked != null) load(s, asked) else reloadDocument(s, wv)
    }

    /**
     * A reload starts a new document: register its scriptlets for the current level and lists
     * first (the Site Controls blocking switch and list updates reload to apply), as for any navigation.
     */
    private fun reloadDocument(s: TabSession, wv: WebView) {
        val u = wv.url ?: s.url
        stopUpgradeWatch(s) // (reloading the address it waits for starts it again)
        prepareIdentity(s, wv, u)
        s.levelCache = levelFor(s.tabId, u)
        prepareScriptlets(s, u)
        wv.reload()
    }

    fun stop(tabId: String) {
        sessions[tabId]?.upgradedFrom = null
        sessions[tabId]?.webView?.stopLoading()
    }

    fun history(tabId: String): List<Pair<String, String>> {
        val wv = sessions[tabId]?.webView ?: return emptyList()
        val list = wv.copyBackForwardList()
        return (0 until list.size).map { i -> list.getItemAtIndex(i).let { (it.title ?: it.url) to it.url } }
    }

    fun goToHistoryIndex(tabId: String, index: Int) {
        val wv = sessions[tabId]?.webView ?: return
        val list = wv.copyBackForwardList()
        giveUpOpening(session(tabId))
        runCatching { list.getItemAtIndex(index)?.url }.getOrNull()?.let {
            prepareScriptlets(session(tabId), it)
            prepareIdentity(session(tabId), wv, it)
        }
        wv.goBackOrForward(index - list.currentIndex)
    }

    fun evaluate(tabId: String, script: String, callback: ((String?) -> Unit)? = null) {
        val wv = sessions[tabId]?.webView ?: return callback?.invoke(null) ?: Unit
        wv.evaluateJavascript(script) { callback?.invoke(it) }
    }

    /** play, pause, toggle, mute or unmute the tab's media, in every frame (see content.js). */
    fun mediaCommand(tabId: String, cmd: String) {
        val s = sessions[tabId]
        val wv = s?.webView
        // Frames act on their own: decide "toggle" here, and send Play to the frame that played last.
        val action = if (cmd == "toggle") (if (s?.media?.playing == true) "pause" else "play") else cmd
        val bridge = bridgeOf(wv) ?: return
        val target = if (action == "play") bridge.mediaFrame.orEmpty() else ""
        val script = "window['${bridge.name}media'] && window['${bridge.name}media']('$action', '$target')"
        if (s != null && wv != null && action == "play" && app.settings.current.backgroundPlayback) {
            // Play from the notification while hidden: make the page visible first, or Chromium
            // pauses the video again straight away.
            s.lastPlayingAt = SystemClock.uptimeMillis()
            holdForMedia(s, wv, null)
            // A hidden tab was paused, and WebView keeps a paused page hidden whatever the window says.
            wv.onResume()
            wv.syncMediaVisibility()
            main.postDelayed({ evaluate(tabId, script) }, 120)
            // If nothing starts playing, the page doesn't stay parked and visible.
            scheduleMediaRelease(s)
            return
        }
        evaluate(tabId, script)
    }

    /** Mutes a tab's audio. Remembered for the session, so a tab muted while unloaded stays muted when it loads. */
    fun setMuted(tabId: String, muted: Boolean) {
        val s = session(tabId)
        s.audioMuted = muted
        val wv = s.webView ?: return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) WebViewCompat.setAudioMuted(wv, muted)
        else mediaCommand(tabId, if (muted) "mute" else "unmute")
        // A muted tab no longer counts as playing (background visibility, unloading, notification).
        if (s.media.has) bridgeEvents.onMediaChanged(s, s.media)
    }

    /**
     * Page zoom belongs to the site, in each Space's storage (Sub-Spaces share it; Private keeps it
     * in memory): every page of the site opens at it, in any tab, and its open pages follow a
     * change. Back at the default, the site forgets it. A page without a site (file:, data:) keeps
     * its zoom while it shows.
     */
    fun setZoom(tabId: String, percent: Int) {
        val s = session(tabId)
        val zoom = percent.coerceIn(25, 500)
        val host = Urls.host(s.url)?.takeIf { Urls.isHttp(s.url) }
        val storage = spaceOf(tabId)?.storageId
        if (host == null || storage == null) {
            applyZoom(s, zoom)
            return
        }
        app.history.setSiteSetting(storage, host, SITE_ZOOM, zoom.takeIf { it != app.settings.current.defaultZoom }?.toString())
        for (t in sessions.values.toList()) {
            if (t === s || (Urls.isHttp(t.url) && Urls.host(t.url) == host && spaceOf(t.tabId)?.storageId == storage)) applyZoom(t, zoom)
        }
    }

    private fun applyZoom(s: TabSession, zoom: Int) {
        s.zoom = zoom
        if (s.webView == null) return
        val name = bridgeOf(s.webView)?.name ?: return
        evaluate(s.tabId, "window['${name}setZoom'] && window['${name}setZoom']($zoom)")
    }

    /** The zoom [url]'s site has in the tab's Space, or the default (any thread: the bridge asks at document start). */
    internal fun siteZoom(s: TabSession, url: String?): Int {
        val default = app.settings.current.defaultZoom
        if (!Urls.isHttp(url)) return if (url == s.url) s.zoom else default
        val host = Urls.host(url)?.takeIf { it.length <= 253 } ?: return default
        val storage = spaceOf(s.tabId)?.storageId ?: return default
        return app.history.siteSettings(storage, host)[SITE_ZOOM]?.toIntOrNull()?.coerceIn(25, 500) ?: default
    }

    fun find(tabId: String, query: String?) {
        val s = session(tabId)
        val wv = s.webView ?: return
        if (query == null) {
            wv.clearMatches()
            s.find = null
            return
        }
        s.find = FindState(query = query, done = false)
        if (query.isEmpty()) wv.clearMatches() else wv.findAllAsync(query)
    }

    fun findNext(tabId: String, forward: Boolean) {
        sessions[tabId]?.webView?.findNext(forward)
    }

    // ---- Desktop mode ---------------------------------------------------------------------

    /** Whether [url] (by default the tab's page) gets the desktop site in [host]'s window. */
    private fun desktopFor(s: TabSession, host: WindowHost?, url: String = s.url): Boolean {
        val space = spaceOf(s.tabId)
        val urlHost = Urls.host(url)
        if (urlHost != null && space != null) {
            // One choice for a site's mobile and desktop hosts; older choices were kept per exact host.
            val site = desktopSiteKey(url)?.let { app.history.siteSettings(space.storageId, it)["desktop"] }
                ?: app.history.siteSettings(space.storageId, urlHost)["desktop"]
            site?.let { return it == "on" }
        }
        return defaultDesktop(space, host)
    }

    /** What a site without a choice of its own gets in [host]'s window: the Space's setting, else the app's. */
    private fun defaultDesktop(space: Space?, host: WindowHost?): Boolean {
        space?.settings?.desktopMode?.let { return it }
        return when (app.settings.current.desktopMode) {
            DesktopMode.ALWAYS -> true
            DesktopMode.NEVER -> false
            DesktopMode.AUTO -> host?.isPhoneSized != true
        }
    }

    /**
     * Applies the desktop or mobile site for the window a tab shows in. With the Automatic setting
     * a window resized between phone and wide sizes changes it: a loaded page then reloads in the
     * new mode (a loading one switches on its next navigation). Per-site choices never change.
     */
    private fun updateDesktopMode(s: TabSession, host: WindowHost) {
        val wv = s.webView ?: return
        // Never reload a page that plays or shows a fullscreen video (e.g. while it is in picture-in-picture):
        // the mode is applied the next time the tab is shown or the window resized.
        // Nor one with text the user typed, which a reload would lose: it switches on its next navigation.
        // Nor one under a notice, which the reload would take away.
        if (s.fullscreenView != null || s.media.playing || s.edited || coversPage(s)) return
        val desktop = desktopFor(s, host)
        // A mobile identity is a phone's or a tablet's, by window size: that changes it too.
        if (desktop == s.desktop && (desktop || host.isPhoneSized == s.phoneIdentity)) return
        s.desktop = desktop
        applyIdentity(wv, s, host)
        if (s.loading || !Urls.isHttp(s.url)) return
        reloadForMode(s, wv, desktop, automatic = true)
    }

    /** Reloads a page in the mode just applied. [automatic]: the user didn't ask (never resends a form). */
    private fun reloadForMode(s: TabSession, wv: BrowserWebView, desktop: Boolean, automatic: Boolean) {
        val current = wv.url ?: return
        val original = runCatching { wv.copyBackForwardList().currentItem?.originalUrl }.getOrNull()
        val target = if (desktop) desktopVersion(current, original) else current
        if (target != current) load(s, target) else {
            s.automaticReload = automatic
            reloadDocument(s, wv)
        }
    }

    /** The window changed between phone and wide sizes: update the tabs it shows. */
    fun refreshDesktopModes(host: WindowHost) {
        sessions.values.filter { it.hostWindowId == host.windowId }.forEach { updateDesktopMode(it, host) }
    }

    fun toggleDesktop(tabId: String) {
        val s = session(tabId)
        val wv = s.webView ?: return
        s.desktop = !s.desktop
        val space = spaceOf(tabId)
        val site = desktopSiteKey(s.url)
        if (space != null && site != null) {
            // Back at what the site gets anyway: nothing is kept, and it follows the window size again.
            val choice = if (s.desktop == defaultDesktop(space, hostFor(s))) null else if (s.desktop) "on" else "off"
            app.history.setSiteSetting(space.storageId, site, "desktop", choice)
            // An older choice, kept for the exact host, would count again.
            Urls.host(s.url)?.takeIf { it != site }?.let { app.history.setSiteSetting(space.storageId, it, "desktop", null) }
        }
        applyIdentity(wv, s, hostFor(s))
        if (Urls.isHttp(s.url)) reloadForMode(s, wv, s.desktop, automatic = false) else reloadDocument(s, wv)
    }

    // ---- Unload / close -------------------------------------------------------------------

    fun unload(tabId: String) {
        val s = sessions[tabId] ?: return
        val wv = s.webView ?: return
        // Its address is what this page shows, so that the two agree when it is shown again.
        syncFromPage(s, wv)
        saveState(tabId, wv)
        destroyWebView(s)
        storeState(tabId)
    }

    /** Unloads a tab and forgets its back/forward history: shown again, it starts from its address. */
    fun unloadAndForget(tabId: String) {
        unload(tabId)
        forgetState(tabId)
        snapshots.remove(tabId)
    }

    fun close(tabId: String) {
        forgetNowPlaying(tabId)
        snapshots.remove(tabId)
        // Also for a tab not loaded since the last start: its history from then is still on disk.
        forgetState(tabId)
        val s = sessions.remove(tabId) ?: return
        destroyWebView(s)
        peekSpaces.remove(tabId)
    }

    /**
     * Resets a pinned/saved tab to its home URL and unloads it, dropping its back/forward history
     * (also the copy kept on disk for a tab not loaded since the last start). A window showing it
     * loads it again, fresh.
     */
    fun resetToHome(tabId: String) {
        forgetState(tabId)
        snapshots.remove(tabId)
        val s = sessions[tabId] ?: return
        s.error = null
        s.pendingUrl = null
        destroyWebView(s)
        app.store.current.tab(tabId)?.let { t ->
            s.url = t.homeUrl ?: t.url
            s.title = t.displayTitle
            s.canGoBack = false
            s.canGoForward = false
        }
    }

    private fun destroyWebView(s: TabSession) {
        val wv = s.webView ?: return
        s.webView = null
        s.firstLoadPending = false
        s.hostWindowId = null
        s.loading = false
        s.progress = 0
        // Always: the notification may still be for this tab after a navigation cleared its media.
        s.media = MediaState()
        syncMediaService(appInForeground = false)
        s.scriptlets.clear()
        s.fullscreenView = null
        loadedOrder.remove(s.tabId)
        (wv.parent as? ViewGroup)?.removeView(wv)
        runCatching {
            wv.stopLoading()
            wv.input = null
            wv.webChromeClient = null
            wv.setDownloadListener(null)
            bridgeOf(wv)?.let { wv.removeJavascriptInterface(it.name) }
            wv.loadUrl("about:blank")
            wv.destroy()
        }
    }

    fun isLoaded(tabId: String) = sessions[tabId]?.webView != null

    private fun saveState(tabId: String, wv: WebView) {
        stateOf(wv, 512 * 1024, forward = true)?.let { savedStates[tabId] = it }
    }

    /** A page's back/forward history, or null when it has none yet: an empty state never replaces a good one. */
    private fun stateOf(wv: WebView, maxBytes: Int, forward: Boolean): Bundle? = runCatching {
        Bundle().also { b ->
            if (WebViewFeature.isFeatureSupported(WebViewFeature.SAVE_STATE)) WebViewCompat.saveState(wv, b, maxBytes, forward) else wv.saveState(b)
        }
    }.getOrNull()?.takeIf { !it.isEmpty }

    /** A listed tab outside private browsing: its history may be written. */
    private fun keepsStateOnDisk(tabId: String): Boolean =
        app.store.current.let { st -> st.space(st.tab(tabId)?.spaceId)?.isPrivate == false }

    /** An unloaded tab's history goes to disk, and out of memory once it is there. */
    private fun storeState(tabId: String) {
        val bundle = savedStates[tabId] ?: return
        if (keepsStateOnDisk(tabId)) writeState(tabId, bundle) { if (savedStates[tabId] === bundle) savedStates.remove(tabId) }
    }

    /** Writes a tab's history in the background, unless its file holds just that; then [done] runs on the main thread. */
    private fun writeState(tabId: String, bundle: Bundle, done: () -> Unit = {}) {
        val p = Parcel.obtain()
        val bytes = try {
            p.writeBundle(bundle)
            p.marshall()
        } catch (t: Throwable) {
            return
        } finally {
            p.recycle()
        }
        val write = Any()
        synchronized(stateWrites) { stateWrites[tabId] = write }
        stateIo.execute {
            val file = File(stateDir, "$tabId.bin")
            val print = (bytes.size.toLong() shl 32) or (bytes.contentHashCode().toLong() and 0xffffffffL)
            val unchanged = synchronized(stateWrites) { stateOnDisk[tabId] == print } && file.exists()
            val part = File(stateDir, "$tabId.tmp")
            val written = unchanged || runCatching {
                part.writeBytes(bytes)
                // Whole or not at all, and not for a tab closed (or written anew) since.
                synchronized(stateWrites) {
                    (stateWrites[tabId] === write && part.renameTo(file)).also { if (it) stateOnDisk[tabId] = print }
                }
            }.getOrDefault(false)
            part.delete()
            if (written) main.post(done)
        }
    }

    /** Forgets a tab's back/forward history: in memory, on disk and on its way there. */
    private fun forgetState(tabId: String) {
        savedStates.remove(tabId)
        synchronized(stateWrites) {
            stateWrites.remove(tabId)
            stateOnDisk.remove(tabId)
            File(stateDir, "$tabId.bin").delete()
        }
    }

    /** The page went on: its history is on disk a few seconds later, as Android may end Strata without a word. */
    private fun saveStateSoon(s: TabSession) {
        if (!keepsStateOnDisk(s.tabId) || !stateSavesDue.add(s.tabId)) return
        main.postDelayed({
            stateSavesDue.remove(s.tabId)
            if (sessions[s.tabId] === s) persistState(s)
        }, STATE_SAVE_MS)
    }

    private fun persistState(s: TabSession) {
        if (!keepsStateOnDisk(s.tabId)) return
        val wv = s.webView ?: return storeState(s.tabId)
        stateOf(wv, 256 * 1024, forward = false)?.let { writeState(s.tabId, it) }
    }

    /** Blocks until the histories handed over so far are on disk. */
    internal fun awaitStateWrites() { stateIo.submit {}.get() }

    private fun restoreState(tabId: String): Bundle? {
        savedStates.remove(tabId)?.let { return it }
        val f = File(stateDir, "$tabId.bin")
        if (!f.exists()) return null
        return runCatching {
            val bytes = f.readBytes()
            val p = Parcel.obtain()
            try {
                p.unmarshall(bytes, 0, bytes.size)
                p.setDataPosition(0)
                p.readBundle(javaClass.classLoader)
            } finally {
                p.recycle()
            }
        }.getOrNull().also { f.delete() }
    }

    /** Persists navigation state of loaded tabs so a cold start restores back/forward history. */
    fun persistStates() {
        sessions.values.forEach { persistState(it) }
        // Drop state for tabs that no longer exist, and what a write cut short left.
        val live = app.store.current.tabs.map { it.id }.toSet()
        stateIo.execute { stateDir.listFiles()?.forEach { if (it.nameWithoutExtension !in live || it.extension == "tmp") it.delete() } }
    }

    // ---- Peek -----------------------------------------------------------------------------

    /** Creates a transient page in [spaceId]'s profile. Promote it with [promotePeek]. */
    fun createPeek(spaceId: String, url: String, host: WindowHost): TabSession {
        val id = app.newTabId()
        peekSpaces[id] = spaceId
        val s = session(id)
        s.url = url
        create(s, host, loadInitial = false)
        load(s, url, host)
        return s
    }

    fun promotePeek(id: String, spaceId: String): String? {
        val s = sessions[id] ?: return null
        val originalSpace = peekSpaces.remove(id)
        if (originalSpace != spaceId) {
            // Different Space means a different profile: reopen the URL there instead.
            val url = s.url
            close(id)
            return app.store.openTab(spaceId, url, TabKind.TEMP, title = s.title).id
        }
        app.store.addTabWithId(id, spaceId, s.url, s.title)
        return id
    }

    fun discardPeek(id: String) {
        if (peekSpaces.containsKey(id)) close(id)
    }

    // ---- Input --------------------------------------------------------------------------

    private inner class InputBridge(private val s: TabSession) : BrowserWebView.InputListener {
        override fun canSwipeNavigate(back: Boolean): Boolean {
            val wv = s.webView ?: return false
            // On a link-opened tab's first page, swiping back returns to the tab that opened it.
            return if (back) canGoBack(s.tabId) || hostFor(s)?.returnsToOpener(s) == true else historySteps(s, wv, 1) != 0
        }

        override fun onSwipeProgress(progress: Float) {
            s.swipeProgress = progress
        }

        override fun onSwipeNavigate(back: Boolean) {
            val host = hostFor(s)
            if (host != null) host.onSwipeNavigate(s, back)
            else if (back) goBack(s.tabId) else goForward(s.tabId)
        }

        override fun onContextMenu(view: BrowserWebView, x: Float, y: Float, fromMouse: Boolean): Boolean {
            return showContextMenu(s, view, x, y, fromMouse)
        }

        override fun onUserInput() {
            s.freshPopup = null
            // As in Chrome, interacting with the page lets its next download through without asking.
            s.downloadsThisPage = 0
            app.store.touchTab(s.tabId)
        }

        override fun onKeyShortcut(event: android.view.KeyEvent): Boolean = false

        override fun holdKey(event: android.view.KeyEvent): Boolean = hostFor(s)?.holdKey(event) == true

        override fun keepVisibleForMedia(): Boolean = keepsPlaying(s)

        override fun canPullToRefresh(): Boolean =
            app.settings.current.pullToRefresh && s.fullscreenView == null && s.error == null && Urls.isHttp(s.url)

        override fun onPullProgress(progress: Float) {
            s.pullProgress = progress
        }

        override fun onPullRefresh() {
            s.pullRefreshing = true
            reload(s.tabId)
            main.postDelayed({ s.pullRefreshing = false }, 1200)
        }
    }

    private fun handleLongPress(s: TabSession, wv: BrowserWebView): Boolean =
        showContextMenu(s, wv, wv.lastTouchX, wv.lastTouchY, fromMouse = false)

    private fun showContextMenu(s: TabSession, wv: BrowserWebView, localX: Float, localY: Float, fromMouse: Boolean): Boolean {
        val hit = wv.hitTestResult
        val host = hostFor(s) ?: return false
        val (x, y) = wv.toWindow(localX, localY)
        if (fromMouse) {
            // The page script reports right clicks with richer context; use this path only if it didn't.
            val type = hit.type
            if (type != WebView.HitTestResult.SRC_ANCHOR_TYPE && type != WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE && type != WebView.HitTestResult.IMAGE_TYPE) return false
            main.postDelayed({
                if (SystemClock.uptimeMillis() - s.lastJsMenuAt > 600) {
                    val link = if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE) hit.extra else null
                    val image = if (type != WebView.HitTestResult.SRC_ANCHOR_TYPE) hit.extra else null
                    host.showContextMenu(s, ContextInfo(link, null, image, x, y, fromMouse = true))
                }
            }, 250)
            return true
        }
        return when (hit.type) {
            WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                val url = hit.extra ?: return false
                if (!fromMouse && app.settings.current.peekOnLongPress && Urls.isHttp(url)) host.peek(url, s)
                else host.showContextMenu(s, ContextInfo(url, null, null, x, y, fromMouse))
                true
            }
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                val image = hit.extra
                val handler = Handler(Looper.getMainLooper()) { msg ->
                    val link = msg.data.getString("url")
                    val title = msg.data.getString("title")
                    host.showContextMenu(s, ContextInfo(link, title, image ?: msg.data.getString("src"), x, y, fromMouse))
                    true
                }
                wv.requestFocusNodeHref(handler.obtainMessage())
                true
            }
            WebView.HitTestResult.IMAGE_TYPE -> {
                host.showContextMenu(s, ContextInfo(null, null, hit.extra, x, y, fromMouse))
                true
            }
            else -> false
        }
    }

    // ---- WebViewClient ------------------------------------------------------------------

    private inner class Client(private val s: TabSession) : WebViewClient() {
        override fun onUnhandledKeyEvent(view: WebView, event: android.view.KeyEvent) {
            if (hostFor(s)?.onKeyUnusedByPage(s, event) != true) super.onUnhandledKeyEvent(view, event)
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            val scheme = request.url.scheme?.lowercase()
            if (!request.isForMainFrame) return false
            stopUpgradeWatch(s)
            // A page navigating on its own (no tap) can't hand over to an app through redirects.
            if (!request.isRedirect) {
                s.externalAllowedChain = request.hasGesture()
                s.modeSwitchedInChain = false
                s.upgradedInChain.clear()
                s.strippedInChain.clear()
                s.upgradedFrom = null // set again below if this navigation is upgraded
            }
            when (scheme) {
                "http", "https" -> {
                    s.pendingMainUrl = url // also when a rewrite below restarts it (same host)
                    s.openingUrl = url
                    val prefs = app.settings.current
                    val level = levelFor(s.tabId, url)
                    val v = documentVerdict(level, url)
                    if (blocksDocument(s, url, v)) {
                        countBlocked(s)
                        showNotice(s, PageError.Blocked(url))
                        return true
                    }
                    // The address to open: without tracking parameters (once per address in a navigation,
                    // so a server that redirects back with them can't loop) and upgraded to HTTPS (unless
                    // the site sent https back to http, i.e. has no working HTTPS). Everything below
                    // applies to it.
                    var target = url
                    strippedUrl(v)?.takeIf { s.strippedInChain.add(it) }?.let {
                        target = it
                        s.lastStrippedUrl = it
                    }
                    val plainHost = Urls.host(target)
                    val upgrade = if (plainHost != null) httpsFirst(s, target) else null
                    if (upgrade != null && request.isRedirect && plainHost in s.upgradedInChain) {
                        // Its https:// page sent us back to http://: the site has no working HTTPS. Ask
                        // before opening the http:// page (HTTPS-First).
                        showNotice(s, PageError.Insecure(target))
                        s.loading = false
                        return true
                    }
                    if (upgrade != null && plainHost != null) {
                        s.upgradedInChain += plainHost
                        s.upgradedFrom = url
                        target = upgrade
                    }
                    // Cross-site links from pinned and saved tabs open in Peek.
                    val tab = app.store.current.tab(s.tabId)
                    if (tab != null && tab.kind != TabKind.TEMP && prefs.peekCrossSiteFromPinned && request.hasGesture() &&
                        !request.isRedirect && !Urls.sameSite(target, s.url) && Urls.isHttp(s.url)
                    ) {
                        hostFor(s)?.let { it.peek(target, s); return true }
                    }
                    // The page that linked stays the referrer when the navigation restarts (never https to http).
                    val referrer = s.url.takeIf { Urls.isHttp(it) && !request.isRedirect && !(it.startsWith("https:") && target.startsWith("http:")) }
                    // Sign-in compatibility and the site's Desktop/Mobile choice (or the default when it
                    // has none): switch identity before the request is made (cancel and reload). A
                    // redirect chain switches modes once at most, so sites can't bounce it.
                    val wantCompat = wantsCompatIdentity(s, target)
                    val wantNative = wantsNativeIdentity(s, target)
                    val desktop = if (request.isRedirect && s.modeSwitchedInChain) s.desktop else desktopFor(s, hostFor(s), target)
                    if (wantCompat != s.compatIdentity || wantNative != s.nativeIdentity || desktop != s.desktop) {
                        if (desktop && !s.desktop) target = desktopAddress(target)
                        if (desktop != s.desktop) s.modeSwitchedInChain = true
                        s.compatIdentity = wantCompat
                        s.nativeIdentity = wantNative
                        s.desktop = desktop
                        applyIdentity(view, s, hostFor(s))
                        restartNavigation(s, view, target, referrer)
                        return true
                    }
                    if (target != url) {
                        // Cancel and open the clean address, with its scriptlets registered first.
                        restartNavigation(s, view, target, referrer)
                        return true
                    }
                    // A redirect to a site whose scriptlets weren't registered yet (youtu.be to YouTube, a
                    // link shortener, http to https) would create its document without them: restart it
                    // as a new navigation now that they are. At most once per origin, so it can't loop.
                    if (prepareScriptlets(s, url) && request.isRedirect && request.method.equals("GET", ignoreCase = true)) {
                        view.loadUrl(url, extraHeaders())
                        return true
                    }
                    // A redirect is not intercepted as a new main-frame request: switch the blocking context here.
                    if (request.isRedirect) beginDocument(s, url, resetCount = false)
                    return false
                }
                // Pages can't open data: documents in the tab (a phishing trick Chrome blocks); images and
                // files still show or download. A typed data: URL never comes through here.
                "data" -> return isDataDocument(url)
                "about", "blob", "javascript", "file", "content" -> return false
                else -> {
                    // Redirects of a navigation the browser started have no gesture: an app's OAuth
                    // callback (com.example.app:/oauth2redirect) or a market:// link from an ad.
                    val gesture = request.hasGesture() || (request.isRedirect && s.externalAllowedChain) || s.freshPopup == true
                    // A new tab opened for an app link ("Share on WhatsApp", a mailto: with target=_blank)
                    // closes, and the page that opened it asks.
                    openExternal(handOffFreshPopup(s) ?: s, url, gesture)
                    return true
                }
            }
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (handleSignInRejection(s, view, url)) return
            if (s.compatIdentity && !isSignInHost(url)) {
                // Left the sign-in pages: back to the normal identity for everything else.
                s.compatIdentity = false
                applyIdentity(view, s, hostFor(s))
            }
            // What the page before still had to say (an alert nobody saw yet, see answeredUnseen) goes with it.
            (s.prompt as? PagePrompt.JsDialog)?.decline()
            val media = s.media
            (view.getTag(BRIDGE_TAG) as? JsBridge)?.newDocument()
            s.resetForNavigation(url)
            // Another site's page opens at that site's zoom (the page itself asked the bridge already).
            if (Urls.isHttp(url)) s.zoom = siteZoom(s, url)
            // The old document's media is gone with it: release the page and update the notification.
            if (media.has) bridgeEvents.onMediaChanged(s, media)
            s.automaticReload = false
            s.failedUpgrades -= addressKey(url).orEmpty()
            s.recovered = sameAddress(url, s.failedMainUrl)
            s.failedMainUrl = null
            s.levelCache = levelFor(s.tabId, url)
            s.loading = true
            s.find = null
            s.favicon = app.favicons.memory(url) ?: favicon
            s.certificate = null
            if (!docStartSupported) {
                // Old WebView: inject as early as we can (after commit).
                val bridge = bridgeOf(view)
                if (bridge != null) view.evaluateJavascript(contentScript(bridge), null)
                val code = app.blocker.scriptlets(s.levelCache, url)
                if (code.isNotEmpty() && bridge != null) view.evaluateJavascript(runOnce(code, bridge.name), null)
            }
            // After a redirect the page may have asked before the tab knew its address, and got another zoom.
            if ((bridgeOf(view)?.zoomGiven ?: 0) !in setOf(0, s.zoom)) applyZoom(s, s.zoom)
            app.store.updateTab(s.tabId) { it.copy(url = url) }
        }

        override fun onPageFinished(view: WebView, url: String) {
            restoreDevTools(s)
            if (sameAddress(url, s.pendingMainUrl)) stopUpgradeWatch(s)
            s.loading = false
            s.progress = 100
            updateBackForward(s, view)
            s.certificate = view.certificate
            s.blocked = s.blockedCounter.get()
            view.title?.takeIf { it.isNotBlank() }?.let { s.title = it }
            // Not [url]: a load that never opened a page (stopped, a 204, handed to an app) ends here too.
            app.store.updateTab(s.tabId) { it.copy(title = s.title) }
            syncFromPage(s, view)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            s.freshPopup = null
            s.upgradedFrom = null
            s.url = url
            s.pageUrlForBlocking = url
            updateBackForward(s, view)
            app.store.updateTab(s.tabId) { it.copy(url = url) }
            saveStateSoon(s)
            val space = spaceOf(s.tabId)
            val blocked = (s.error as? PageError.Blocked)?.url == url
            // An error page has a place in the back/forward list, but it isn't a visit.
            val failed = sameAddress(url, s.failedMainUrl)
            val visit = !isReload || s.recovered
            s.recovered = false
            if (visit && !failed && !blocked && space != null && !space.isPrivate && Urls.isHttp(url) && app.store.current.tab(s.tabId) != null) {
                app.history.recordVisit(space.storageId, url, view.title ?: "")
            }
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            try { intercept(s, request) } catch (t: Throwable) { null }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            val code = if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_RESOURCE_ERROR_GET_CODE)) error.errorCode else 0
            if (code == ERROR_UNSUPPORTED_SCHEME) return
            s.failedMainUrl = request.url.toString()
            if (offerHttp(request.url.toString(), code)) return
            s.error = PageError.Network(code, error.description?.toString() ?: "", request.url.toString())
            s.loading = false
        }

        /**
         * An address Strata upgraded to https (not one the site or the user chose) failed over HTTPS:
         * the page asks whether to open its http:// original (PageError.Insecure), as Chrome's
         * HTTPS-First mode does. [code] 0: a WebView too old to say why.
         */
        private fun offerHttp(failed: String, code: Int): Boolean {
            val original = s.upgradedFrom ?: return false
            if (!failed.startsWith("https://") || Urls.host(failed) != Urls.host(original)) return false
            if (code != Int.MIN_VALUE && code !in setOf(0, ERROR_CONNECT, ERROR_FAILED_SSL_HANDSHAKE, ERROR_TIMEOUT, ERROR_UNKNOWN)) return false
            s.upgradedFrom = null
            if (code != Int.MIN_VALUE) addressKey(failed)?.let { s.failedUpgrades += it }
            main.post {
                showNotice(s, PageError.Insecure(original))
                s.loading = false
            }
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            // An upgraded address whose certificate is bad: ask about the site's http:// page instead of
            // a certificate warning (the user never asked for https).
            if (offerHttp(error.url ?: "", Int.MIN_VALUE)) {
                handler.cancel()
                return
            }
            // Only the page itself gets the full-page warning: an image, script or frame from another
            // host with a bad certificate is blocked quietly, as in Chrome.
            val failedHost = Urls.host(error.url)
            val pageHost = Urls.host(s.pendingMainUrl)
            if (failedHost != null && pageHost != null && failedHost != pageHost && failedHost != Urls.host(s.url)) {
                handler.cancel()
                return
            }
            s.prompt = PagePrompt.SslError(error.url ?: s.url, error.primaryError, error.certificate) { proceed ->
                s.prompt = null
                // The site loads, but it is no longer shown as secure (no lock).
                if (proceed) Urls.markUntrusted(error.url ?: s.url)
                if (proceed) handler.proceed() else handler.cancel()
            }
        }

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
            stopUpgradeWatch(s)
            s.prompt = PagePrompt.HttpAuth(host, realm) { user, pass ->
                s.prompt = null
                if (user != null && pass != null) handler.proceed(user, pass) else handler.cancel()
            }
        }

        /**
         * A site asks for a TLS client certificate (work-profile device certificates, certificate
         * sign-in, national e-ID): let the user pick one from Android's KeyChain, as Chrome does.
         * The default cancels, and the server then fails with no hint of why.
         */
        override fun onReceivedClientCertRequest(view: WebView, request: android.webkit.ClientCertRequest) {
            stopUpgradeWatch(s)
            val activity = hostFor(s)?.activityContext as? android.app.Activity ?: return request.cancel()
            val space = spaceOf(s.tabId)?.takeIf { !it.isPrivate }
            val remembered = space?.let { app.history.siteSettings(it.storageId, request.host)["clientCert"] }
            runCatching {
                android.security.KeyChain.choosePrivateKeyAlias(activity, { alias ->
                    if (alias == null) return@choosePrivateKeyAlias request.cancel()
                    if (space != null) main.post { app.history.setSiteSetting(space.storageId, request.host, "clientCert", alias) }
                    // KeyChain reads block: off the main thread (this callback runs on a binder thread).
                    Thread {
                        val key = runCatching { android.security.KeyChain.getPrivateKey(app, alias) }.getOrNull()
                        val chain = runCatching { android.security.KeyChain.getCertificateChain(app, alias) }.getOrNull()
                        if (key != null && chain != null) request.proceed(key, chain) else request.cancel()
                    }.start()
                }, request.keyTypes, request.principals, request.host, request.port, remembered)
            }.onFailure { request.cancel() }
        }

        override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
            // Reloading a page that came from a form (an order, a payment, a post) sends the form
            // again: ask, as Chrome does. Reloads the browser starts itself never resend.
            if (s.automaticReload) {
                s.automaticReload = false
                dontResend.sendToTarget()
                return
            }
            s.prompt = PagePrompt.JsDialog(
                PagePrompt.JsDialog.Kind.CONFIRM, "Resubmit form?",
                "The page will send the information you entered again. This can repeat an action, such as a purchase.", null,
            ) { ok, _ ->
                s.prompt = null
                (if (ok) resend else dontResend).sendToTarget()
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // Each affected WebView gets its own callback. Returning true keeps the app alive.
            Log.w(TAG, "Renderer gone for ${s.url} (crash=${detail.didCrash()})")
            if (s.webView !== view) {
                runCatching { (view.parent as? ViewGroup)?.removeView(view); view.destroy() }
                return true
            }
            val visible = s.hostWindowId != null
            saveState(s.tabId, view)
            destroyWebView(s)
            storeState(s.tabId)
            // A hidden page Android took back for memory just loads again when it is shown, like any unloaded tab.
            if (visible || detail.didCrash()) s.error = PageError.Crashed(outOfMemory = !detail.didCrash())
            // A page killed for memory comes back once on its own; a page that crashes waits for Reload.
            val now = SystemClock.uptimeMillis()
            val recent = now - s.lastCrashAt < 60_000
            s.lastCrashAt = now
            if (visible && !detail.didCrash() && !recent) main.postDelayed({ if (s.error is PageError.Crashed) reload(s.tabId) }, 500)
            return true
        }
    }

    // ---- WebChromeClient ----------------------------------------------------------------

    private inner class Chrome(private val s: TabSession) : WebChromeClient() {
        private var kept: PageTitle? = null
        private var waiting: PageTitle? = null
        private var keptAt = 0L
        /** How often the page at this address changed its title so far. */
        private var changes = 0
        private val keepWaiting = Runnable { waiting?.let(::keep) }

        /** Writes a title down: the tab's (whatever its page is called by now) and that of the page's history entry. */
        private fun keep(title: PageTitle) {
            main.removeCallbacks(keepWaiting)
            waiting = null
            kept = title
            keptAt = SystemClock.uptimeMillis()
            val now = s.title
            if (now.isNotBlank()) app.store.updateTab(s.tabId) { it.copy(title = now) }
            if (title.historyOf != null) app.history.updateTitle(title.historyOf, title.url, title.title)
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            s.progress = newProgress
            if (newProgress >= 100) s.loading = false
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            val t = title?.takeIf { it.isNotBlank() && !it.startsWith("http") } ?: return
            s.title = t
            // The error page's title ("Webpage not available") isn't the site's.
            val failed = sameAddress(s.url, s.failedMainUrl)
            val page = PageTitle(s.url, t, spaceOf(s.tabId)?.takeIf { !it.isPrivate && !failed }?.storageId)
            if (page.url != kept?.url) {
                waiting?.let(::keep) // the last title of the page before
                changes = 0
            } else if (page != kept) changes++
            // Some pages never stop changing it (a blinking "New message", a countdown), and each one kept writes the
            // whole session: after a few, the latest every 5 s is enough. The sidebar shows the live one.
            val wait = TITLE_INTERVAL_MS - (SystemClock.uptimeMillis() - keptAt)
            if (changes <= TITLES_AT_ONCE || wait <= 0) keep(page)
            else {
                if (waiting == null) main.postDelayed(keepWaiting, wait)
                waiting = page
            }
        }

        override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
            icon ?: return
            app.favicons.put(s.url, icon, persist = spaceOf(s.tabId)?.isPrivate != true)
            app.favicons.get(s.url)?.let { s.favicon = it }
        }

        override fun onReceivedTouchIconUrl(view: WebView, url: String?, precomposed: Boolean) {
            url ?: return
            app.favicons.fetchHighRes(s.url, url, 180, spaceOf(s.tabId)?.isPrivate != true) {
                app.favicons.get(s.url)?.let { s.favicon = it }
            }
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            val space = spaceOf(s.tabId) ?: return false
            val host = hostFor(s) ?: return false
            if (!isUserGesture) {
                val site = Urls.host(s.url)
                val allowed = site != null && app.history.siteSettings(space.storageId, site)["popups"] == "allow"
                if (!allowed) {
                    s.popupBlocked = true
                    return false
                }
            }
            // Also from a Peek, which has no tab yet: it becomes one, with this id, when the window shows this tab.
            val tab = app.store.openTab(space.id, Urls.NEW_TAB, TabKind.TEMP, openerId = s.tabId)
            val ns = session(tab.id)
            ns.freshPopup = isUserGesture
            val wv = create(ns, host, loadInitial = false)
            // Until its first request, a pop-up belongs to its opener (about:blank inherits the opener's origin).
            ns.pageUrlForBlocking = s.pageUrlForBlocking
            ns.levelCache = levelFor(ns.tabId, s.pageUrlForBlocking.ifEmpty { s.url })
            (resultMsg.obj as WebView.WebViewTransport).webView = wv
            resultMsg.sendToTarget()
            host.onTabOpenedFromPage(tab.id, background = !app.settings.current.switchToNewLinkTabs && isUserGesture && !isDialog)
            return true
        }

        override fun onCloseWindow(window: WebView) {
            // A sign-in or payment pop-up that finished: its window goes back to the page that opened it.
            if (hostFor(s)?.onPageClosedItself(s.tabId) != true) app.closeTab(s.tabId)
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            s.fullscreenView = view
            s.fullscreenCallback = callback
        }

        override fun onHideCustomView() {
            s.fullscreenView = null
            s.fullscreenCallback?.onCustomViewHidden()
            s.fullscreenCallback = null
        }

        override fun onShowFileChooser(webView: WebView, filePathCallback: ValueCallback<Array<Uri>>, fileChooserParams: FileChooserParams): Boolean =
            hostFor(s)?.showFileChooser(filePathCallback, fileChooserParams) ?: false

        override fun onPermissionRequest(request: PermissionRequest) {
            val origin = request.origin.toString()
            val host = Urls.host(origin) ?: return request.deny()
            val space = spaceOf(s.tabId) ?: return request.deny()
            val wanted = request.resources.toList()
            // Protected media (DRM) is granted like desktop Chrome does by default.
            if (wanted.all { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }) return request.grant(request.resources)
            val keys = wanted.mapNotNull { permissionKey(it) }
            val saved = app.history.siteSettings(space.storageId, host)
            if (keys.isNotEmpty() && keys.all { saved[it] == "allow" }) return grantWithAndroid(s, request, wanted)
            if (keys.any { saved[it] == "deny" }) return request.deny()
            s.prompt = PagePrompt.Permission(origin, keys, request) { allow, remember ->
                s.prompt = null
                if (remember) keys.forEach { app.history.setSiteSetting(space.storageId, host, it, if (allow) "allow" else "deny") }
                if (allow) grantWithAndroid(s, request, wanted) else request.deny()
            }
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            if ((s.prompt as? PagePrompt.Permission)?.request === request) s.prompt = null
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            val host = Urls.host(origin) ?: return callback.invoke(origin, false, false)
            val space = spaceOf(s.tabId) ?: return callback.invoke(origin, false, false)
            val saved = app.history.siteSettings(space.storageId, host)["location"]
            val grant = { allow: Boolean ->
                if (allow) hostFor(s)?.requestAnyAndroidPermission(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)) { ok ->
                    callback.invoke(origin, ok, false)
                } ?: callback.invoke(origin, false, false)
                else callback.invoke(origin, false, false)
            }
            when (saved) {
                "allow" -> grant(true)
                "deny" -> grant(false)
                else -> s.prompt = PagePrompt.Permission(origin, listOf("location")) { allow, remember ->
                    s.prompt = null
                    if (remember) app.history.setSiteSetting(space.storageId, host, "location", if (allow) "allow" else "deny")
                    grant(allow)
                }
            }
        }

        /** A page the user stopped from showing dialogs gets them answered at once ([leave]: beforeunload). */
        private fun dialogsStopped(result: JsResult, leave: Boolean = false): Boolean {
            if (!s.dialogsSuppressed) { s.jsDialogs++; return false }
            if (leave) result.confirm() else result.cancel()
            return true
        }

        /**
         * A dialog of a page no window shows is answered at once: alert() goes on, a question is a no.
         * The page waits for the answer, and with it every tab of its Space (they share a process).
         */
        private fun answeredUnseen(result: JsResult, alert: Boolean = false): Boolean {
            if (isShown(s)) return false
            if (alert) result.confirm() else result.cancel()
            return true
        }

        /** From a page's second dialog on, the dialog offers to stop more (pages that loop alert()). */
        private fun stopOffer(): (() -> Unit)? = if (s.jsDialogs > 1) ({ s.dialogsSuppressed = true }) else null

        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            if (answeredUnseen(result, alert = true)) {
                // What it said waits for the user instead.
                if (s.prompt == null && !s.dialogsSuppressed) {
                    s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.ALERT, Urls.displayHost(url), message, null) { _, _ -> s.prompt = null }
                }
                return true
            }
            if (dialogsStopped(result)) return true
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.ALERT, Urls.displayHost(url), message, null, stopOffer()) { _, _ ->
                s.prompt = null; result.confirm()
            }
            return true
        }

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
            if (answeredUnseen(result) || dialogsStopped(result)) return true
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.CONFIRM, Urls.displayHost(url), message, null, stopOffer()) { ok, _ ->
                s.prompt = null; if (ok) result.confirm() else result.cancel()
            }
            return true
        }

        override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean {
            if (answeredUnseen(result) || dialogsStopped(result)) return true
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.PROMPT, Urls.displayHost(url), message, defaultValue, stopOffer()) { ok, text ->
                s.prompt = null; if (ok) result.confirm(text ?: "") else result.cancel()
            }
            return true
        }

        override fun onJsBeforeUnload(view: WebView, url: String, message: String, result: JsResult): Boolean {
            if (answeredUnseen(result) || dialogsStopped(result, leave = true)) return true
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.BEFORE_UNLOAD, Urls.displayHost(url), message, null, stopOffer()) { ok, _ ->
                s.prompt = null; if (ok) result.confirm() else result.cancel()
            }
            return true
        }

        override fun getDefaultVideoPoster(): Bitmap = transparentPoster

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
    }

    private fun permissionKey(resource: String) = when (resource) {
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "camera"
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "microphone"
        PermissionRequest.RESOURCE_MIDI_SYSEX -> "midi"
        PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> null
        else -> null
    }

    private fun grantWithAndroid(s: TabSession, request: PermissionRequest, resources: List<String>) {
        val android = buildList {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in resources) add(android.Manifest.permission.CAMERA)
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in resources) add(android.Manifest.permission.RECORD_AUDIO)
        }
        if (android.isEmpty()) return request.grant(resources.toTypedArray())
        val host = hostFor(s) ?: return request.deny()
        host.requestAndroidPermissions(android.toTypedArray()) { ok ->
            if (ok) request.grant(resources.toTypedArray()) else request.deny()
        }
    }

    /**
     * Opens an app link (mailto:, tel:, intent:, market:…) the user picked themselves: typed, or
     * chosen from a link menu. Returns false when no app (and no fallback page) can open it.
     */
    fun openExternal(tabId: String?, url: String, host: WindowHost?): Boolean {
        val intent = externalIntent(url) ?: return false
        if (startExternal(intent, host)) return true
        val fallback = intent.getStringExtra("browser_fallback_url")?.takeIf { Urls.isHttp(it) } ?: return storePageFor(intent, host)
        load(tabId ?: return false, fallback, host)
        return true
    }

    /** No app for [intent]: an intent: link naming its app opens that app's store page, as in Chrome. */
    private fun storePageFor(intent: Intent, host: WindowHost?): Boolean {
        val pkg = intent.`package`?.takeIf { it.isNotBlank() } ?: return false
        return startExternal(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + Uri.encode(pkg))), host)
    }

    private fun externalIntent(url: String): Intent? {
        val intent = runCatching {
            if (url.startsWith("intent:")) Intent.parseUri(url, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, Uri.parse(url))
        }.getOrNull() ?: return null
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null
        intent.selector = null
        return intent
    }

    /** Starts [intent] from [host]'s window; false when no app takes it. */
    private fun startExternal(intent: Intent, host: WindowHost?): Boolean = try {
        val ctx = host?.activityContext ?: app
        // In a task of its own, so an app's screen (an email draft) never takes over a browser window
        // (or comes back from Recents in its place); a Custom Tab's hand-off stays in its caller's task.
        ctx.startActivity(intent.addFlags(if (host?.isCustomTab == true && ctx !== app) 0 else Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Throwable) {
        false // ActivityNotFoundException, or an app that refuses (SecurityException)
    }

    private fun openExternal(s: TabSession, url: String, gesture: Boolean) {
        val intent = externalIntent(url) ?: return
        // An intent: link back into Strata (its package, or a web address Strata itself opens) is
        // just a link: it loads here, and the page's extras never reach the browser's windows.
        val self = intent.`package` == app.packageName ||
            runCatching { intent.resolveActivity(app.packageManager)?.packageName }.getOrNull() == app.packageName
        if (self) {
            intent.dataString?.takeIf { Urls.isHttp(it) }?.let { load(s, it) }
            return
        }
        val fallback = intent.getStringExtra("browser_fallback_url")?.takeIf { Urls.isHttp(it) }
        // Site Controls > External Apps: Block always wins (even over a tap), Allow skips the question.
        val choice = Urls.host(s.url)?.let { site -> spaceOf(s.tabId)?.let { app.history.siteSettings(it.storageId, site)[SITE_APPS] } }
        if (!gesture || choice == "deny") {
            fallback?.let { load(s, it) }
            return
        }
        if (choice == "allow") return launchExternal(s, intent, fallback)
        // Package visibility hides most apps from resolveActivity on Android 11+, so just try.
        val pm = app.packageManager
        val label = runCatching { intent.resolveActivityInfo(pm, 0)?.loadLabel(pm)?.toString() }.getOrNull() ?: "another app"
        s.prompt = PagePrompt.ExternalApp(url, label) { ok ->
            s.prompt = null
            if (ok) launchExternal(s, intent, fallback)
        }
    }

    /** Opens the app for a page's link; with none installed, its fallback page or store page. */
    private fun launchExternal(s: TabSession, intent: Intent, fallback: String?) {
        val host = hostFor(s)
        if (startExternal(intent, host)) return
        when {
            fallback != null -> load(s, fallback)
            storePageFor(intent, host) -> Unit
            !intent.`package`.isNullOrBlank() -> load(s, "https://play.google.com/store/apps/details?id=" + Uri.encode(intent.`package`))
            else -> android.widget.Toast.makeText(app, "No app can open this link", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Reads a blob: download in the page and saves it. The page's own file name (<a download>, kept
     * by content.js) wins over one guessed from the blob's UUID. The blob itself comes from content.js
     * too: fetching its address is refused by pages with a strict connect-src. Failures say so instead of
     * vanishing, and blobs too large to pass through the bridge are refused with a message.
     */
    private fun downloadBlob(s: TabSession, url: String, contentDisposition: String?, mime: String?) {
        val wv = s.webView ?: return
        val bridge = wv.getTag(BRIDGE_TAG) as? JsBridge ?: return
        val nonce = JsBridge.token("n")
        if (bridge.blobNonces.size > 32) bridge.blobNonces.clear()
        bridge.blobNonces += nonce
        val name = android.webkit.URLUtil.guessFileName(url, contentDisposition, mime)
        val q = org.json.JSONObject::quote
        val b = "window[${q(bridge.name)}]"
        val js = """
            (function(){const n=${q(nonce)},u=${q(url)};const f=window[${q(bridge.name + "dlname")}];const named=(f&&f(u))||'';
            const g=window[${q(bridge.name + "blobof")}];
            Promise.resolve((g&&g(u))||fetch(u).then(r=>r.blob())).then(b=>{if(b.size>$MAX_BLOB_BYTES){$b.blobFailed(n,'large');return;}const fr=new FileReader();
            fr.onloadend=()=>{if(fr.error){$b.blobFailed(n,'');return;}const d=String(fr.result);$b.blob(n,d.substring(d.indexOf(',')+1),b.type||${q(mime ?: "")},named||${q(name)});};
            fr.readAsDataURL(b);}).catch(()=>$b.blobFailed(n,''));})();
        """.trimIndent()
        wv.evaluateJavascript(js, null)
    }

    /** Injects the Block Element picker into the page. [onFailed]: there is no page, or it couldn't start there. */
    fun startElementPicker(tabId: String, onFailed: () -> Unit) {
        val wv = sessions[tabId]?.webView ?: return onFailed()
        val bridge = wv.getTag(BRIDGE_TAG) as? JsBridge ?: return onFailed()
        val nonce = JsBridge.token("p")
        bridge.pickerNonce = nonce
        val script = app.assets.open("js/picker.js").bufferedReader().use { it.readText() }
            .replace("__BRIDGE__", bridge.name).replace("__NONCE__", nonce)
        wv.evaluateJavascript(script) { if (it != "true") onFailed() }
    }

    /**
     * A document a page handed over for printing (content.js, printout), in a WebView of its own that is
     * never shown: in the tab's Space and identity, with the tab's blocking, scripts off. [onReady] gets it
     * once, when it has loaded with its images (or after a while without them), and destroys it when done.
     */
    fun openForPrinting(tabId: String, context: Context, html: String, baseUrl: String?, onReady: (WebView) -> Unit): WebView {
        val s = session(tabId)
        val space = spaceOf(tabId)
        val wv = WebView(context)
        if (space != null) Profiles.apply(wv, space)
        wv.settings.javaScriptEnabled = false
        wv.settings.allowContentAccess = false
        if (space?.isPrivate == true) wv.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(wv.settings, emptySet())
        }
        UserAgents.apply(wv, s.desktop, s.phoneIdentity, s.compatIdentity, native = s.nativeIdentity && !s.compatIdentity)
        var waiting = true
        val ready = Runnable { if (waiting) { waiting = false; onReady(wv) } }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.isForMainFrame) null else try { intercept(s, request) } catch (t: Throwable) { null }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun onPageFinished(view: WebView, url: String) {
                main.removeCallbacks(ready)
                ready.run()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                main.removeCallbacks(ready)
                waiting = false
                view.destroy()
                return true
            }
        }
        main.postDelayed(ready, PRINT_LOAD_MS)
        wv.loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null)
        return wv
    }

    fun runReader(tabId: String, callback: (String?) -> Unit) {
        val wv = sessions[tabId]?.webView ?: return callback(null)
        val readability = app.assets.open("js/Readability.js").bufferedReader().use { it.readText() }
        val script = "(function(){$readability\n;try{var d=document.cloneNode(true);var a=new Readability(d).parse();" +
            "return a?JSON.stringify({title:a.title,byline:a.byline,content:a.content,site:a.siteName,length:a.length,lang:document.documentElement.lang}):null;}catch(e){return null;}})()"
        wv.evaluateJavascript(script) { raw -> callback(raw?.takeIf { it != "null" }) }
    }

    // ---- Memory -------------------------------------------------------------------------

    override fun onTrimMemory(level: Int) {
        val hidden = hiddenTabs()
        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) snapshots.clear()
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> hidden.forEach { unload(it) }
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> hidden.take(hidden.size / 2 + 1).forEach { unload(it) }
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
                // Since Android 14 the only word an app in the background gets, on nearly every trip away and
                // however short memory is. Only when it is short do the tabs used longest ago go: before
                // Android closes all of Strata instead, private tabs with it.
                val memory = memoryInfo()
                if (memory.lowMemory || memory.availMem < 2 * memory.threshold) {
                    snapshots.clear()
                    sparable(hidden, (hidden.size + 1) / 2).forEach { unload(it) }
                }
                persistStates()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() = onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {}

    companion object {
        private const val MAX_SNAPSHOTS = 6
        private const val STATE_SAVE_MS = 3000L
        /** A mobile-site address with the mobile host label removed (en.m.wikipedia.org → en.wikipedia.org). */
        fun desktopAddress(url: String): String {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url
            val host = uri.host ?: return url
            val stripped = host.replace(Regex("(^|\\.)(m|mobile)\\."), "$1")
            if (stripped == host || !stripped.contains('.')) return url
            return uri.buildUpon().encodedAuthority(stripped + if (uri.port != -1) ":${uri.port}" else "").build().toString()
        }

        /** [url] as WebView writes it: a typed or synced address can lack the final slash or name the default port. */
        internal fun addressKey(url: String?): String? {
            val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return url
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return url
            val host = uri.host?.lowercase()?.let { h -> runCatching { java.net.IDN.toASCII(h) }.getOrDefault(h) } ?: return url
            val port = uri.port.takeIf { it != -1 && it != (if (scheme == "https") 443 else 80) }?.let { ":$it" }.orEmpty()
            val query = uri.encodedQuery?.let { "?$it" }.orEmpty()
            val fragment = uri.encodedFragment?.let { "#$it" }.orEmpty()
            return "$scheme://$host$port${uri.encodedPath.orEmpty().ifEmpty { "/" }}$query$fragment"
        }

        /** Whether [a] and [b] are the same page, whichever way they are written. */
        internal fun sameAddress(a: String?, b: String?): Boolean = a == b || addressKey(a) == addressKey(b)

        private val MOBILE_LABEL = Regex("(^|\\.)(m|mobile|touch|mobi|wap)\\.")

        /**
         * Where the page at [current] has its desktop version. Mobile sites often live on their own
         * host (en.m.wikipedia.org, m.youtube.com): back to the host the page was opened on
         * ([original], the address before any redirects), or without the mobile label. Any other
         * page stays at its own address: the one it was opened with can be a one-time link (add to
         * cart, sign out, an OAuth callback), or name another place in an app that keeps its own.
         */
        internal fun desktopVersion(current: String, original: String?): String {
            val plain = desktopAddress(current)
            val now = Uri.parse(current)
            val from = original?.takeIf { Urls.isHttp(it) && Urls.sameSite(it, current) }?.let { Uri.parse(it) } ?: return plain
            if (!MOBILE_LABEL.containsMatchIn(now.host.orEmpty()) || MOBILE_LABEL.containsMatchIn(from.host.orEmpty())) return plain
            // A less common label: only for the very page that was opened, its other pages may exist on this host alone.
            if (plain == current && (from.encodedPath != now.encodedPath || from.encodedQuery != now.encodedQuery)) return plain
            return now.buildUpon().scheme(from.scheme).encodedAuthority(from.encodedAuthority).build().toString()
        }

        /**
         * A scriptlet bundle that runs at most once per frame. A cross-origin frame whose origin also
         * has a native registration gets the bundle from it and from content.js's fallback, which
         * wraps its copy the same way: whichever runs first sets the flag. uBO's scriptlets expect the
         * `scriptletGlobals` its injector declares (safeSelf() reads it).
         */
        fun runOnce(code: String, name: String): String =
            "(function(){if(window['${name}sl'])return;Object.defineProperty(window,'${name}sl',{value:1});var scriptletGlobals={};\n$code\n})();"

        internal const val DEVTOOLS_CLOSE = "(function(){try{if(window.eruda&&window.__strataDevtools){eruda.destroy();window.__strataDevtools=0}}catch(e){}})();"

        /**
         * Loads Eruda into the page (once per document) and shows it. The UMD wrapper is fed no
         * define/module/exports, so a page that uses an AMD loader still gets window.eruda.
         */
        internal fun devToolsScript(src: String, show: Boolean, panel: String?, selectAt: Pair<Float, Float>?, dark: Boolean): String = buildString {
            append("(function(){try{")
            // Pages that enforce Trusted Types (Google, YouTube) reject the tools' HTML: a pass-through
            // default policy lets them render. Only ever added when the user opens the tools.
            append("if(window.trustedTypes&&trustedTypes.createPolicy&&!trustedTypes.defaultPolicy){try{trustedTypes.createPolicy('default',{createHTML:function(s){return s},createScript:function(s){return s},createScriptURL:function(s){return s}})}catch(e){}}")
            append("if(!window.eruda){(function(define,module,exports){\n")
            append(src)
            append("\n}).call(window);}")
            append("var e=window.eruda;if(!e)return;")
            append("if(!window.__strataDevtools){e.init({defaults:{theme:'").append(if (dark) "Dark" else "Light").append("',displaySize:55,transparency:1}});window.__strataDevtools=1;}")
            if (show) {
                val p = panel?.takeIf { it.matches(Regex("[a-z]{1,16}")) }
                // show(name) only switches panels: open the tools first.
                append("e.show();")
                if (p != null) append("e.show('$p');")
            }
            if (selectAt != null) {
                // The page's own coordinates: a zoomed page is shown at a scale (content.js, setZoom).
                append("var v=window.visualViewport,d=(window.devicePixelRatio||1)*(v?v.scale:1),el=document.elementFromPoint(${selectAt.first}/d,${selectAt.second}/d);")
                append("if(el){e.show();e.show('elements');try{e.get('elements').select(el)}catch(x){}}")
            }
            append("}catch(err){console.error('Developer tools: '+err)}})();")
        }

        /** Where a site's Desktop/Mobile choice is kept: m.youtube.com, www.youtube.com and youtube.com share one. */
        fun desktopSiteKey(url: String?): String? = Urls.host(url?.let { desktopAddress(it) })?.removePrefix("www.")

        /** A data: URL that would render as a page (HTML, XML, SVG, or no type given). */
        fun isDataDocument(url: String): Boolean {
            val mime = url.substringAfter(':').substringBefore(',').substringBefore(';').trim().lowercase()
            return mime.isEmpty() || mime == "text/html" || mime == "application/xhtml+xml" || mime == "image/svg+xml" ||
                mime == "text/xml" || mime == "application/xml" || mime.endsWith("+xml")
        }

        /** Blob downloads pass through the bridge as one base64 string: larger ones are refused. */
        private const val MAX_BLOB_BYTES = 50L * 1024 * 1024

        internal const val MEDIA_GRACE_MS = 30_000L
        /** Site setting: "allow" once the user chose to open the site over HTTP (HTTPS-First). */
        const val SITE_HTTP = "http"
        /** External Apps in Site Controls: null asks, "allow" opens without asking, "deny" never opens one. */
        const val SITE_APPS = "apps"
        private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

        /** No certificate to check a local name or an address against: never upgraded to HTTPS. */
        fun isLocalHost(host: String): Boolean =
            host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") ||
                '.' !in host || host.startsWith("[") || IPV4.matches(host)
        private const val BLOCKER_WAIT_MS = 4000L
        /** How long an address upgraded to HTTPS may stay unanswered (HTTPS-First). Chrome waits 3 to 5 s. */
        private const val UPGRADE_WAIT_MS = 8000L
        private const val MAX_SCRIPTLET_ORIGINS = 24
        private const val MAX_SCRIPTLET_ENTRIES = 96
        private const val HISTORY_STEP_ENTRIES = 3
        private const val RESTORED_ENTRIES = 4
        private const val BLOCKED_BADGE_DELAY_MS = 250L
        private const val TITLES_AT_ONCE = 3
        private const val TITLE_INTERVAL_MS = 5_000L
        /** A subresource whose request doesn't tell XHR/fetch from script (see verdictFor). */
        private const val TYPE_AMBIGUOUS = -1
        /** WebView refuses more than 20 MB of base64 in loadDataWithBaseURL. */
        private const val MAX_PRINT_CHARS = 14_000_000
        private const val PRINT_LOAD_MS = 10_000L
        /** Stands in for a blocked page that was requested anyway (the Blocked notice covers it). */
        private val BLOCKED_PAGE = "<!doctype html><meta name=\"viewport\" content=\"width=device-width\"><title>Blocked</title>".toByteArray()

        /**
         * The origins whose scriptlets a navigation to [url] may need, its usual redirect targets
         * included: its own, its www./m. siblings (or the mobile or desktop host of a deeper one, as
         * en.wikipedia.org and en.m.wikipedia.org), and for an http:// address the https:// ones.
         */
        fun scriptletOrigins(url: String): List<String> {
            val origin = Urls.originOf(url) ?: return emptyList()
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return listOf(origin)
            val host = uri.host ?: return listOf(origin)
            val base = Urls.baseDomain(host) ?: return listOf(origin)
            val scheme = uri.scheme ?: return listOf(origin)
            val hosts = linkedSetOf(host)
            if (host == base || host == "www.$base" || host == "m.$base") {
                hosts += listOf(base, "www.$base", "m.$base")
            } else {
                val desktop = Uri.parse(desktopAddress("https://$host/")).host ?: host
                if (desktop != host) hosts += desktop
                else if (host.count { it == '.' } == base.count { it == '.' } + 1) hosts += host.removeSuffix(".$base") + ".m.$base"
            }
            val port = if (uri.port != -1) ":${uri.port}" else ""
            val schemes = if (scheme.equals("http", ignoreCase = true)) listOf(scheme, "https") else listOf(scheme)
            return schemes.flatMap { sc -> hosts.map { "$sc://$it$port" } }
        }

        private const val TAG = "TabEngine"
        private val SIGN_IN_HOSTS = setOf("accounts.google.com")

        /** Site setting: which identity the site gets ([IDENTITY_WEBVIEW], or none for Chrome's). */
        /** Site setting: the site's page zoom in percent (none = the default zoom). */
        const val SITE_ZOOM = "zoom"
        const val SITE_IDENTITY = "identity"
        const val IDENTITY_WEBVIEW = "webview"
        /** The script of Cloudflare's interstitial challenge ("Just a moment..."), served from the site itself. */
        val CHALLENGE_SCRIPT = Regex("/cdn-cgi/challenge-platform/h/[^/?]+/orchestrate/(chl_page|managed|jsch|captcha)/")
        /** Requests this close together belong to one challenge page. */
        const val CHALLENGE_SAME_PAGE_MS = 4_000L
        /** A second challenge within this long of the last one means the first solve didn't hold. */
        const val CHALLENGE_LOOP_MS = 5 * 60_000L
        private val BRIDGE_TAG = app.strata.browser.R.id.strata_bridge
    }
}

/** What the page at [url] called itself, and the storage id whose history has the page (null: private, or it didn't load). */
private data class PageTitle(val url: String, val title: String, val historyOf: String?)
