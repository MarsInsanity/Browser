package app.strata.browser.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * How a Split View's panes are arranged: side by side or stacked, nested to any depth (as Zen's
 * split nodes), so two panes can sit side by side or stacked, and three or four in a row, a column,
 * a grid, or one beside two stacked.
 */
@Serializable
sealed interface SplitNode {
    @Serializable
    @SerialName("pane")
    data class Pane(val tabId: String) : SplitNode

    /** [stacked]: children top to bottom, else left to right. [sizes]: their relative shares. */
    @Serializable
    @SerialName("box")
    data class Box(val stacked: Boolean, val children: List<SplitNode>, val sizes: List<Float> = List(children.size) { 1f }) : SplitNode
}

/** Which edge of a pane another pane is dropped on. */
enum class DockSide { LEFT, RIGHT, TOP, BOTTOM }

/** A rectangle in px (kept free of Compose so the arrangement logic is plain JVM code). */
data class PaneRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom
}

object SplitTree {
    /** Smallest share a pane keeps of its box when a divider is dragged. */
    const val MIN_SHARE = 0.12f

    /** The panes' tabs in reading order (left to right, then top to bottom, depth first). */
    fun panes(node: SplitNode): List<String> = when (node) {
        is SplitNode.Pane -> listOf(node.tabId)
        is SplitNode.Box -> node.children.flatMap { panes(it) }
    }

    /** The preset arrangements: side by side, stacked, or a grid (two on top, then one or two). */
    fun preset(layout: SplitLayout, ids: List<String>): SplitNode = when {
        ids.size == 1 -> SplitNode.Pane(ids[0])
        layout == SplitLayout.ROWS -> SplitNode.Box(true, ids.map { SplitNode.Pane(it) })
        layout == SplitLayout.GRID && ids.size >= 3 -> {
            val bottom = ids.drop(2)
            SplitNode.Box(
                true,
                listOf(
                    SplitNode.Box(false, ids.take(2).map { SplitNode.Pane(it) }),
                    if (bottom.size == 1) SplitNode.Pane(bottom[0]) else SplitNode.Box(false, bottom.map { SplitNode.Pane(it) }),
                ),
            )
        }
        else -> SplitNode.Box(false, ids.map { SplitNode.Pane(it) })
    }

    /** A group saved before arrangements existed: its layout, widths and grid splits. */
    fun fromLegacy(g: SplitGroup): SplitNode {
        val ids = g.tabIds
        val weights = g.weights.takeIf { it.size == ids.size } ?: List(ids.size) { 1f }
        return when {
            ids.size < 2 -> preset(SplitLayout.COLUMNS, ids)
            g.layout == SplitLayout.GRID && ids.size >= 3 -> {
                val c = g.colSplits.takeIf { it.size == 2 } ?: listOf(0.5f, 0.5f)
                val r = g.rowSplit.coerceIn(0.15f, 0.85f)
                val bottom = ids.drop(2)
                SplitNode.Box(
                    true,
                    listOf(
                        SplitNode.Box(false, ids.take(2).map { SplitNode.Pane(it) }, listOf(c[0], 1f - c[0])),
                        if (bottom.size == 1) SplitNode.Pane(bottom[0]) else SplitNode.Box(false, bottom.map { SplitNode.Pane(it) }, listOf(c[1], 1f - c[1])),
                    ),
                    listOf(r, 1f - r),
                )
            }
            else -> SplitNode.Box(g.layout == SplitLayout.ROWS, ids.map { SplitNode.Pane(it) }, weights)
        }
    }

    /** The nearest preset: a single row, a single column, or anything else (a grid). */
    fun kind(node: SplitNode): SplitLayout = when {
        node is SplitNode.Box && node.children.all { it is SplitNode.Pane } -> if (node.stacked) SplitLayout.ROWS else SplitLayout.COLUMNS
        else -> SplitLayout.GRID
    }

