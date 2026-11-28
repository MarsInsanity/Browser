package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.engine.MediaState
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Auto-archive of inactive current tabs (Space setting "Archive tabs after", 12 h by default). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class MaintenanceTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun onlyIdleTabsNobodyIsUsingAreArchived() {
        val store = app.store
        val space = store.current.orderedSpaces().first { !it.isPrivate }
        assertEquals(12, space.settings.cleanupHours)
        fun tab(name: String) = store.openTab(space.id, "https://$name.test/", TabKind.TEMP, title = name)
        val shownA = tab("shown")
        val shownInClosedWindow = tab("closed-window")
        val split1 = tab("split1")
        val split2 = tab("split2")
        val keep = tab("keep")
        val playing = tab("playing")
        val plain = tab("plain")
        val private = store.openTab(app.privateSpace().id, "https://private.test/", TabKind.TEMP)

        store.ensureWindow("A", space.id)
        store.updateWindow("A") { it.copy(selectedTabs = mapOf(space.id to shownA.id)) }
        store.ensureWindow("B", space.id)
        store.updateWindow("B") { it.copy(selectedTabs = mapOf(space.id to shownInClosedWindow.id), closedAt = System.currentTimeMillis()) }
        store.createSplit(listOf(split1.id, split2.id))
        store.updateTab(keep.id) { it.copy(keepLoaded = true) }
        // Background playback: switched away from, so attached to no window, but still playing.
        app.engine.session(playing.id).media = MediaState(has = true, playing = true)
        val old = System.currentTimeMillis() - 13 * 3600_000L
        for (t in listOf(shownA, shownInClosedWindow, split1, split2, keep, playing, plain, private)) {
            store.updateTab(t.id) { it.copy(lastActiveAt = old) }
        }

        app.runMaintenance()

        assertNull("idle for 13 h", store.current.tab(plain.id))
        for (t in listOf(shownA, shownInClosedWindow, split1, split2, keep, playing, private)) {
            assertNotNull("${t.title.ifEmpty { t.url }} was archived", store.current.tab(t.id))
        }
        app.history.awaitWrites()
        assertEquals(listOf(plain.url), app.history.archived(space.id).map { it.url })
    }
}
