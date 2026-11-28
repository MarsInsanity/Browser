package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** App side of Zen/Firefox Sync (SyncController). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SyncTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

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
}
