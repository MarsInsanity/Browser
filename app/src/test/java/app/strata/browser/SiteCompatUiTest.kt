package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.PagePrompt
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.PagePromptDialog
import app.strata.browser.util.Urls
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The browser chrome's side of site compatibility: what pages and links look like to the user. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class SiteCompatUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun window(url: String): Pair<WindowController, String> {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val c = WindowController(app, "site-compat-ui")
        val tab = app.store.openTab(c.currentSpace().id, url, TabKind.TEMP, title = "Page")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = url
        return c to tab.id
    }

    @Test
    fun siteControlsSayWhenACertificateErrorWasIgnored() {
        val (c, _) = window("https://expired.example/account")
        Urls.markUntrusted("https://expired.example/")
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Certificate is not valid").assertExists()
        compose.onNodeWithText("Connection is secure").assertDoesNotExist()
    }

    @Test
    fun theLinkMenuOpensAppLinksInTheirApp() {
        val (c, id) = window("https://example.com/contact")
        c.contextMenu = c.engine.session(id) to ContextInfo("mailto:me@example.com", "Email us", null, 700f, 220f, fromMouse = true)
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Open in App").assertExists()
        compose.onNodeWithText("Copy Address").assertExists()
        compose.onNodeWithText("Open in New Tab").assertDoesNotExist()
    }

    @Test
    fun aPageThatKeepsShowingDialogsCanBeStopped() {
        var stopped = false
        var answered: Boolean? = null
        val prompt = PagePrompt.JsDialog(PagePrompt.JsDialog.Kind.ALERT, "scam.example", "Your computer is infected", null, { stopped = true }) { ok, _ -> answered = ok }
        compose.setContent { PagePromptDialog(prompt) }
        compose.onNodeWithText("Don't allow more dialogs from this page").assertExists()
        compose.onNode(androidx.compose.ui.test.isToggleable()).performClick()
        compose.onNodeWithText("OK").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertTrue(stopped)
        org.junit.Assert.assertEquals(true, answered)
    }

    @Test
    fun theOpenInAppPromptSaysWhatTheLinkDoes() {
        compose.setContent { PagePromptDialog(PagePrompt.ExternalApp("tel:+1900555", "Phone") {}) }
        compose.onNodeWithText("This page wants to call +1900555.").assertExists()
    }

    @Test
    fun siteControlsOfferToAllowABlockedPopUp() {
        val (c, id) = window("https://bank.example/pay")
        c.engine.session(id).popupBlocked = true
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Pop-up blocked").assertExists()
        compose.onNodeWithText("Allow").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals("allow", c.app.history.siteSettings(c.currentSpace().storageId, "bank.example")["popups"])
    }

    @Test
    fun theHttpSignInDialogShowsItsFields() {
        var answer: Pair<String?, String?>? = null
        compose.setContent { PagePromptDialog(PagePrompt.HttpAuth("router.local", "Admin") { u, p -> answer = u to p }) }
        compose.onNodeWithText("Sign in to router.local").assertExists()
        compose.onNodeWithText("Sign In").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals("" to "", answer)
    }
}
