package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.NoKeyboardLearningWhenPrivate
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.sync.SyncDialog
import app.strata.sync.FxaAccount
import app.strata.sync.ScopedKey
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What the browser chrome shows when another app or a page asks for something sensitive. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class SecurityUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()
    private val pairingUrl = "https://accounts.firefox.com/pair#channel_id=abc&channel_key=def"

    @Suppress("UNCHECKED_CAST")
    private fun setAccount(account: FxaAccount?) {
        val field = app.sync.javaClass.getDeclaredField("_account").apply { isAccessible = true }
        (field.get(app.sync) as kotlinx.coroutines.flow.MutableStateFlow<FxaAccount?>).value = account
    }

    @Test
    fun privateTabsOfferNoHomeScreenShortcut() {
        val c = WindowController(app, "home-screen-private")
        c.togglePrivate(openStartPage = false)
        val tab = app.store.openTab(c.currentSpace().id, "https://secret.example/", TabKind.TEMP, title = "Secret")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Clear Cookies and Site Data").assertExists()
        compose.onNodeWithText("Add to Home Screen").assertDoesNotExist()
    }

    @Test
    fun theKeyboardDoesntLearnWhatIsTypedInAPrivateWindow() {
        val c = WindowController(app, "keyboard-private")
        var view: android.view.View? = null
        compose.setContent {
            view = androidx.compose.ui.platform.LocalView.current
            NoKeyboardLearningWhenPrivate(c) {
                androidx.compose.foundation.text.BasicTextField("", {}, androidx.compose.ui.Modifier.testTag("field"))
            }
        }
        fun learns(): Boolean {
            compose.onNodeWithTag("field").performClick()
            compose.waitForIdle()
            val info = android.view.inputmethod.EditorInfo()
            compose.runOnUiThread { view!!.onCreateInputConnection(info) }
            return info.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING == 0
        }
        org.junit.Assert.assertTrue(learns())
        compose.runOnUiThread { view!!.clearFocus() }
        c.togglePrivate(openStartPage = false)
        org.junit.Assert.assertFalse(learns())
        c.togglePrivate()
    }

    @Test
    fun aPairingLinkFromAnotherAppAsksFirst() {
        val c = WindowController(app, "pairing-confirm")
        c.syncPairingUrl = pairingUrl
        c.syncDialog = true
        compose.setContent { SyncDialog(c) }
        // Nothing loads until the user says the code is their own.
        compose.onNodeWithText("Continue only if you just scanned", substring = true).assertExists()
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Continue only if you just scanned", substring = true).assertDoesNotExist()
    }

    @Test
    fun aPairingLinkNeverReplacesTheSyncedAccount() {
        setAccount(FxaAccount(uid = "mine", email = "me@example.com", refreshToken = "r", syncKey = ScopedKey("k", "kid")))
        try {
            val c = WindowController(app, "pairing-signed-in")
            c.syncPairingUrl = pairingUrl
            c.syncDialog = true
            compose.setContent { SyncDialog(c) }
            compose.onNodeWithText("Strata already syncs with a Mozilla account", substring = true).assertExists()
            compose.onNodeWithText("Continue").assertDoesNotExist()
        } finally {
            setAccount(null)
        }
    }
}
