package app.strata.browser.ui.customtab

import android.app.PendingIntent
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.IntentCompat
import androidx.core.os.BundleCompat
import app.strata.browser.BrowserActivity

/** How a Custom Tab is laid out: the whole window, or a sheet over the app that opened it. */
enum class SheetMode { FULL, BOTTOM, SIDE }

/** A button or menu item the calling app added; [intent] gets the page URL as data when sent. */
data class CustomTabAction(val label: String, val intent: PendingIntent, val icon: Bitmap? = null)

/**
 * What the app that opened a Custom Tab asked for (androidx.browser CustomTabsIntent extras).
 * Everything comes from another app, so it is read defensively and nothing in it is trusted.
 */
data class CustomTabConfig(
    val toolbarColor: Int? = null,
    val showTitle: Boolean = false,
    val showShare: Boolean = true,
    val closeIcon: Bitmap? = null,
    val actionButton: CustomTabAction? = null,
    val menuItems: List<CustomTabAction> = emptyList(),
    val mode: SheetMode = SheetMode.FULL,
    val heightPx: Int = 0,
    val widthPx: Int = 0,
    val sideAtStart: Boolean = false,
    val backgroundInteraction: Boolean = true,
    val sideBreakpointDp: Int = DEFAULT_SIDE_BREAKPOINT_DP,
) {
    val partial: Boolean get() = mode != SheetMode.FULL

    /** The layout for a screen this wide: only a wide one has room for a side sheet. */
    fun inWindow(widthDp: Int): CustomTabConfig = copy(
        mode = when {
            widthPx > 0 && widthDp >= sideBreakpointDp -> SheetMode.SIDE
            heightPx > 0 -> SheetMode.BOTTOM
            else -> SheetMode.FULL
        },
    )

    companion object {
        private const val DEFAULT_SIDE_BREAKPOINT_DP = 840

        /**
         * Custom Tabs are VIEW intents carrying a session extra (null for session-less ones). Not a pairing link from
         * Zen's "Connect another device" code (scanners open those as Custom Tabs too): that opens the sign-in.
         */
        fun isCustomTab(intent: Intent?): Boolean =
            intent?.action == Intent.ACTION_VIEW && intent.hasExtra(CustomTabsIntent.EXTRA_SESSION) &&
                !BrowserActivity.isPairingLink(intent.dataString.orEmpty())

        fun from(intent: Intent, resources: Resources): CustomTabConfig = runCatching {
            val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            val scheme = CustomTabsIntent.getColorSchemeParams(intent, if (dark) CustomTabsIntent.COLOR_SCHEME_DARK else CustomTabsIntent.COLOR_SCHEME_LIGHT)
            val action = IntentCompat.getParcelableExtra(intent, CustomTabsIntent.EXTRA_ACTION_BUTTON_BUNDLE, Bundle::class.java)?.let { b ->
                val pi = BundleCompat.getParcelable(b, CustomTabsIntent.KEY_PENDING_INTENT, PendingIntent::class.java) ?: return@let null
                CustomTabAction(
                    b.getString(CustomTabsIntent.KEY_DESCRIPTION).orEmpty().take(60), pi,
                    BundleCompat.getParcelable(b, CustomTabsIntent.KEY_ICON, Bitmap::class.java),
                )
            }
            val menu = IntentCompat.getParcelableArrayListExtra(intent, CustomTabsIntent.EXTRA_MENU_ITEMS, Bundle::class.java).orEmpty().mapNotNull { b ->
                val title = b.getString(CustomTabsIntent.KEY_MENU_ITEM_TITLE)?.take(60) ?: return@mapNotNull null
                val pi = BundleCompat.getParcelable(b, CustomTabsIntent.KEY_PENDING_INTENT, PendingIntent::class.java) ?: return@mapNotNull null
                CustomTabAction(title, pi)
            }.take(5)
            val height = intent.getIntExtra(CustomTabsIntent.EXTRA_INITIAL_ACTIVITY_HEIGHT_PX, 0)
            val width = intent.getIntExtra(CustomTabsIntent.EXTRA_INITIAL_ACTIVITY_WIDTH_PX, 0)
            CustomTabConfig(
                toolbarColor = scheme.toolbarColor,
                showTitle = intent.getIntExtra(CustomTabsIntent.EXTRA_TITLE_VISIBILITY_STATE, CustomTabsIntent.NO_TITLE) == CustomTabsIntent.SHOW_PAGE_TITLE,
                showShare = intent.getIntExtra(CustomTabsIntent.EXTRA_SHARE_STATE, CustomTabsIntent.SHARE_STATE_DEFAULT) != CustomTabsIntent.SHARE_STATE_OFF,
                closeIcon = IntentCompat.getParcelableExtra(intent, CustomTabsIntent.EXTRA_CLOSE_BUTTON_ICON, Bitmap::class.java),
                actionButton = action,
                menuItems = menu,
                heightPx = height,
                widthPx = width,
                sideAtStart = intent.getIntExtra(CustomTabsIntent.EXTRA_ACTIVITY_SIDE_SHEET_POSITION, CustomTabsIntent.ACTIVITY_SIDE_SHEET_POSITION_DEFAULT) ==
                    CustomTabsIntent.ACTIVITY_SIDE_SHEET_POSITION_START,
                backgroundInteraction = !intent.getBooleanExtra(CustomTabsIntent.EXTRA_DISABLE_BACKGROUND_INTERACTION, false),
                sideBreakpointDp = intent.getIntExtra(CustomTabsIntent.EXTRA_ACTIVITY_SIDE_SHEET_BREAKPOINT_DP, DEFAULT_SIDE_BREAKPOINT_DP),
            ).inWindow(resources.configuration.screenWidthDp)
        }.getOrDefault(CustomTabConfig())
    }
}
