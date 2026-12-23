package app.strata.browser

import android.app.ActivityManager
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.Space
import app.strata.browser.model.TabKind
import app.strata.browser.ui.settings.Page
import app.strata.browser.ui.settings.SettingsRoot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppTask

/** Windows as tasks, Custom Tabs, what an intent from another app opens, and what a lock hides. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class WindowsAndLocksTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    private fun view(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url))

    private fun home(): Space = app.store.current.orderedSpaces().first { !it.isPrivate }

    /** A Space with "Lock" on, locked now. */
    private fun lockedSpace(name: String = "Vault"): Space {
        val space = app.store.createSpace(name, "🔐", app.store.current.spaces.first().theme)
        app.store.updateSpaceSettings(space.id) { it.copy(lockWithBiometrics = true) }
        return app.store.current.space(space.id)!!
    }

    private fun customTab(url: String, build: CustomTabsIntent.Builder.() -> Unit = {}): Intent =
        CustomTabsIntent.Builder().apply(build).build().intent.setData(Uri.parse(url))

    /** Tasks of this app in Recents, by what each was started with. */
    private fun recents(vararg base: Intent): List<ShadowAppTask> {
        val tasks = base.map { intent ->
            ShadowAppTask.newInstance().also { t ->
                Shadow.extract<ShadowAppTask>(t).setTaskInfo(ActivityManager.RecentTaskInfo().apply { baseIntent = intent })
            }
        }
        shadowOf(app.getSystemService(ActivityManager::class.java)).setAppTasks(tasks)
        return tasks.map { Shadow.extract(it) }
    }

    @Test
    fun theLockOfPrivateBrowsingCantBeSwitchedOffWhileItHidesTabs() {
        app.settings.update { it.copy(lockPrivate = true) }
        val private = app.privateSpace()
        app.store.openTab(private.id, "https://private.example/", TabKind.TEMP)
        app.unlockedSpaces.clear()
        compose.setContent { SettingsRoot(app, Page.PRIVACY) {} }
        compose.waitForIdle()
        val toggle = compose.onNode(isToggleable() and hasText("Lock private browsing"))
        toggle.performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue("the private tabs are still locked", app.isLocked(private))
        compose.onNodeWithText("Unlock private browsing in a browser window first", substring = true).assertExists()
        // Unlocked, it can be switched off.
        compose.runOnUiThread { app.unlock(private) }
        compose.waitForIdle()
        toggle.performClick()
        compose.waitForIdle()
        assertFalse(app.settings.current.lockPrivate)
    }
}