    /**
     * Tidies a tree: empty boxes go, a box with one child becomes that child, and a box inside one
     * of the same direction merges into it (its children taking its share), so a pane dropped beside
     * another in a row simply joins the row. Sizes are kept relative, summing to the child count.
     */
    fun normalize(node: SplitNode): SplitNode? = when (node) {
        is SplitNode.Pane -> node
        is SplitNode.Box -> {
            val kids = ArrayList<SplitNode>()
            val shares = ArrayList<Float>()
            node.children.forEachIndexed { i, child ->
                val share = node.sizes.getOrNull(i)?.takeIf { it > 0f } ?: 1f
                val n = normalize(child) ?: return@forEachIndexed
                if (n is SplitNode.Box && n.stacked == node.stacked) {
                    val sum = n.sizes.sum().takeIf { it > 0f } ?: 1f
                    n.children.forEachIndexed { j, g -> kids += g; shares += share * n.sizes[j] / sum }
                } else {
                    kids += n
                    shares += share
                }
            }
            when (kids.size) {
                0 -> null
                1 -> kids[0]
                else -> {
                    val sum = shares.sum().takeIf { it > 0f } ?: 1f
                    SplitNode.Box(node.stacked, kids, shares.map { it * kids.size / sum })
                }
            }
        }
    }

    fun remove(node: SplitNode, tabId: String): SplitNode? {
        val rest = strip(node, tabId) ?: return null
        return normalize(rest)
    }

    private fun strip(node: SplitNode, tabId: String): SplitNode? = when (node) {
        is SplitNode.Pane -> node.takeIf { it.tabId != tabId }
        is SplitNode.Box -> {
            val kept = node.children.mapIndexedNotNull { i, c -> strip(c, tabId)?.let { it to (node.sizes.getOrNull(i) ?: 1f) } }
            if (kept.isEmpty()) null else SplitNode.Box(node.stacked, kept.map { it.first }, kept.map { it.second })
        }
    }

    private fun mapPanes(node: SplitNode, f: (SplitNode.Pane) -> SplitNode): SplitNode = when (node) {
        is SplitNode.Pane -> f(node)
        is SplitNode.Box -> node.copy(children = node.children.map { mapPanes(it, f) })
    }

    /** Two panes trade places (their sizes stay with the places). */
    fun swap(node: SplitNode, a: String, b: String): SplitNode = mapPanes(node) {
        when (it.tabId) {
            a -> SplitNode.Pane(b)
            b -> SplitNode.Pane(a)
            else -> it
        }
    }

    /** [dragged] leaves its place and goes beside [target], on [side] of it, sharing its space. */
    fun dock(node: SplitNode, dragged: String, target: String, side: DockSide): SplitNode {
        if (dragged == target || target !in panes(node)) return node
        val without = remove(node, dragged) ?: return node
        val stacked = side == DockSide.TOP || side == DockSide.BOTTOM
        val first = side == DockSide.LEFT || side == DockSide.TOP
        val placed = mapPanes(without) { pane ->
            if (pane.tabId != target) pane
            else SplitNode.Box(stacked, if (first) listOf(SplitNode.Pane(dragged), pane) else listOf(pane, SplitNode.Pane(dragged)))
        }
        return normalize(placed) ?: node
    }

    /** A tab joining the split: after the others, at an average share. */
    fun add(node: SplitNode, tabId: String): SplitNode {
        if (tabId in panes(node)) return node
        val grown = when (node) {
            is SplitNode.Pane -> SplitNode.Box(false, listOf(node, SplitNode.Pane(tabId)))
            is SplitNode.Box -> node.copy(children = node.children + SplitNode.Pane(tabId), sizes = node.sizes + (node.sizes.average().toFloat().takeIf { it > 0f } ?: 1f))
        }
        return normalize(grown) ?: node
    }

    /**
     * The same arrangement with the tabs in [ids] reading order. In a single row or column each pane
     * keeps its size with its tab; in other arrangements the places keep their sizes.
     */
    fun withOrder(node: SplitNode, ids: List<String>): SplitNode {
        val current = panes(node)
        if (current.toSet() != ids.toSet() || current == ids) return node
        if (node is SplitNode.Box && node.children.all { it is SplitNode.Pane }) {
            val size = current.zip(node.sizes).toMap()
            return SplitNode.Box(node.stacked, ids.map { SplitNode.Pane(it) }, ids.map { size[it] ?: 1f })
        }
        var i = 0
        return mapPanes(node) { SplitNode.Pane(ids[i++]) }
    }

