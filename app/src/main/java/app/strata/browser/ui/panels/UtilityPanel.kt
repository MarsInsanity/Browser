package app.strata.browser.ui.panels

import android.app.DownloadManager
import android.content.Intent
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.data.ArchivedTab
import app.strata.browser.data.HistoryItem
import app.strata.browser.engine.DownloadItem
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.Utility
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ChromeButton
import app.strata.browser.ui.components.ConfirmDialog
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.components.sharedClearNote
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.util.Urls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun UtilityPanel(c: WindowController, utility: Utility, modifier: Modifier = Modifier) {
    val colors = LocalSpaceColors.current
    var query by remember(utility) { mutableStateOf("") }
    val account by c.app.sync.account.collectAsState()
    val devices by c.app.sync.remoteClients.collectAsState()
    Column(modifier) {
        Text(
            utility.title,
            fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.padding(start = 18.dp, bottom = 6.dp),
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(20.dp)).background(colors.content.copy(alpha = 0.08f)).padding(3.dp),
            ) {
                for (u in Utility.entries) {
                    val selected = u == utility
                    Box(
                        Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(17.dp))
                            .background(if (selected) colors.content.copy(alpha = 0.16f) else Color.Transparent)
                            .browserClickable({ c.utility = u }, label = u.title, selected = selected),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            when (u) {
                                Utility.ARCHIVE -> Icons.Rounded.Inventory2
                                Utility.HISTORY -> Icons.Rounded.History
                                Utility.DOWNLOADS -> Icons.Rounded.Download
                                Utility.DEVICES -> Icons.Rounded.Devices
                            },
                            null, Modifier.size(18.dp), tint = if (selected) colors.content else colors.contentSecondary,
                        )
                    }
                }
            }
            ChromeButton(Icons.Rounded.Close, "Close", { c.utility = null })
        }
        // Signed out, or before the first sync, Other Devices lists nothing to search.
        if (utility != Utility.DEVICES || (account != null && devices.isNotEmpty())) Row(
            Modifier.padding(8.dp).fillMaxWidth().height(40.dp).clip(RoundedCornerShape(12.dp)).background(colors.content.copy(alpha = 0.08f)).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Search, null, Modifier.size(16.dp), tint = colors.contentSecondary)
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                query, { query = it }, singleLine = true,
                textStyle = TextStyle(color = colors.content, fontSize = 14.sp), cursorBrush = SolidColor(colors.accentOn(colors.base, colors.content)),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    if (query.isEmpty()) Text("Search ${utility.name.lowercase().replaceFirstChar { it.uppercase() }}…", color = colors.contentSecondary, fontSize = 14.sp)
                    inner()
                },
            )
        }
        when (utility) {
            Utility.ARCHIVE -> ArchiveList(c, query)
            Utility.HISTORY -> HistoryList(c, query)
            Utility.DOWNLOADS -> DownloadList(c, query)
            Utility.DEVICES -> app.strata.browser.ui.sync.DevicesList(c, query)
        }
    }
}

private val Utility.title: String get() = when (this) {
    Utility.ARCHIVE -> "Archive"; Utility.HISTORY -> "History"; Utility.DOWNLOADS -> "Downloads"; Utility.DEVICES -> "Other Devices"
}

@Composable
internal fun EmptyState(title: String, body: String) {
    val colors = LocalSpaceColors.current
    Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Spacer(Modifier.height(6.dp))
        Text(body, fontSize = 13.sp, color = colors.contentSecondary, textAlign = TextAlign.Center)
    }
}

/** A list's rows, the search they answer and how many rows were asked for at most. */
private class Found<T>(val query: String = "", val limit: Int = 0, val rows: List<T> = emptyList())

/** History and the Archive are read this many rows at a time, and further back near the end of what is shown. */
private const val FIRST_ROWS = 300

/** In one of the last rows of a list cut at its limit: asks for twice as many. */
@Composable
private fun ReadFurtherBack(found: Found<*>, setLimit: (Int) -> Unit) {
    LaunchedEffect(found) { if (found.rows.size >= found.limit) setLimit(found.limit * 2) }
}

