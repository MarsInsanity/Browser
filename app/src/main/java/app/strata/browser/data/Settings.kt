package app.strata.browser.data

import android.content.Context
import app.strata.browser.model.BlockingLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable enum class DesktopMode { AUTO, ALWAYS, NEVER }
@Serializable enum class SidebarEdge { LEFT, RIGHT }
@Serializable enum class ThemeMode { SYSTEM, LIGHT, DARK }
@Serializable enum class TabShape { ROUNDED, PILL, SQUARE }
@Serializable enum class PinLayout { GRID, ROW, LIST }
@Serializable enum class AddressColor { NEUTRAL, ACCENT }
@Serializable enum class AddressStyle { TWO_LINES, ONE_LINE, SITE_ONLY }
@Serializable enum class SelectedTabStyle { WHITE, MATERIAL }
@Serializable enum class SpaceIconStyle { ICONS, DOTS }

@Serializable
data class SearchEngine(val id: String, val name: String, val template: String, val suggest: String? = null)

object SearchEngines {
    val builtIn = listOf(
        SearchEngine("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q=%s", "https://duckduckgo.com/ac/?type=list&q=%s"),
        SearchEngine("google", "Google", "https://www.google.com/search?q=%s", "https://suggestqueries.google.com/complete/search?client=firefox&q=%s"),
        SearchEngine("bing", "Bing", "https://www.bing.com/search?q=%s", "https://api.bing.com/osjson.aspx?query=%s"),
        SearchEngine("brave", "Brave Search", "https://search.brave.com/search?q=%s", "https://search.brave.com/api/suggest?q=%s"),
        SearchEngine("startpage", "Startpage", "https://www.startpage.com/do/search?q=%s"),
        SearchEngine("ecosia", "Ecosia", "https://www.ecosia.org/search?q=%s", "https://ac.ecosia.org/autocomplete?type=list&q=%s"),
        SearchEngine("kagi", "Kagi", "https://kagi.com/search?q=%s", "https://kagi.com/api/autosuggest?q=%s"),
        SearchEngine("perplexity", "Perplexity", "https://www.perplexity.ai/search?q=%s"),
        SearchEngine("wikipedia", "Wikipedia", "https://en.wikipedia.org/w/index.php?search=%s"),
    )

    fun byId(id: String?, custom: List<SearchEngine>): SearchEngine =
        (builtIn + custom).firstOrNull { it.id == id } ?: builtIn.first()
}

