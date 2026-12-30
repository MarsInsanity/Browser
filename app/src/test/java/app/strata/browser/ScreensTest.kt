package app.strata.browser

import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.AddressStyle
import app.strata.browser.data.ThemeMode
import app.strata.browser.engine.PageError
import app.strata.browser.engine.TabSession
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.ReaderContent
import app.strata.browser.ui.Utility
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.settings.Page
import app.strata.browser.ui.settings.SettingsActivity
import app.strata.browser.ui.settings.SettingsRoot
import app.strata.browser.ui.theme.SpaceThemes
import app.strata.sync.FxaAccount
import app.strata.sync.RemoteClient
import app.strata.sync.RemoteTab
import app.strata.sync.ScopedKey
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Archive lists, Settings, Reader, Site Controls and the places that show a page's address. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class ScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    private fun window(name: String): WindowController {
        val space = app.store.createSpace(name, "🧪", app.store.current.spaces.first().theme)
        return WindowController(app, "screens-$name").also { it.switchSpace(space.id) }
    }

    private fun awaitText(text: String) =
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    /** Delivers window insets to the Compose host as the system does. */
    private fun insets(status: Int = 24, ime: Int = 0) {
        compose.runOnUiThread {
            val host = compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
            ViewCompat.dispatchApplyWindowInsets(
                host,
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, status, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, ime))
                    .setVisible(WindowInsetsCompat.Type.ime(), ime > 0)
                    .build(),
            )
        }
        compose.waitForIdle()
    }

    // ---- History, Archive and Other Devices -------------------------------------------------

    @Test
    fun clearingTheHistorySearchShowsTheListByDayAgain() {
        val c = window("Search")
        val storage = c.currentSpace().storageId
        val now = System.currentTimeMillis()
        // A page visited often yesterday ranks between two of today's in a search.
        val pages = listOf("https://a.test/" to 0L, "https://b.test/" to 86_400_000L, "https://c.test/" to 0L)
        pages.forEach { (url, ago) -> app.history.mergeRemoteVisit(storage, url, "Page $url", now - ago) }
        app.history.awaitWrites()
        app.history.writableDatabase.execSQL("UPDATE history SET visits=10 WHERE url='https://a.test/'")
        app.history.writableDatabase.execSQL("UPDATE history SET visits=5 WHERE url='https://b.test/'")
        assertEquals(pages.map { it.first }, app.history.search(storage, "test").map { it.url })
        c.utility = Utility.HISTORY
        compose.setContent { BrowserScreen(c) }
        awaitText("Page https://a.test/")
        compose.onNodeWithText("Today").assertExists()

        compose.onNode(hasSetTextAction()).performTextInput("test")
        // The search's order: yesterday's page before today's second one.
        fun top(url: String) = compose.onNodeWithText("Page $url").fetchSemanticsNode().boundsInRoot.top
        compose.waitUntil(5_000) { top("https://b.test/") < top("https://c.test/") }
        compose.onAllNodesWithText("Today", useUnmergedTree = true).assertCountEquals(0)
        // In the frame where the field empties, the rows are still the search's.
        compose.onNode(hasSetTextAction()).performTextClearance()
        awaitText("Today")
        compose.onAllNodesWithText("Today", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("Yesterday", useUnmergedTree = true).assertCountEquals(1)
    }

    /** Scrolls to the end of the open list again and again, as a finger does, until [title] is there. */
    private fun scrollsBackTo(title: String, end: String): Boolean {
        repeat(6) {
            val list = compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("Page", substring = true)))
            if (runCatching { list.performScrollToNode(hasText(title)) }.isSuccess) return true
            runCatching { list.performScrollToNode(hasText(end)) }
            Thread.sleep(150)
            compose.waitForIdle()
        }
        return false
    }

    @Test
    fun historyGoesBackFurtherThanItsFirstPage() {
        val c = window("Long history")
        val now = System.currentTimeMillis()
        repeat(350) { i -> app.history.mergeRemoteVisit(c.currentSpace().storageId, "https://h$i.test/", "Page $i", now - i * 60_000L) }
        app.history.awaitWrites()
        c.utility = Utility.HISTORY
        compose.setContent { BrowserScreen(c) }
        awaitText("Page 0")
        assertTrue(scrollsBackTo("Page 349", "Clear History…"))
    }

    @Test
    fun theArchiveGoesBackFurtherThanItsFirstPage() {
        val c = window("Long archive")
        val space = c.currentSpace()
        val now = System.currentTimeMillis()
        repeat(350) { i -> app.history.archiveTab(Tab(id = "arch$i", spaceId = space.id, url = "https://z$i.test/", title = "Page $i"), space.storageId) }
        app.history.awaitWrites()
        repeat(350) { i -> app.history.writableDatabase.execSQL("UPDATE archive SET closed_at=? WHERE id=?", arrayOf<Any>(now - i * 60_000L, "arch$i")) }
        c.utility = Utility.ARCHIVE
        compose.setContent { BrowserScreen(c) }
        awaitText("Page 0")
        assertTrue(scrollsBackTo("Page 349", "Clear Archive…"))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> sync(field: String) = app.sync.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(app.sync) as MutableStateFlow<T>

    @Test
    fun theSearchOverOtherDevicesFindsTheirTabs() {
        val c = window("Devices")
        c.utility = Utility.DEVICES
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        // Signed out there is nothing to search.
        compose.onNodeWithText("Sync with Zen Browser").assertExists()
        compose.onAllNodesWithText("Search Devices…", useUnmergedTree = true).assertCountEquals(0)

        sync<FxaAccount?>("_account").value = FxaAccount("uid1", "user@example.com", "rt", ScopedKey("AAAA", "1-AAAA"))
        val old = (1..60).map { RemoteTab("Old $it", "https://old$it.test/", null, lastUsed = 100L - it) }
        sync<List<RemoteClient>>("_clients").value = listOf(
            RemoteClient("d2", "Phone", "mobile", "fxa2", 1, listOf(RemoteTab("Weather", "https://weather.test/", null, 1))),
            RemoteClient("d1", "Desk", "desktop", "fxa1", 1, listOf(RemoteTab("YouTube", "https://www.youtube.com/", null, 200), RemoteTab("GitHub", "https://github.com/", null, 199)) + old),
        )
        compose.waitForIdle()
        compose.onNodeWithText("YouTube").assertExists()
        compose.onNodeWithText("PHONE", useUnmergedTree = true).assertExists()

        compose.onNode(hasSetTextAction()).performTextInput("git")
        compose.waitForIdle()
        compose.onNodeWithText("GitHub").assertExists()
        compose.onNodeWithText("YouTube").assertDoesNotExist()
        compose.onNodeWithText("PHONE", useUnmergedTree = true).assertDoesNotExist()

        // Also a tab past the 50 listed for a device.
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput("old60.test")
        compose.waitForIdle()
        compose.onNodeWithText("Old 60").assertExists()

        compose.onNode(hasSetTextAction()).performTextInput("zzz")
        compose.waitForIdle()
        compose.onNodeWithText("No matches").assertExists()
    }

    // ---- Settings ---------------------------------------------------------------------------

    @Test
    fun theKeyboardLeavesTheSettingsFieldInView() {
        compose.setContent { SettingsRoot(app, Page.BLOCKING) {} }
        insets()
        compose.onNode(hasSetTextAction()).performScrollTo().performClick()
        compose.waitForIdle()
        insets(ime = 380)
        val field = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("the field ends at ${field.bottom}, above the keyboard at 420", field.bottom <= 420.5f && field.height > 100f)
        // Its Save button too, with a scroll.
        compose.onNodeWithText("Save").performScrollTo()
        val save = compose.onNodeWithText("Save").fetchSemanticsNode().boundsInRoot
        assertTrue("Save ends at ${save.bottom}", save.bottom <= 420.5f)
    }

    @Test
    fun clearingASpacesDataFromSettingsNamesTheSpacesThatShareIt() {
        val store = app.store
        val theme = store.current.spaces.first().theme
        val main = store.createSpace("Household", "🏠", theme)
        val reading = store.createSpace("Reading", "📚", theme)
        store.setSharedStorage(reading.id, main.id)
        store.createSpace("Alone", "🌙", theme)
        compose.setContent { SettingsRoot(app, Page.PRIVACY) {} }
        val shared = "clears it for Household"

        compose.onNodeWithText("Alone").performClick()
        compose.onNodeWithText("Other Spaces aren't affected.").assertExists()
        compose.onAllNodesWithText(shared, substring = true).assertCountEquals(0)

        compose.onNodeWithText("Reading").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Other Spaces aren't affected.").assertDoesNotExist()
        for (row in listOf("Clear History…", "Clear Cookies and Site Data…")) {
            compose.onNodeWithText(row).performScrollTo().performClick()
            compose.waitForIdle()
            // The rows say so, and the dialog over them.
            compose.onAllNodesWithText(shared, substring = true).assertCountEquals(3)
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
        }
    }

    @Test
    fun aRecreatedSettingsKeepsItsPageAndTheRulesTypedSoFar() {
        val restore = StateRestorationTester(compose)
        restore.setContent { SettingsRoot(app, null) {} }
        compose.onNodeWithText("Ad Blocking").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("example.com##.banner")
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("MY FILTERS").assertExists()
        compose.onNode(hasSetTextAction()).assertTextContains("example.com##.banner")
        assertEquals("not saved yet", "", app.settings.current.customFilters)

        // Without unsaved typing the field shows the rules as they are now.
        compose.onNodeWithText("Save").performScrollTo().performClick()
        app.settings.update { it.copy(customFilters = it.customFilters + "\nshop.test##.popup") }
        restore.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assertTextContains("example.com##.banner\nshop.test##.popup")
    }

    @Test
    fun settingsHandlesTheConfigurationChangesTheBrowserHandles() {
        fun changes(cls: Class<*>) = app.packageManager.getActivityInfo(android.content.ComponentName(app, cls), 0).configChanges
        val browser = changes(BrowserActivity::class.java)
        assertTrue(browser and android.content.pm.ActivityInfo.CONFIG_FONT_SCALE != 0)
        assertEquals(browser, changes(SettingsActivity::class.java) and browser)
    }

    @Test
    fun aSettingsPageOpensAtItsTop() {
        compose.setContent { SettingsRoot(app, Page.APPEARANCE) {} }
        compose.onNodeWithText("Reset All Appearance Settings").performScrollTo()
        compose.onNodeWithText("Privacy & Permissions").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Settings for").assertIsDisplayed()
    }

    // ---- Reader and Edit Space --------------------------------------------------------------

    private fun webViews(v: android.view.View): List<WebView> = when (v) {
        is WebView -> listOf(v)
        is android.view.ViewGroup -> (0 until v.childCount).flatMap { webViews(v.getChildAt(it)) }
        else -> emptyList()
    }

    private fun article(c: WindowController): ReaderContent {
        val tab = app.store.openTab(c.currentSpace().id, "https://news.test/story", TabKind.TEMP, title = "Story")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        return ReaderContent(tab.id, "Story", null, "<p>Text</p>", null)
    }

    @Test
    fun readerKeepsItsPlaceWhileTheTextSizeAndFontChange() {
        val c = window("Reader")
        c.reader = article(c)
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val view = webViews(compose.activity.window.decorView).single()
        val loaded = shadowOf(view).lastLoadDataWithBaseURL
        assertNotNull(loaded)
        assertEquals("https://news.test/story", loaded.baseUrl)
        val zoom = view.settings.textZoom
        val font = view.settings.standardFontFamily
        // Loading the article again starts it at the top: size and font change in place.
        compose.onNodeWithContentDescription("Larger text").performClick()
        compose.waitForIdle()
        assertSame(loaded, shadowOf(view).lastLoadDataWithBaseURL)
        assertTrue("$zoom to ${view.settings.textZoom}", view.settings.textZoom > zoom)
        compose.onNodeWithContentDescription("Smaller text").performClick()
        compose.waitForIdle()
        assertEquals(zoom, view.settings.textZoom)
        compose.onNodeWithContentDescription("Toggle font").performClick()
        compose.waitForIdle()
        assertSame(loaded, shadowOf(view).lastLoadDataWithBaseURL)
        assertTrue("$font to ${view.settings.standardFontFamily}", view.settings.standardFontFamily != font)
        // The page underneath changing its address doesn't touch the article either.
        compose.runOnUiThread { c.engine.session(c.reader!!.tabId).url = "https://news.test/story#comments" }
        compose.waitForIdle()
        assertSame(loaded, shadowOf(view).lastLoadDataWithBaseURL)
    }

    @Test
    fun readerFollowsTheThemeSettingAndRemembersSizeAndFont() {
        val c = window("Reader look")
        val story = article(c)
        app.settings.update { it.copy(themeMode = ThemeMode.DARK) }
        c.reader = story
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        fun view() = webViews(compose.activity.window.decorView).single()
        // The device is in light mode here.
        assertTrue(shadowOf(view()).lastLoadDataWithBaseURL.data.contains("background:#181612"))
        repeat(3) { compose.onNodeWithContentDescription("Larger text").performClick() }
        compose.onNodeWithContentDescription("Toggle font").performClick()
        compose.waitForIdle()
        val zoom = view().settings.textZoom
        val font = view().settings.standardFontFamily
        assertTrue(zoom > 100)

        compose.onNodeWithContentDescription("Close Reader").performClick()
        compose.waitForIdle()
        assertEquals(0, webViews(compose.activity.window.decorView).size)
        compose.runOnUiThread { c.reader = story.copy(title = "Next story") }
        compose.waitForIdle()
        assertEquals(zoom, view().settings.textZoom)
        assertEquals(font, view().settings.standardFontFamily)
        assertEquals(22, app.settings.current.readerFontSize)
        assertEquals(false, app.settings.current.readerSerif)
    }

    @Test
    fun readersToolbarStaysClearOfTheStatusBarAndTheWindowHandle() {
        val c = window("Reader insets")
        c.reader = article(c)
        compose.setContent { BrowserScreen(c) }
        insets(status = 24)
        fun top() = compose.onNodeWithContentDescription("Close Reader").fetchSemanticsNode().boundsInRoot.top
        assertTrue("under a 24dp status bar: ${top()}", top() >= 24f)
        compose.runOnUiThread { c.floatingWindow = true }
        compose.waitForIdle()
        assertTrue("under the 30dp window handle: ${top()}", top() >= 30f)
        val view = webViews(compose.activity.window.decorView).single()
        val at = IntArray(2).also { view.getLocationInWindow(it) }
        assertTrue("the article ends above the resize bar: ${at[1] + view.height}", at[1] + view.height <= 800 - 14)
    }

    @Test
    fun theCompactSpaceEditorsButtonsStayClearOfTheStatusBarAndTheWindowHandle() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = window("Studio insets")
        c.studioSpaceId = c.currentSpace().id
        compose.setContent { BrowserScreen(c) }
        insets(status = 40)
        fun top() = compose.onNodeWithText("Done").fetchSemanticsNode().boundsInRoot.top
        assertTrue("under a 40dp status bar: ${top()}", top() >= 40f)
        insets(status = 0)
        compose.runOnUiThread { c.floatingWindow = true }
        compose.waitForIdle()
        assertTrue("under the 30dp window handle: ${top()}", top() >= 30f)
    }

    // ---- Addresses --------------------------------------------------------------------------

    private val phishing = "accounts.google.com.session-check.example.net"

    /** Every place showing [phishing] shows its end, the site it really is, whole or after an ellipsis. */
    private fun assertShowsTheRealSite(where: String, atLeast: Int = 1) {
        compose.waitForIdle()
        val nodes = compose.onAllNodesWithText(phishing, substring = true, useUnmergedTree = true).fetchSemanticsNodes()
        val layouts = nodes.mapNotNull { n ->
            val out = mutableListOf<TextLayoutResult>()
            n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
            out.firstOrNull()?.takeIf { n.size.width > 0 }
        }
        assertTrue("$where shows the address ${layouts.size} times", layouts.size >= atLeast)
        for (l in layouts) {
            val text = l.layoutInput.text.text
            val end = text.indexOf(phishing) + phishing.length
            assertTrue("$where cuts the end off “$text”", l.getLineEnd(l.lineCount - 1, visibleEnd = true) >= end)
        }
    }

    private fun phishingPage(c: WindowController): Tab {
        val tab = app.store.openTab(c.currentSpace().id, "https://$phishing/signin", TabKind.TEMP, title = "Sign in")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        return tab
    }

    @Test
    fun theSidebarAddressAlwaysShowsTheRealSite() {
        val c = window("Phishing")
        phishingPage(c)
        compose.setContent { BrowserScreen(c) }
        for (style in AddressStyle.entries) {
            compose.runOnUiThread { app.settings.update { it.copy(addressStyle = style) } }
            assertShowsTheRealSite("the $style address")
        }
        compose.runOnUiThread { app.settings.update { it.copy(addressStyle = AddressStyle.TWO_LINES) }; c.siteControls = true }
        assertShowsTheRealSite("Site Controls", atLeast = 3)
    }

    @Test
    fun theCompactAddressAlwaysShowsTheRealSite() {
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-port")
        val c = window("Phishing compact")
        phishingPage(c)
        compose.setContent { BrowserScreen(c) }
        assertShowsTheRealSite("the compact toolbar")
    }

    @Test
    fun aCustomTabsAddressAlwaysShowsTheRealSite() {
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-port")
        val intent = androidx.browser.customtabs.CustomTabsIntent.Builder().build().intent
            .setData(android.net.Uri.parse("https://$phishing/signin")).setPackage(app.packageName)
        val built = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup()
        assertShowsTheRealSite("the Custom Tab toolbar")
        built.pause().stop().destroy()
    }

    // ---- Badge and Site Controls ------------------------------------------------------------

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-xxhdpi")
    fun theNewDownloadBadgeIsAWholeCircleWithItsNumberInTheMiddle() {
        val c = window("Badge")
        c.newDownloads = 8
        compose.setContent { BrowserScreen(c) }
        compose.waitForIdle()
        val button = compose.onNodeWithContentDescription("Archive, History and Downloads, 8 new downloads").fetchSemanticsNode().boundsInRoot
        val root = compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
        val image = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { root.draw(android.graphics.Canvas(image)) }
        // The badge, 16dp wide on the button's top right corner: at 3 pixels per dp.
        val accent = SpaceThemes.resolve(c.currentSpace().theme, null, false).accent
        val fill = android.graphics.Color.rgb((accent.red * 255).toInt(), (accent.green * 255).toInt(), (accent.blue * 255).toInt())
        fun near(p: Int, q: Int, by: Int) = listOf(16, 8, 0).all { kotlin.math.abs((p shr it and 255) - (q shr it and 255)) <= by }
        val xs = (button.right.toInt() - 60)..(button.right.toInt() + 15)
        val ys = (button.top.toInt() - 15)..(button.top.toInt() + 60)
        val badge = ys.flatMap { y -> xs.filter { x -> near(image.getPixel(x, y), fill, 6) }.map { it to y } }
        val left = badge.minOf { it.first }; val right = badge.maxOf { it.first }
        val top = badge.minOf { it.second }; val bottom = badge.maxOf { it.second }
        // Its edges are blended with what is behind, so up to a pixel is missing on each side: cut off at the capsule, 3 were.
        assertTrue("its whole height: ${bottom - top + 1}", bottom - top + 1 in 46..48)
        assertTrue("its whole width: ${right - left + 1}", right - left + 1 in 46..48)
        // The digit: what isn't the badge's colour, well inside the circle.
        val middle = (left + right) / 2
        val digit = (top + 6..bottom - 6).filter { y -> (middle - 6..middle + 6).any { x -> !near(image.getPixel(x, y), fill, 60) } }
        val above = digit.min() - top; val below = bottom - digit.max()
        assertTrue("the number is in the middle: $above above, $below below", kotlin.math.abs(above - below) <= 4)
    }

    @Test
    fun privatePagesHaveDeveloperToolsInSiteControls() {
        val c = WindowController(app, "screens-devtools")
        c.togglePrivate(openStartPage = false)
        val tab = app.store.openTab(c.currentSpace().id, "https://secret.example/", TabKind.TEMP, title = "Secret")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("Developer Tools").assertExists()
        compose.onNodeWithText("Add to Home Screen").assertDoesNotExist()
        c.togglePrivate()
    }
}

