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
}

/** A pending decision the page asked for (permissions, certificate errors, HTTP auth, ...). */
sealed interface PagePrompt {
    data class Permission(val origin: String, val resources: List<String>, val onResult: (Boolean, Boolean) -> Unit) : PagePrompt
    data class SslError(val url: String, val primaryError: Int, val certificate: SslCertificate?, val onResult: (Boolean) -> Unit) : PagePrompt
    data class HttpAuth(val host: String, val realm: String, val onResult: (String?, String?) -> Unit) : PagePrompt
    data class ExternalApp(val url: String, val label: String, val onResult: (Boolean) -> Unit) : PagePrompt
    data class JsDialog(val kind: Kind, val origin: String, val message: String, val default: String?, val onResult: (Boolean, String?) -> Unit) : PagePrompt {
        enum class Kind { ALERT, CONFIRM, PROMPT, BEFORE_UNLOAD }
    }
}

/**
 * Live, observable state for one tab. The WebView itself is owned by [TabEngine] and may be
 * destroyed (unloaded) while the session keeps the last known title, favicon and URL.
 */
@Stable
class TabSession(val tabId: String) {
    var webView: BrowserWebView? = null
        internal set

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
    var error by mutableStateOf<PageError?>(null)
    var prompt by mutableStateOf<PagePrompt?>(null)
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

    val loaded: Boolean get() = webView != null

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
    var lastHiddenAt: Long = System.currentTimeMillis()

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
    }
}
