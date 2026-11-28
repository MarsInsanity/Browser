package app.strata.browser.engine

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import app.strata.browser.adblock.ContentBlocker
import app.strata.browser.model.BlockingLevel
import org.json.JSONObject
import java.security.SecureRandom

/**
 * The object exposed to page JavaScript under a random per-process name. Every method is safe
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
) {
    interface Events {
        fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int)
        fun onElementPicked(session: TabSession, selector: String, host: String)
        fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String)
        fun onMediaChanged(session: TabSession) {}
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile var pickerNonce: String? = null
    @Volatile var blobNonce: String? = null

    @JavascriptInterface
    fun cosmetic(url: String?): String? {
        url ?: return null
        val level = levelFor(url)
        if (level == BlockingLevel.OFF) return null
        return blocker.cosmetic(level, url)
    }

    @JavascriptInterface
    fun hidden(classes: String?, ids: String?, exceptions: String?): String? {
        val level = levelFor(session.pageUrlForBlocking)
        if (level == BlockingLevel.OFF) return null
        return blocker.hiddenSelectors(level, classes.orEmpty().take(MAX_INPUT), ids.orEmpty().take(MAX_INPUT), exceptions.orEmpty().take(MAX_INPUT))
    }

    @JavascriptInterface
    fun media(json: String?) {
        val o = runCatching { JSONObject(json ?: return) }.getOrNull() ?: return
        val state = MediaState(
            has = o.optBoolean("has"), playing = o.optBoolean("playing"), muted = o.optBoolean("muted", true),
            video = o.optBoolean("video"), title = o.optString("title").take(200),
        )
        main.post {
            // Frames report independently; keep "playing" if any frame plays.
            val prev = session.media
            val next = if (!o.optBoolean("top") && !state.has && prev.has) prev else state
            if (next != prev) {
                session.media = next
                events.onMediaChanged(session)
            }
        }
    }

    @JavascriptInterface
    fun hover(url: String?) {
        val value = url?.takeIf { it.isNotEmpty() && it.length < 4096 }
        main.post { session.hoverUrl = value }
    }

    @JavascriptInterface
    fun zoom(url: String?): Int = zoomFor(url ?: session.pageUrlForBlocking)

    @JavascriptInterface
    fun pageInfo(json: String?) {
        val o = runCatching { JSONObject(json ?: return) }.getOrNull() ?: return
        val color = o.optString("themeColor").takeIf { it.isNotBlank() }?.let { runCatching { Color.parseColor(it.trim()) }.getOrNull() }
        val icon = o.optString("icon").takeIf { it.startsWith("http") }
        val size = o.optInt("iconSize", -1)
        main.post { events.onPageInfo(session, color, icon, size) }
    }

    @JavascriptInterface
    fun picked(nonce: String?, selector: String?, host: String?) {
        if (nonce == null || nonce != pickerNonce || selector.isNullOrBlank() || host.isNullOrBlank()) return
        pickerNonce = null
        main.post { events.onElementPicked(session, selector.take(1000), host) }
    }

    @JavascriptInterface
    fun blob(nonce: String?, base64: String?, mime: String?, fileName: String?) {
        if (nonce == null || nonce != blobNonce || base64 == null) return
        main.post { events.onBlobDownloaded(session, base64, mime ?: "application/octet-stream", fileName ?: "download") }
    }

    companion object {
        private const val MAX_INPUT = 200_000
        private val random = SecureRandom()

        /** Random identifier used for the bridge name and nonces. */
        fun token(prefix: String = "_"): String {
            val chars = "abcdefghijklmnopqrstuvwxyz"
            return prefix + (1..12).map { chars[random.nextInt(chars.length)] }.joinToString("")
        }

        val NAME: String = token("_s")
    }
}