/** Peek, in a real window so its page is attached. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PeekScreenTest {
    @get:Rule val compose = createAndroidComposeRule<BrowserActivity>()

    private val app get() = compose.activity.application as StrataApp
    private val c get() = compose.activity.controller

    private fun peek(url: String = "https://example.net/"): TabSession {
        compose.runOnUiThread {
            val tab = app.store.openTab(c.currentSpace().id, "https://example.com/", TabKind.TEMP).id
            c.select(tab)
            c.peekUrl(url, app.engine.session(tab))
        }
        compose.waitForIdle()
        return c.peek!!.session
    }

    @Test
    fun aPeekSaysWhyItsPageDidntOpenAndCanGoOn() {
        val page = peek("https://only-http.test/")
        compose.runOnUiThread { page.error = PageError.Insecure("http://only-http.test/") }
        compose.onNodeWithText("This site doesn't support a secure connection").assertExists()
        compose.onNodeWithText("Continue to http://only-http.test").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("http://only-http.test/", shadowOf(page.webView!!).lastLoadedUrl)
        compose.onNodeWithText("This site doesn't support a secure connection").assertDoesNotExist()

        // It opened straight at a page that didn't load: going back closes it.
        compose.runOnUiThread { page.error = PageError.Blocked("https://ads.test/") }
        compose.onNodeWithText("Go back").performScrollTo().performClick()
        compose.waitForIdle()
        assertNull(c.peek)
    }

    @Test
    fun aCrashedPeekOffersReloadAndComesBack() {
        val page = peek()
        val view = page.webView!!
        compose.runOnUiThread {
            shadowOf(view).webViewClient.onRenderProcessGone(view, object : android.webkit.RenderProcessGoneDetail() {
                override fun didCrash() = true
                override fun rendererPriorityAtExit() = 0
            })
        }
        compose.onNodeWithText("This page crashed").assertExists()
        assertNull(page.webView)
        compose.onNodeWithText("Reload").performClick()
        compose.waitForIdle()
        assertNotNull("the page is back", page.webView)
        assertTrue("on screen", page.webView!!.isAttachedToWindow)
        compose.onNodeWithText("This page crashed").assertDoesNotExist()

        // Closed, its page stays gone: nothing re-creates it.
        compose.runOnUiThread { c.closePeek() }
        compose.waitForIdle()
        assertNull(app.engine.peekSession(page.tabId))
    }

    @Test
    fun aPeekWhosePageClosesItselfCloses() {
        val page = peek()
        compose.runOnUiThread { shadowOf(page.webView!!).webChromeClient.onCloseWindow(page.webView!!) }
        compose.waitForIdle()
        assertNull(c.peek)
        assertNull(app.engine.peekSession(page.tabId))
    }

    /** The page in the Peek opens a window; returns the new tab's id. */
    private fun popup(page: TabSession, dialog: Boolean): String {
        val before = app.store.current.tabs.map { it.id }.toSet()
        compose.runOnUiThread {
            val wv = page.webView!!
            val msg = android.os.Message.obtain(android.os.Handler(android.os.Looper.getMainLooper()), 0, wv.WebViewTransport())
            shadowOf(wv).webChromeClient.onCreateWindow(wv, dialog, true, msg)
        }
        compose.waitForIdle()
        return app.store.current.tabs.single { it.id !in before && it.id != page.tabId }.id
    }

    @Test
    fun aSignInPopupFromAPeekShowsAndReturnsToThePageThatOpenedIt() {
        val page = peek("https://shop.test/login")
        val opener = page.webView!!
        val popup = popup(page, dialog = true)
        assertNull("the Peek no longer covers it", c.peek)
        assertEquals(popup, c.selectedTabId())
        // The page waiting for the sign-in is a tab now, still the same page.
        assertEquals("https://shop.test/login", app.store.current.tab(page.tabId)?.url)
        assertSame(opener, app.engine.peekSession(page.tabId)?.webView)

        compose.runOnUiThread { c.onPageClosedItself(popup) }
        compose.waitForIdle()
        assertNull(app.store.current.tab(popup))
        assertEquals("back to the page that asked", page.tabId, c.selectedTabId())
    }

    @Test
    fun aPopupFromAPeekInACustomTabClosesBackToThePageThatOpenedIt() {
        val intent = androidx.browser.customtabs.CustomTabsIntent.Builder().build().intent
            .setData(android.net.Uri.parse("https://example.com/")).setPackage(app.packageName)
        val built = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup()
        val custom = built.get().controller
        compose.waitForIdle()
        val first = custom.selectedTabId()!!
        compose.runOnUiThread { custom.peekUrl("https://shop.test/login", app.engine.session(first)) }
        compose.waitForIdle()
        val page = custom.peek!!.session
        val popup = popup(page, dialog = true)
        assertNull(custom.peek)
        assertEquals(listOf(first, page.tabId, popup), custom.customTabStack.toList())
        assertTrue("not listed as tabs", custom.customTabStack.all { app.store.current.tab(it)!!.hidden })
        compose.runOnUiThread { custom.onPageClosedItself(popup) }
        compose.waitForIdle()
        assertEquals(page.tabId, custom.selectedTabId())
        built.pause().stop().destroy()
    }

    @Test
    fun aLinkAPeekOpensInTheBackgroundShowsOnlyWhenAsked() {
        val page = peek()
        val opened = popup(page, dialog = false)
        assertNotNull("the Peek stays", c.peek)
        assertNull(app.store.current.tab(page.tabId))
        assertEquals("Opened in background", c.notice?.text)
        compose.runOnUiThread { c.notice?.action?.invoke() }
        compose.waitForIdle()
        assertNull(c.peek)
        assertEquals(opened, c.selectedTabId())
        assertNotNull(app.store.current.tab(page.tabId))
    }

    @Test
    fun aPeekIsDiscardedWhenItsSpaceLocksAgain() {
        val space = c.currentSpace()
        compose.runOnUiThread {
            app.store.updateSpaceSettings(space.id) { it.copy(lockWithBiometrics = true) }
            app.unlock(space)
        }
        val page = peek("https://example.net/relock")
        compose.runOnUiThread { app.unlockedSpaces.clear() }
        compose.waitForIdle()
        assertNull(c.peek)
        assertNull(app.engine.peekSession(page.tabId))
    }

    @Test
    fun aPeekIsDiscardedWhenItsOriginSpaceIsDeleted() {
        val origin = c.currentSpace()
        val page = peek("https://example.net/origin")
        val elsewhere = app.store.createSpace("Elsewhere", "E", origin.theme)
        compose.runOnUiThread { c.switchSpace(elsewhere.id) }
        compose.waitForIdle()
        assertNotNull("an ordinary Space switch keeps the Peek", c.peek)
        var deleted = false
        compose.runOnUiThread { deleted = app.deleteSpace(origin.id) }
        compose.waitForIdle()
        assertTrue(deleted)
        assertNull(c.peek)
        assertNull(app.engine.peekSession(page.tabId))
    }

    @Test
    fun aLinkFromAPeekOpensInThePeeksSpace() {
        val page = peek()
        val home = c.currentSpace().id
        compose.runOnUiThread { c.switchSpace(app.store.createSpace("Elsewhere", "🧭", c.currentSpace().theme).id) }
        compose.runOnUiThread { compose.activity.openLinkFromPage(page, "https://example.net/next", background = true) }
        compose.waitForIdle()
        assertEquals(home, app.store.current.tabs.single { it.url == "https://example.net/next" }.spaceId)
        compose.runOnUiThread { compose.activity.openLinkFromPage(page, "https://example.net/front", background = false) }
        compose.waitForIdle()
        assertNull(c.peek)
        assertEquals("https://example.net/front", app.store.current.tab(c.selectedTabId())?.url)
    }
}
