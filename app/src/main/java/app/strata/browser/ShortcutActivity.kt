package app.strata.browser

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log

/**
 * Target of the launcher's app shortcuts (New Tab, New Window, Private Browsing).
 *
 * Android always starts a static shortcut with FLAG_ACTIVITY_CLEAR_TASK, which would destroy the
 * open browser window if the shortcut pointed at it. This activity lives in a task of its own
 * (empty affinity, no UI) and hands the action to the right window before finishing.
 */
class ShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as StrataApp
        val intent = when (val action = intent.action) {
            BrowserActivity.ACTION_NEW_WINDOW -> {
                val state = app.store.current
                val main = getSharedPreferences("strata_windows", MODE_PRIVATE).getString("main", null)?.let { state.window(it) }
                val space = (main ?: state.windows.firstOrNull())?.spaceId?.takeIf { state.space(it)?.isPrivate == false }
                // A retried window launch (see BrowserActivity.onMisdeliveredWindow) keeps its window and extras.
                // Only Strata's own: other apps can start this activity too.
                val existing = intent.getStringExtra(BrowserActivity.EXTRA_WINDOW)
                    ?.takeIf { intent.getStringExtra(BrowserActivity.EXTRA_TOKEN) == BrowserActivity.TOKEN }
                // Every window open: the main window says so. Reusing a slot in use would start a second
                // task of that window's affinity, and some systems (HyperOS) then drop one of them.
                if (BrowserActivity.windowSlot(this, app) == null) Intent(this, BrowserActivity::class.java).setAction(action)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                else if (existing != null) BrowserActivity.windowIntent(this, app, space, windowId = existing).putExtras(intent)
                else BrowserActivity.windowIntent(this, app, space).putExtra(BrowserActivity.EXTRA_NEW, true)
            }
            BrowserActivity.ACTION_NEW_TAB, BrowserActivity.ACTION_PRIVATE -> Intent(this, BrowserActivity::class.java)
                .setAction(action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            else -> null
        }
        intent?.let { runCatching { startActivity(it) }.onFailure { e -> Log.w("ShortcutActivity", "launch", e) } }
        finish()
    }
}
