package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.util.CrashReports
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class CrashReportsTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun crashesAreKeptWithTheirStackTraceUntilCleared() {
        CrashReports.clear(app)
        val error = IllegalStateException("page went away", NullPointerException("no session"))
        CrashReports.record(app, "main", error, now = System.currentTimeMillis() + 1000)
        val reports = CrashReports.list(app)
        assertEquals(1, reports.size)
        val text = reports.single().text
        assertTrue(text.startsWith("Strata ${BuildConfig.VERSION_NAME}"))
        assertTrue(text.contains("Thread: main"))
        assertTrue(text.contains("java.lang.IllegalStateException: page went away"))
        assertTrue("the cause too", text.contains("Caused by: java.lang.NullPointerException: no session"))
        assertTrue("where it happened", text.contains("CrashReportsTest"))
        // Only the newest few are kept.
        repeat(12) { CrashReports.record(app, "main", RuntimeException("crash $it"), now = System.currentTimeMillis() + 2000 + it) }
        assertEquals(8, CrashReports.list(app).size)
        assertTrue(CrashReports.list(app).first().text.contains("crash 11"))
        CrashReports.clear(app)
        assertTrue(CrashReports.list(app).isEmpty())
    }

    @Test
    fun nativeCrashTombstonesKeepTheirReadableParts() {
        val tombstone = byteArrayOf(0x0A, 0x12) + "signal 6 (SIGABRT)".toByteArray() + byteArrayOf(0, 1, 2) +
            "panicked at src/lib.rs:42".toByteArray() + byteArrayOf(0x7F, 0x10) + "libstrata_adblock.so".toByteArray() + byteArrayOf(3) + "ab".toByteArray()
        assertEquals(listOf("signal 6 (SIGABRT)", "panicked at src/lib.rs:42", "libstrata_adblock.so"), CrashReports.readableStrings(tombstone))
    }
}
