package app.strata.browser

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.ui.settings.SettingsActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Settings that send the user to Android and back (password manager). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class SiteCompatSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<SettingsActivity>()

    @Test
    fun thePasswordManagerRowUpdatesAfterOnePickedInAndroidSettings() {
        val autofill = compose.activity.getSystemService(android.view.autofill.AutofillManager::class.java)
        shadowOf(autofill).setEnabled(false)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("No autofill service is on", substring = true).performScrollTo().assertExists()
        // Back from Android's settings with a password manager picked.
        shadowOf(autofill).setEnabled(true)
        shadowOf(autofill).setAutofillServiceComponentName(android.content.ComponentName(compose.activity.packageName, "PasswordManager"))
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("Sign-in forms are filled by", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("No autofill service is on", substring = true).assertDoesNotExist()
    }
}
