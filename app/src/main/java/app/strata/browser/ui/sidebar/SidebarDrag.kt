package app.strata.browser.ui.sidebar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.model.TabKind
import app.strata.browser.ui.SidebarItem
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.DragHandler
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.theme.Ink
import app.strata.browser.ui.theme.LocalMetrics
import app.strata.browser.ui.theme.LocalSpaceColors
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

enum class DropZone { BEFORE, INTO, AFTER }

/** [fromPin]: a pin dragged out of the pins (dropped in the list, it is unpinned there). */
data class DragInfo(val item: SidebarItem, val startTop: Float, val touchY: Float, val dy: Float, val dx: Float = 0f, val fromPin: Boolean = false) {
    val pointerY: Float get() = startTop + touchY + dy
}

data class DropTarget(val key: String, val zone: DropZone, val top: Int, val size: Int)

/** Drag-and-drop for one Space's sidebar list. */
@Stable
class SidebarDragState(private val c: WindowController, private val list: LazyListState, private val splitThresholdPx: Float) {
    var drag by mutableStateOf<DragInfo?>(null)
        private set
    var target by mutableStateOf<DropTarget?>(null)
        private set
    var items: List<SidebarItem> = emptyList()
    /** The list's top in the window: pins (inside the first list item) start their drags from it. */
    var listTop = 0f

    /**
     * [pinnable] keeps the dragged row composed while auto-scroll carries it out of view; otherwise
     * the list disposes it, and its gesture with it, before the drop.
     */
    fun handler(item: SidebarItem, pinnable: androidx.compose.ui.layout.PinnableContainer? = null, pinTopInWindow: (() -> Float)? = null): DragHandler = object : DragHandler {
        private var pinned: androidx.compose.ui.layout.PinnableContainer.PinnedHandle? = null

        override fun onStart(position: Offset) {
            val top = if (pinTopInWindow != null) pinTopInWindow() - listTop
            else list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == item.key }?.offset?.toFloat() ?: return
            pinned = pinnable?.pin()
            drag = DragInfo(item, top, position.y, 0f, fromPin = pinTopInWindow != null)
            updateTarget()
        }

        override fun onMove(delta: Offset) {
            val d = drag?.let { it.copy(dy = it.dy + delta.y, dx = it.dx + delta.x) } ?: return
            drag = d
            // Dragging a tab out of the sidebar onto the page offers Split View.
            c.splitDropHint = d.item is SidebarItem.TabRow && !d.fromPin && !c.compact && kotlin.math.abs(d.dx) > splitThresholdPx
            if (c.splitDropHint) target = null else updateTarget()
        }

