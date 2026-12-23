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
    private const val NO_SEARCH = "$INTERNAL_SCHEME:search?q=%s"

    private val schemeRegex = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val hostLike = Regex("^(localhost|\\[[0-9a-fA-F:]+]|[\\p{L}\\p{N}-]+(\\.[\\p{L}\\p{N}-]+)+)(:\\d{1,5})?(/.*)?$")

    private val ipv4 = Regex("^((25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(?!$)|$)){4}$")
    /** Endings of names on the local network, which aren't on the internet's list. */
    private val localEndings = setOf("local", "lan", "internal", "home", "test", "localhost")

    /** Whether [text], which looks like an address, has a host that can be one: not node.js, 3.14 or package.json. */
    private fun hasKnownEnding(text: String): Boolean {
        val host = text.substringBefore('?').substringBefore('#')
        // A port, a path or an IPv6 address leaves no doubt.
        if (host.contains(':') || host.contains('/')) return true
        if (host.equals("localhost", ignoreCase = true) || ipv4.matches(host)) return true
        val ending = host.substringAfterLast('.').lowercase(Locale.ROOT)
        return ending in localEndings || ending in TopLevelDomains
    }

    /**
     * Turns what the user typed into something loadable: a URL or a search. [anyEnding]: a host name counts
     * as an address whatever its last part, for where one is known to be meant (an intranet's wiki.corp).
     */
    fun fixup(input: String, searchTemplate: String, anyEnding: Boolean = false): String {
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
        if ((hostLike.matches(text) || Patterns.WEB_URL.matcher(text).matches()) && (anyEnding || hasKnownEnding(text))) return withScheme(text)
        return searchUrl(text, searchTemplate)
    }

    private val completeEndings = setOf("com", "org", "net", "edu", "gov")

    /**
     * Whether [text] is a whole host name that isn't the start of a longer one: amazon.com is not on the way to
     * amazon.com.au. Two-letter endings are left out, being where github.com and bbc.co.uk pass through.
     */
    fun isCompleteName(text: String): Boolean {
        val labels = text.lowercase(Locale.ROOT).split('.')
        return labels.size > 1 && labels.none { it.isEmpty() } && labels.last() in completeEndings
    }

    /** Whether [input] typed in the address field opens a page rather than searching. */
    fun isAddress(input: String): Boolean = !fixup(input, NO_SEARCH).startsWith(NO_SEARCH.substringBefore('%'))

    /**
     * What the user typed as a tab's own address (a pinned or saved tab's URL): a web address,
     * with https:// added when left out, or null when it is empty or would be a search.
     */
    fun address(input: String): String? {
        val text = input.trim()
        if (text.isEmpty() || text.startsWith("javascript:", ignoreCase = true)) return null
        val url = fixup(text, NO_SEARCH, anyEnding = true)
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
        val unicode = runCatching { displayIdn(h) }.getOrDefault(h)
        return unicode.removePrefix("www.")
    }

    /**
     * A host as Chrome would show it: each punycode label in Unicode only when it can't pass for
     * another name. Labels that mix scripts, are all Latin look-alikes (Cyrillic "аррӏе" for
     * apple), or hold invisible characters, combining accents or symbols keep their xn-- form.
     */
    fun displayIdn(host: String): String {
        if (!host.contains("xn--")) return host
        val labels = host.split('.')
        val tld = labels.last().let { if (it.startsWith("xn--")) runCatching { IDN.toUnicode(it) }.getOrDefault(it) else it }
        return labels.joinToString(".") { label ->
            val unicode = if (label.startsWith("xn--")) runCatching { IDN.toUnicode(label) }.getOrNull() else null
            if (unicode == null || unicode == label || !isSafeLabel(unicode, tld)) label else unicode
        }
    }

    private val latinLookalikes = mapOf(
        Character.UnicodeScript.CYRILLIC to "аысԁеԍһіюјӏорԗԛѕԝхуъьҽпгѵѡ",
        Character.UnicodeScript.GREEK to "αγεηικνορτυχω",
        Character.UnicodeScript.ARMENIAN to "ահոսւօցզ",
    )

    /** Scripts that may share a label (Japanese, Chinese, Korean, each with Latin), as in Chrome. */
    private val scriptMixes = listOf(
        setOf(Character.UnicodeScript.LATIN, Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA),
        setOf(Character.UnicodeScript.LATIN, Character.UnicodeScript.HAN, Character.UnicodeScript.BOPOMOFO),
        setOf(Character.UnicodeScript.LATIN, Character.UnicodeScript.HAN, Character.UnicodeScript.HANGUL),
    )

    private fun isSafeLabel(label: String, tld: String): Boolean {
        // Punycode that decodes to plain ASCII is a disguise.
        if (label.all { it.code < 0x80 }) return false
        val scripts = mutableSetOf<Character.UnicodeScript>()
        var i = 0
        while (i < label.length) {
            val cp = label.codePointAt(i)
            i += Character.charCount(cp)
            // Combining accents (on Latin letters) and invisible characters (zero-width joiners...).
            if (cp in 0x0300..0x036F || Character.getType(cp) == Character.FORMAT.toInt()) return false
            when (val script = Character.UnicodeScript.of(cp)) {
                // Digits and hyphens; anything else shared (slashes, dots, dashes look-alikes) is a symbol.
                Character.UnicodeScript.COMMON -> if (cp !in '0'.code..'9'.code && cp != '-'.code && cp != 0x30FC) return false
                Character.UnicodeScript.INHERITED -> {}
                else -> scripts += script
            }
        }
        if (scripts.size > 1 && scriptMixes.none { it.containsAll(scripts) }) return false
        val script = scripts.singleOrNull() ?: return true
        val lookalikes = latinLookalikes[script] ?: return true
        // Fine under a top-level domain in the same script (.рф), as in Chrome.
        if (tld.any { it.code >= 0x80 && Character.UnicodeScript.of(it.code) == script }) return true
        return !label.all { it in lookalikes || it in '0'..'9' || it == '-' }
    }

    /** Short, human address for the sidebar field (host + path for non-root pages). */
    fun displayUrl(url: String?): String {
        if (url.isNullOrEmpty() || url == NEW_TAB) return ""
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url
        if (uri.scheme != "http" && uri.scheme != "https") return url
        return displayHost(url)
    }

    /** The same page, whatever the scheme, "www." or a slash at the end. */
    fun sameAddress(a: String, b: String): Boolean {
        fun afterHost(url: String) = url.substringAfter("://").dropWhile { it != ':' && it != '/' }.trimEnd('/')
        return displayHost(a) == displayHost(b) && afterHost(a) == afterHost(b)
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
