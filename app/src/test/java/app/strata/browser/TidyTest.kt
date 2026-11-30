package app.strata.browser

import app.strata.browser.tidy.Tidy
import app.strata.browser.tidy.TidyModel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * Tidy's model and grouping, on the packed model scripts/fetch-filters.sh puts in the assets
 * (skipped when the build has none). Expected token ids come from Hugging Face's tokenizers
 * library with the model's own tokenizer.json.
 */
class TidyTest {
    companion object {
        private var model: TidyModel? = null

        @JvmStatic @BeforeClass
        fun load() {
            model = TidyModel.load { name -> File("src/main/assets/$name").takeIf { it.isFile }?.inputStream() }
        }

        fun item(id: String, title: String, url: String) = Tidy.Item(id, title, url)

        /** Kotlin, a Japan trip, baking, tablets, and three tabs on their own. */
        val TABS = listOf(
            item("k1", "Coroutines basics | Kotlin Documentation", "https://kotlinlang.org/docs/coroutines-basics.html"),
            item("k2", "Asynchronous Flow | Kotlin Documentation", "https://kotlinlang.org/docs/flow.html"),
            item("k3", "StateFlow and SharedFlow | Kotlin | Android Developers", "https://developer.android.com/kotlin/flow/stateflow-and-sharedflow"),
            item("k4", "kotlin - How to cancel a CoroutineScope properly - Stack Overflow", "https://stackoverflow.com/questions/59368838/how-to-cancel-a-coroutinescope"),
            item("j1", "Tokyo travel guide - Lonely Planet", "https://www.lonelyplanet.com/japan/tokyo"),
            item("j2", "Kyoto in 3 days: the perfect itinerary", "https://www.japan-guide.com/e/e3900.html"),
            item("j3", "Japan Rail Pass prices 2026 | JRailPass", "https://www.jrailpass.com/prices"),
            item("j4", "Hotels in Osaka - Booking.com", "https://www.booking.com/city/jp/osaka.html"),
            item("b1", "Sourdough Bread for Beginners | King Arthur Baking", "https://www.kingarthurbaking.com/recipes/sourdough-bread"),
            item("b2", "How to make a sourdough starter - YouTube", "https://www.youtube.com/watch?v=abc123"),
            item("t1", "Samsung Galaxy Tab S11 Ultra review: the best Android tablet", "https://www.theverge.com/reviews/galaxy-tab-s11-ultra"),
            item("t2", "Best Android tablets 2026 | Tom's Guide", "https://www.tomsguide.com/best-picks/best-android-tablets"),
            item("m1", "Inbox (3) - Gmail", "https://mail.google.com/mail/u/0/#inbox"),
            item("m2", "lofi hip hop radio 📚 beats to relax/study to - YouTube", "https://www.youtube.com/watch?v=jfKfPfyJRdk"),
            item("m3", "Weather forecast - Seattle, WA", "https://weather.com/weather/today/l/Seattle"),
        )
    }

    private fun model(): TidyModel {
        assumeTrue("Tidy's model isn't in the assets (run scripts/fetch-filters.sh)", model != null)
        return model!!
    }

    @Test
    fun tokensMatchTheModelsOwnTokenizer() {
        val m = model()
        assertArrayEquals(
            intArrayOf(1528, 21500, 9202, 1021, 23084, 70, 11855, 18652, 1384, 11659, 523, 6674, 14749, 885, 761),
            m.tokenize("Coroutines basics | Kotlin Documentation — Café naïve 東京"),
        )
        assertArrayEquals(intArrayOf(8739, 18, 3018, 30, 7839, 3227, 1824, 24636, 5315, 61), m.tokenize("Amazon.com: Logitech MX Keys S"))
        assertArrayEquals(intArrayOf(26266, 7514, 522, 6515, 8100), m.tokenize("Ünïcödé façade – São Paulo"))
        assertArrayEquals(intArrayOf(6867, 28153, 1078, 2237, 20634, 56, 4916, 1367), m.tokenize("emoji 🎉 test\ttab nbsp"))
    }

    @Test
    fun vectorsMatchTheFullPrecisionModel() {
        val m = model()
        val cookies = m.embed("chocolate chip cookies recipe")
        // model2vec's own similarities (float32): 0.3549 and 0.1491. The int8 table moves them by < 0.01.
        assertEquals(0.3549f, Tidy.dot(cookies, m.embed("sourdough bread baking")), 0.01f)
        assertEquals(0.1491f, Tidy.dot(cookies, m.embed("kotlin coroutines tutorial")), 0.01f)
        assertEquals(1f, Tidy.dot(cookies, cookies), 0.001f)
        assertTrue("nothing known: no direction", m.embed("").all { it == 0f })
    }

