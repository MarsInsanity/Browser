package app.strata.browser.engine

import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.strata.browser.model.Space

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

    fun clearData(space: Space) {
        runCatching {
            cookieManager(space).removeAllCookies(null)
            webStorage(space).deleteAllData()
        }
    }

    const val DEFAULT_SPACE_STORAGE = "__default__"
}
