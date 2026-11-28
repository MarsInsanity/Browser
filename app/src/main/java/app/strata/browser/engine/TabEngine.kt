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
    fun onElementPicked(session: TabSession, selector: String, host: String)
    fun openLinkFromPage(session: TabSession, url: String, background: Boolean)
    /** A page asked to print itself (its own Print button). */
    fun print(session: TabSession) {}
    /** An in-app browser view (Custom Tab) in another app's task. */
    val isCustomTab: Boolean get() = false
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
            if (inThisActivity) {
                // Never keep a destroyed Activity as a WebView's context (leaks, bad window tokens).
                (wv.parent as? ViewGroup)?.removeView(wv)
                if (s.hostWindowId == host.windowId) s.hostWindowId = null
                wv.setBaseContext(app)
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

    /** Peek and Quick Window pages have no Tab yet; remember which Space they belong to. */
    private val peekSpaces = HashMap<String, String>()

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
            else if (!s.media.playing) wv.onPause()
        }
    }

    // ---- Background playback --------------------------------------------------------------

    /** Media plays (or played moments ago: the next video may be about to start) and may continue hidden. */
    private fun keepsPlaying(s: TabSession): Boolean =
        app.settings.current.backgroundPlayback &&
            (s.media.playing || (s.media.has && SystemClock.uptimeMillis() - s.lastPlayingAt < MEDIA_GRACE_MS))

    /**
     * A page taken out of the window is hidden, and Chromium pauses hidden video: a playing tab
     * that's switched away from waits in the window's media holder instead.
     */
    private fun holdForMedia(s: TabSession, wv: BrowserWebView, preferred: WindowHost?) {
        if (wv.parent != null) return
        val holder = (preferred ?: hosts.values.lastOrNull())?.mediaHolder ?: return
        wv.clearFocus()
        holder.addView(wv, FrameLayout.LayoutParams(wv.width.coerceAtLeast(1), wv.height.coerceAtLeast(1)))
    }

    private fun isInMediaHolder(wv: View): Boolean {
        val parent = wv.parent ?: return false
        return hosts.values.any { it.mediaHolder === parent }
    }

    /** Media stopped: once the grace period has passed, the page goes back to normal hidden behaviour. */
    private fun onMediaStateChanged(s: TabSession) {
        val wv = s.webView ?: return
        if (s.media.playing) s.lastPlayingAt = SystemClock.uptimeMillis()
        wv.syncMediaVisibility()
        if (s.media.playing) return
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
            s.hostWindowId == null && !s.media.playing && s.fullscreenView == null && tab?.keepLoaded != true && tab != null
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
        s.webViewActivity = java.lang.ref.WeakReference(host?.activityContext ?: app)
        if (space != null) Profiles.apply(wv, space)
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
                val restored = restoreState(s.tabId)?.let { runCatching { wv.restoreState(it) }.getOrNull() }
                if (restored == null || restored.size == 0) {
                    if (url != Urls.NEW_TAB) load(s, url, host)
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
        UserAgents.init(app) // never apply the identity before the versions are known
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
            // Pop-ups reach onCreateWindow, which blocks those without a tap unless the site is allowed
            // them (with this off, Blink blocked them before the per-site setting could apply).
            javaScriptCanOpenWindowsAutomatically = true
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
        applyIdentity(wv, s, host)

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
                    }
                })
            }
        }

        wv.webViewClient = Client(s)
        wv.webChromeClient = Chrome(s)
        wv.input = InputBridge(s)
        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            // A new tab opened just for a download would stay empty: it goes, and the download is its opener's.
            val from = handOffFreshPopup(s) ?: s
            val start = {
                if (url.startsWith("blob:")) {
                    downloadBlob(from, url, contentDisposition, mimetype)
                } else {
                    val sp = spaceOf(s.tabId)
                    app.downloads.start(url, userAgent, contentDisposition, mimetype, cookies, from.url, sp?.storageId)
                }
            }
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

    private val blobIo by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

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

        override fun onMediaChanged(session: TabSession) {
            val foreground = androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            onMediaStateChanged(session)
            if (spaceOf(session.tabId)?.isPrivate == true && !session.media.playing) return
            MediaService.update(app, session, foreground)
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

        override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) {
            // Decoding and writing a large file would freeze the browser: in the background.
            blobIo.execute { runCatching { app.downloads.saveBytes(Base64.decode(base64, Base64.DEFAULT), fileName, mime) } }
        }

        override fun onBlobFailed(session: TabSession, tooLarge: Boolean) {
            android.widget.Toast.makeText(
                app, if (tooLarge) "This file is too large to download from the page" else "Couldn't download this file", android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    // ---- Blocking -------------------------------------------------------------------------

    fun levelFor(tabId: String, url: String?): BlockingLevel {
        val space = spaceOf(tabId)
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
     */
    private fun prepareScriptlets(s: TabSession, url: String?) {
        // Every main-frame navigation passes here before it starts.
        if (url != null) s.pendingMainUrl = url
        if (!docStartSupported || url == null || !Urls.isHttp(url)) return
        val wv = s.webView ?: return
        for (origin in scriptletOrigins(url)) {
            val level = levelFor(s.tabId, "$origin/")
            if (!app.blocker.isReady(level)) continue
            val key = "$level|${app.blocker.generation}"
            val existing = s.scriptlets.remove(origin)
            if (existing?.first == key) { s.scriptlets[origin] = existing; continue }
            existing?.second?.let { runCatching { it.remove() } }
            val code = app.blocker.scriptlets(level, "$origin/")
            val handler = if (code.isEmpty()) null else runCatching { WebViewCompat.addDocumentStartJavaScript(wv, code, setOf(origin)) }.getOrNull()
            if (code.isNotEmpty() && handler == null) continue // failed: try again on the next navigation
            s.scriptlets[origin] = key to handler // an empty bundle is remembered too
        }
        while (s.scriptlets.size > MAX_SCRIPTLET_ORIGINS) {
            val oldest = s.scriptlets.keys.first()
            s.scriptlets.remove(oldest)?.second?.let { runCatching { it.remove() } }
        }
    }

    private fun intercept(s: TabSession, request: WebResourceRequest): WebResourceResponse? {
        if (request.isForMainFrame) return null
        val url = request.url.toString()
        if (!url.startsWith("http")) return null
        val page = s.pageUrlForBlocking
        val level = s.levelCache
        if (level == BlockingLevel.OFF) return null
        val type = requestType(request, url)
        val verdict = app.blocker.match(level, url, page.ifEmpty { url }, type) ?: return null
        return when (verdict[0]) {
            'B' -> {
                countBlocked(s)
                if (type == AdblockNative.TYPE_SUBDOCUMENT) {
                    WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(ByteArray(0)))
                } else {
                    WebResourceResponse("text/plain", "utf-8", 204, "Blocked", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(ByteArray(0)))
                }
            }
            'R' -> {
                countBlocked(s)
                val data = verdict.substring(1)
                val mime = data.removePrefix("data:").substringBefore(';')
                val bytes = runCatching { Base64.decode(data.substringAfter("base64,"), Base64.DEFAULT) }.getOrDefault(ByteArray(0))
                WebResourceResponse(mime, "utf-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
            }
            else -> null
        }
    }

    private fun countBlocked(s: TabSession) {
        val n = s.blockedCounter.incrementAndGet()
        app.blocker.countBlocked()
        if (n == 1 || n % 5 == 0) main.post { s.blocked = s.blockedCounter.get() }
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
        }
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
            else -> AdblockNative.TYPE_OTHER
        }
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
        UserAgents.apply(wv, s.desktop, s.phoneIdentity, compat)
    }

    /** Re-applies identity after the Chrome version changed (takes effect on the next navigation). */
    fun refreshIdentity() {
        for (s in sessions.values) {
            val wv = s.webView ?: continue
            applyIdentity(wv, s, hostFor(s))
        }
    }

    // ---- Navigation API -------------------------------------------------------------------

    fun load(s: TabSession, url: String) = load(s, url, hostFor(s))

    private fun load(s: TabSession, url: String, host: WindowHost?) {
        val wv = s.webView
        if (wv == null) {
            s.url = url
            app.store.updateTab(s.tabId) { it.copy(url = url) }
            return
        }
        prepareScriptlets(s, url)
        s.levelCache = levelFor(s.tabId, url)
        if (url.startsWith("javascript:")) {
            wv.evaluateJavascript(Uri.decode(url.removePrefix("javascript:")), null)
            return
        }
        // The site's own Desktop/Mobile choice, or the default for a site without one.
        val desktop = desktopFor(s, host, url)
        if (desktop != s.desktop) {
            s.desktop = desktop
            applyIdentity(wv, s, host)
        }
        s.modeSwitchedInChain = false
        s.externalAllowedChain = true
        s.upgradedFrom = null // an address the user gave is never swapped for an older http:// one
        wv.loadUrl(url, extraHeaders())
    }

    /** Loads [url] in a tab; an unloaded tab's page is created for [host], the window the user typed in. */
    fun load(tabId: String, url: String, host: WindowHost? = null) {
        val s = session(tabId)
        if (s.webView == null) {
            s.error = null
            s.url = url
            app.store.updateTab(tabId) { it.copy(url = url) }
            create(s, host ?: s.hostWindowId?.let { hosts[it] } ?: hosts.values.lastOrNull())
        } else {
            load(s, url)
        }
    }

    private fun extraHeaders(): Map<String, String> =
        if (app.settings.current.doNotTrack) mapOf("DNT" to "1", "Sec-GPC" to "1") else emptyMap()

    fun goBack(tabId: String) {
        val wv = sessions[tabId]?.webView ?: return
        val list = wv.copyBackForwardList()
        if (list.currentIndex > 0) list.getItemAtIndex(list.currentIndex - 1)?.url?.let { prepareScriptlets(session(tabId), it) }
        if (wv.canGoBack()) wv.goBack()
    }

    fun goForward(tabId: String) {
        val wv = sessions[tabId]?.webView ?: return
        val list = wv.copyBackForwardList()
        if (list.currentIndex < list.size - 1) list.getItemAtIndex(list.currentIndex + 1)?.url?.let { prepareScriptlets(session(tabId), it) }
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
        runCatching { list.getItemAtIndex(index)?.url }.getOrNull()?.let { sessions[tabId]?.pendingMainUrl = it }
        wv.goBackOrForward(index - list.currentIndex)
    }

    fun evaluate(tabId: String, script: String, callback: ((String?) -> Unit)? = null) {
        val wv = sessions[tabId]?.webView ?: return callback?.invoke(null) ?: Unit
        wv.evaluateJavascript(script) { callback?.invoke(it) }
    }

    fun mediaCommand(tabId: String, cmd: String) {
        val s = sessions[tabId]
        val wv = s?.webView
        if (s != null && wv != null && cmd == "toggle" && !s.media.playing && app.settings.current.backgroundPlayback) {
            // Play from the notification while hidden: make the page visible first, or Chromium
            // pauses the video again straight away.
            s.lastPlayingAt = SystemClock.uptimeMillis()
            holdForMedia(s, wv, null)
            wv.syncMediaVisibility()
            main.postDelayed({ evaluate(tabId, "window['${JsBridge.NAME}media'] && window['${JsBridge.NAME}media']('$cmd')") }, 120)
            return
        }
        evaluate(tabId, "window['${JsBridge.NAME}media'] && window['${JsBridge.NAME}media']('$cmd')")
    }

    /** Mutes a tab's audio. Remembered for the session, so a tab muted while unloaded stays muted when it loads. */
    fun setMuted(tabId: String, muted: Boolean) {
        val s = session(tabId)
        s.audioMuted = muted
        val wv = s.webView ?: return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) WebViewCompat.setAudioMuted(wv, muted)
        else mediaCommand(tabId, if (muted) "mute" else "unmute")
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
        // Mobile sites often live on their own host (en.m.wikipedia.org, m.youtube.com): go back
        // to the address that was opened, or drop the mobile label, so desktop really is desktop.
        val original = runCatching { wv.copyBackForwardList().currentItem?.originalUrl }.getOrNull()
        var target = original?.takeIf { Urls.isHttp(it) && Urls.sameSite(it, current) } ?: current
        if (desktop) target = desktopAddress(target)
        if (target != current) load(s, target) else {
            s.automaticReload = automatic
            wv.reload()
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
        val host = desktopSiteKey(s.url)
        if (space != null && host != null) app.history.setSiteSetting(space.storageId, host, "desktop", if (s.desktop) "on" else "off")
        applyIdentity(wv, s, hostFor(s))
        if (Urls.isHttp(s.url)) reloadForMode(s, wv, s.desktop, automatic = false) else wv.reload()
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

    /** Resets a pinned/saved tab to its home URL and unloads it. */
    fun resetToHome(tabId: String) {
        val s = sessions[tabId] ?: return
        savedStates.remove(tabId)
        File(stateDir, "$tabId.bin").delete()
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
        if (s.media.has) {
            s.media = MediaState()
            MediaService.update(app, s, appInForeground = false)
        }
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
            s.freshPopup = null
            // As in Chrome, interacting with the page lets its next download through without asking.
            s.downloadsThisPage = 0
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
                    val prefs = app.settings.current
                    val level = levelFor(s.tabId, url)
                    if (prefs.stripTrackingParams && level != BlockingLevel.OFF) {
                        val v = app.blocker.match(level, url, url, AdblockNative.TYPE_DOCUMENT)
                        // Once per address in a navigation: a server that redirects back with the
                        // parameter would otherwise loop forever.
                        if (v != null && v.startsWith("W") && s.strippedInChain.add(v.substring(1))) {
                            view.loadUrl(v.substring(1), extraHeaders())
                            return true
                        }
                    }
                    val plainHost = Urls.host(url)
                    if (prefs.httpsUpgrade && scheme == "http" && plainHost?.let { !it.endsWith(".local") && it != "localhost" && !it[0].isDigit() } == true) {
                        // A site that sends https back to http has no working HTTPS: stay on http.
                        if (request.isRedirect && plainHost in s.upgradedInChain) s.httpOnlyHosts += plainHost
                        if (plainHost !in s.httpOnlyHosts) {
                            s.upgradedInChain += plainHost
                            s.upgradedFrom = url
                            view.loadUrl("https://" + url.removePrefix("http://"), extraHeaders())
                            return true
                        }
                    }
                    // Cross-site links from pinned and saved tabs open in Peek.
                    val tab = app.store.current.tab(s.tabId)
                    if (tab != null && tab.kind != TabKind.TEMP && prefs.peekCrossSiteFromPinned && request.hasGesture() &&
                        !request.isRedirect && !Urls.sameSite(url, s.url) && Urls.isHttp(s.url)
                    ) {
                        hostFor(s)?.let { it.peek(url, s); return true }
                    }
                    // Sign-in compatibility and the site's Desktop/Mobile choice (or the default when
                    // it has none): switch identity before the request is made (cancel and reload).
                    // A redirect chain switches modes once at most, so sites can't bounce it.
                    val wantCompat = wantsCompatIdentity(s, url)
                    val desktop = if (request.isRedirect && s.modeSwitchedInChain) s.desktop else desktopFor(s, hostFor(s), url)
                    if (wantCompat != s.compatIdentity || desktop != s.desktop) {
                        val target = if (desktop && !s.desktop) desktopAddress(url) else url
                        if (desktop != s.desktop) s.modeSwitchedInChain = true
                        s.compatIdentity = wantCompat
                        s.desktop = desktop
                        applyIdentity(view, s, hostFor(s))
                        prepareScriptlets(s, target)
                        view.loadUrl(target, extraHeaders())
                        return true
                    }
                    prepareScriptlets(s, url)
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
            s.resetForNavigation(url)
            s.automaticReload = false
            s.levelCache = levelFor(s.tabId, url)
            s.loading = true
            s.find = null
            s.favicon = app.favicons.memory(url) ?: favicon
            s.certificate = null
            if (!docStartSupported) {
                // Old WebView: inject as early as we can (after commit).
                view.evaluateJavascript(contentScript, null)
                val code = app.blocker.scriptlets(s.levelCache, url)
                if (code.isNotEmpty()) view.evaluateJavascript(code, null)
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
            s.freshPopup = null
            s.upgradedFrom = null
            s.url = url
            s.pageUrlForBlocking = url
            s.canGoBack = view.canGoBack()
            s.canGoForward = view.canGoForward()
            app.store.updateTab(s.tabId) { it.copy(url = url) }
            val space = spaceOf(s.tabId)
            if (!isReload && space != null && !space.isPrivate && Urls.isHttp(url) && app.store.current.tab(s.tabId) != null) {
                app.history.recordVisit(space.storageId, url, view.title ?: "")
            }
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            try { intercept(s, request) } catch (t: Throwable) { null }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            val code = if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_RESOURCE_ERROR_GET_CODE)) error.errorCode else 0
            if (code == ERROR_UNSUPPORTED_SCHEME) return
            if (fallBackToHttp(view, request.url.toString(), code)) return
            s.error = PageError.Network(code, error.description?.toString() ?: "", request.url.toString())
            s.loading = false
        }

        /**
         * An address Strata upgraded to https (not one the site or the user chose) failed over HTTPS:
         * load the http:// original once, as Chrome's HTTPS-Upgrades does.
         */
        private fun fallBackToHttp(view: WebView, failed: String, code: Int): Boolean {
            val original = s.upgradedFrom ?: return false
            if (!failed.startsWith("https://") || Urls.host(failed) != Urls.host(original)) return false
            if (code != Int.MIN_VALUE && code !in setOf(ERROR_CONNECT, ERROR_FAILED_SSL_HANDSHAKE, ERROR_TIMEOUT, ERROR_UNKNOWN)) return false
            s.upgradedFrom = null
            Urls.host(original)?.let { s.httpOnlyHosts += it }
            main.post { view.loadUrl(original, extraHeaders()) }
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            // An upgraded address whose certificate is bad: the site's http:// page, without a warning
            // (the user never asked for https).
            if (fallBackToHttp(view, error.url ?: "", Int.MIN_VALUE)) {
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
                if (!allowed) {
                    s.popupBlocked = true
                    return false
                }
            }
            val tab = app.store.openTab(space.id, Urls.NEW_TAB, TabKind.TEMP, openerId = app.store.current.tab(s.tabId)?.id)
            val ns = session(tab.id)
            ns.freshPopup = isUserGesture
            val wv = create(ns, host, loadInitial = false)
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

        /** From a page's second dialog on, the dialog offers to stop more (pages that loop alert()). */
        private fun stopOffer(): (() -> Unit)? = if (s.jsDialogs > 1) ({ s.dialogsSuppressed = true }) else null

        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            if (dialogsStopped(result)) return true
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.ALERT, Urls.displayHost(url), message, null, stopOffer()) { _, _ ->
                s.prompt = null; result.confirm()
            }
            return true
        }

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
            if (dialogsStopped(result)) return true
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.CONFIRM, Urls.displayHost(url), message, null, stopOffer()) { ok, _ ->
                s.prompt = null; if (ok) result.confirm() else result.cancel()
            }
            return true
        }

        override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean {
            if (dialogsStopped(result)) return true
            s.prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.PROMPT, Urls.displayHost(url), message, defaultValue, stopOffer()) { ok, text ->
                s.prompt = null; if (ok) result.confirm(text ?: "") else result.cancel()
            }
            return true
        }

        override fun onJsBeforeUnload(view: WebView, url: String, message: String, result: JsResult): Boolean {
            if (dialogsStopped(result, leave = true)) return true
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
            val host = hostFor(s)
            if (!ok || startExternal(intent, host)) return@ExternalApp
            when {
                fallback != null -> load(s, fallback)
                storePageFor(intent, host) -> Unit
                !intent.`package`.isNullOrBlank() -> load(s, "https://play.google.com/store/apps/details?id=" + Uri.encode(intent.`package`))
                else -> android.widget.Toast.makeText(app, "No app can open this link", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Reads a blob: download in the page and saves it. The page's own file name (<a download>, kept
     * by content.js) wins over one guessed from the blob's UUID; failures say so instead of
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
        val b = "window[${q(JsBridge.NAME)}]"
        val js = """
            (function(){const n=${q(nonce)},u=${q(url)};const f=window[${q(JsBridge.NAME + "dlname")}];const named=(f&&f(u))||'';
            fetch(u).then(r=>r.blob()).then(b=>{if(b.size>$MAX_BLOB_BYTES){$b.blobFailed(n,'large');return;}const fr=new FileReader();
            fr.onloadend=()=>{if(fr.error){$b.blobFailed(n,'');return;}const d=String(fr.result);$b.blob(n,d.substring(d.indexOf(',')+1),b.type||${q(mime ?: "")},named||${q(name)});};
            fr.readAsDataURL(b);}).catch(()=>$b.blobFailed(n,''));})();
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
            s != null && s.hostWindowId == null && !s.media.playing && app.store.current.tab(id)?.keepLoaded != true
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

        private const val MEDIA_GRACE_MS = 30_000L
        private const val BLOCKER_WAIT_MS = 4000L
        private const val MAX_SCRIPTLET_ORIGINS = 24

        /** The origins whose scriptlets a navigation to [url] may need: its own, plus www./m. siblings. */
        fun scriptletOrigins(url: String): List<String> {
            val origin = Urls.originOf(url) ?: return emptyList()
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return listOf(origin)
            val host = uri.host ?: return listOf(origin)
            val base = Urls.baseDomain(host) ?: return listOf(origin)
            if (host != base && host != "www.$base" && host != "m.$base") return listOf(origin)
            val scheme = uri.scheme ?: return listOf(origin)
            val port = if (uri.port != -1) ":${uri.port}" else ""
            return listOf(origin) + listOf(base, "www.$base", "m.$base").filter { it != host }.map { "$scheme://$it$port" }
        }

        private const val TAG = "TabEngine"
        private val SIGN_IN_HOSTS = setOf("accounts.google.com")
        private val BRIDGE_TAG = app.strata.browser.R.id.strata_bridge
    }
}