@Composable
private fun ArchiveList(c: WindowController, query: String) {
    val space = c.currentSpace()
    var confirmClear by remember { mutableStateOf(false) }
    val version by c.app.history.archiveVersion.collectAsState()
    var limit by remember(space.id, query) { mutableIntStateOf(FIRST_ROWS) }
    val found by produceState(Found<ArchivedTab>(), space.id, query, version, limit) {
        value = Found(query, limit, withContext(Dispatchers.IO) { c.app.history.archived(space.id, query.ifBlank { null }, limit) })
    }
    val items = found.rows
    if (items.isEmpty()) {
        EmptyState(if (query.isBlank()) "No Archived Tabs" else "No matches", if (query.isBlank()) "Closed and automatically cleaned tabs from this Space appear here." else "No archived tabs in this Space match “$query”.")
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        val headings = TimeSections()
        var last: String? = null
        for ((i, item) in items.withIndex()) {
            val section = headings.of(item.closedAt)
            if (section.id != last) {
                last = section.id
                item(key = "h:${section.id}") { TimeHeader(section) }
            }
            item(key = item.id) {
                if (i >= items.size - 40) ReadFurtherBack(found) { limit = it }
                Row2(item.url, item.title.ifBlank { item.url }, DateUtils.getRelativeTimeSpanString(item.closedAt).toString(),
                    onClick = { c.restoreArchived(item.id) },
                    trailing = { ChromeButton(Icons.Rounded.Close, "Remove", { c.app.history.removeArchived(item.id) }, size = 32.dp, iconSize = 14.dp) })
            }
        }
        item(key = "clear") {
            ClearAction("Clear Archive…") { confirmClear = true }
        }
    }
    if (confirmClear) {
        app.strata.browser.ui.sidebar.KeepSidebar(c)
        ConfirmDialog(
            "Clear the Archive of ${space.name}?", "Every archived tab of this Space is deleted. This can't be undone.",
            confirm = "Clear", danger = true,
            onConfirm = { c.app.history.clearArchive(space.id) },
            onDismiss = { confirmClear = false },
        )
    }
}

@Composable
private fun HistoryList(c: WindowController, query: String) {
    val space = c.currentSpace()
    var confirmClear by remember { mutableStateOf(false) }
    val version by c.app.history.historyVersion.collectAsState()
    // The rows come with the search they answer. When the field is cleared, that search's rows are still here for
    // a frame, ranked by visits rather than by date: with headings, a day came up twice and crashed the list.
    var limit by remember(space.id, query) { mutableIntStateOf(FIRST_ROWS) }
    val found by produceState(Found<HistoryItem>(), space.storageId, query, version, limit) {
        delay(if (query.isBlank()) 0 else 120)
        value = Found(query, limit, withContext(Dispatchers.IO) { c.app.history.recent(space.storageId, limit, query = query.ifBlank { null }) })
    }
    val items = found.rows
    val dated = found.query.isBlank()
    if (space.isPrivate) { EmptyState("Private Browsing", "History isn't saved in private browsing."); return }
    if (items.isEmpty()) {
        EmptyState(if (dated) "No History" else "No matches", if (dated) "Completed visits from this Space appear here and remain separate from every other Space." else "No history in this Space matches “${found.query}”.")
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        val headings = TimeSections()
        var last: String? = null
        for ((i, item) in items.withIndex()) {
            val section = headings.of(item.lastVisit)
            if (section.id != last && dated) {
                last = section.id
                item(key = "h:${section.id}") { TimeHeader(section) }
            }
            item(key = item.id) {
                if (i >= items.size - 40) ReadFurtherBack(found) { limit = it }
                Row2(item.url, item.title.ifBlank { item.url }, Urls.displayHost(item.url),
                    onClick = { c.open(item.url, OpenIn.NEW_TAB) },
                    trailing = { ChromeButton(Icons.Rounded.Close, "Delete", { c.app.history.deleteHistory(space.storageId, item.id) }, size = 32.dp, iconSize = 14.dp) })
            }
        }
        item(key = "clear") {
            ClearAction("Clear History…") { confirmClear = true }
        }
    }
    if (confirmClear) {
        app.strata.browser.ui.sidebar.KeepSidebar(c)
        ConfirmDialog(
            "Clear history in ${space.name}?",
            "Completed visits in this Space are deleted. This can't be undone." + sharedClearNote(c.store.current, space),
            confirm = "Clear", danger = true,
            onConfirm = { c.app.history.clearHistory(space.storageId) },
            onDismiss = { confirmClear = false },
        )
    }
}