        override fun onEnd(cancelled: Boolean) {
            pinned?.release()
            pinned = null
            val d = drag
            val t = target
            val toPage = c.splitDropHint
            drag = null
            target = null
            c.splitDropHint = false
            if (cancelled || d == null) return
            if (toPage && d.item is SidebarItem.TabRow) {
                val tab = d.item.tab
                val sel = c.selectedTabId()
                if (sel != null && sel != tab.id) c.splitWith(sel, tab.id) else c.select(tab.id)
                return
            }
            if (t != null) drop(d.item, t)
        }
    }

    fun updateTarget() {
        val d = drag ?: return
        val y = d.pointerY
        // Above the list once it's scrolled to the top: the pins (drag a tab up and out to pin it).
        if (y < 0 && list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0 && d.item is SidebarItem.TabRow && !d.fromPin) {
            list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "pins" }?.let { pins ->
                target = DropTarget("pins", DropZone.INTO, pins.offset, pins.size)
                return
            }
        }
        val info = list.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size }
        if (info == null || info.key == d.item.key) { target = null; return }
        // A pin let go over the pins stays a pin.
        if (d.fromPin && info.key == "pins") { target = null; return }
        val rel = (y - info.offset) / info.size.coerceAtLeast(1)
        val key = info.key as String
        val folderTarget = key.startsWith("f:") && d.item !is SidebarItem.SplitRow
        val tabTarget = key.startsWith("t:") && d.item is SidebarItem.TabRow
        val zone = when {
            key == "pins" || key == "divider" || key == "newtab" || key == "header" -> DropZone.INTO
            (folderTarget || tabTarget) && rel in 0.3f..0.7f -> DropZone.INTO
            rel < 0.5f -> DropZone.BEFORE
            else -> DropZone.AFTER
        }
        target = DropTarget(key, zone, info.offset, info.size)
    }

    /** Keeps the list scrolling while the pointer rests near an edge. */
    suspend fun autoScroll(edgePx: Float) {
        while (drag != null) {
            val d = drag ?: break
            val height = list.layoutInfo.viewportEndOffset.toFloat()
            val y = d.pointerY
            // Faster the closer to (or further past) the edge: ~400 px/s at the band's inner edge, up
            // to ~2500 px/s, so far-away rows (and the pins) are a short hold away.
            fun speed(depth: Float) = -(6f + 34f * (depth / edgePx).coerceIn(0f, 1.2f))
            val step = when {
                y < edgePx -> speed(edgePx - y)
                y > height - edgePx -> -speed(y - (height - edgePx))
                else -> 0f
            }
            if (step != 0f) {
                list.scrollBy(step)
                updateTarget()
            }
            delay(16)
        }
    }

    private fun drop(item: SidebarItem, t: DropTarget) {
        val store = c.store
        val s = store.current
        val targetItem = items.firstOrNull { it.key == t.key }
        when (item) {
            is SidebarItem.TabRow -> {
                val id = item.tab.id
                if (item.tab.splitGroupId != null) store.removeFromSplit(id)
                // A pin dropped among the tabs is unpinned there (saved or temporary, by section:
                // placeTab sets the kind); dropped on a tab it shares a new folder as tabs do.
                when {
                    t.key == "pins" -> c.pin(id)
                    t.key == "header" -> store.placeTab(id, saved = true, folderId = null, anchorId = null, after = false)
                    t.key == "divider" || t.key == "newtab" -> store.placeTab(id, saved = false, folderId = null, anchorId = null, after = false)
                    targetItem is SidebarItem.TabRow -> {
                        val other = targetItem.tab
                        val saved = other.kind == TabKind.SAVED
                        if (t.zone == DropZone.INTO) {
                            // A tab dropped onto another tab makes a folder holding both.
                            val f = store.createFolder(other.spaceId, "New Folder", other.folderId)
                            store.updateFolder(f.id) { it.copy(saved = saved, order = other.order) }
                            store.placeTab(other.id, saved, f.id, null, after = true)
                            store.placeTab(id, saved, f.id, null, after = true)
                            c.renameTarget = app.strata.browser.ui.MenuTarget.FolderItem(f.id)
                        } else {
                            store.placeTab(id, saved, other.folderId, other.id, after = t.zone == DropZone.AFTER)
                        }
                    }
                    targetItem is SidebarItem.SplitRow -> {
                        val first = targetItem.tabs.firstOrNull() ?: return
                        store.placeTab(id, first.kind == TabKind.SAVED, first.folderId, first.id, after = t.zone == DropZone.AFTER)
                    }
                    targetItem is SidebarItem.FolderRow -> {
                        val f = targetItem.folder
                        when {
                            t.zone == DropZone.INTO -> store.placeTab(id, f.saved, f.id, null, after = true)
                            t.zone == DropZone.AFTER && f.expanded -> store.placeTab(id, f.saved, f.id, null, after = false)
                            else -> store.placeTab(id, f.saved, f.parentId, f.id, after = t.zone == DropZone.AFTER)
                        }
                    }
                }
            }
            is SidebarItem.FolderRow -> {
                val id = item.folder.id
                when {
                    t.key == "header" -> store.placeFolder(id, saved = true, parentId = null, anchorId = null, after = false)
                    t.key == "divider" || t.key == "newtab" -> store.placeFolder(id, saved = false, parentId = null, anchorId = null, after = false)
                    targetItem is SidebarItem.TabRow -> {
                        val other = targetItem.tab
                        store.placeFolder(id, other.kind == TabKind.SAVED, other.folderId, other.id, after = t.zone != DropZone.BEFORE)
                    }
                    targetItem is SidebarItem.FolderRow -> {
                        val f = targetItem.folder
                        if (t.zone == DropZone.INTO) store.placeFolder(id, f.saved, f.id, null, after = true)
                        else store.placeFolder(id, f.saved, f.parentId, f.id, after = t.zone == DropZone.AFTER)
                    }
                    targetItem is SidebarItem.SplitRow -> {
                        val first = targetItem.tabs.firstOrNull() ?: return
                        store.placeFolder(id, first.kind == TabKind.SAVED, first.folderId, first.id, after = t.zone == DropZone.AFTER)
                    }
                }
            }
            else -> {}
        }
        @Suppress("UNUSED_EXPRESSION") s
    }
}

/** Ghost of the dragged row plus the insertion indicator, drawn over the list. */
@Composable
fun DragOverlay(state: SidebarDragState, c: WindowController) {
    val d = state.drag ?: return
    val colors = LocalSpaceColors.current
    val m = LocalMetrics.current
    val density = LocalDensity.current
    LaunchedEffect(d.item.key) { state.autoScroll(with(density) { 64.dp.toPx() }) }
    // A tick when the drop would pin the tab (or file it into a folder).
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val intoKey = state.target?.takeIf { it.zone == DropZone.INTO }?.key
    LaunchedEffect(intoKey) {
        if (intoKey != null) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
    }
    state.target?.let { t ->
        val y = when (t.zone) {
            DropZone.BEFORE -> t.top
            DropZone.AFTER -> t.top + t.size
            DropZone.INTO -> t.top
        }
        if (t.zone == DropZone.INTO) {
            Box(
                Modifier.offset { IntOffset(0, y) }.padding(horizontal = 8.dp).fillMaxWidth()
                    .height(with(density) { t.size.toDp() })
                    .border(2.dp, colors.accent, RoundedCornerShape(m.rowCorner)),
            )
        } else {
            Box(Modifier.offset { IntOffset(0, y - 1) }.padding(horizontal = 14.dp).fillMaxWidth().height(2.dp).background(colors.accent, RoundedCornerShape(1.dp)))
        }
    }
    val (title, url) = when (val item = d.item) {
        is SidebarItem.TabRow -> item.tab.displayTitle to item.tab.url
        is SidebarItem.FolderRow -> item.folder.name to null
        else -> "" to null
    }
    Row(
        Modifier
            .offset { IntOffset(0, (d.pointerY - d.touchY).roundToInt()) }
            .padding(horizontal = 8.dp)
            .fillMaxWidth()
            .height(m.rowHeight)
            .shadow(10.dp, RoundedCornerShape(m.rowCorner))
            .background(Ink.paper, RoundedCornerShape(m.rowCorner))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (url != null) Favicon(url, c.engine.peekSession((d.item as SidebarItem.TabRow).tab.id)?.favicon, 18.dp, colors.accent)
        else Icon(Icons.Rounded.Folder, null, tint = Ink.ink)
        Spacer(Modifier.width(8.dp))
        Text(title, color = Ink.ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
