package app.strata.browser

import app.strata.browser.model.DockSide
import app.strata.browser.model.PaneRect
import app.strata.browser.model.SessionState
import app.strata.browser.model.SplitGroup
import app.strata.browser.model.SplitLayout
import app.strata.browser.model.SplitNode
import app.strata.browser.model.SplitNode.Box
import app.strata.browser.model.SplitNode.Pane
import app.strata.browser.model.SplitTree
import app.strata.browser.model.arrangement
import app.strata.browser.model.arranged
import app.strata.browser.model.retaining
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Split View arrangements: panes side by side or stacked, nested (SplitTree). */
class SplitTreeTest {
    private fun row(vararg ids: String) = Box(false, ids.map { Pane(it) })
    private fun column(vararg ids: String) = Box(true, ids.map { Pane(it) })
    private fun shape(n: SplitNode?): String = when (n) {
        null -> "-"
        is Pane -> n.tabId
        is Box -> (if (n.stacked) "col(" else "row(") + n.children.joinToString(",") { shape(it) } + ")"
    }

    @Test
    fun presetsPutAnyNumberOfPanesSideBySideStackedOrInAGrid() {
        assertEquals("row(a,b)", shape(SplitTree.preset(SplitLayout.COLUMNS, listOf("a", "b"))))
        assertEquals("col(a,b)", shape(SplitTree.preset(SplitLayout.ROWS, listOf("a", "b"))))
        assertEquals("row(a,b,c)", shape(SplitTree.preset(SplitLayout.COLUMNS, listOf("a", "b", "c"))))
        assertEquals("col(a,b,c)", shape(SplitTree.preset(SplitLayout.ROWS, listOf("a", "b", "c"))))
        assertEquals("col(row(a,b),c)", shape(SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c"))))
        assertEquals("col(row(a,b),row(c,d))", shape(SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c", "d"))))
        assertEquals("row(a,b,c,d)", shape(SplitTree.preset(SplitLayout.COLUMNS, listOf("a", "b", "c", "d"))))
        // A grid needs three: two stay side by side.
        assertEquals("row(a,b)", shape(SplitTree.preset(SplitLayout.GRID, listOf("a", "b"))))
        assertEquals(SplitLayout.COLUMNS, SplitTree.kind(row("a", "b")))
        assertEquals(SplitLayout.ROWS, SplitTree.kind(column("a", "b", "c")))
        assertEquals(SplitLayout.GRID, SplitTree.kind(SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c"))))
    }

    @Test
    fun aPaneDroppedOnAnEdgeGoesBesideAboveOrBelow() {
        // Two side by side; b onto a's bottom edge: stacked.
        assertEquals("col(a,b)", shape(SplitTree.dock(row("a", "b"), "b", "a", DockSide.BOTTOM)))
        assertEquals("col(b,a)", shape(SplitTree.dock(row("a", "b"), "b", "a", DockSide.TOP)))
        // Stacked back to side by side.
        assertEquals("row(b,a)", shape(SplitTree.dock(column("a", "b"), "b", "a", DockSide.LEFT)))
        // Three in a row: c below b gives a beside a stack of two.
        assertEquals("row(a,col(b,c))", shape(SplitTree.dock(row("a", "b", "c"), "c", "b", DockSide.BOTTOM)))
        // Beside a pane in a row it simply joins the row (no box inside a box of the same direction).
        assertEquals("row(c,a,b)", shape(SplitTree.dock(row("a", "b", "c"), "c", "a", DockSide.LEFT)))
        // Out of a grid's top row and onto the bottom pane's top edge: one column of three.
        val grid = SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c"))
        assertEquals("col(a,b,c)", shape(SplitTree.dock(grid, "b", "c", DockSide.TOP)))
        // Or beside it: a over (c beside b).
        assertEquals("col(a,row(c,b))", shape(SplitTree.dock(grid, "b", "c", DockSide.RIGHT)))
        // Onto itself or a pane that isn't there: nothing changes.
        assertEquals(row("a", "b"), SplitTree.dock(row("a", "b"), "a", "a", DockSide.LEFT))
        assertEquals(row("a", "b"), SplitTree.dock(row("a", "b"), "a", "x", DockSide.LEFT))
    }

    @Test
    fun swappingRemovingAndAddingKeepTheArrangement() {
        val grid = SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c", "d"))
        assertEquals("col(row(d,b),row(c,a))", shape(SplitTree.swap(grid, "a", "d")))
        // A pane leaving: its neighbour takes the row, and a single child box disappears.
        assertEquals("col(row(a,b),c)", shape(SplitTree.remove(grid, "d")))
        assertEquals("row(a,b)", shape(SplitTree.remove(SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c")), "c")))
        assertNull(SplitTree.remove(Pane("a"), "a"))
        // A tab joining goes after the others.
        assertEquals("col(a,b,c)", shape(SplitTree.add(column("a", "b"), "c")))
        assertEquals("col(row(a,b),c,d)", shape(SplitTree.add(SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c")), "d")))
    }

    @Test
    fun reorderingKeepsTheShapeAndARowsWidthsStayWithTheirTabs() {
        val wide = Box(false, listOf(Pane("a"), Pane("b"), Pane("c")), listOf(2f, 1f, 1f))
        val moved = SplitTree.withOrder(wide, listOf("b", "c", "a")) as Box
        assertEquals(listOf("b", "c", "a"), SplitTree.panes(moved))
        assertEquals(listOf(1f, 1f, 2f), moved.sizes)
        val grid = SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c"))
        assertEquals("col(row(c,a),b)", shape(SplitTree.withOrder(grid, listOf("c", "a", "b"))))
    }

    @Test
    fun dividersSplitTheSpaceAndResizeWithinLimits() {
        val grid = SplitTree.preset(SplitLayout.GRID, listOf("a", "b", "c"))
        val placed = SplitTree.arrange(grid, PaneRect(0f, 0f, 1000f, 610f), 10f)
        assertEquals(PaneRect(0f, 0f, 495f, 300f), placed.panes["a"])
        assertEquals(PaneRect(505f, 0f, 1000f, 300f), placed.panes["b"])
        assertEquals(PaneRect(0f, 310f, 1000f, 610f), placed.panes["c"])
        // One between the rows, one between a and b.
        assertEquals(2, placed.dividers.size)
        val rows = placed.dividers.single { it.stacked }
        assertEquals(emptyList<Int>(), rows.path)
        assertEquals(PaneRect(0f, 300f, 1000f, 310f), rows.area)
        val cols = placed.dividers.single { !it.stacked }
        assertEquals(listOf(0), cols.path)
        // Drag the a|b divider right by a fifth of the row.
        val resized = SplitTree.resize(grid, cols.path, cols.index, 0.2f)
        val after = SplitTree.arrange(resized, PaneRect(0f, 0f, 1000f, 610f), 10f)
        assertEquals(693f, after.panes["a"]!!.width, 1f)
        assertEquals(310f, after.panes["c"]!!.top, 1f)
        // A pane never shrinks past its minimum.
        val squeezed = SplitTree.resize(row("a", "b"), emptyList(), 0, 5f) as Box
        assertTrue(squeezed.sizes[1] >= SplitTree.MIN_SHARE * squeezed.sizes.sum() - 0.001f)
    }

    @Test
    fun groupsSavedBeforeArrangementsKeepTheirLayoutAndSizes() {
        val legacy = SplitGroup(id = "g", spaceId = "s", tabIds = listOf("a", "b"), weights = listOf(1f, 3f), layout = SplitLayout.ROWS)
        val tree = legacy.arrangement as Box
        assertTrue(tree.stacked)
        assertEquals(3f, tree.sizes[1] / tree.sizes[0], 0.001f)
        val grid = SplitGroup(id = "g", spaceId = "s", tabIds = listOf("a", "b", "c"), layout = SplitLayout.GRID, rowSplit = 0.7f, colSplits = listOf(0.4f, 0.5f))
        val g = grid.arrangement as Box
        assertEquals("col(row(a,b),c)", shape(g))
        assertEquals(0.7f / 0.3f, g.sizes[0] / g.sizes[1], 0.01f)
        // A tree out of step with the group's tabs (a tab closed elsewhere) is made to hold exactly them.
        val stale = legacy.copy(tabIds = listOf("a", "c"), tree = column("a", "b"))
        assertEquals("col(a,c)", shape(stale.arrangement))
        assertNull(legacy.arranged(column("a", "b")).retaining(setOf("a")))
        assertEquals(listOf("b", "a"), legacy.arranged(column("b", "a")).tabIds)
    }

    @Test
    fun arrangementsAreSavedAndReadBack() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        val tree = SplitTree.dock(SplitTree.preset(SplitLayout.COLUMNS, listOf("a", "b", "c")), "c", "b", DockSide.BOTTOM)
        val state = SessionState(splits = listOf(SplitGroup(id = "g", spaceId = "s", tabIds = listOf("a", "b", "c")).arranged(tree)))
        val back = json.decodeFromString(SessionState.serializer(), json.encodeToString(SessionState.serializer(), state))
        assertEquals(tree, back.splits.single().tree)
        assertEquals("row(a,col(b,c))", shape(back.splits.single().arrangement))
        // Older files (no tree) still read.
        val old = json.decodeFromString(SessionState.serializer(), """{"splits":[{"id":"g","spaceId":"s","tabIds":["a","b"],"layout":"ROWS"}]}""")
        assertEquals("col(a,b)", shape(old.splits.single().arrangement))
    }
}
