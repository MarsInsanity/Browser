package app.strata.browser.ui.sync

import androidx.compose.runtime.Composable
import app.strata.browser.ui.WindowController

/** Mozilla account / Zen sync sign-in and status. Filled in by the sync integration. */
@Composable
fun SyncDialog(c: WindowController) {
    if (!c.syncDialog) return
    c.syncDialog = false
}
