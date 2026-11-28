package app.strata.browser.engine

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
    fun showContextMenu(session: TabSession, info: ContextInfo)
    fun showFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean
    fun onTabOpenedFromPage(tabId: String, background: Boolean)
    fun peek(url: String, source: TabSession)
    fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit)
    fun onSwipeNavigate(session: TabSession, back: Boolean)
    fun onElementPicked(session: TabSession, selector: String, host: String)
    fun openLinkFromPage(session: TabSession, url: String, background: Boolean)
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
    private val savedStates = HashMap<String, Bundle>()
    private val stateDir = File(app.filesDir, "tabstate").apply { mkdirs() }

    private val docStartSupported by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }
    private val navListenerSupported by lazy { runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.NAVIGATION_LISTENER) }.getOrDefault(false) }
    private val contentScript: String by lazy {
        app.assets.open("js/content.js").bufferedReader().use { it.readText() }.replace("__BRIDGE__", JsBridge.NAME)
    }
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
                s.zoom = t.zoom ?: app.settings.current.defaultZoom
            }
        }
    }

    fun peekSession(tabId: String): TabSession? = sessions[tabId]

    /** Classes of the activities hosting windows right now. */
    fun hostClassNames(): Set<String> = hosts.values.map { it.javaClass.name }.toSet()

    fun registerHost(host: WindowHost) {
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

    private fun hostFor(s: TabSession): WindowHost? = s.hostWindowId?.let { hosts[it] } ?: hosts.values.lastOrNull()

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
        val wv = s.webView ?: create(s, host)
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
        updateDesktopMode(s, host)
        enforceLimit()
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
    private fun onMediaStateChanged(s: TabSession, prev: MediaState) {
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

    private fun enforceLimit() {
        val limit = maxLive
        if (loadedOrder.size <= limit) return
        val candidates = loadedOrder.filter { id ->
            val s = sessions[id] ?: return@filter false
            val tab = app.store.current.tab(id)
            s.hostWindowId == null && !playsAudibly(s) && s.fullscreenView == null && tab?.keepLoaded != true && tab != null
        }
        var excess = loadedOrder.size - limit
        for (id in candidates) {
            if (excess <= 0) break
            unload(id)
            excess--
        }
    }

    // ---- Creating -------------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun create(s: TabSession, host: WindowHost?, loadInitial: Boolean = true): BrowserWebView {
        val space = spaceOf(s.tabId)
        val ctx = MutableContextWrapper(host?.activityContext ?: app)
        val wv = BrowserWebView(ctx, s.tabId)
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
            whenBlockerReady(levelFor(s.tabId, url)) {
                if (s.webView !== wv) return@whenBlockerReady
                // Restoring navigates right away: register the scriptlets first.
                prepareScriptlets(s, url)
                s.pageUrlForBlocking = url
                s.levelCache = levelFor(s.tabId, url)
                val restored = restoreState(s.tabId)?.let { runCatching { wv.restoreState(it) }.getOrNull() }
                if (restored == null || restored.size == 0) {
                    if (url != Urls.NEW_TAB) load(s, url)
                } else {
                    // Nothing is in the back/forward cache after a restore: the neighbouring entries
                    // (also reached by page-initiated history.back()) load as fresh documents.
                    prepareHistory(s, restored, (0 until restored.size).sortedBy { kotlin.math.abs(it - restored.currentIndex) }.take(RESTORED_ENTRIES))
                }
            }
        }
        return wv
    }

    private fun whenBlockerReady(level: BlockingLevel, block: () -> Unit) {
        if (app.blocker.isReady(level)) return block()
        app.blocker.prepare(level)
        val deadline = SystemClock.uptimeMillis() + BLOCKER_WAIT_MS
        main.postDelayed(object : Runnable {
            override fun run() {
                if (app.blocker.isReady(level) || SystemClock.uptimeMillis() >= deadline) block()
                else main.postDelayed(this, 40)
            }
        }, 40)
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface", "RequiresFeature")
    private fun configure(wv: BrowserWebView, s: TabSession, space: Space?, host: WindowHost?) {
        val prefs = app.settings.current
        val isPrivate = space?.isPrivate == true
        with(wv.settings) {
            javaScriptEnabled = prefs.javascript
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = !prefs.autoplay
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setGeolocationEnabled(true)
            textZoom = 100
            safeBrowsingEnabled = prefs.safeBrowsing
            cacheMode = if (isPrivate) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        }
        // Sign-in forms are filled by the system autofill service (Bitwarden, …); passkeys go through
        // Credential Manager on behalf of the page's origin, as in a browser.
        wv.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            runCatching { WebSettingsCompat.setWebAuthenticationSupport(wv.settings, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER) }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching { WebSettingsCompat.setAlgorithmicDarkeningAllowed(wv.settings, prefs.forceDarkPages) }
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
        cookies.setAcceptThirdPartyCookies(wv, prefs.thirdPartyCookies && !isPrivate)

        s.desktop = desktopFor(s, host)
        UserAgents.apply(wv, s.desktop, host?.isCompact == true, s.compatIdentity)

        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        wv.setBackgroundColor(android.graphics.Color.WHITE)
        wv.swipeEnabled = prefs.trackpadSwipeNavigation

        val bridge = JsBridge(s, app.blocker, levelFor = { url -> levelFor(s.tabId, url) }, zoomFor = { s.zoom }, events = bridgeEvents,
            backgroundPlayback = { app.settings.current.backgroundPlayback })
        wv.addJavascriptInterface(bridge, JsBridge.NAME)
        wv.setTag(BRIDGE_TAG, bridge)
        if (docStartSupported) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(wv, contentScript, setOf("*")) }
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
                        if (navigation.isSameDocument || navigation.didCommit() || s.pageUrlForBlocking != navigation.url) return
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
            if (url.startsWith("blob:")) {
                downloadBlob(s, url, contentDisposition, mimetype)
            } else {
                val sp = spaceOf(s.tabId)
                app.downloads.start(url, userAgent, contentDisposition, mimetype, cookies, s.url, sp?.storageId)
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

    private val bridgeEvents = object : JsBridge.Events {
        override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {
            session.themeColor = themeColor
            val private = spaceOf(session.tabId)?.isPrivate == true
            if (iconUrl != null) app.favicons.fetchHighRes(session.url, iconUrl, iconSize, !private) {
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

        override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {
            runCatching { app.downloads.saveBytes(Base64.decode(base64, Base64.DEFAULT), fileName, mime) }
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
        val host = Urls.host(url) ?: return base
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
            val handler = if (code.isEmpty()) null else runCatching { WebViewCompat.addDocumentStartJavaScript(wv, runOnce(code), setOf(origin)) }.getOrNull()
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

    /** "Go back" on a blocked page: to the page before it, or just away from the notice when it never loaded. */
    fun leaveBlocked(tabId: String) {
        val s = sessions[tabId] ?: return
        val blocked = s.error as? PageError.Blocked ?: return
        s.error = null
        val wv = s.webView ?: return
        if (wv.url == blocked.url && wv.canGoBack()) goBack(tabId)
    }

    /** "Continue once": opens a blocked page for this visit to its site. */
    fun continueBlocked(tabId: String) {
        val s = sessions[tabId] ?: return
        val blocked = s.error as? PageError.Blocked ?: return
        s.allowedDocumentHost = Urls.host(blocked.url)
        s.error = null
        val wv = s.webView ?: return
        if (wv.url == blocked.url) reload(tabId) else load(s, blocked.url)
    }

    private fun intercept(s: TabSession, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (!url.startsWith("http")) return null
        if (request.isForMainFrame) {
            beginDocument(s, url)
            // Navigations the browser starts itself (restores, back/forward, reloads) only show up here.
            if (!blocksDocument(s, url, documentVerdict(s.levelCache, url))) return null
            countBlocked(s)
            main.post { s.error = PageError.Blocked(url) }
            return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(BLOCKED_PAGE))
        }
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
        UserAgents.apply(view, s.desktop, hostFor(s)?.isCompact == true, true)
        val next = uri.getQueryParameter("continue")?.takeIf { Urls.isHttp(it) }
        val retry = if (next != null) "https://accounts.google.com/ServiceLogin?continue=" + Uri.encode(next) else "https://accounts.google.com/"
        main.post { view.loadUrl(retry, extraHeaders()) }
        return true
    }

    /** Re-applies identity after the Chrome version changed (takes effect on the next navigation). */
    fun refreshIdentity() {
        for (s in sessions.values) {
            val wv = s.webView ?: continue
            UserAgents.apply(wv, s.desktop, hostFor(s)?.isCompact == true, s.compatIdentity)
        }
    }

    // ---- Navigation API -------------------------------------------------------------------

    fun load(s: TabSession, url: String, referrer: String? = null) {
        val wv = s.webView
        if (wv == null) {
            s.url = url
            app.store.updateTab(s.tabId) { it.copy(url = url) }
            return
        }
        if (url.startsWith("javascript:")) {
            wv.evaluateJavascript(Uri.decode(url.removePrefix("javascript:")), null)
            return
        }
        val level = levelFor(s.tabId, url)
        val verdict = documentVerdict(level, url)
        if (blocksDocument(s, url, verdict)) {
            s.error = PageError.Blocked(url)
            return
        }
        // Links from other apps, Custom Tabs, shares, new and background tabs, Peek and typed
        // addresses never pass through shouldOverrideUrlLoading: strip their tracking parameters here.
        val target = strippedUrl(verdict)?.also { s.lastStrippedUrl = it } ?: url
        prepareScriptlets(s, target)
        s.levelCache = level
        if (Urls.isHttp(target)) s.pageUrlForBlocking = target
        wv.loadUrl(target, if (referrer == null) extraHeaders() else extraHeaders() + ("Referer" to referrer))
    }

    /** The address without its tracking parameters, when the lists remove some and stripping is on. */
    private fun strippedUrl(verdict: String?): String? =
        if (verdict != null && verdict.startsWith("W") && app.settings.current.stripTrackingParams) verdict.substring(1) else null

    fun load(tabId: String, url: String) {
        val s = session(tabId)
        if (s.webView == null) {
            s.error = null
            s.url = url
            app.store.updateTab(tabId) { it.copy(url = url) }
            val host = hosts.values.lastOrNull()
            create(s, host)
        } else {
            load(s, url)
        }
    }

    private fun extraHeaders(): Map<String, String> =
        if (app.settings.current.doNotTrack) mapOf("DNT" to "1", "Sec-GPC" to "1") else emptyMap()

    // Chromium skips entries added without a user gesture (client-side redirectors such as t.co), so
    // the page Back or Forward shows can be a few entries away: register the next few.
    fun goBack(tabId: String) {
        val wv = sessions[tabId]?.webView ?: return
        val list = wv.copyBackForwardList()
        prepareHistory(session(tabId), list, (list.currentIndex - 1 downTo maxOf(0, list.currentIndex - HISTORY_STEP_ENTRIES)))
        if (wv.canGoBack()) wv.goBack()
    }

    fun goForward(tabId: String) {
        val wv = sessions[tabId]?.webView ?: return
        val list = wv.copyBackForwardList()
        prepareHistory(session(tabId), list, (list.currentIndex + 1..minOf(list.size - 1, list.currentIndex + HISTORY_STEP_ENTRIES)))
        if (wv.canGoForward()) wv.goForward()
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
        s.error = null
        if (bypassCache) wv.clearCache(false)
        reloadDocument(s, wv)
    }

    /**
     * A reload starts a new document: register its scriptlets for the current level and lists
     * first (the Site Controls blocking switch and list updates reload to apply), as for any navigation.
     */
    private fun reloadDocument(s: TabSession, wv: WebView) {
        val u = wv.url ?: s.url
        s.levelCache = levelFor(s.tabId, u)
        prepareScriptlets(s, u)
        wv.reload()
    }

    fun stop(tabId: String) {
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
        list.getItemAtIndex(index)?.url?.let { prepareScriptlets(session(tabId), it) }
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
        val target = if (action == "play") (wv?.getTag(BRIDGE_TAG) as? JsBridge)?.mediaFrame.orEmpty() else ""
        val script = "window['${JsBridge.NAME}media'] && window['${JsBridge.NAME}media']('$action', '$target')"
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

    fun setZoom(tabId: String, percent: Int) {
        val s = session(tabId)
        s.zoom = percent.coerceIn(25, 500)
        app.store.updateTab(tabId) { it.copy(zoom = s.zoom.takeIf { z -> z != app.settings.current.defaultZoom }) }
        evaluate(tabId, "window['${JsBridge.NAME}setZoom'] && window['${JsBridge.NAME}setZoom'](${s.zoom})")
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

    private fun desktopFor(s: TabSession, host: WindowHost?): Boolean {
        val space = spaceOf(s.tabId)
        val urlHost = Urls.host(s.url)
        if (urlHost != null && space != null) {
            app.history.siteSettings(space.storageId, urlHost)["desktop"]?.let { return it == "on" }
        }
        space?.settings?.desktopMode?.let { return it }
        return when (app.settings.current.desktopMode) {
            DesktopMode.ALWAYS -> true
            DesktopMode.NEVER -> false
            DesktopMode.AUTO -> host?.isCompact != true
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
        if (s.fullscreenView != null || s.media.playing) return
        val desktop = desktopFor(s, host)
        if (desktop == s.desktop) return
        s.desktop = desktop
        UserAgents.apply(wv, desktop, host.isCompact, s.compatIdentity)
        if (s.loading || !Urls.isHttp(s.url)) return
        val current = wv.url ?: return
        // Mobile sites often live on their own host (en.m.wikipedia.org, m.youtube.com): go back
        // to the address that was opened, or drop the mobile label, so desktop really is desktop.
        val original = runCatching { wv.copyBackForwardList().currentItem?.originalUrl }.getOrNull()
        var target = original?.takeIf { Urls.isHttp(it) && Urls.sameSite(it, current) } ?: current
        if (desktop) target = desktopAddress(target)
        if (target != current) load(s, target) else reloadDocument(s, wv)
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
        val host = Urls.host(s.url)
        if (space != null && host != null) app.history.setSiteSetting(space.storageId, host, "desktop", if (s.desktop) "on" else "off")
        UserAgents.apply(wv, s.desktop, hostFor(s)?.isCompact == true, s.compatIdentity)
        reloadDocument(s, wv)
    }

    // ---- Unload / close -------------------------------------------------------------------

    fun unload(tabId: String) {
        val s = sessions[tabId] ?: return
        val wv = s.webView ?: return
        saveState(tabId, wv)
        destroyWebView(s)
    }

    fun close(tabId: String) {
        snapshots.remove(tabId)
        val s = sessions.remove(tabId) ?: return
        savedStates.remove(tabId)
        File(stateDir, "$tabId.bin").delete()
        destroyWebView(s)
        peekSpaces.remove(tabId)
    }

    /**
     * Resets a pinned/saved tab to its home URL and unloads it, dropping its back/forward history
     * (also the copy kept on disk for a tab not loaded since the last start). A window showing it
     * loads it again, fresh.
     */
    fun resetToHome(tabId: String) {
        savedStates.remove(tabId)
        File(stateDir, "$tabId.bin").delete()
        snapshots.remove(tabId)
        val s = sessions[tabId] ?: return
        s.error = null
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
            wv.removeJavascriptInterface(JsBridge.NAME)
            wv.loadUrl("about:blank")
            wv.destroy()
        }
    }

    fun isLoaded(tabId: String) = sessions[tabId]?.webView != null

    private fun saveState(tabId: String, wv: WebView) {
        val bundle = Bundle()
        val ok = runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.SAVE_STATE)) {
                WebViewCompat.saveState(wv, bundle, 512 * 1024, true)
                true
            } else {
                wv.saveState(bundle) != null
            }
        }.getOrDefault(false)
        if (ok) savedStates[tabId] = bundle
    }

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
        val private = app.store.current.spaces.filter { it.isPrivate }.map { it.id }.toSet()
        for ((id, s) in sessions) {
            val tab = app.store.current.tab(id) ?: continue
            if (tab.spaceId in private) continue
            val wv = s.webView
            val bundle = if (wv != null) Bundle().also { b ->
                runCatching {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.SAVE_STATE)) WebViewCompat.saveState(wv, b, 256 * 1024, false) else wv.saveState(b)
                }
            } else savedStates[id]
            bundle ?: continue
            runCatching {
                val p = Parcel.obtain()
                try {
                    p.writeBundle(bundle)
                    File(stateDir, "$id.bin").writeBytes(p.marshall())
                } finally {
                    p.recycle()
                }
            }
        }
        // Drop state for tabs that no longer exist.
        val live = app.store.current.tabs.map { it.id }.toSet()
        stateDir.listFiles()?.forEach { if (it.nameWithoutExtension !in live) it.delete() }
    }

    // ---- Peek -----------------------------------------------------------------------------

    /** Creates a transient page in [spaceId]'s profile. Promote it with [promotePeek]. */
    fun createPeek(spaceId: String, url: String, host: WindowHost): TabSession {
        val id = app.newTabId()
        peekSpaces[id] = spaceId
        val s = session(id)
        s.url = url
        create(s, host, loadInitial = false)
        load(s, url)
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
            return if (back) wv.canGoBack() else wv.canGoForward()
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
            app.store.touchTab(s.tabId)
        }

        override fun onKeyShortcut(event: android.view.KeyEvent): Boolean = false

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
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            val scheme = request.url.scheme?.lowercase()
            if (!request.isForMainFrame) return false
            when (scheme) {
                "http", "https" -> {
                    val prefs = app.settings.current
                    val level = levelFor(s.tabId, url)
                    val v = documentVerdict(level, url)
                    if (blocksDocument(s, url, v)) {
                        countBlocked(s)
                        s.error = PageError.Blocked(url)
                        return true
                    }
                    // The address to open: without tracking parameters (unless a redirect puts back the ones
                    // just stripped, which would loop) and upgraded to HTTPS. Everything below applies to it.
                    var target = url
                    strippedUrl(v)?.takeIf { !(request.isRedirect && it == s.lastStrippedUrl) }?.let {
                        target = it
                        s.lastStrippedUrl = it
                    }
                    if (prefs.httpsUpgrade && scheme == "http" && Urls.host(url)?.let { !it.endsWith(".local") && it != "localhost" && !it[0].isDigit() } == true) {
                        target = "https://" + target.removePrefix("http://")
                    }
                    // Cross-site links from pinned and saved tabs open in Peek.
                    val tab = app.store.current.tab(s.tabId)
                    if (tab != null && tab.kind != TabKind.TEMP && prefs.peekCrossSiteFromPinned && request.hasGesture() &&
                        !request.isRedirect && !Urls.sameSite(target, s.url) && Urls.isHttp(s.url)
                    ) {
                        hostFor(s)?.let { it.peek(target, s); return true }
                    }
                    // Sign-in compatibility: switch identity before the request is made (cancel and reload).
                    val wantCompat = wantsCompatIdentity(s, target)
                    if (wantCompat != s.compatIdentity) {
                        s.compatIdentity = wantCompat
                        UserAgents.apply(view as BrowserWebView, s.desktop, hostFor(s)?.isCompact == true, wantCompat)
                        load(s, target)
                        return true
                    }
                    if (target != url) {
                        // Cancel and open the clean address, through load() so its scriptlets are registered
                        // first and DNT/GPC are sent. The page that linked stays the referrer (never to http).
                        val referrer = s.url.takeIf { Urls.isHttp(it) && !request.isRedirect && !(it.startsWith("https:") && target.startsWith("http:")) }
                        load(s, target, referrer)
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
                "about", "data", "blob", "javascript", "file", "content" -> return false
                else -> {
                    openExternal(s, url, request.hasGesture())
                    return true
                }
            }
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (handleSignInRejection(s, view, url)) return
            if (s.compatIdentity && !isSignInHost(url)) {
                // Left the sign-in pages: back to the normal identity for everything else.
                s.compatIdentity = false
                UserAgents.apply(view, s.desktop, hostFor(s)?.isCompact == true, false)
            }
            val media = s.media
            (view.getTag(BRIDGE_TAG) as? JsBridge)?.resetMedia()
            s.resetForNavigation(url)
            // The old document's media is gone with it: release the page and update the notification.
            if (media.has) bridgeEvents.onMediaChanged(s, media)
            s.levelCache = levelFor(s.tabId, url)
            s.loading = true
            s.find = null
            s.favicon = app.favicons.memory(url) ?: favicon
            s.certificate = null
            if (!docStartSupported) {
                // Old WebView: inject as early as we can (after commit).
                view.evaluateJavascript(contentScript, null)
                val code = app.blocker.scriptlets(s.levelCache, url)
                if (code.isNotEmpty()) view.evaluateJavascript(runOnce(code), null)
            }
            app.store.updateTab(s.tabId) { it.copy(url = url) }
        }

        override fun onPageFinished(view: WebView, url: String) {
            s.loading = false
            s.progress = 100
            s.canGoBack = view.canGoBack()
            s.canGoForward = view.canGoForward()
            s.certificate = view.certificate
            s.blocked = s.blockedCounter.get()
            view.title?.takeIf { it.isNotBlank() }?.let { s.title = it }
            app.store.updateTab(s.tabId) { it.copy(url = url, title = s.title) }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            s.url = url
            s.pageUrlForBlocking = url
            s.canGoBack = view.canGoBack()
            s.canGoForward = view.canGoForward()
            app.store.updateTab(s.tabId) { it.copy(url = url) }
            val space = spaceOf(s.tabId)
            val blocked = (s.error as? PageError.Blocked)?.url == url
            if (!isReload && !blocked && space != null && !space.isPrivate && Urls.isHttp(url) && app.store.current.tab(s.tabId) != null) {
                app.history.recordVisit(space.storageId, url, view.title ?: "")
            }
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            try { intercept(s, request) } catch (t: Throwable) { null }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            val code = if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_RESOURCE_ERROR_GET_CODE)) error.errorCode else 0
            if (code == ERROR_UNSUPPORTED_SCHEME) return
            s.error = PageError.Network(code, error.description?.toString() ?: "", request.url.toString())
            s.loading = false
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            s.prompt = PagePrompt.SslError(error.url ?: s.url, error.primaryError, error.certificate) { proceed ->
                s.prompt = null
                if (proceed) handler.proceed() else handler.cancel()
            }
        }

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
            s.prompt = PagePrompt.HttpAuth(host, realm) { user, pass ->
                s.prompt = null
                if (user != null && pass != null) handler.proceed(user, pass) else handler.cancel()
            }
        }

        override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
            resend.sendToTarget()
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
            s.error = PageError.Crashed(outOfMemory = !detail.didCrash())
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
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            s.progress = newProgress
            if (newProgress >= 100) s.loading = false
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            val t = title?.takeIf { it.isNotBlank() && !it.startsWith("http") } ?: return
            s.title = t
            app.store.updateTab(s.tabId) { it.copy(title = t) }
            val space = spaceOf(s.tabId)
            if (space != null && !space.isPrivate) app.history.updateTitle(space.storageId, s.url, t)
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
                if (!allowed) return false
            }
            val tab = app.store.openTab(space.id, Urls.NEW_TAB, TabKind.TEMP, openerId = app.store.current.tab(s.tabId)?.id)
            val ns = session(tab.id)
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
            app.closeTab(s.tabId)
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
            s.prompt = PagePrompt.Permission(origin, keys) { allow, remember ->
                s.prompt = null
                if (remember) keys.forEach { app.history.setSiteSetting(space.storageId, host, it, if (allow) "allow" else "deny") }
                if (allow) grantWithAndroid(s, request, wanted) else request.deny()
            }
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            if (s.prompt is PagePrompt.Permission) s.prompt = null
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            val host = Urls.host(origin) ?: return callback.invoke(origin, false, false)
            val space = spaceOf(s.tabId) ?: return callback.invoke(origin, false, false)
            val saved = app.history.siteSettings(space.storageId, host)["location"]
            val grant = { allow: Boolean ->
                if (allow) hostFor(s)?.requestAndroidPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)) { ok ->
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

        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.ALERT, Urls.displayHost(url), message, null) { _, _ ->
                s.prompt = null; result.confirm()
            }
            return true
        }

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.CONFIRM, Urls.displayHost(url), message, null) { ok, _ ->
                s.prompt = null; if (ok) result.confirm() else result.cancel()
            }
            return true
        }

        override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean {
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.PROMPT, Urls.displayHost(url), message, defaultValue) { ok, text ->
                s.prompt = null; if (ok) result.confirm(text ?: "") else result.cancel()
            }
            return true
        }

        override fun onJsBeforeUnload(view: WebView, url: String, message: String, result: JsResult): Boolean {
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.BEFORE_UNLOAD, Urls.displayHost(url), message, null) { ok, _ ->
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

    private fun openExternal(s: TabSession, url: String, gesture: Boolean) {
        val intent = runCatching {
            if (url.startsWith("intent:")) Intent.parseUri(url, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, Uri.parse(url))
        }.getOrNull() ?: return
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null
        intent.selector = null
        val fallback = intent.getStringExtra("browser_fallback_url")?.takeIf { Urls.isHttp(it) }
        if (!gesture) {
            fallback?.let { load(s, it) }
            return
        }
        // Package visibility hides most apps from resolveActivity on Android 11+, so just try.
        val pm = app.packageManager
        val label = runCatching { intent.resolveActivityInfo(pm, 0)?.loadLabel(pm)?.toString() }.getOrNull() ?: "another app"
        s.prompt = PagePrompt.ExternalApp(url, label) { ok ->
            s.prompt = null
            if (!ok) return@ExternalApp
            try {
                val ctx = hostFor(s)?.activityContext ?: app
                ctx.startActivity(intent.addFlags(if (ctx === app) Intent.FLAG_ACTIVITY_NEW_TASK else 0))
            } catch (_: android.content.ActivityNotFoundException) {
                fallback?.let { load(s, it) }
            } catch (_: Throwable) {
            }
        }
    }

    private fun downloadBlob(s: TabSession, url: String, contentDisposition: String?, mime: String?) {
        val wv = s.webView ?: return
        val bridge = wv.getTag(BRIDGE_TAG) as? JsBridge ?: return
        val nonce = JsBridge.token("n")
        bridge.blobNonce = nonce
        val name = android.webkit.URLUtil.guessFileName(url, contentDisposition, mime).replace("'", "")
        val js = """
            (function(){fetch('${url.replace("'", "\\'")}').then(r=>r.blob()).then(b=>{const fr=new FileReader();
            fr.onloadend=()=>{const d=String(fr.result);window['${JsBridge.NAME}'].blob('$nonce',d.substring(d.indexOf(',')+1),b.type||'${mime ?: ""}','$name');};
            fr.readAsDataURL(b);});})();
        """.trimIndent()
        wv.evaluateJavascript(js, null)
    }

    /** Injects the Block Element picker into the page. */
    fun startElementPicker(tabId: String) {
        val wv = sessions[tabId]?.webView ?: return
        val bridge = wv.getTag(BRIDGE_TAG) as? JsBridge ?: return
        val nonce = JsBridge.token("p")
        bridge.pickerNonce = nonce
        val script = app.assets.open("js/picker.js").bufferedReader().use { it.readText() }
            .replace("__BRIDGE__", JsBridge.NAME).replace("__NONCE__", nonce)
        wv.evaluateJavascript(script, null)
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
        val hidden = loadedOrder.filter { id ->
            val s = sessions[id]
            s != null && s.hostWindowId == null && !playsAudibly(s) && app.store.current.tab(id)?.keepLoaded != true
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) snapshots.clear()
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> hidden.forEach { unload(it) }
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> hidden.take(hidden.size / 2 + 1).forEach { unload(it) }
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> persistStates()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() = onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {}

    companion object {
        private const val MAX_SNAPSHOTS = 6
        /** A mobile-site address with the mobile host label removed (en.m.wikipedia.org → en.wikipedia.org). */
        fun desktopAddress(url: String): String {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url
            val host = uri.host ?: return url
            val stripped = host.replace(Regex("(^|\\.)(m|mobile)\\."), "$1")
            if (stripped == host || !stripped.contains('.')) return url
            return uri.buildUpon().encodedAuthority(stripped + if (uri.port != -1) ":${uri.port}" else "").build().toString()
        }

        /**
         * A scriptlet bundle that runs at most once per frame. A cross-origin frame whose origin also
         * has a native registration gets the bundle from it and from content.js's fallback, which
         * wraps its copy the same way: whichever runs first sets the flag. uBO's scriptlets expect the
         * `scriptletGlobals` its injector declares (safeSelf() reads it).
         */
        fun runOnce(code: String, name: String = JsBridge.NAME): String =
            "(function(){if(window['${name}sl'])return;Object.defineProperty(window,'${name}sl',{value:1});var scriptletGlobals={};\n$code\n})();"

        internal const val MEDIA_GRACE_MS = 30_000L
        private const val BLOCKER_WAIT_MS = 4000L
        private const val MAX_SCRIPTLET_ORIGINS = 24
        private const val MAX_SCRIPTLET_ENTRIES = 96
        private const val HISTORY_STEP_ENTRIES = 3
        private const val RESTORED_ENTRIES = 4
        private const val BLOCKED_BADGE_DELAY_MS = 250L
        /** A subresource whose request doesn't tell XHR/fetch from script (see verdictFor). */
        private const val TYPE_AMBIGUOUS = -1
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
        private val BRIDGE_TAG = app.strata.browser.R.id.strata_bridge
    }
}
