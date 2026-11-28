package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.WindowController
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What TalkBack, Switch Access, Voice Access and keyboard users get from the browser chrome. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class AccessibilityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun sidebarRowsOfferTheirClickAndMenuToAccessibilityServices() {
        val c = WindowController(app, "a11y-actions")
        val space = c.currentSpace()
        val folder = app.store.createFolder(space.id, "Reading list")
        app.store.openTab(space.id, "https://example.com/a", TabKind.SAVED, title = "Article", folderId = folder.id)
        val tab = app.store.openTab(space.id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.setContent { BrowserScreen(c) }

        compose.onNodeWithContentDescription("Example page").assertHasClickAction().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(tab.id, c.selectedTabId())

        // The folder menu otherwise opens only on a long press or a right click.
        compose.onNodeWithContentDescription("Reading list").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
        compose.onNodeWithText("New Nested Folder").assertExists()
    }
}
