package app.strata.browser.engine

import android.content.Context
import android.os.Build
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * Builds Chrome-equivalent user agents from the installed WebView's version. The WebView marker
 * ("; wv") and the legacy "Version/4.0" token are removed so sites treat the app like Chrome;
 * desktop mode reports Linux x86_64 exactly like Chrome's "Request desktop site".
 */
object UserAgents {
    private var base: String? = null
    private var chromeFull: String = "131.0.0.0"

    fun init(context: Context) {
        if (base != null) return
        val ua = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault(
            "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        )
        base = ua
        Regex("Chrome/([\\d.]+)").find(ua)?.groupValues?.get(1)?.let { chromeFull = it }
    }

    private val major get() = chromeFull.substringBefore('.')

    fun mobile(): String =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Mobile Safari/537.36"

    fun tablet(): String =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"

    fun desktop(): String =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"

    fun apply(view: WebView, desktop: Boolean, compact: Boolean) {
        val ua = when {
            desktop -> desktop()
            compact -> mobile()
            else -> tablet()
        }
        if (view.settings.userAgentString != ua) view.settings.userAgentString = ua
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            runCatching {
                val brands = listOf(
                    UserAgentMetadata.BrandVersion.Builder().setBrand("Chromium").setMajorVersion(major).setFullVersion(chromeFull).build(),
                    UserAgentMetadata.BrandVersion.Builder().setBrand("Not_A Brand").setMajorVersion("24").setFullVersion("24.0.0.0").build(),
                )
                val builder = UserAgentMetadata.Builder()
                    .setBrandVersionList(brands)
                    .setFullVersion(chromeFull)
                    .setMobile(!desktop && compact)
                if (desktop) {
                    builder.setPlatform("Linux").setPlatformVersion("").setArchitecture("x86").setModel("").setBitness(64)
                } else {
                    builder.setPlatform("Android").setPlatformVersion(Build.VERSION.RELEASE).setModel("")
                }
                if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)) {
                    builder.setFormFactors(
                        listOf(
                            when {
                                desktop -> UserAgentMetadata.FORM_FACTOR_DESKTOP
                                compact -> UserAgentMetadata.FORM_FACTOR_MOBILE
                                else -> UserAgentMetadata.FORM_FACTOR_TABLET
                            },
                        ),
                    )
                }
                WebSettingsCompat.setUserAgentMetadata(view.settings, builder.build())
            }
        }
    }
}
