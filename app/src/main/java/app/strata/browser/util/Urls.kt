package app.strata.browser.util

import android.net.Uri
import android.util.Patterns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.net.IDN
import java.util.Locale

/** URL helpers shared by the address field, command palette and engine. */
object Urls {
    const val NEW_TAB = "about:blank"
    const val INTERNAL_SCHEME = "strata"

    private val schemeRegex = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val hostLike = Regex("^(localhost|\\[[0-9a-fA-F:]+]|[\\p{L}\\p{N}-]+(\\.[\\p{L}\\p{N}-]+)+)(:\\d{1,5})?(/.*)?$")

    /** Turns what the user typed into something loadable: a URL or a search. */
    fun fixup(input: String, searchTemplate: String): String {
        val text = input.trim()
        if (text.isEmpty()) return NEW_TAB
        if (text.startsWith("about:") || text.startsWith("$INTERNAL_SCHEME:")) return text
        if (text.contains(' ') && !text.startsWith("http")) return searchUrl(text, searchTemplate)
        if (schemeRegex.containsMatchIn(text)) {
            val scheme = text.substringBefore(':').lowercase(Locale.ROOT)
            if (scheme in setOf("http", "https", "file", "data", "javascript", "view-source", "content", "intent", "mailto", "tel", "geo", "market", "sms")) {
                return text
            }
            // "localhost:3000" or "example.com:8080/path" look like a scheme to the regex.
            if (hostLike.matches(text)) return withScheme(text)
            return searchUrl(text, searchTemplate)
        }
        if (hostLike.matches(text) || Patterns.WEB_URL.matcher(text).matches()) return withScheme(text)
        return searchUrl(text, searchTemplate)
    }

    /**
     * What the user typed as a tab's own address (a pinned or saved tab's URL): a web address,
     * with https:// added when left out, or null when it is empty or would be a search.
     */
    fun address(input: String): String? {
        val text = input.trim()
        if (text.isEmpty() || text.startsWith("javascript:", ignoreCase = true)) return null
        val url = fixup(text, "$INTERNAL_SCHEME:search?q=%s")
        if (url.startsWith("$INTERNAL_SCHEME:search?")) return null
        val scheme = url.substringBefore(':').lowercase(Locale.ROOT)
        return url.takeIf { scheme in setOf("http", "https", "file", "about", INTERNAL_SCHEME) }
    }

    private fun withScheme(text: String): String {
        val host = text.substringBefore('/').substringBefore(':').lowercase(Locale.ROOT)
        val local = host == "localhost" || host.endsWith(".local") || host.startsWith("127.") || host.startsWith("192.168.") ||
            host.startsWith("10.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
        return (if (local) "http://" else "https://") + text
    }

    fun searchUrl(query: String, template: String): String =
        template.replace("%s", Uri.encode(query))

    fun isSearchFor(url: String, template: String): String? {
        val prefix = template.substringBefore("%s")
        if (prefix.isEmpty() || !url.startsWith(prefix)) return null
        val rest = url.removePrefix(prefix).substringBefore('&')
        return runCatching { Uri.decode(rest).replace('+', ' ') }.getOrNull()
    }

    fun host(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        return runCatching { Uri.parse(url).host?.lowercase(Locale.ROOT) }.getOrNull()
    }

    /** Host without a leading "www." for display. */
    fun displayHost(url: String?): String {
        val h = host(url) ?: return url.orEmpty()
        val unicode = runCatching { IDN.toUnicode(h) }.getOrDefault(h)
        return unicode.removePrefix("www.")
    }

    /** Short, human address for the sidebar field (host + path for non-root pages). */
    fun displayUrl(url: String?): String {
        if (url.isNullOrEmpty() || url == NEW_TAB) return ""
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url
        if (uri.scheme != "http" && uri.scheme != "https") return url
        return displayHost(url)
    }

    fun isHttp(url: String?): Boolean =
        url != null && (url.startsWith("http://") || url.startsWith("https://"))

    /**
     * Hosts whose certificate error the user overrode ("Visit Anyway"). WebView keeps that decision
     * while the app runs, so their pages never count as secure. Compose state.
     */
    var untrustedHosts by androidx.compose.runtime.mutableStateOf(emptySet<String>())
        private set

    fun markUntrusted(url: String?) {
        host(url)?.let { if (it !in untrustedHosts) untrustedHosts = untrustedHosts + it }
    }

    fun isSecure(url: String?): Boolean =
        url?.startsWith("https://") == true && (untrustedHosts.isEmpty() || host(url) !in untrustedHosts)

    private val pageSchemes = setOf("http", "https", "about", "data", "blob", "javascript", "file", "content", "view-source", INTERNAL_SCHEME)

    /** A link for another app (mailto:, tel:, intent:, market:, whatsapp:…), which a tab can't load. */
    fun isExternalScheme(url: String?): Boolean {
        val scheme = url?.takeIf { schemeRegex.containsMatchIn(it) }?.substringBefore(':')?.lowercase(Locale.ROOT) ?: return false
        return scheme !in pageSchemes
    }

    /** Registrable-ish domain (last two labels, or three for common second-level suffixes). */
    fun baseDomain(host: String?): String? {
        if (host.isNullOrEmpty()) return null
        val parts = host.split('.')
        if (parts.size <= 2) return host
        val sld = setOf("co", "com", "org", "net", "gov", "ac", "edu", "ne", "or")
        return if (parts[parts.size - 2] in sld && parts.last().length == 2) {
            parts.takeLast(3).joinToString(".")
        } else {
            parts.takeLast(2).joinToString(".")
        }
    }

    fun sameSite(a: String?, b: String?): Boolean {
        val ha = baseDomain(host(a)) ?: return false
        return ha == baseDomain(host(b))
    }

    fun markdownLink(title: String, url: String): String {
        val safeTitle = title.ifBlank { displayHost(url) }.replace("[", "\\[").replace("]", "\\]")
        return "[$safeTitle](${url.replace(")", "%29")})"
    }

    fun originOf(url: String?): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val scheme = uri.scheme ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port != -1) ":${uri.port}" else ""
        return "$scheme://$host$port"
    }
}
