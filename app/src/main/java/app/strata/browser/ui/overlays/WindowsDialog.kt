package app.strata.browser.ui.overlays

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.strata.browser.model.SessionState
import app.strata.browser.model.WindowState
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ChromeButton
import app.strata.browser.ui.components.SpaceIcon

/**
 * All Windows: every open window (switch to it) and recently closed ones (reopen them), like
 * Chrome's Manage windows. Windows the system hid or dropped can always be found here.
 */
@Composable
fun WindowsDialog(c: WindowController) {
    if (!c.windowsDialog) return
    val state by c.store.state.collectAsState()
    val open = state.windows.filter { it.closedAt == null && !it.customTab }.sortedBy { if (it.id == c.windowId) 0 else 1 }
    val closed = state.windows.filter { it.closedAt != null && !it.customTab }.sortedByDescending { it.closedAt }
    val dismiss = { c.windowsDialog = false }
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 6.dp, modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth()) {
            Column(Modifier.padding(top = 20.dp, bottom = 10.dp)) {
                Text("Windows", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 24.dp))
                Spacer(Modifier.padding(top = 8.dp))
                LazyColumn(Modifier.heightIn(max = 460.dp)) {
                    items(open, key = { it.id }) { w ->
                        val current = w.id == c.windowId
                        WindowRow(
                            c, state, w, if (current) "This window" else "Open",
                            onOpen = { dismiss(); if (!current) c.activity?.switchToWindow(w.id) },
                            onClose = if (current) null else ({ c.activity?.closeWindow(w.id) }),
                        )
                    }
                    if (closed.isNotEmpty()) {
                        item(key = "closed-header") {
                            Text(
                                "RECENTLY CLOSED", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 24.dp, top = 14.dp, bottom = 4.dp),
                            )
                        }
                        items(closed, key = { it.id }) { w ->
                            val ago = DateUtils.getRelativeTimeSpanString(w.closedAt ?: 0, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
                            WindowRow(
                                c, state, w, "Closed $ago",
                                onOpen = { dismiss(); c.activity?.switchToWindow(w.id) },
                                // The launcher opens the main window again, so it isn't forgotten.
                                onClose = if (c.activity?.isMainWindow(w.id) == true) null else ({ c.store.removeWindow(w.id) }),
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { dismiss(); c.newWindow() }) { Text("New Window") }
                    TextButton(onClick = dismiss) { Text("Done") }
                }
            }
        }
    }
}

@Composable
private fun WindowRow(c: WindowController, state: SessionState, w: WindowState, status: String, onOpen: () -> Unit, onClose: (() -> Unit)?) {
    val space = state.space(w.spaceId)
    val title = when {
        !c.hidesPagesOf(space, state) -> w.selectedTabs[w.spaceId]?.let { state.tab(it)?.displayTitle }?.takeIf { it.isNotBlank() } ?: "Start Page"
        space?.isPrivate == true -> "Private window"
        else -> "Locked window"
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp).clip(RoundedCornerShape(14.dp)).clickable(onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SpaceIcon(space?.icon.orEmpty(), space?.name ?: "?", 28.dp, MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(space?.name, status).joinToString(" · "), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        if (onClose != null) ChromeButton(Icons.Rounded.Close, "Close window", onClose, size = 36.dp, iconSize = 18.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
