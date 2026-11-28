package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.PagePrompt
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.Notice
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.PagePromptDialog
import app.strata.browser.ui.settings.Page
import app.strata.browser.ui.settings.SettingsRoot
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

    @Test
    fun noticesAndSheetsAreAnnouncedWhenTheyAppear() {
        val c = WindowController(app, "a11y-announce")
        val tab = app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.siteControls = true
        c.notice = Notice("Tab deleted", "Undo") {}
        compose.setContent { BrowserScreen(c) }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and hasAnyDescendant(hasText("Tab deleted"))).assertExists()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Site controls")).assertExists()
    }

    @Test
    fun settingsSwitchesReadTheirTitle() {
        compose.setContent { SettingsRoot(app, Page.GENERAL) {} }
        compose.onNode(isToggleable() and hasText("Restore tabs and windows")).assertExists()
    }

    @Test
    fun thePermissionPromptSaysWhatItsCheckboxRemembers() {
        val prompt = PagePrompt.Permission("https://meet.example", listOf(android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE)) { _, _ -> }
        compose.setContent { PagePromptDialog(prompt) }
        compose.onNode(isToggleable()).assertTextContains("Remember for this site").assertIsOn().performClick()
        compose.onNode(isToggleable()).assertIsOff()
    }
}
