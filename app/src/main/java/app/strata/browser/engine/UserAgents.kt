package app.strata.browser.engine

import android.content.Context
import android.os.Build
import android.util.Log
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The browser's identity: user agent strings and User-Agent Client Hints that match Google
 * Chrome exactly (Strata runs Chromium through Android System WebView).
 *
 * - The version follows the current Chrome stable release (fetched from Google's public version
 *   history and cached), never older than the installed WebView, so sites don't see an outdated
 *   browser when WebView updates lag behind Chrome.
 * - Brands follow Chromium's own GREASE algorithm with "Google Chrome", "Chromium" and the
 *   per-version placeholder brand. A bare "Chromium" brand list is what embedded and automated
 *   Chromium sends, which sites treat as "may not be secure" and answer with captchas.
 * - The WebView marker ("; wv", "Version/4.0") never appears, except in WebView's own identity
 *   ([apply] with `native`), kept for sites whose bot checks keep challenging the Chrome one.
 */
object UserAgents {
    private const val TAG = "UserAgents"
    private const val PREFS = "strata_identity"
    private const val REFRESH_MS = 6 * 3600 * 1000L

    @Volatile private var webviewFull: String = "131.0.0.0"
    @Volatile private var stableAndroid: String? = null
    @Volatile private var stableDesktop: String? = null
    @Volatile var followStable: Boolean = true
    @Volatile private var initialized = false

    /**
     * Loads the WebView version and the cached Chrome versions before any identity is applied.
     * Called from several threads (and before every WebView is configured): calls wait for one in
     * progress, and the first on the main thread settles it, so no page ever gets the placeholder.
     */
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        // The default user agent names the Chromium version itself, but reading it starts Chromium,
        // which waits for the main thread (possibly blocked here): only there. Elsewhere the WebView
        // package's version (not always Chromium's numbering) stands in until the main thread reads it.
        val version = (if (onMain) runCatching { WebSettings.getDefaultUserAgent(context) }.getOrNull()
            ?.let { Regex("Chrome/([\\d.]+)").find(it)?.groupValues?.get(1) } else null)
            ?: runCatching { androidx.webkit.WebViewCompat.getCurrentWebViewPackage(context)?.versionName }.getOrNull()
                ?.let { Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+").find(it)?.value }
        version?.let { webviewFull = it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        stableAndroid = prefs.getString("stable_android", null)
        stableDesktop = prefs.getString("stable_desktop", null)
        // configure() calls this on the main thread before any identity is applied.
        initialized = onMain
    }

    private fun newest(a: String, b: String?): String = if (b != null && compare(b, a) > 0) b else a

    /** Compares dotted version strings numerically. */
    fun compare(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d
        }
        return 0
    }

    fun fullVersion(desktop: Boolean): String =
        if (!followStable) webviewFull else newest(webviewFull, if (desktop) stableDesktop ?: stableAndroid else stableAndroid)

    fun major(desktop: Boolean = false): Int = fullVersion(desktop).substringBefore('.').toIntOrNull() ?: 131

    val webViewVersion: String get() = webviewFull

    fun mobile(): String =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${major()}.0.0.0 Mobile Safari/537.36"

    fun tablet(): String =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${major()}.0.0.0 Safari/537.36"

    fun desktop(): String =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${major(true)}.0.0.0 Safari/537.36"

    /** Firefox identity, used only as a sign-in compatibility fallback (see TabEngine). */
    fun firefox(desktop: Boolean): String {
        val v = firefoxVersion()
        return if (desktop) "Mozilla/5.0 (X11; Linux x86_64; rv:$v.0) Gecko/20100101 Firefox/$v.0"
        else "Mozilla/5.0 (Android ${Build.VERSION.RELEASE}; Mobile; rv:$v.0) Gecko/$v.0 Firefox/$v.0"
    }

