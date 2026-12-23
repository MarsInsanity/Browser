package app.strata.browser.engine

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.strata.browser.model.Space
import app.strata.browser.util.Urls

/**
 * Maps a Space's storage id to an isolated WebView profile (cookies, local storage, cache,
 * service workers, permissions). Sub-Spaces share a storage id and therefore a profile.
 * Requires WebView with MULTI_PROFILE; on older WebViews every Space shares the default profile.
 */
object Profiles {
    val supported: Boolean by lazy { runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false) }

    fun nameFor(space: Space): String = if (space.storageId == DEFAULT_SPACE_STORAGE) Profile.DEFAULT_PROFILE_NAME else "space-${space.storageId}"

    fun apply(view: WebView, space: Space) {
        if (!supported) return
        val name = nameFor(space)
        runCatching {
            ProfileStore.getInstance().getOrCreateProfile(name)
            WebViewCompat.setProfile(view, name)
        }.onFailure { Log.w("Profiles", "setProfile failed", it) }
    }

    fun profile(space: Space): Profile? =
        if (!supported) null else runCatching { ProfileStore.getInstance().getOrCreateProfile(nameFor(space)) }.getOrNull()

    fun cookieManager(space: Space): CookieManager = profile(space)?.cookieManager ?: CookieManager.getInstance()
    fun webStorage(space: Space): WebStorage = profile(space)?.webStorage ?: WebStorage.getInstance()

    /** Deletes a profile's data; only succeeds when no WebView is using it. */
    fun delete(space: Space): Boolean {
        if (!supported) return false
        val name = nameFor(space)
        if (name == Profile.DEFAULT_PROFILE_NAME) return false
        return runCatching { ProfileStore.getInstance().deleteProfile(name) }.getOrDefault(false)
    }

    /** Whether [space]'s own profile was ever made; asking doesn't make one. */
    fun exists(space: Space): Boolean = supported && runCatching { nameFor(space) in ProfileStore.getInstance().allProfileNames }.getOrDefault(false)

    /**
     * The profile of a deleted Space: WebView can't delete one used since Strata started, so its name is
     * kept and the profile goes at the next start ([purgeDeleted]).
     */
    fun deleteAtNextStart(context: Context, space: Space) {
        val name = nameFor(space)
        if (!supported || name == Profile.DEFAULT_PROFILE_NAME) return
        val prefs = context.getSharedPreferences(DELETED, Context.MODE_PRIVATE)
        prefs.edit().putStringSet(DELETED, prefs.getStringSet(DELETED, null).orEmpty() + name).apply()
    }

    /** At start, before any page: removes the profiles of Spaces deleted earlier, exactly those, and forgets them once gone. */
    fun purgeDeleted(context: Context, spaces: List<Space>) {
        val prefs = context.getSharedPreferences(DELETED, Context.MODE_PRIVATE)
        val names = prefs.getStringSet(DELETED, null).orEmpty()
        if (!supported || names.isEmpty()) return
        val left = deletable(names, spaces).filter { name ->
            // In use after all (it throws then): at the next start.
            runCatching { ProfileStore.getInstance().deleteProfile(name) }.isFailure
        }
        prefs.edit().putStringSet(DELETED, left.toSet()).apply()
    }

    /** The recorded [names] no Space uses (one may have come back, from sync). */
    internal fun deletable(names: Set<String>, spaces: List<Space>): Set<String> =
        names - spaces.map { nameFor(it) }.toSet() - Profile.DEFAULT_PROFILE_NAME

    /** Removes leftovers of private Spaces from a previous run. */
    fun purgePrivate(liveStorageIds: Set<String>) {
        if (!supported) return
        runCatching {
            val store = ProfileStore.getInstance()
            for (name in store.allProfileNames) {
                if (name.startsWith("space-private-") && name.removePrefix("space-") !in liveStorageIds) store.deleteProfile(name)
            }
        }
    }

    /** Everything sites stored in [space]'s profile: sign-ins, storage, service workers and caches (main thread). */
    fun clearData(space: Space) {
        runCatching {
            if (canDeleteAll) WebStorageCompat.deleteBrowsingData(webStorage(space)) {}
            else {
                // An older WebView: its service workers and caches can't be reached.
                cookieManager(space).removeAllCookies(null)
                webStorage(space).deleteAllData()
            }
        }
    }

    private val canDeleteAll: Boolean get() = runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA) }.getOrDefault(false)

    /**
     * Clears everything the whole site of [url] stored (example.com and all its subdomains), then calls [done]
     * with the site's name. False when this WebView can't: [expireCookies] is what's left then.
     */
    fun clearSite(space: Space, url: String, done: (site: String) -> Unit): Boolean = canDeleteAll && runCatching {
        // WebView names the site as it starts, before the callback.
        var site = Urls.host(url).orEmpty()
        site = WebStorageCompat.deleteBrowsingDataForSite(webStorage(space), url) { done(site) }
    }.isSuccess

    /** Expires the cookies sent to the page at [url], on an older WebView. */
    fun expireCookies(cookies: CookieManager, url: String) {
        val host = Urls.host(url) ?: return
        // Without them Chromium refuses the line for a __Secure-, __Host- or __Http- cookie, and the cookie stays.
        val secure = if (url.startsWith("https:")) "; Secure; HttpOnly" else ""
        cookies.getCookie(url)?.split(';')?.map { it.substringBefore('=').trim() }?.forEach { name ->
            for (domain in listOfNotNull(host, ".$host", Urls.baseDomain(host)?.let { ".$it" })) {
                cookies.setCookie(url, "$name=; Max-Age=0; Domain=$domain; Path=/$secure")
            }
            cookies.setCookie(url, "$name=; Max-Age=0; Path=/$secure")
        }
        cookies.flush()
    }

    const val DEFAULT_SPACE_STORAGE = "__default__"
    private const val DELETED = "strata_deleted_profiles"
}
