package app.strata.browser

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** What the app does when it goes to the background, which Robolectric never does by itself. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ProcessLifecycleTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun leavingTheAppLocksSpacesAgainAndSavesTheSession() {
        // Every test gets a new app; TestStrataApp releases the earlier ones, so only this one reacts.
        assertTrue(app is TestStrataApp)
        val lifecycle = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
        assertEquals("observers of the process lifecycle (earlier tests' apps are released)", 1, lifecycle.observerCount)

        app.settings.update { it.copy(followChromeStable = false) } // coming back would ask Google for the Chrome version
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        app.store.openTab(space.id, "https://saved.test/", TabKind.TEMP)
        app.unlockedSpaces += "locked-space"
        try {
            lifecycle.currentState = Lifecycle.State.STARTED
            lifecycle.currentState = Lifecycle.State.CREATED
        } finally {
            // The process lifecycle outlives this test: never leave later tests in the foreground.
            lifecycle.currentState = Lifecycle.State.CREATED
        }
        assertTrue("a locked Space asks again", app.unlockedSpaces.isEmpty())
        val session = File(app.filesDir, "session.json")
        val deadline = System.currentTimeMillis() + 5_000
        while (!(session.exists() && session.readText().contains("https://saved.test/")) && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("the session is written at once", session.readText().contains("https://saved.test/"))
    }
}