@Serializable
data class AppSettings(
    // Search
    val searchEngine: String = "duckduckgo",
    /** Search engine of private browsing (Crest: DuckDuckGo). */
    val privateSearchEngine: String = "duckduckgo",
    /** Private browsing needs the fingerprint, face or screen lock again each time Strata comes back (as a locked Space). */
    val lockPrivate: Boolean = false,
    val customEngines: List<SearchEngine> = emptyList(),
    val searchSuggestions: Boolean = false,
    // Privacy & blocking
    val blocking: BlockingLevel = BlockingLevel.BALANCED,
    val customFilters: String = "",
    val extraLists: List<String> = emptyList(),
    /** HTTPS-First: http:// addresses open over HTTPS, and a site that only works over HTTP asks first. */
    val httpsUpgrade: Boolean = true,
    val stripTrackingParams: Boolean = true,
    val doNotTrack: Boolean = false,
    val safeBrowsing: Boolean = true,
    val thirdPartyCookies: Boolean = false,
    /** Tidy: a button over the open tabs files loose tabs into folders by topic, on the device. */
    val tidy: Boolean = false,
    // Pages
    val desktopMode: DesktopMode = DesktopMode.AUTO,
    val defaultZoom: Int = 100,
    val forceDarkPages: Boolean = false,
    val autoplay: Boolean = true,
    /** Media keeps playing when its page is hidden (other tab or Space, app in the background). */
    val backgroundPlayback: Boolean = true,
    val linkStatus: Boolean = true,
    /** Reader's text size (px) and font: serif or sans-serif. */
    val readerFontSize: Int = 19,
    val readerSerif: Boolean = true,
    val remoteDebugging: Boolean = false,
    /** Report the current Chrome stable version even when the installed WebView lags behind. */
    val followChromeStable: Boolean = true,
    val javascript: Boolean = true,
    // Appearance (defaults follow the Crest design tokens)
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val sidebarEdge: SidebarEdge = SidebarEdge.LEFT,
    val sidebarWidthDp: Int = 240,
    /** Window border around the page card, 0..10 dp; 0 = borderless. */
    val borderDp: Int = 8,
    val cornerRadius: Int = 10,
    val tabScale: Float = 1f,
    val spacing: Float = 1f,
    val pinLayout: PinLayout = PinLayout.GRID,
    val stretchPins: Boolean = false,
    val selectedTabStyle: SelectedTabStyle = SelectedTabStyle.WHITE,
    val selectedTabOpacity: Float = 0.8f,
    val accentOutlineSelected: Boolean = false,
    val websiteColorsForPins: Boolean = true,
    val dimUnloadedTabs: Boolean = true,
    val addressStyle: AddressStyle = AddressStyle.TWO_LINES,
    val addressFill: Float = 0f,
    /** A Copy URL button in the sidebar's address field (Appearance › Address field). */
    val copyUrlButton: Boolean = false,
    val spaceIconStyle: SpaceIconStyle = SpaceIconStyle.ICONS,
    val animateSpacePages: Boolean = true,
    val followSpaceAccent: Boolean = true,
    val customAccent: Long? = null,
    val showFolderCounts: Boolean = true,
    val compactLayout: Boolean = false,
    val showNowPlaying: Boolean = true,
    // Tabs & archive
    /** Archive current tabs after this many hours of inactivity; 0 disables cleanup. */
    val archiveAfterHours: Int = 12,
    /** Keep archived tabs for this many days; 0 keeps them forever. */
    val archiveRetentionDays: Int = 0,
    val maxLiveTabs: Int = 0,
    val newTabsAtTop: Boolean = true,
    val openExternalInSpace: String? = null,
    // Input
    val swipeNavigation: Boolean = true,
    val trackpadSwipeNavigation: Boolean = true,
    val pullToRefresh: Boolean = true,
    // Peek
    val peekOnLongPress: Boolean = true,
    val peekCrossSiteFromPinned: Boolean = true,
    val switchToNewLinkTabs: Boolean = false,
    // Startup
    /** False: Startup > Start on new tab (each window opens on the Start Page once per app start). */
    val restoreSession: Boolean = true,
    val gettingStartedShown: Boolean = false,
) {
    /** Settings → Appearance → Reset: the defaults for that page's rows only, everything else kept. */
    fun withDefaultAppearance(): AppSettings {
        val d = AppSettings()
        return copy(
            sidebarEdge = d.sidebarEdge, sidebarWidthDp = d.sidebarWidthDp, borderDp = d.borderDp,
            followSpaceAccent = d.followSpaceAccent, customAccent = d.customAccent, animateSpacePages = d.animateSpacePages,
            spaceIconStyle = d.spaceIconStyle, defaultZoom = d.defaultZoom, cornerRadius = d.cornerRadius, tabScale = d.tabScale,
            spacing = d.spacing, pinLayout = d.pinLayout, stretchPins = d.stretchPins, selectedTabStyle = d.selectedTabStyle,
            selectedTabOpacity = d.selectedTabOpacity, accentOutlineSelected = d.accentOutlineSelected,
            websiteColorsForPins = d.websiteColorsForPins, dimUnloadedTabs = d.dimUnloadedTabs, addressStyle = d.addressStyle,
            addressFill = d.addressFill, copyUrlButton = d.copyUrlButton, showFolderCounts = d.showFolderCounts,
        )
    }
}

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("strata_settings", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private val _state = MutableStateFlow(
        prefs.getString(KEY, null)?.let { runCatching { json.decodeFromString(AppSettings.serializer(), it) }.getOrNull() } ?: AppSettings(),
    )
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val current: AppSettings get() = _state.value

    fun update(transform: (AppSettings) -> AppSettings) {
        _state.update(transform)
        prefs.edit().putString(KEY, json.encodeToString(AppSettings.serializer(), _state.value)).apply()
    }

    fun searchEngine(spaceOverride: String? = null): SearchEngine =
        SearchEngines.byId(spaceOverride ?: current.searchEngine, current.customEngines)

    /** The engine a Space searches with: its own choice, or the private browsing engine. */
    fun searchEngineFor(space: app.strata.browser.model.Space): SearchEngine =
        if (space.isPrivate) SearchEngines.byId(current.privateSearchEngine, current.customEngines)
        else searchEngine(space.settings.searchEngine)

    private companion object {
        const val KEY = "settings_v1"
    }
}
