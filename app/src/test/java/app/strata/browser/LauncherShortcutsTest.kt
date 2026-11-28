package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.File

/** Launcher long-press shortcuts (New Tab, New Window, Private Browsing) must open this build. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class LauncherShortcutsTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()
    private val android = "http://schemas.android.com/apk/res/android"

    @Test
    fun shortcutsTargetThisBuild() {
        val targets = mutableListOf<Pair<String?, String?>>()
        app.resources.getXml(R.xml.shortcuts).use { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "intent") {
                    targets += p.getAttributeValue(android, "targetPackage") to p.getAttributeValue(android, "targetClass")
                }
            }
        }
        assertEquals(3, targets.size)
        for ((pkg, cls) in targets) {
            assertEquals("debug builds are ${app.packageName}", app.packageName, pkg)
            assertEquals(ShortcutActivity::class.java.name, cls)
        }
    }

    @Test
    fun theDebugCopyMatchesTheMainShortcuts() {
        // Resource XML can't use placeholders, so the debug build has its own copy.
        val main = File("src/main/res/xml/shortcuts.xml").readText()
        val debug = File("src/debug/res/xml/shortcuts.xml").readText().replace(Regex("<!--.*?-->\\s*", RegexOption.DOT_MATCHES_ALL), "")
        assertTrue(main.contains("android:targetPackage=\"app.strata.browser\""))
        assertEquals(main.replace("android:targetPackage=\"app.strata.browser\"", "android:targetPackage=\"app.strata.browser.debug\""), debug)
    }
}
