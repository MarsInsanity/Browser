package app.strata.browser

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.adblock.FilterLists
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The APK must ship every bundled list and uBO's scriptlets: fresh installs block with them until
 * the first list update (6 h+), and resources.json only ever comes from the APK. CI fetches them
 * before the tests run; locally run ./scripts/fetch-filters.sh once.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class BundledFiltersTest {
    private val app = ApplicationProvider.getApplicationContext<StrataApp>()

    private fun asset(name: String): ByteArray? = runCatching { app.assets.open("filters/$name").use { it.readBytes() } }.getOrNull()

    @Test
    fun everyBundledListIsInTheApk() {
        val bundled = FilterLists.all.filter { it.bundled }
        assertTrue(bundled.isNotEmpty())
        val problems = bundled.mapNotNull { list ->
            val bytes = asset("${list.id}.txt") ?: return@mapNotNull "${list.id}.txt is missing"
            when {
                bytes.size < 10_000 -> "${list.id}.txt has only ${bytes.size} bytes"
                // Nothing follows an include: a list that has one is an index, and its rules are missing.
                bytes.decodeToString().lineSequence().any { it.startsWith("!#include") } -> "${list.id}.txt is only an index of other lists"
                else -> null
            }
        }
        if (problems.isNotEmpty()) fail("Bundled filter lists (run ./scripts/fetch-filters.sh): ${problems.joinToString()}")
    }

    @Test
    fun scriptletsAndRedirectResourcesAreInTheApk() {
        val bytes = asset("resources.json") ?: return fail("filters/resources.json is missing (run ./scripts/fetch-filters.sh)")
        val resources = Json.parseToJsonElement(bytes.decodeToString()).jsonArray.map { it.jsonObject }
        val scriptlets = resources.count { "dependencies" in it }
        val fnScriptlets = resources.count { it["kind"]?.jsonObject?.get("mime")?.toString() == "\"fn/javascript\"" }
        assertTrue("only $scriptlets scriptlets", scriptlets >= 100)
        assertTrue("only $fnScriptlets fn/javascript scriptlets", fnScriptlets >= 30)
        assertTrue("Brave's scriptlets are missing", resources.any { it["name"]?.toString() == "\"brave-video-bg-play.js\"" })
        assertTrue("only ${resources.size - scriptlets} redirect resources", resources.size - scriptlets >= 20)
    }
}