    /**
     * The tree made to hold exactly [ids]: a new tab takes the place of one that's gone (keeping the
     * arrangement), other panes that are gone leave, and any more new tabs join at the end.
     */
    fun reconcile(node: SplitNode, ids: List<String>): SplitNode {
        val present = panes(node)
        if (present == ids) return node
        // A tab twice in a damaged tree: start over from its nearest preset.
        if (present.size != present.toSet().size) return preset(kind(node), ids)
        val want = ids.toSet()
        val extra = ids.filter { it !in present }.toMutableList()
        var tree: SplitNode = mapPanes(node) { p -> if (p.tabId in want) p else extra.removeFirstOrNull()?.let { SplitNode.Pane(it) } ?: p }
        for (gone in panes(tree).filter { it !in want }) tree = remove(tree, gone) ?: return preset(SplitLayout.COLUMNS, ids)
        for (e in extra) tree = add(tree, e)
        return normalize(tree) ?: preset(SplitLayout.COLUMNS, ids)
    }

    /** A divider between child [index] and [index]+1 of the box at [path], with its drag area. */
    data class Divider(val path: List<Int>, val index: Int, val stacked: Boolean, val area: PaneRect, val length: Float)

    data class Arranged(val panes: Map<String, PaneRect>, val dividers: List<Divider>)

    /** Where each pane and divider goes in [area], with [gap] px between neighbours. */
    fun arrange(node: SplitNode, area: PaneRect, gap: Float): Arranged {
        val panes = LinkedHashMap<String, PaneRect>()
        val dividers = ArrayList<Divider>()
        fun place(n: SplitNode, r: PaneRect, path: List<Int>) {
            when (n) {
                is SplitNode.Pane -> panes[n.tabId] = r
                is SplitNode.Box -> {
                    val total = if (n.stacked) r.height else r.width
                    val usable = (total - gap * (n.children.size - 1)).coerceAtLeast(0f)
                    val sum = n.sizes.sum().takeIf { it > 0f } ?: 1f
                    var start = if (n.stacked) r.top else r.left
                    n.children.forEachIndexed { i, child ->
                        val size = usable * (n.sizes.getOrNull(i) ?: 1f) / sum
                        val cr = if (n.stacked) PaneRect(r.left, start, r.right, start + size) else PaneRect(start, r.top, start + size, r.bottom)
                        place(child, cr, path + i)
                        start += size
                        if (i < n.children.size - 1) {
                            val d = if (n.stacked) PaneRect(r.left, start, r.right, start + gap) else PaneRect(start, r.top, start + gap, r.bottom)
                            dividers += Divider(path, i, n.stacked, d, usable)
                            start += gap
                        }
                    }
                }
            }
        }
        place(node, area, emptyList())
        return Arranged(panes, dividers)
    }

    /** Moves the divider after child [index] of the box at [path] by [fraction] of the box's length. */
    fun resize(node: SplitNode, path: List<Int>, index: Int, fraction: Float): SplitNode {
        if (path.isEmpty()) {
            val box = node as? SplitNode.Box ?: return node
            if (index !in 0 until box.children.size - 1) return node
            val sum = box.sizes.sum()
            val d = fraction * sum
            val pair = box.sizes[index] + box.sizes[index + 1]
            // Two panes with less room than two minimums (one docked beside a narrow pane) share it evenly.
            val min = minOf(MIN_SHARE * sum, pair / 2f)
            val a = (box.sizes[index] + d).coerceIn(min, maxOf(min, pair - min))
            return box.copy(sizes = box.sizes.toMutableList().also { it[index] = a; it[index + 1] = pair - a })
        }
        val box = node as? SplitNode.Box ?: return node
        val i = path.first()
        val child = box.children.getOrNull(i) ?: return node
        return box.copy(children = box.children.toMutableList().also { it[i] = resize(child, path.drop(1), index, fraction) })
    }
}

/** The group's arrangement: its saved tree (or one built from its older fields), holding exactly its tabs. */
val SplitGroup.arrangement: SplitNode get() = SplitTree.reconcile(tree ?: SplitTree.fromLegacy(this), tabIds)

/** This group arranged as [node]: its tabs in reading order, and its nearest preset as [SplitGroup.layout]. */
fun SplitGroup.arranged(node: SplitNode): SplitGroup {
    val ids = SplitTree.panes(node)
    return copy(tree = node, tabIds = ids, layout = SplitTree.kind(node), focusedTabId = focusedTabId?.takeIf { it in ids } ?: ids.firstOrNull())
}

/** This group with only the tabs in [keep], or null when fewer than two are left. */
fun SplitGroup.retaining(keep: Set<String>): SplitGroup? {
    val left = tabIds.filter { it in keep }
    if (left.size < 2) return null
    if (left.size == tabIds.size) return this
    return arranged(SplitTree.reconcile(arrangement, left))
}
