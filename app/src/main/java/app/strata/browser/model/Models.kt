package app.strata.browser.model

import kotlinx.serialization.Serializable
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()

/** Content blocking strength, settable globally and per Space. */
@Serializable
enum class BlockingLevel { OFF, BALANCED, STRICT }

/**
 * Where a tab lives in the sidebar.
 * - [PIN]: favicon tile in the grid at the top of a Space ("everyday sites").
 * - [SAVED]: kept in the sidebar (optionally inside folders) and remembers a home URL.
 * - [TEMP]: a current tab; closing or cleanup moves it to the Archive.
 */
@Serializable
enum class TabKind { PIN, SAVED, TEMP }

@Serializable
data class SpaceTheme(
    /** One to three ARGB stops; more than one renders as a gradient. */
    val background: List<Long>,
    val accent: List<Long>,
    /** 0..1 grain/texture strength applied over the sidebar background. */
    val texture: Float = 0f,
    /** Id of the built-in color set this theme came from, null when custom. */
    val paletteId: String? = null,
    /** Sidebar pattern id (see Patterns), null for none. */
    val pattern: String? = null,
    /** Gradient angle in degrees (90 = top to bottom). */
    val angle: Float = 90f,
    /** 0..1 dark/light overlay that keeps sidebar text readable. */
    val readabilityFade: Float = 0f,
    /** null = automatic (contrast based), true = light text, false = dark text. */
    val lightText: Boolean? = null,
)

@Serializable
data class SpaceSettings(
    val blocking: BlockingLevel? = null,
    val searchEngine: String? = null,
    val desktopMode: Boolean? = null,
    /** Open these hosts in this Space when links arrive from other apps. */
    val routedHosts: List<String> = emptyList(),
    val lockWithBiometrics: Boolean = false,
    /** Archive current tabs after this many hours of inactivity; 0 = never. */
    val cleanupHours: Int = 12,
    /** Days to keep history and archived tabs; 0 = forever. */
    val retentionDays: Int = 0,
)

@Serializable
data class Space(
    val id: String = newId(),
    val name: String,
    /** An emoji, or a symbol key prefixed with "sym:". */
    val icon: String = "",
    val theme: SpaceTheme,
    /**
     * Website storage partition (cookies, local storage, cache, permissions, history).
     * Sub-Spaces share one value; a plain Space uses its own id.
     */
    val storageId: String = id,
    val isPrivate: Boolean = false,
    val settings: SpaceSettings = SpaceSettings(),
    val order: Double = 0.0,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class Tab(
    val id: String = newId(),
    val spaceId: String,
    val kind: TabKind = TabKind.TEMP,
    val url: String,
    val title: String = "",
    /** Home URL for pins and saved tabs; "Back to home" returns here. */
    val homeUrl: String? = null,
    val customTitle: String? = null,
    val folderId: String? = null,
    val order: Double = 0.0,
    val keepLoaded: Boolean = false,
    val splitGroupId: String? = null,
    val openerId: String? = null,
    val zoom: Int? = null,
    val lastActiveAt: Long = System.currentTimeMillis(),
    val createdAt: Long = System.currentTimeMillis(),
    /** A page of an in-app browser view (Custom Tab) opened by another app: not listed anywhere. */
    val hidden: Boolean = false,
) {
    val displayTitle: String get() = customTitle?.takeIf { it.isNotBlank() } ?: title.ifBlank { url }
}

@Serializable
data class Folder(
    val id: String = newId(),
    val spaceId: String,
    val parentId: String? = null,
    val name: String,
    /** Saved folders live above the divider; current folders group open tabs below it. */
    val saved: Boolean = true,
    val order: Double = 0.0,
    val expanded: Boolean = true,
    val color: Long? = null,
    val icon: String? = null,
    /** Made by Tidy: a later Tidy may add tabs to it (never to a folder the user made). */
    val tidy: Boolean = false,
)

@Serializable
data class SplitGroup(
    val id: String = newId(),
    val spaceId: String,
    /** Two to four tabs, in reading order (left to right, then top to bottom). */
    val tabIds: List<String>,
    /** Relative pane sizes along the split (widths side by side, heights top to bottom), same length as [tabIds]. */
    val weights: List<Float> = List(tabIds.size) { 1f },
    val focusedTabId: String? = tabIds.firstOrNull(),
    val layout: SplitLayout = SplitLayout.COLUMNS,
    /** Grid: the top row's share of the height. */
    val rowSplit: Float = 0.5f,
    /** Grid: the left pane's share of each row's width (top row, bottom row). */
    val colSplits: List<Float> = listOf(0.5f, 0.5f),
    /**
     * The arrangement (panes side by side or stacked, nested). Null in groups saved before it existed:
     * [arrangement] builds one from [layout], [weights], [rowSplit] and [colSplits].
     */
    val tree: SplitNode? = null,
)

/** How a Split View arranges its panes (Zen's "vsep", "hsep" and "grid"). */
@Serializable
enum class SplitLayout { COLUMNS, ROWS, GRID }

@Serializable
data class WindowState(
    val id: String = newId(),
    val spaceId: String? = null,
    /** Selected tab per Space, so switching Spaces returns to where you were. */
    val selectedTabs: Map<String, String> = emptyMap(),
    val sidebarVisible: Boolean = true,
    val isBlank: Boolean = false,
    /** Space shown before entering private browsing, restored on leaving. */
    val beforePrivateSpaceId: String? = null,
    /** When the window was closed; closed windows can be reopened from All Windows. */
    val closedAt: Long? = null,
    /** An in-app browser view (Custom Tab) opened by another app. */
    val customTab: Boolean = false,
)

@Serializable
data class SessionState(
    val version: Int = 1,
    val spaces: List<Space> = emptyList(),
    val tabs: List<Tab> = emptyList(),
    val folders: List<Folder> = emptyList(),
    val splits: List<SplitGroup> = emptyList(),
    val windows: List<WindowState> = emptyList(),
    val onboarded: Boolean = false,
) {
    fun space(id: String?): Space? = spaces.firstOrNull { it.id == id }
    fun tab(id: String?): Tab? = if (id == null) null else tabs.firstOrNull { it.id == id }
    fun folder(id: String?): Folder? = folders.firstOrNull { it.id == id }
    fun window(id: String): WindowState? = windows.firstOrNull { it.id == id }
    fun split(id: String?): SplitGroup? = if (id == null) null else splits.firstOrNull { it.id == id }
    fun tabsIn(spaceId: String): List<Tab> = tabs.filter { it.spaceId == spaceId && !it.hidden }
    fun orderedSpaces(): List<Space> = spaces.sortedBy { it.order }
}
