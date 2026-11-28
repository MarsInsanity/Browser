package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PrivacyTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    private fun rows(table: String, storageId: String): Int =
        app.history.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table WHERE storage_id=?", arrayOf(storageId)).use { it.moveToFirst(); it.getInt(0) }

    /** Waits until the database writer has run everything queued so far. */
    private fun awaitWrites() {
        val marker = "writes-done-${System.nanoTime()}"
        app.history.setSiteSetting("marker", marker, "k", "v")
        val until = System.currentTimeMillis() + 5000
        while (rows("site_settings", "marker") == 0 && System.currentTimeMillis() < until) Thread.sleep(10)
        app.history.clearSiteSettings("marker", marker)
    }

    @Test
    fun privateSiteSettingsStayInMemoryAndEndWithTheSession() {
        val sp = app.privateSpace()
        val h = app.history
        h.setSiteSetting(sp.storageId, "cam.example", "camera", "allow")
        h.setSiteSetting(sp.storageId, "ads.example", "blocking", "off")
        // They apply for the rest of the session...
        assertEquals("allow", h.siteSettings(sp.storageId, "cam.example")["camera"])
        assertEquals(listOf("ads.example", "cam.example"), h.allSiteSettings(sp.storageId).map { it.host })
        h.setSiteSetting(sp.storageId, "ads.example", "blocking", null)
        assertEquals(emptyMap<String, String>(), h.siteSettings(sp.storageId, "ads.example"))
        // ...but none is written to disk.
        awaitWrites()
        assertEquals(0, rows("site_settings", sp.storageId))
        // Close Private Tabs ends the session: a later private session asks again.
        app.closePrivateTabs()
        assertNull(h.siteSettings(sp.storageId, "cam.example")["camera"])
        assertTrue(h.allSiteSettings(sp.storageId).isEmpty())
        // Normal Spaces keep theirs.
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        h.setSiteSetting(normal.storageId, "cam.example", "camera", "allow")
        awaitWrites()
        assertEquals(1, rows("site_settings", normal.storageId))
        h.clearSiteSettings(normal.storageId, "cam.example")
    }

    @Test
    fun privateDownloadsAreListedOnlyInPrivateWindowsAndNeverWritten() {
        val sp = app.privateSpace()
        val normal = app.store.current.orderedSpaces().first { !it.isPrivate }
        val h = app.history
        h.recordDownload(9001, "https://private.example/file.pdf", "file.pdf", "application/pdf", sp.storageId)
        h.recordDownload(9002, "https://normal.example/file.pdf", "file.pdf", "application/pdf", normal.storageId)
        awaitWrites()
        assertEquals(0, rows("downloads", sp.storageId))
        assertEquals(listOf(9002L), h.downloadIds())
        assertEquals(setOf(9001L, 9002L), h.downloadIds(includePrivate = true).toSet())
        // Close Private Tabs: the private session's downloads leave the list (the files stay).
        app.closePrivateTabs()
        assertEquals(listOf(9002L), h.downloadIds(includePrivate = true))
        h.removeDownload(9002)
    }
}
