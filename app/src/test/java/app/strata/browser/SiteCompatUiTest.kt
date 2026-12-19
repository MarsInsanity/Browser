package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
    fun siteControlsCanBlockASiteFromOpeningApps() {
        val (c, _) = window("https://shop.example/item")
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("External Apps").assertExists().performScrollTo()
        compose.onNodeWithContentDescription("External Apps: Ask").performClick()
        compose.onNodeWithText("Block").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals("deny", c.app.history.siteSettings(c.currentSpace().storageId, "shop.example")[app.strata.browser.engine.TabEngine.SITE_APPS])
        compose.onNodeWithContentDescription("External Apps: Block").assertExists()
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

    /** The sign-in fields on screen (Android views in the dialog's window). */
    private fun httpAuthFields(): List<app.strata.browser.ui.components.HttpAuthField> {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val roots = org.robolectric.util.ReflectionHelpers.getField<List<android.view.View>>(global, "mViews")
        fun walk(v: android.view.View): List<app.strata.browser.ui.components.HttpAuthField> = when (v) {
            is app.strata.browser.ui.components.HttpAuthField -> listOf(v)
            is android.view.ViewGroup -> (0 until v.childCount).flatMap { walk(v.getChildAt(it)) }
            else -> emptyList()
        }
        return roots.flatMap { walk(it) }
    }

    @Test
    fun aSignInAskedAgainGetsFreshFieldsAndEnterAnswersOnce() {
        val answers = mutableListOf<String>()
        val first = PagePrompt.HttpAuth("router.local", "Admin") { u, p -> answers += "first $u $p" }
        val again = PagePrompt.HttpAuth("router.local", "Admin") { u, p -> answers += "again $u $p" }
        val current = androidx.compose.runtime.mutableStateOf<PagePrompt>(first)
        compose.setContent { PagePromptDialog(current.value) }
        compose.waitForIdle()
        val old = httpAuthFields()
        org.junit.Assert.assertEquals(2, old.size)
        // A wrong password: the site asks again before the dialog ever went away.
        compose.runOnUiThread { current.value = again }
        compose.waitForIdle()
        val (user, pass) = httpAuthFields()
        org.junit.Assert.assertFalse("new fields for the new request", user in old || pass in old)
        compose.runOnUiThread {
            user.setText("admin")
            pass.setText("secret")
            // A hardware Enter: its key down and key up both reach the field.
            pass.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
            pass.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER))
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals(listOf("again admin secret"), answers)
    }

    @Test
    fun pageActionsAndTheRightClickMenuOpenTheDeveloperTools() {
        val (c, id) = window("https://example.com/app")
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Developer Tools").assertExists().performScrollTo().performClick()
        compose.waitForIdle()
        org.junit.Assert.assertTrue(c.engine.session(id).devTools)
        org.junit.Assert.assertFalse("the sheet closes for the tools", c.siteControls)
        compose.runOnUiThread { c.contextMenu = c.engine.session(id) to ContextInfo(null, null, null, 640f, 300f, fromMouse = true) }
        compose.waitForIdle()
        compose.onNodeWithText("Inspect").assertExists()
    }
}
