package app.strata.browser.engine

import android.graphics.Bitmap
import android.net.http.SslCertificate
import android.view.View
import android.webkit.WebChromeClient
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ScriptHandler
import java.util.concurrent.atomic.AtomicInteger

/** What content.js reports: [playing] means playing with sound (a muted autoplay loop is not). */
data class MediaState(val has: Boolean = false, val playing: Boolean = false, val muted: Boolean = true, val video: Boolean = false, val title: String = "")

data class FindState(val query: String = "", val active: Int = 0, val total: Int = 0, val done: Boolean = true)

sealed interface PageError {
    data class Network(val code: Int, val description: String, val url: String) : PageError
    data class Crashed(val outOfMemory: Boolean) : PageError
    data class Blocked(val url: String) : PageError
    /** HTTPS-First: [url] (http://) couldn't be opened over HTTPS; the page asks before opening it as it is. */
    data class Insecure(val url: String) : PageError
}

/** A pending decision the page asked for (permissions, certificate errors, HTTP auth, ...). */
sealed interface PagePrompt {
    /** [request]: the page's PermissionRequest, if any (so its cancellation clears only this prompt). */
    data class Permission(val origin: String, val resources: List<String>, val request: Any? = null, val onResult: (Boolean, Boolean) -> Unit) : PagePrompt
    data class SslError(val url: String, val primaryError: Int, val certificate: SslCertificate?, val onResult: (Boolean) -> Unit) : PagePrompt
    data class HttpAuth(val host: String, val realm: String, val onResult: (String?, String?) -> Unit) : PagePrompt
    data class ExternalApp(val url: String, val label: String, val onResult: (Boolean) -> Unit) : PagePrompt
    /** [suppress]: offered from a page's second dialog on, stops it from showing more (alert loops). */
    data class JsDialog(
        val kind: Kind, val origin: String, val message: String, val default: String?, val suppress: (() -> Unit)? = null,
        val onResult: (Boolean, String?) -> Unit,
    ) : PagePrompt {
        enum class Kind { ALERT, CONFIRM, PROMPT, BEFORE_UNLOAD }
    }

    /** Answers no (deny, cancel, stay): the page gets an answer even when the prompt is never shown. */
    fun decline() = when (this) {
        is Permission -> onResult(false, false)
        is SslError -> onResult(false)
        is HttpAuth -> onResult(null, null)
        is ExternalApp -> onResult(false)
        is JsDialog -> onResult(false, null)
    }
}

/**
 * Live, observable state for one tab. The WebView itself is owned by [TabEngine] and may be
 * destroyed (unloaded) while the session keeps the last known title, favicon and URL.
 */
@Stable
class TabSession(val tabId: String) {
    var webView: BrowserWebView? = null
        internal set(value) {
            field = value
            if (hasWebView != (value != null)) hasWebView = value != null
        }
    /** Snapshot state, so what shows the loaded state (a row's unload or delete button) follows LRU unloads. */
    private var hasWebView by mutableStateOf(false)

    var url by mutableStateOf("")
    var title by mutableStateOf("")
    var progress by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var favicon by mutableStateOf<Bitmap?>(null)
    var themeColor by mutableStateOf<Int?>(null)
    var certificate by mutableStateOf<SslCertificate?>(null)
    var blocked by mutableIntStateOf(0)
    var media by mutableStateOf(MediaState())
    var find by mutableStateOf<FindState?>(null)
    var hoverUrl by mutableStateOf<String?>(null)
    /** The page tried to open a pop-up without a tap and it was blocked (Site Controls offers Allow). */
    var popupBlocked by mutableStateOf(false)
    /** The in-page developer tools (Eruda) are on for this tab: they come back after each page load. */
    var devTools by mutableStateOf(false)
    /** An address given while the tab had no page: goes ahead of the restored history when the page is created. */
    var pendingUrl: String? = null
    /** The tab's first page still waits for the blocker: an address given now is loaded in its place. Main thread. */
    internal var firstLoadPending = false
    var error by mutableStateOf<PageError?>(null)
    private var pendingPrompt by mutableStateOf<PagePrompt?>(null)
    /**
     * What the page waits on. One is shown at a time: a new prompt declines the pending one, whose
     * callback (a permission request, a certificate or sign-in handler) would otherwise never be
     * answered and leave the page waiting.
     */
    var prompt: PagePrompt?
        get() = pendingPrompt
        set(value) {
            val old = pendingPrompt
            if (old != null && value != null && old !== value) old.decline() // its callback clears the slot
            pendingPrompt = value
        }
    var desktop by mutableStateOf(true)
    var zoom by mutableIntStateOf(100)
    var audioMuted by mutableStateOf(false)
    var swipeProgress by mutableStateOf(0f) // -1..1 for back/forward gesture feedback
    var pullProgress by mutableStateOf(0f) // 0..1.5 pull to refresh (1 = release reloads)
    var pullRefreshing by mutableStateOf(false)
    /** Uptime media was last seen playing (background playback keeps the page visible a while after). */
    @Volatile var lastPlayingAt: Long = 0
    /** Uptime media last started playing with sound: the newest player owns the media notification. */
    var playStartedAt: Long = 0

    /** Window currently displaying this tab's WebView, if any. */
    var hostWindowId by mutableStateOf<String?>(null)