    /**
     * A Firefox version that has certainly shipped (a never-released version is a classic sign of a
     * spoofed UA). Firefox ships about every four weeks, 147 on 2026-01-13, but its summer and
     * year-end cycles run longer: count four-week cycles two weeks late, lose one a year, and stay
     * one release behind.
     */
    fun firefoxVersion(now: Long = System.currentTimeMillis()): Int {
        val base = 1_768_262_400_000L // 2026-01-13T00:00:00Z, Firefox 147
        val days = (now - base) / 86_400_000L
        if (days < 0) return 146
        return 147 + ((days - 14) / 28).toInt().coerceAtLeast(0) - (days / 365).toInt() - 1
    }

    data class Brand(val brand: String, val version: String)

    /**
     * Chromium's brand list for a major version: the GREASE brand, "Chromium" and "Google Chrome"
     * in the pseudo-random order Chrome uses (components/embedder_support/user_agent_utils.cc).
     */
    fun brandList(major: Int, full: Boolean, fullVersion: String): List<Brand> {
        val chars = listOf(" ", "(", ":", "-", ".", "/", ")", ";", "=", "?", "_")
        val greaseVersions = listOf("8", "99", "24")
        val greaseBrand = "Not" + chars[major % chars.size] + "A" + chars[(major + 1) % chars.size] + "Brand"
        val greaseVersion = greaseVersions[major % greaseVersions.size]
        val v = if (full) fullVersion else major.toString()
        val grease = Brand(greaseBrand, if (full) "$greaseVersion.0.0.0" else greaseVersion)
        val chromium = Brand("Chromium", v)
        val chrome = Brand("Google Chrome", v)
        val orders = listOf(intArrayOf(0, 1, 2), intArrayOf(0, 2, 1), intArrayOf(1, 0, 2), intArrayOf(1, 2, 0), intArrayOf(2, 0, 1), intArrayOf(2, 1, 0))
        val order = orders[major % orders.size]
        val out = arrayOfNulls<Brand>(3)
        out[order[0]] = grease
        out[order[1]] = chromium
        out[order[2]] = chrome
        return out.filterNotNull()
    }

    /** WebView's own user agent and client hints, read from the first WebView before anything changed them. */
    @Volatile private var nativeUa: String? = null
    @Volatile private var nativeMetadata: UserAgentMetadata? = null

