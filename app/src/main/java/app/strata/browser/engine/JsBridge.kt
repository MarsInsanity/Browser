package app.strata.browser.engine

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import app.strata.browser.adblock.ContentBlocker
import app.strata.browser.model.BlockingLevel
import app.strata.browser.util.Urls
import org.json.JSONObject
import java.security.SecureRandom

/**
 * The object exposed to page JavaScript under a random name, one per WebView ([name]): pages can
 * read it, so a shared one would let them recognise the same browser across Spaces, Private
 * browsing and tabs. Every method is safe
 * to call from hostile pages: it only answers cosmetic-filter lookups or reports display state.
 * Anything with side effects (Block Element, blob downloads) requires a one-time nonce that
 * only our own injected scripts know.
 */
class JsBridge(
    private val session: TabSession,
    private val blocker: ContentBlocker,
    private val levelFor: (String) -> BlockingLevel,
    private val zoomFor: (String) -> Int,
    private val events: Events,
    private val backgroundPlayback: () -> Boolean = { true },
    /** The bridge's global in this WebView's pages (and the prefix of content.js's helpers). */
    val name: String = token("_s"),
) {
    interface Events {
        fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int)
        fun onElementPicked(session: TabSession, selector: String, host: String)
        fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String)
        fun onBlobFailed(session: TabSession, tooLarge: Boolean) {}
        fun onMediaChanged(session: TabSession, prev: MediaState) {}
        fun onContextMenuRequest(session: TabSession, link: String?, linkText: String?, image: String?, selection: String?, editable: Boolean) {}
        fun onLinkAction(session: TabSession, action: String, url: String) {}
        fun onPrintRequest(session: TabSession) {}
        fun onPrintDocument(session: TabSession, html: String, baseUrl: String?, title: String) {}
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile var pickerNonce: String? = null
    /** One nonce per blob download in flight ("download all" starts several at once); each is used once. */
    val blobNonces: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * [address] if it is on the tab's own site, else the tab's page: pages can ask about any site, and an
     * answer that depends on what is saved for it would tell them the user goes there.
     */
    private fun ownPage(address: String?): String {
        val page = session.pageUrlForBlocking
        val asked = address?.take(MAX_URL)?.takeIf { Urls.isHttp(it) } ?: return page
        val host = Urls.host(asked)
        // A page its service worker answers never asks the network, so the tab hears of it only once it has
        // started: until then it is the page the tab is on its way to.
        return if (host == Urls.host(page) || host == Urls.host(session.openingUrl)) asked else page
    }

    /** Cosmetic resources for a frame at [url], at the blocking level of the top-level page [top]. */
    @JavascriptInterface
    fun cosmetic(url: String?, top: String?): String? {
        // Pages call this too, with any strings: the rules depend only on the start of an address.
        val frame = url?.take(MAX_URL) ?: return null
        val level = levelFor(ownPage(top).ifEmpty { frame })
        if (level == BlockingLevel.OFF) return null
        return blocker.cosmetic(level, frame)
    }

    @JavascriptInterface
    fun hidden(classes: String?, ids: String?, exceptions: String?): String? {
        val level = levelFor(session.pageUrlForBlocking)
        if (level == BlockingLevel.OFF) return null
        return blocker.hiddenSelectors(level, classes.orEmpty().take(MAX_INPUT), ids.orEmpty().take(MAX_INPUT), exceptions.orEmpty().take(MAX_INPUT))
    }

    /** Each frame's last media report, by frame id (main thread only). The session shows them merged. */
    private val mediaFrames = LinkedHashMap<String, MediaState>()

    /** The frame that last started playing (main thread only): Play goes to it. */
    var mediaFrame: String? = null
        private set

    @JavascriptInterface
    fun media(json: String?) {
        val o = runCatching { JSONObject(json ?: return) }.getOrNull() ?: return
        val frame = o.optString("frame").takeIf { FRAME_ID.matches(it) } ?: return
        val gone = o.optBoolean("gone")
        val state = MediaState(
            has = o.optBoolean("has"), playing = o.optBoolean("playing"), muted = o.optBoolean("muted", true),
            video = o.optBoolean("video"), title = o.optString("title").take(200),
        )
        main.post {
            // Frames report independently: one frame's report never replaces another's.
            val before = mediaFrames[frame]
            if (gone || !state.has) mediaFrames.remove(frame)
            else if (frame in mediaFrames || mediaFrames.size < MAX_FRAMES) mediaFrames[frame] = state
            if (state.playing && before?.playing != true && frame in mediaFrames) mediaFrame = frame
            if (mediaFrame != null && mediaFrame !in mediaFrames) mediaFrame = mediaFrames.entries.lastOrNull { it.value.playing }?.key
            val prev = session.media
            val next = mergedMedia()
            if (next != prev) {
                session.media = next
                events.onMediaChanged(session, prev)
            }
        }
    }

    /** A new document: the frames that reported before are gone, and the names given to files (main thread). */
    fun newDocument() {
        mediaFrames.clear()
        mediaFrame = null
        synchronized(downloadNames) { downloadNames.clear() }
    }

    private fun mergedMedia(): MediaState {
        val all = mediaFrames.values
        if (all.isEmpty()) return MediaState()
        val playing = all.filter { it.playing }
        return MediaState(
            has = true, playing = playing.isNotEmpty(), muted = all.all { it.muted }, video = playing.any { it.video },
            title = (playing + all).firstOrNull { it.title.isNotBlank() }?.title.orEmpty(),
        )
    }

    @JavascriptInterface
    fun hover(url: String?) {
        val value = url?.takeIf { it.isNotEmpty() && it.length < 4096 }
        main.post { session.hoverUrl = value }
    }

    /** The user filled in part of the page: it isn't reloaded for a new window size (TabSession.edited). */
    @JavascriptInterface
    fun edited() {
        main.post { session.edited = true }
    }

    /** The zoom last answered (0: never asked). The tab checks it against its page once that has started. */
    @Volatile var zoomGiven = 0
        private set

    @JavascriptInterface
    fun zoom(url: String?): Int =
        zoomFor(if (url != null && !Urls.isHttp(url)) url else ownPage(url)).also { zoomGiven = it }

    /** Whether media may keep playing while the page is hidden (see content.js). */
    @JavascriptInterface
    fun bgPlay(): Boolean = backgroundPlayback()

    @JavascriptInterface
    fun pageInfo(json: String?) {
        val o = runCatching { JSONObject(json ?: return) }.getOrNull() ?: return
        val color = o.optString("themeColor").takeIf { it.isNotBlank() }?.let { runCatching { Color.parseColor(it.trim()) }.getOrNull() }
        val icon = o.optString("icon").takeIf { it.startsWith("http") }?.take(MAX_URL)
        // content.js caps the sizes it reports at 512: a bigger claim would always beat the stored icon.
        val size = o.optInt("iconSize", -1).coerceIn(-1, 512)
        val description = o.optString("description").trim().takeIf { it.isNotEmpty() && it != "null" }?.take(MAX_DESCRIPTION)
        main.post {
            // Once per document (content.js reports from the top frame when it is parsed): a frame
            // calling it over and over can't make the browser fetch address after address.
            if (session.pageInfoTaken) return@post
            session.pageInfoTaken = true
            session.description = description
            events.onPageInfo(session, color, icon, size)
        }
    }

    @Volatile private var menuForSecondaryAt = 0L

    /**
     * Right-click menu for the page. Only honoured right after a real secondary click, and once per
     * click: a frame calling it over and over can't replace the menu, or open it again once closed.
     */
    @JavascriptInterface
    fun menu(json: String?) {
        val wv = session.webView ?: return
        val at = wv.lastSecondaryAt
        if (at == 0L || at == menuForSecondaryAt || android.os.SystemClock.uptimeMillis() - at > 2000) return
        val o = runCatching { JSONObject(json ?: return) }.getOrNull() ?: return
        menuForSecondaryAt = at
        fun str(k: String) = o.optString(k).takeIf { it.isNotBlank() && it != "null" }?.take(4096)
        val link = str("link")?.takeIf { it.startsWith("http") }
        val image = str("image")?.takeIf { it.startsWith("http") || it.startsWith("data:") }
        main.post { events.onContextMenuRequest(session, link, str("linkText"), image, str("selection"), o.optBoolean("editable")) }
    }

    @Volatile private var printedForInputAt = 0L

    /**
     * window.print() (see content.js): the print dialog, only right after a tap or click, and once
     * per input, so a page can't open it by itself or over and over.
     */
    @JavascriptInterface
    fun print() {
        if (mayPrint()) main.post { events.onPrintRequest(session) }
    }

    /**
     * print() of a frame, or of a document the page wrote into a pop-up (content.js, printout): that
     * document as HTML, to be printed on its own. Under the same limit as [print].
     */
    @JavascriptInterface
    fun printPage(html: String?, baseUrl: String?, title: String?) {
        if (html == null || !mayPrint()) return
        // Any page can call this: the document counts as the site's own only at an address of the tab's site.
        val base = baseUrl?.takeIf { it.length <= MAX_URL && Urls.isHttp(it) && Urls.originOf(it) == Urls.originOf(session.pageUrlForBlocking) }
        main.post { events.onPrintDocument(session, html, base, title.orEmpty().take(200)) }
    }

    private fun mayPrint(): Boolean {
        val at = (session.webView ?: return false).lastInputAt
        if (at == 0L || at == printedForInputAt || android.os.SystemClock.uptimeMillis() - at > 5000) return false
        printedForInputAt = at
        return true
    }

    @Volatile private var linkedForInputAt = 0L

    /**
     * Modifier clicks on links (Alt/Shift = Peek, Ctrl = background tab, middle click). One link
     * per tap or click, right after it: a script can't open tabs or Peeks by itself, or a burst
     * of them from one touch.
     */
    @JavascriptInterface
    fun link(action: String?, url: String?) {
        val wv = session.webView ?: return
        val at = wv.lastInputAt
        if (at == 0L || at == linkedForInputAt || android.os.SystemClock.uptimeMillis() - at > 2000) return
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://")) || url.length > 8192) return
        val a = action?.takeIf { it in setOf("peek", "background", "foreground") } ?: return
        linkedForInputAt = at
        main.post { events.onLinkAction(session, a, url) }
    }

    /**
     * Block Element's choice. The picker runs among the page's scripts, which can tamper with what
     * it builds (CSS.escape is theirs): the rule's host is the tab's own, never the one passed in,
     * and a selector that would add further filter lines or rule types is refused.
     */
    @Suppress("UNUSED_PARAMETER")
    @JavascriptInterface
    fun picked(nonce: String?, selector: String?, host: String?) {
        if (nonce == null || nonce != pickerNonce || selector == null || !isPlainSelector(selector)) return
        val site = Urls.host(session.url)?.takeIf { it.isNotBlank() } ?: return
        pickerNonce = null
        main.post { events.onElementPicked(session, selector, site) }
    }

    /** Names the page gave the files its links download (<a download="…">), by [nameKey]: the latest 50. */
    private val downloadNames = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 50
    }

    /** The user picked a link that names its file. Only ever used for that address, if it downloads. */
    @JavascriptInterface
    fun downloadName(key: String?, name: String?) {
        if (key == null || key.length > MAX_URL || name.isNullOrBlank()) return
        synchronized(downloadNames) { downloadNames[key] = safeFileName(name) }
    }

    /** The name a link in this page gave the file at [url]. */
    fun downloadNameFor(url: String): String? = synchronized(downloadNames) { downloadNames[nameKey(url)] }

    @JavascriptInterface
    fun blob(nonce: String?, base64: String?, mime: String?, fileName: String?) {
        if (nonce == null || base64 == null || !blobNonces.remove(nonce)) return
        val name = safeFileName(fileName.orEmpty())
        main.post { events.onBlobDownloaded(session, base64, mime ?: "application/octet-stream", name) }
    }

    /** The page couldn't hand over a blob download (gone, unreadable or too large). */
    @JavascriptInterface
    fun blobFailed(nonce: String?, reason: String?) {
        if (nonce == null || !blobNonces.remove(nonce)) return
        main.post { events.onBlobFailed(session, reason == "large") }
    }

    companion object {
        private const val MAX_INPUT = 200_000
        private const val MAX_URL = 8192
        private const val MAX_DESCRIPTION = 300
        private const val MAX_FRAMES = 32
        private val FRAME_ID = Regex("[a-z0-9]{1,16}")
        /** What only filter syntax uses, never a selector the picker builds: rule separators, scriptlets, line breaks. */
        private val FILTER_SYNTAX = Regex("""[\u0000-\u001f\u007f\u2028\u2029{}]|#[@?$%]?#|\+js\(""")

        /** A CSS selector Block Element may store as `host##selector`. */
        internal fun isPlainSelector(selector: String): Boolean =
            selector.isNotBlank() && selector.length <= 1000 && !FILTER_SYNTAX.containsMatchIn(selector)
        /** The page names the file (<a download>): never a path. */
        private fun safeFileName(name: String): String =
            name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().take(120).let { n -> if (n.all { it == '.' }) "download" else n }

        /** What content.js sends for an address: a data: one can be megabytes long. */
        internal fun nameKey(url: String): String = if (url.length > 500) "${url.length}${url.take(250)}${url.takeLast(250)}" else url

        private val random = SecureRandom()

        /** Random identifier used for the bridge name and nonces. */
        fun token(prefix: String = "_"): String {
            val chars = "abcdefghijklmnopqrstuvwxyz"
            return prefix + (1..12).map { chars[random.nextInt(chars.length)] }.joinToString("")
        }
    }
}
