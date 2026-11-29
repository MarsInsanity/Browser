package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.settings.Page
import app.strata.browser.ui.settings.SettingsRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Private browsing locked behind the fingerprint, face or screen lock, as a locked Space is. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class PrivateLockTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun privateBrowsingLocksOnlyWhenAskedAndWithTabsToHide() {
        val private = app.privateSpace()
        assertFalse("off by default", app.lockRequired(private))
        app.settings.update { it.copy(lockPrivate = true) }
        assertTrue(app.lockRequired(private))
        val c = WindowController(app, "private-lock")
        // Entering with no private tabs: nothing to hide, so no lock screen over the first one.
        compose.runOnUiThread { c.togglePrivate(openStartPage = false) }
        assertTrue(c.isPrivate())
        assertFalse(app.isLocked(private))
        app.store.openTab(private.id, "https://private.example/", TabKind.TEMP)
        assertFalse("still the visit it was unlocked for", app.isLocked(private))
        // Strata went to the background (the process lifecycle clears the unlocks): locked.
        app.unlockedSpaces.clear()
        assertTrue(app.isLocked(private))
        app.unlock(private)
        assertFalse(app.isLocked(private))
        app.settings.update { it.copy(lockPrivate = false) }
    }

    @Test
    fun theLockScreenSaysPrivateAndCanLeaveIt() {
        app.settings.update { it.copy(lockPrivate = true) }
        val private = app.privateSpace()
        app.store.openTab(private.id, "https://private.example/", TabKind.TEMP)
        val c = WindowController(app, "private-lock-ui")
        val before = c.currentSpace().id
        compose.runOnUiThread { c.togglePrivate(openStartPage = false) }
        app.unlockedSpaces.clear()
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        compose.onNodeWithText("Private Browsing Locked").assertExists()
        compose.onNodeWithText("Unlock to view your private tabs.").assertExists()
        compose.onAllNodesWithText("Unlock Private Browsing")[0].assertExists()
        // Leaving goes back to the Space before private browsing; the private tabs stay (locked).
        compose.onNodeWithText("Leave Private Browsing").performClick()
        compose.waitForIdle()
        assertFalse(c.isPrivate())
        assertEquals(before, c.currentSpace().id)
        assertTrue(app.store.current.tabsIn(private.id).isNotEmpty())
        compose.onAllNodesWithText("Private Browsing Locked").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
        app.settings.update { it.copy(lockPrivate = false) }
    }

    @Test
    fun settingsTurnsTheLockOn() {
        app.settings.update { it.copy(lockPrivate = false) }
        compose.setContent { SettingsRoot(app, Page.PRIVACY) {} }
        compose.waitForIdle()
        val toggle = compose.onNode(isToggleable() and hasText("Lock private browsing"))
        toggle.performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(app.settings.current.lockPrivate)
        toggle.performClick()
        compose.waitForIdle()
        assertFalse(app.settings.current.lockPrivate)
    }
}
