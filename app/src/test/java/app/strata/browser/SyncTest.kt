package app.strata.browser

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.sync.SyncController
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.sync.DevicesList
import app.strata.sync.FxaAccount
import app.strata.sync.RemoteClient
import app.strata.sync.RemoteTab
import app.strata.sync.ScopedKey
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** App side of Zen/Firefox Sync (SyncController and its UI). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SyncTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    /** The controller's private state, for showing the UI as a signed-in account would see it. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> SyncController.state(name: String) =
        SyncController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as MutableStateFlow<T>

    private fun signedInAccount() = FxaAccount("uid1", "user@example.com", "rt", ScopedKey("AAAA", "1-AAAA"))

    @Test
    fun theTabsRecordLeavesOutCustomTabPagesAndPrivateSpaces() {
        val store = app.store
        val space = store.current.orderedSpaces().first { !it.isPrivate }
        val private = store.createSpace("Private", "P", space.theme, isPrivate = true)
        store.openTab(space.id, "https://example.com/open", TabKind.TEMP)
        store.openTab(space.id, "https://example.com/reset?token=secret", TabKind.TEMP, hidden = true)
        store.openTab(private.id, "https://example.com/private", TabKind.TEMP)

        val urls = app.sync.localTabs().flatMap { it.urlHistory }
        assertTrue(urls.contains("https://example.com/open"))
        assertEquals(emptyList<String>(), urls.filter { "secret" in it || "private" in it })
    }

    @Test
    fun aDeviceWithTwoTabsOnOnePageIsListedWithoutCrashing() {
        val sync = app.sync
        sync.state<FxaAccount?>("_account").value = signedInAccount()
        val tabs = listOf(
            RemoteTab("YouTube", "https://www.youtube.com/", null, lastUsed = 3),
            RemoteTab("YouTube", "https://www.youtube.com/", null, lastUsed = 2),
            RemoteTab("GitHub", "https://github.com/", null, lastUsed = 1),
        )
        sync.state<List<RemoteClient>>("_clients").value =
            listOf(RemoteClient("zen1", "Zen on Desktop", "desktop", "fxa1", lastModified = 1, tabs = tabs))
        val c = WindowController(app, "devices-window")
        compose.setContent { DevicesList(c) }
        compose.onNodeWithText("GitHub").assertExists()
        assertEquals(1, compose.onAllNodesWithText("YouTube").fetchSemanticsNodes().size)
    }
}