@Composable
private fun DownloadList(c: WindowController, query: String) {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    val private = c.isPrivate()
    // Downloads from this Space (and its Sub-Spaces) only.
    val storageId = c.currentSpace().storageId
    val items by produceState(emptyList<DownloadItem>(), tick, private, storageId) {
        value = withContext(Dispatchers.IO) { c.app.downloads.list(includePrivate = private, storageId = storageId) }
    }
    val filtered = items.filter { query.isBlank() || it.title.contains(query, true) }
    if (filtered.isEmpty()) {
        if (query.isNotBlank() && items.isNotEmpty()) EmptyState("No matches", "No downloads in this Space match “$query”.")
        else EmptyState("No Downloads", "Downloads from this Space appear here. Removing download records doesn't delete the files.")
        return
    }
    val colors = LocalSpaceColors.current
    val headings = TimeSections()
    LazyColumn(Modifier.fillMaxSize()) {
        var last: String? = null
        for (d in filtered) {
            val section = headings.of(d.time)
            if (section.id != last) {
                last = section.id
                item(key = "h:${section.id}") { TimeHeader(section) }
            }
            item(key = d.id) {
                val running = d.status == DownloadManager.STATUS_RUNNING || d.status == DownloadManager.STATUS_PENDING || d.status == DownloadManager.STATUS_PAUSED
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).clip(RoundedCornerShape(12.dp)).browserClickable({
                    if (d.status == DownloadManager.STATUS_SUCCESSFUL) {
                        c.app.downloads.uriFor(d.id)?.let { uri ->
                            runCatching {
                                c.activity?.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, d.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            }.onFailure { c.toast("No app can open this file") }
                        }
                    }
                }).padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (d.status == DownloadManager.STATUS_FAILED) Icons.Rounded.ErrorOutline else Icons.Rounded.InsertDriveFile, null, Modifier.size(20.dp), tint = colors.contentSecondary)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(d.title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val status = when (d.status) {
                                DownloadManager.STATUS_SUCCESSFUL -> Formatter.formatShortFileSize(c.app, d.total)
                                DownloadManager.STATUS_FAILED -> "Failed"
                                DownloadManager.STATUS_PAUSED -> "Paused"
                                else -> if (d.total > 0) "${Formatter.formatShortFileSize(c.app, d.downloaded)} of ${Formatter.formatShortFileSize(c.app, d.total)}" else "Starting…"
                            }
                            Text(status, fontSize = 12.sp, color = colors.contentSecondary)
                        }
                        ChromeButton(Icons.Rounded.Close, "Remove", { c.app.downloads.remove(d.id, deleteFile = running) }, size = 32.dp, iconSize = 14.dp)
                    }
                    if (running && d.total > 0) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { d.downloaded / d.total.toFloat() }, Modifier.fillMaxWidth(), color = colors.accent, trackColor = colors.content.copy(alpha = 0.15f))
                    }
                }
            }
        }
    }
}

/**
 * In the Space's text colour with a clear icon: a fixed coral read 1.1-2.7:1 on most Space
 * backgrounds (Ocean, Orchid, Sunset, the pastels, Harbor's bright end).
 */
@Composable
private fun ClearAction(text: String, onClick: () -> Unit) {
    val colors = LocalSpaceColors.current
    Row(
        Modifier.padding(8.dp).clip(RoundedCornerShape(10.dp)).browserClickable(onClick).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.DeleteSweep, null, Modifier.size(16.dp), tint = colors.content)
        Spacer(Modifier.width(6.dp))
        Text(text, color = colors.content, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** A time section's running head: its name, and its date beside it in small caps, in line with the rows' icons. */
@Composable
private fun TimeHeader(heading: TimeHeading) {
    val colors = LocalSpaceColors.current
    Row(
        Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 4.dp).semantics(mergeDescendants = true) { heading() },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(heading.title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = colors.content, maxLines = 1,
            modifier = Modifier.alignByBaseline())
        Text(heading.caption.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp,
            color = colors.contentSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.alignByBaseline())
    }
}

@Composable
private fun Row2(url: String, title: String, subtitle: String, onClick: () -> Unit, trailing: @Composable () -> Unit) {
    val colors = LocalSpaceColors.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp)).browserClickable(onClick).padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Start,
    ) {
        Favicon(url, null, 18.dp, colors.accent)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = LocalContentColor.current)
            Text(subtitle, fontSize = 11.sp, color = colors.contentSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}