    @Test
    fun tabsAreGroupedByTopicAndNamedByWhatTheyShare() {
        val m = model()
        val groups = Tidy.plan(m::embed, TABS)
        val topic = { id: String -> id.take(1) }
        // Never a wrong group: every group holds one topic, and the tabs on their own stay loose.
        for (g in groups) assertEquals("one topic in $g", 1, g.tabIds.map(topic).toSet().size)
        assertTrue(groups.none { g -> g.tabIds.any { it.startsWith("m") } })
        val byTopic = groups.associateBy { topic(it.tabIds.first()) }
        assertEquals("$groups", "Kotlin", byTopic["k"]?.name)
        assertEquals(setOf("k1", "k2", "k3", "k4"), byTopic["k"]?.tabIds?.toSet())
        assertEquals("Sourdough", byTopic["b"]?.name)
        assertTrue("the trip is found: ${byTopic["j"]}", (byTopic["j"]?.tabIds?.size ?: 0) >= 2)
    }

    @Test
    fun aLaterTidyFillsTheFoldersItMadeAndNeverTheUsersOwn() {
        val m = model()
        val kotlin = Tidy.Existing("f-kotlin", "Kotlin", TABS.filter { it.id.startsWith("k") })
        val more = listOf(
            item("n1", "Channels | Kotlin Documentation", "https://kotlinlang.org/docs/channels.html"),
            item("n2", "Cancellation and timeouts | Kotlin Documentation", "https://kotlinlang.org/docs/cancellation-and-timeouts.html"),
            item("n3", "Hotels in Kyoto - Booking.com", "https://www.booking.com/city/jp/kyoto.html"),
            item("n4", "Ryokan stays in Kyoto and Tokyo - Japan Guide", "https://www.japan-guide.com/e/e2029.html"),
            item("n5", "Inbox (3) - Gmail", "https://mail.google.com/mail/u/0/#inbox"),
            item("n6", "Weather forecast - Seattle, WA", "https://weather.com/weather/today/l/Seattle"),
        )
        // The user has a folder called "Japan": a new group never takes that name, nor fills it.
        val groups = Tidy.plan(m::embed, more, listOf(kotlin), taken = setOf("Japan"))
        val intoKotlin = groups.singleOrNull { it.folderId == "f-kotlin" } ?: error("$groups")
        assertEquals(setOf("n1", "n2"), intoKotlin.tabIds.toSet())
        groups.filter { it.folderId == null }.forEach { g -> assertTrue(g.name, !g.name.equals("Japan", ignoreCase = true)) }
        assertTrue("$groups", groups.none { g -> g.tabIds.any { it == "n5" || it == "n6" } })
    }

    @Test
    fun titlesLoseTheirSiteNameAndAddressesGiveTheirWords() {
        // The site's own name goes; a part that says more than the address stays (it is often the topic).
        assertEquals("kotlin How to cancel a CoroutineScope", Tidy.stripSiteName("kotlin - How to cancel a CoroutineScope - Stack Overflow", "https://stackoverflow.com/questions/1"))
        assertEquals("Hotels in Osaka", Tidy.stripSiteName("Hotels in Osaka - Booking.com", "https://www.booking.com/city/jp/osaka.html"))
        assertEquals("How to make a sourdough starter", Tidy.stripSiteName("How to make a sourdough starter - YouTube", "https://m.youtube.com/watch?v=1"))
        assertEquals("Asynchronous Flow Kotlin Documentation", Tidy.stripSiteName("Asynchronous Flow | Kotlin Documentation", "https://kotlinlang.org/docs/flow.html"))
        assertEquals("Kyoto in 3 days: the perfect itinerary", Tidy.stripSiteName("Kyoto in 3 days: the perfect itinerary", "https://www.japan-guide.com/e/e3900.html"))
        assertEquals("developer android", Tidy.siteWords("https://developer.android.com/kotlin/flow"))
        assertEquals("kotlinlang", Tidy.siteWords("https://www.kotlinlang.org/docs/flow.html"))
        assertEquals("compose layouts basics", Tidy.pathWords("https://developer.android.com/develop/ui/compose/layouts/basics"))
    }
}
