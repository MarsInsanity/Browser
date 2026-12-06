package app.strata.browser

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performImeAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The palette's rows follow the tabs while it is open, and a pick that can't be opened says so. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PalettePickTest {
    @get:Rule val compose = createAndroidComposeRule<BrowserActivity>()

    /** Opens two pages and shows the second: the first heads the address palette's Recent Tabs. */
    private fun twoTabs(): Pair<String, String> {
        val activity = compose.activity
        val app = activity.application as StrataApp
        val c = activity.controller
        lateinit var first: String
        lateinit var second: String
        compose.runOnUiThread {
            first = app.store.openTab(c.currentSpace().id, "https://example.com/", TabKind.TEMP).id
            c.select(first)
            second = app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP).id
            c.select(second)
            c.editAddress()
        }
        compose.waitForIdle()
        return first to second
    }

    @Test
    fun aTabClosedWhileThePaletteIsOpenLeavesItsList() {
        val c = compose.activity.controller
        val app = compose.activity.application as StrataApp
        val (first, second) = twoTabs()
        // Closed elsewhere (another window, a sync) while the palette shows it at the top.
        compose.runOnUiThread { app.closeTab(first) }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitForIdle()
        assertNull(c.palette)
        assertNull("Return picks a tab that is still there", c.notice)
        assertNotEquals(second, c.selectedTabId())
        assertNotEquals(first, c.selectedTabId())
    }

    @Test
    fun aPickThatCanNoLongerOpenSaysSo() {
        val c = compose.activity.controller
        val app = compose.activity.application as StrataApp
        val (first, second) = twoTabs()
        val go = compose.onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsActions.OnImeAction].action!!
        // Return in the same moment the tab closes, before the list can catch up.
        compose.runOnUiThread {
            app.closeTab(first)
            go()
        }
        compose.waitForIdle()
        assertNull(c.palette)
        assertEquals("Couldn't open that", c.notice?.text)
        assertEquals("the window stays where it was", second, c.selectedTabId())
    }
}