    private fun rememberNative(view: WebView) {
        if (nativeUa != null) return
        nativeUa = view.settings.userAgentString
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            nativeMetadata = runCatching { WebSettingsCompat.getUserAgentMetadata(view.settings) }.getOrNull()
        }
    }

    /**
     * Applies the identity to a WebView. [compat] switches to the Firefox user agent for sites
     * that refuse embedded Chromium (Google sign-in fallback). [native] is WebView's own identity,
     * exactly as an app's WebView presents itself: for sites whose bot checks (Cloudflare) won't
     * accept the Chrome one. Its user agent, client hints, service worker requests (which always
     * carry WebView's own) and window.chrome (content.js leaves it out) then all agree.
     */
    fun apply(view: WebView, desktop: Boolean, compact: Boolean, compat: Boolean = false, native: Boolean = false) {
        rememberNative(view)
        val ua = when {
            compat -> firefox(desktop)
            native -> nativeUa?.takeIf { it.isNotBlank() } ?: WebSettings.getDefaultUserAgent(view.context)
            desktop -> desktop()
            compact -> mobile()
            else -> tablet()
        }
        if (view.settings.userAgentString != ua) view.settings.userAgentString = ua
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return
        if (native) {
            nativeMetadata?.let { m -> runCatching { WebSettingsCompat.setUserAgentMetadata(view.settings, m) } }
            return
        }
        runCatching {
            val major = major(desktop)
            val full = fullVersion(desktop)
            val brands = brandList(major, full = false, fullVersion = full).map {
                UserAgentMetadata.BrandVersion.Builder().setBrand(it.brand).setMajorVersion(it.version.substringBefore('.'))
                    .setFullVersion(brandFull(it, full)).build()
            }
            val builder = UserAgentMetadata.Builder()
                .setBrandVersionList(brands)
                .setFullVersion(full)
                .setMobile(!desktop && compact)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)) {
                builder.setFormFactors(formFactors(desktop, compact))
            }
            val hints = platformHints(desktop)
            builder.setPlatform(hints.platform).setPlatformVersion(hints.platformVersion).setModel(hints.model)
            if (hints.architecture.isNotEmpty()) builder.setArchitecture(hints.architecture)
            if (hints.bitness != 0) builder.setBitness(hints.bitness)
            WebSettingsCompat.setUserAgentMetadata(view.settings, builder.build())
        }.onFailure { Log.w(TAG, "UA metadata", it) }
    }

    /** The platform client hints of Chrome on Android (bitness 0 is reported as none). */
    data class PlatformHints(val platform: String, val platformVersion: String, val model: String, val architecture: String, val bitness: Int)

    /**
     * What Chrome on Android reports. Its "Request desktop site" mode (ContentUtils.setUserAgentOverride)
     * matches its desktop user agent ("X11; Linux x86_64"): Linux, no version or model, x86, 64-bit.
     * Otherwise the real Android version and model, and no architecture or bitness.
     */
    fun platformHints(desktop: Boolean): PlatformHints =
        if (desktop) PlatformHints("Linux", "", "", "x86", 64)
        else PlatformHints("Android", platformVersion(Build.VERSION.RELEASE), Build.MODEL ?: "", "", 0)

    /**
     * Chrome's form factor follows its mobile bit only: "Mobile" on phones, "Desktop" on tablets and
     * in desktop-site mode. It never reports "Tablet".
     */
    fun formFactors(desktop: Boolean, compact: Boolean): List<String> =
        listOf(if (!desktop && compact) UserAgentMetadata.FORM_FACTOR_MOBILE else UserAgentMetadata.FORM_FACTOR_DESKTOP)

    /** The client hints Chrome sends with every request (tablet identity), for requests made outside WebView. */
    fun lowEntropyHints(): Map<String, String> {
        val brands = brandList(major(), full = false, fullVersion = fullVersion(false)).joinToString(", ") { "\"${it.brand}\";v=\"${it.version}\"" }
        return mapOf("sec-ch-ua" to brands, "sec-ch-ua-mobile" to "?0", "sec-ch-ua-platform" to "\"Android\"")
    }

    /** Android's version the way Chrome reports it in sec-ch-ua-platform-version: "17" → "17.0.0". */
    fun platformVersion(release: String?): String {
        val parts = release.orEmpty().split('.').map { p -> p.filter(Char::isDigit).toIntOrNull() ?: 0 }
        return (parts + listOf(0, 0, 0)).take(3).joinToString(".")
    }

    private fun brandFull(b: Brand, full: String): String =
        if (b.brand == "Chromium" || b.brand == "Google Chrome") full else "${b.version.substringBefore('.')}.0.0.0"

    private val client by lazy { OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build() }

    /**
     * Refreshes the current Chrome stable versions (at most every few hours). Returns true when the
     * reported version changed. Runs network I/O: call off the main thread.
     */
    fun refresh(context: Context, force: Boolean = false): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong("checked_at", 0)
        if (!force && System.currentTimeMillis() - last < REFRESH_MS) return false
        fun latest(platform: String): String? = runCatching {
            val url = "https://versionhistory.googleapis.com/v1/chrome/platforms/$platform/channels/stable/versions?pageSize=1"
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) return@use null
                JSONObject(r.body.string()).getJSONArray("versions").getJSONObject(0).getString("version")
                    .takeIf { Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$").matches(it) }
            }
        }.getOrNull()
        val android = latest("android") ?: return false
        val desktop = latest("linux") ?: android
        val changed = android != stableAndroid || desktop != stableDesktop
        stableAndroid = android
        stableDesktop = desktop
        prefs.edit().putString("stable_android", android).putString("stable_desktop", desktop)
            .putLong("checked_at", System.currentTimeMillis()).apply()
        return changed
    }
}