    var fullscreenView: View? by mutableStateOf(null)
    var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    val loaded: Boolean get() = hasWebView

    // Thread-safe bits read from the network thread.
    @Volatile var pageUrlForBlocking: String = ""
    @Volatile var levelCache: app.strata.browser.model.BlockingLevel = app.strata.browser.model.BlockingLevel.BALANCED
    internal val blockedCounter = AtomicInteger(0)
    internal val blockedPostPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Scriptlet registrations by origin (key = level and blocker generation, handler). Main thread only. */
    internal val scriptlets = LinkedHashMap<String, Pair<String, ScriptHandler?>>()
    internal var lastLoadedAt: Long = 0
    internal var lastCrashAt: Long = 0
    @Volatile var lastJsMenuAt: Long = 0
    /** The last address opened without its tracking parameters (a redirect that puts them back isn't stripped again). Main thread. */
    internal var lastStrippedUrl: String? = null
    /** A site the lists block that the user chose to open anyway ("Continue once"), until the tab leaves it. */
    @Volatile var allowedDocumentHost: String? = null
    /** Using the sign-in compatibility identity (see TabEngine.handleSignInRejection). */
    @Volatile var compatIdentity: Boolean = false
    /** Using WebView's own identity for a site whose bot checks keep challenging the Chrome one (TabEngine.noteChallenge). */
    @Volatile var nativeIdentity: Boolean = false
    /** The last Cloudflare challenge page in this tab: its site and when (network thread). */
    @Volatile internal var challengeSite: String? = null
    @Volatile internal var challengeAt: Long = 0
    var lastHiddenAt: Long = System.currentTimeMillis()
    /** A reload the browser started on its own (not the user): it never sends a form again. Main thread. */
    internal var automaticReload = false
    /**
     * The current navigation was started by the browser (an address, a link from another app, a
     * Custom Tab) or by a tap: its server redirects may hand over to an app (OAuth callbacks).
     */
    internal var externalAllowedChain = false
    /** The current navigation already switched between the desktop and mobile site (redirects switch once). */
    internal var modeSwitchedInChain = false
    /** The identity was made for a phone-sized window (phone, not tablet, when not desktop). */
    internal var phoneIdentity = false
    /** A pop-up or new tab that hasn't shown a page yet (null once it has); true when a tap opened it. */
    internal var freshPopup: Boolean? = null
    /** Downloads the current page started (the first goes through; more without a tap ask first). */
    internal var downloadsThisPage = 0
    /** HTTPS upgrades and tracking-parameter strips made in the current navigation (loop guards). */
    internal val upgradedInChain = HashSet<String>()
    internal val strippedInChain = HashSet<String>()
    /** The http:// address last upgraded to https, to fall back to when HTTPS doesn't work. */
    internal var upgradedFrom: String? = null
    /** Upgraded addresses whose error page is in the back/forward list (HTTPS refused): Back and Forward pass them. Main thread. */
    internal val failedUpgrades = HashSet<String>()
    /** Asks about http when an upgraded address doesn't answer (TabEngine.watchUpgrade). Main thread. */
    internal var upgradeWatch: Runnable? = null
    /** Hosts without working HTTPS (they redirect back to http, or refuse it): never upgraded again. */
    internal val httpOnlyHosts = HashSet<String>()
    /** The address the main frame is loading (or last loaded): certificate errors from other hosts are subresources. */
    internal var pendingMainUrl: String? = null
    /** The page a navigation under way will open; null again when it opened none. Read by the bridge (JsBridge.ownPage). */
    @Volatile internal var openingUrl: String? = null
    /** The address whose error page is on screen: not a visit, and its title isn't the site's. Main thread. */
    internal var failedMainUrl: String? = null
    /** The page opening now is one that had failed before (a Reload that worked: the first real visit). */
    internal var recovered = false
    /** The Activity the WebView was built in: Chromium ties its autofill and passkey plumbing to it for good. */
    internal var webViewActivity: java.lang.ref.WeakReference<android.content.Context>? = null
    /** JavaScript dialogs the current page showed, and whether the user stopped it from showing more. */
    internal var jsDialogs = 0
    internal var dialogsSuppressed = false
    /** The page reported its theme colour and icon (content.js does once per document; main thread). */
    internal var pageInfoTaken = false
    /** The user typed or chose something on this page (JsBridge.edited): it isn't reloaded on its own. Main thread. */
    internal var edited = false
    /** The page's own description (meta description), for Tidy. In memory only, gone with the page. */
    @Volatile var description: String? = null

    fun resetForNavigation(newUrl: String) {
        url = newUrl
        // The blocking context normally switched when the main-frame request was made (TabEngine.intercept),
        // and the count since then belongs to this page. A page that never asked the network starts from zero.
        if (pageUrlForBlocking != newUrl) {
            pageUrlForBlocking = newUrl
            blockedCounter.set(0)
        }
        // A blocked page requested anyway commits a placeholder at its address: keep its notice.
        if ((error as? PageError.Blocked)?.url != newUrl) error = null
        blocked = blockedCounter.get()
        themeColor = null
        media = MediaState()
        hoverUrl = null
        popupBlocked = false
        jsDialogs = 0
        dialogsSuppressed = false
        downloadsThisPage = 0
        pageInfoTaken = false
        edited = false
        description = null
    }
}
