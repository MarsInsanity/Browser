package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.BlockingLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AdblockCacheTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun aReinstalledBuildRecompilesTheEngine() {
        val before = app.blocker.cacheKey(BlockingLevel.BALANCED)
        assertEquals("stable while nothing changes", before, app.blocker.cacheKey(BlockingLevel.BALANCED))
        // Local builds all have version 1: installing another one over it must not reuse the
        // engine the previous build compiled (other native code, other bundled lists).
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).lastUpdateTime += 60_000
        assertNotEquals(before, app.blocker.cacheKey(BlockingLevel.BALANCED))
        // Custom filters are part of the key too.
        val reinstalled = app.blocker.cacheKey(BlockingLevel.BALANCED)
        app.settings.update { it.copy(customFilters = "||ads.example.test^") }
        assertNotEquals(reinstalled, app.blocker.cacheKey(BlockingLevel.BALANCED))
    }
}
