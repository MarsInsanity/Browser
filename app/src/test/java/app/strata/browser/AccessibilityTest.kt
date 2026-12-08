package app.strata.browser

import androidx.compose.ui.test.onFirst
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertCountEquals
import app.strata.browser.ui.studio.ColorPicker
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.AppSettings
import app.strata.browser.data.ThemeMode
import app.strata.browser.engine.MediaState
import app.strata.browser.engine.PagePrompt
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.Notice
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.Utility
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.sidebar.MenuEntry
import androidx.compose.material.icons.rounded.Delete
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.PagePromptDialog
import app.strata.browser.ui.settings.Page
import app.strata.browser.ui.settings.SettingsRoot
import app.strata.browser.ui.theme.Palettes
import app.strata.browser.ui.theme.SpaceThemes
import app.strata.browser.ui.theme.StrataTheme
import app.strata.browser.ui.theme.paintedBackground
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What TalkBack, Switch Access, Voice Access and keyboard users get from the browser chrome. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class AccessibilityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    @Test
    fun sidebarRowsOfferTheirClickAndMenuToAccessibilityServices() {
        val c = WindowController(app, "a11y-actions")
        val space = c.currentSpace()
        val folder = app.store.createFolder(space.id, "Reading list")
        app.store.openTab(space.id, "https://example.com/a", TabKind.SAVED, title = "Article", folderId = folder.id)
        val tab = app.store.openTab(space.id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.setContent { BrowserScreen(c) }

        compose.onNodeWithContentDescription("Example page").assertHasClickAction().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(tab.id, c.selectedTabId())

        // The folder menu otherwise opens only on a long press or a right click.
        compose.onNodeWithContentDescription("Reading list").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
        compose.onNodeWithText("New Nested Folder").assertExists()
    }

    @Test
    fun noticesAndSheetsAreAnnouncedWhenTheyAppear() {
        val c = WindowController(app, "a11y-announce")
        val tab = app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.siteControls = true
        c.notice = Notice("Tab deleted", "Undo") {}
        compose.setContent { BrowserScreen(c) }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and hasAnyDescendant(hasText("Tab deleted"))).assertExists()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Site controls")).assertExists()
    }

    @Test
    fun settingsSwitchesReadTheirTitle() {
        compose.setContent { SettingsRoot(app, Page.GENERAL) {} }
        compose.onNode(isToggleable() and hasText("Start on new tab")).assertExists()
    }

    @Test
    fun thePermissionPromptSaysWhatItsCheckboxRemembers() {
        val prompt = PagePrompt.Permission("https://meet.example", listOf(android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE)) { _, _ -> }
        compose.setContent { PagePromptDialog(prompt) }
        compose.onNode(isToggleable()).assertTextContains("Remember for this site").assertIsOn().performClick()
        compose.onNode(isToggleable()).assertIsOff()
    }

    @Test
    fun themeControlsAndPrimaryTextStandOutFromEverySurface() {
        val schemes = mutableMapOf<ThemeMode, androidx.compose.material3.ColorScheme>()
        compose.setContent {
            for (mode in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
                StrataTheme(AppSettings(themeMode = mode)) { schemes[mode] = androidx.compose.material3.MaterialTheme.colorScheme }
            }
        }
        compose.waitForIdle()
        fun contrast(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color) =
            androidx.core.graphics.ColorUtils.calculateContrast(a.toArgb(), b.toArgb())
        for ((mode, s) in schemes) {
            // An off Switch and text field borders are drawn in outline (WCAG 1.4.11: 3:1).
            for (surface in listOf(s.surface, s.background, s.surfaceContainerHigh, s.surfaceContainerHighest)) {
                org.junit.Assert.assertTrue("$mode outline on $surface", contrast(s.outline, surface) >= 3.0)
            }
            org.junit.Assert.assertTrue("$mode text on primary", contrast(s.onPrimary, s.primary) >= 4.5)
        }
        val dark = schemes.getValue(ThemeMode.DARK)
        org.junit.Assert.assertTrue("dark primary text", contrast(dark.primary, dark.surfaceContainerHigh) >= 4.5)
    }

    @Test
    fun lightAccentsGiveWayOnLightSurfaces() {
        val white = androidx.compose.ui.graphics.Color.White
        val primary = androidx.compose.ui.graphics.Color(0xFF2B6CC4)
        fun colors(id: String) = SpaceThemes.resolve(Palettes.themeFor(Palettes.byId(id)!!))
        // Sunset's near-white accent would make the palette's caret and selection invisible.
        for (id in listOf("sunset", "ocean", "orchid", "harbor")) assertEquals(id, primary, colors(id).accentOn(white, primary))
        // Dark accents stay.
        for (id in listOf("lagoon", "citrus", "lilac")) assertEquals(id, colors(id).accent, colors(id).accentOn(white, primary))
    }

    @Test
    fun letterTilesKeepTheirLetterInsideAtLargeFontSizes() {
        var tilePx = 0f
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            tilePx = with(d) { 18.dp.toPx() }
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale = 2f)) {
                Favicon("https://example.com/", null, 18.dp, androidx.compose.ui.graphics.Color.Blue)
            }
        }
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("E").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        // The line used to inherit a 24sp line height: 48dp at 200%, so the letter landed below the 18dp tile.
        org.junit.Assert.assertTrue("line ${layouts.single().getLineBottom(0)} px in a $tilePx px tile", layouts.single().getLineBottom(0) <= tilePx)
    }

    @Test
    fun theCustomTabToolbarKeepsTheAddressUnderTheTitleAtLargeFontSizes() {
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        val intent = androidx.browser.customtabs.CustomTabsIntent.Builder().setShowTitle(true).build().intent
            .setData(android.net.Uri.parse("https://github.com/explore")).setPackage(app.packageName)
        val built = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup()
        try {
            app.engine.session(built.get().controller.customTabStack.single()).title = "Explore GitHub"
            compose.waitForIdle()
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("github.com").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            org.junit.Assert.assertFalse("the address is cut off", layouts.single().didOverflowHeight)
        } finally {
            built.pause().stop().destroy()
            org.robolectric.RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test
    fun paletteRowsKeepTheirAddressLineAtLargeFontSizes() {
        val c = WindowController(app, "a11y-palette-scale")
        app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP, title = "Example page")
        c.paletteText = ""
        c.palette = PaletteMode.EDIT
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale = 1.5f)) {
                BrowserScreen(c)
            }
        }
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("example.org").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        org.junit.Assert.assertFalse("the address under the title is cut off", layouts.single().didOverflowHeight)
    }

    @Test
    fun theReadabilityFadeIsPaintedUnderTheTextItChoseFor() {
        val sunset = Palettes.themeFor(Palettes.byId("sunset")!!)
        val faded = SpaceThemes.resolve(sunset.copy(readabilityFade = 0.45f))
        // The fade switches Sunset to white text: it must be drawn on the darkened colors, not the raw orange.
        org.junit.Assert.assertTrue(faded.lightContent)
        for (stop in faded.paintedBackground) {
            val ratio = androidx.core.graphics.ColorUtils.calculateContrast(faded.content.toArgb(), stop.toArgb())
            org.junit.Assert.assertTrue("white text on $stop: $ratio", ratio >= 3.0)
        }
        assertEquals(SpaceThemes.resolve(sunset).background, SpaceThemes.resolve(sunset).paintedBackground)
    }

    @Test
    fun aLockedSpaceKeepsItsPageOutAndFocusesUnlock() {
        val c = WindowController(app, "a11y-locked")
        val space = c.currentSpace()
        app.store.updateSpaceSettings(space.id) { it.copy(lockWithBiometrics = true) }
        app.unlockedSpaces.add(space.id)
        var inputModes: androidx.compose.ui.input.InputModeManager? = null
        compose.setContent { inputModes = androidx.compose.ui.platform.LocalInputModeManager.current; BrowserScreen(c) }
        compose.onNodeWithText("or enter an address", substring = true).assertExists()
        // Back from the background with a hardware keyboard in use: the Space locks again.
        compose.runOnUiThread {
            inputModes!!.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard)
            app.unlockedSpaces.remove(space.id)
        }
        // Over the page (and in the sidebar's Space list).
        compose.onAllNodesWithText("Space Locked").onFirst().assertExists()
        compose.onNodeWithText("Unlock ${space.name}").assertIsFocused()
        // The start page (the page of an empty Space) isn't composed under the lock screen.
        compose.onNodeWithText("or enter an address", substring = true).assertDoesNotExist()
        compose.runOnUiThread { app.unlockedSpaces.add(space.id) }
        compose.onNodeWithText("or enter an address", substring = true).assertExists()
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    fun aNarrowSettingsWindowCanBeUsedWithAKeyboard() {
        // Below 720dp the first screen is only the list of pages.
        org.robolectric.RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        compose.setContent { SettingsRoot(app, null) {} }
        val general = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.RequestFocus) and hasText("Browsing and startup"))
        general.performSemanticsAction(SemanticsActions.RequestFocus)
        general.assertIsFocused()
        general.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        compose.waitForIdle()
        compose.onNode(isToggleable() and hasText("Start on new tab")).assertExists()
    }

    @Test
    fun textOnAccentsUsesWhicheverInkReadsBetter() {
        val ink = androidx.compose.ui.graphics.Color(0xFF172238)
        // Custom accents offered in Settings and Studio: gold, sand and sky took white text (2-2.6:1).
        for (accent in listOf(0xFFE0AB40, 0xFFD1B88F, 0xFF59A8D6, 0xFFC76174)) {
            assertEquals(ink, SpaceThemes.inkOn(androidx.compose.ui.graphics.Color(accent)))
        }
        for (accent in listOf(0xFF172238, 0xFF2B6CC4, 0xFF8168BE)) {
            assertEquals(androidx.compose.ui.graphics.Color.White, SpaceThemes.inkOn(androidx.compose.ui.graphics.Color(accent)))
        }
    }

    @Test
    fun letterTilesUseDarkInkOnLightTints() {
        compose.setContent { Favicon("https://example.com/", null, 18.dp, androidx.compose.ui.graphics.Color(0xFFFFF7EB)) }
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("E").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF172238), layouts.single().layoutInput.style.color)
    }

    @Test
    fun theCustomTabToolbarUsesDarkTextOnMidToneAppColors() {
        val intent = androidx.browser.customtabs.CustomTabsIntent.Builder()
            .setDefaultColorSchemeParams(androidx.browser.customtabs.CustomTabColorSchemeParams.Builder().setToolbarColor(0xFF00BCD4.toInt()).build())
            .build().intent.setData(android.net.Uri.parse("https://github.com/explore")).setPackage(app.packageName)
        val built = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup()
        try {
            compose.waitForIdle()
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("github.com").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            // White on this cyan was 2.3:1; dark text is 7.5:1.
            assertEquals(androidx.compose.ui.graphics.Color(0xFF1C1B1F), layouts.single().layoutInput.style.color)
        } finally {
            built.pause().stop().destroy()
        }
    }

    @Test
    fun muteControlsSayWhatATapWillDo() {
        val c = WindowController(app, "a11y-mute")
        val tab = app.store.openTab(c.currentSpace().id, "https://radio.example/", TabKind.TEMP, title = "Radio")
        c.engine.session(tab.id).media = MediaState(has = true, playing = true, muted = false)
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithContentDescription("Mute tab").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        org.junit.Assert.assertTrue(c.engine.session(tab.id).audioMuted)
        compose.onNodeWithContentDescription("Unmute tab").assertExists()
    }

    @Test
    fun deleteMenuItemsReadOnDarkMenus() {
        var menu = androidx.compose.ui.graphics.Color.Unspecified
        compose.setContent {
            StrataTheme(AppSettings(themeMode = ThemeMode.DARK)) {
                menu = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainer
                androidx.compose.material3.DropdownMenu(true, {}) {
                    MenuEntry("Delete Tab", androidx.compose.material.icons.Icons.Rounded.Delete, danger = true) {}
                }
            }
        }
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("Delete Tab").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val red = layouts.single().layoutInput.style.color
        val ratio = androidx.core.graphics.ColorUtils.calculateContrast(red.toArgb(), menu.toArgb())
        // Ink.danger was 2.3:1 on the dark menu.
        org.junit.Assert.assertTrue("Delete on the dark menu: $ratio", ratio >= 4.5)
    }

    @Test
    fun clearHistoryIsDrawnInTheSpaceTextColour() {
        val c = WindowController(app, "a11y-clear-history")
        app.history.recordVisit(c.currentSpace().storageId, "https://example.org/", "Example page")
        app.history.awaitWrites()
        c.utility = Utility.HISTORY
        compose.setContent { BrowserScreen(c) }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Clear History…").fetchSemanticsNodes().isNotEmpty() }
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("Clear History…").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        // A fixed coral (#E9604B) read 1.1-2.7:1 on most Spaces; the Space's own ink is what its text tone was chosen for.
        val color = layouts.single().layoutInput.style.color
        org.junit.Assert.assertTrue("$color", color == androidx.compose.ui.graphics.Color(0xFFFFFDF7) || color == androidx.compose.ui.graphics.Color(0xFF172238))
    }

    @Test
    fun siteControlsKeepWrappedLabelsAtLargeFontSizes() {
        val c = WindowController(app, "a11y-site-scale")
        val tab = app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.siteControls = true
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale = 2f)) {
                BrowserScreen(c)
            }
        }
        fun layout(text: String): androidx.compose.ui.text.TextLayoutResult {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(text).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            return layouts.single()
        }
        // The 46dp rows cut a wrapped label's second line off.
        org.junit.Assert.assertFalse(layout("Clear Cookies and Site Data").didOverflowHeight)
        org.junit.Assert.assertFalse(layout("Translate Page (Google Translate)").didOverflowHeight)
        // The top actions show only their symbols: their names are read whole, not cut to "Copy Li…".
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Copy Link") and androidx.compose.ui.test.hasClickAction()).assertExists()
    }

    @Test
    fun theZoomReadoutSaysItResetsTheZoom() {
        val c = WindowController(app, "a11y-zoom")
        val tab = app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.engine.session(tab.id).zoom = 125
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Reset zoom") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "125%"))
            .assertHasClickAction()
    }

    @Test
    fun eachControlIsReadAsOneStop() {
        val c = WindowController(app, "a11y-merge")
        app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.setContent { BrowserScreen(c) }
        // A tab row is one node with its title; the favicon's fallback letter isn't read with it.
        val row = compose.onNodeWithContentDescription("Example page").fetchSemanticsNode().config
        org.junit.Assert.assertTrue(row[SemanticsProperties.Text].any { it.text == "Example page" })
        org.junit.Assert.assertTrue(row[SemanticsProperties.Text].none { it.text == "E" })
        // A chrome button says its name once, not again for its icon.
        assertEquals(listOf("Settings"), compose.onNodeWithContentDescription("Settings").fetchSemanticsNode().config[SemanticsProperties.ContentDescription])
    }

    @Test
    fun theCompactTabsButtonSaysHowManyTabsAreOpen() {
        org.robolectric.RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = WindowController(app, "a11y-tab-count")
        val space = c.currentSpace().id
        app.store.openTab(space, "https://example.org/", TabKind.TEMP, title = "Example page")
        val open = app.store.current.tabsIn(space).count { it.kind == TabKind.TEMP }
        compose.setContent { BrowserScreen(c) }
        // It used to be read as a bare number: the count was the only text in it.
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Tabs") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "$open open"))
            .assertHasClickAction()
    }

    @Test
    fun theCompactAddressLongPressActionSaysItOpensANewTab() {
        org.robolectric.RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = WindowController(app, "a11y-compact-address")
        val space = c.currentSpace().id
        app.store.openTab(space, "https://example.org/", TabKind.TEMP, title = "Example page")
        val before = app.store.current.tabsIn(space).size
        compose.setContent { BrowserScreen(c) }
        // Holding the compact address opens a new tab, not a menu: its action must say so.
        val address = compose.onNode(SemanticsMatcher("long press labelled New Tab") { SemanticsActions.OnLongClick in it.config && it.config[SemanticsActions.OnLongClick].label == "New Tab" })
        address.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitForIdle()
        assertEquals(before + 1, app.store.current.tabsIn(space).size)
    }

    @Test
    fun currentExpandedAndUnavailableStatesAreExposed() {
        val c = WindowController(app, "a11y-states")
        val space = c.currentSpace()
        val folder = app.store.createFolder(space.id, "Reading list")
        app.store.openTab(space.id, "https://example.com/a", TabKind.SAVED, title = "Article", folderId = folder.id)
        app.store.openTab(space.id, "https://example.net/", TabKind.TEMP, title = "Other page")
        val tab = app.store.openTab(space.id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.runOnUiThread { c.select(tab.id) }
        compose.setContent { BrowserScreen(c) }
        // The current tab and Space, otherwise shown only by their fill.
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Example page") and androidx.compose.ui.test.isSelected()).assertExists()
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Other page") and androidx.compose.ui.test.isNotSelected()).assertExists()
        compose.onNode(androidx.compose.ui.test.hasContentDescription(space.name) and androidx.compose.ui.test.isSelected()).assertHasClickAction()
        // Folders say whether they are open, and open and close from their actions.
        val expanded = app.store.current.folder(folder.id)!!.expanded
        val row = compose.onNodeWithContentDescription("Reading list")
        row.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, if (expanded) "Expanded" else "Collapsed"))
        row.performSemanticsAction(if (expanded) SemanticsActions.Collapse else SemanticsActions.Expand)
        compose.waitForIdle()
        assertEquals(!expanded, app.store.current.folder(folder.id)!!.expanded)
        // Back with no history is an unavailable button, not a picture.
        compose.onNodeWithContentDescription("Back").assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
    }

    @Test
    fun siteControlsTogglesAreSwitches() {
        val c = WindowController(app, "a11y-site-toggles")
        val tab = app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.siteControls = true
        compose.setContent { BrowserScreen(c) }
        val desktop = androidx.compose.ui.state.ToggleableState(c.engine.session(tab.id).desktop)
        compose.onNode(isToggleable() and hasText("Desktop Site")).assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, desktop))
        compose.onNode(isToggleable() and hasText("Reader")).assertIsOff()
        // An action, with no "Off" under it.
        compose.onNodeWithContentDescription("Block Element").assertHasClickAction().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState))
    }

    @Test
    fun accentChoicesAndColorSwatchesAreNamed() {
        app.settings.update { it.copy(followSpaceAccent = false) }
        compose.setContent { SettingsRoot(app, Page.APPEARANCE) {} }
        // Twelve chips labelled "■" before: no way to tell them apart, seen or heard.
        compose.onAllNodesWithText("■").assertCountEquals(0)
        compose.onNodeWithText("Gold").performScrollTo().assertHasClickAction()
    }

    @Test
    fun studioColorSwatchesAreNamed() {
        compose.setContent { ColorPicker(androidx.compose.ui.graphics.Color.Red) {} }
        compose.onNodeWithContentDescription("Gold").assertHasClickAction()
        compose.onNodeWithContentDescription("Paper").assertHasClickAction()
    }

    @Test
    fun touchingAPlayingTabsIconSelectsTheTab() {
        val c = WindowController(app, "a11y-badge-touch")
        val space = c.currentSpace().id
        val radio = app.store.openTab(space, "https://radio.example/", TabKind.TEMP, title = "Radio")
        val other = app.store.openTab(space, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.runOnUiThread { c.select(other.id) }
        c.engine.session(radio.id).media = MediaState(has = true, playing = true, muted = false)
        compose.setContent { BrowserScreen(c) }
        // On the favicon, within the 48dp touch area Compose gives the 13dp speaker badge.
        compose.onNodeWithContentDescription("Radio").performTouchInput { click(androidx.compose.ui.geometry.Offset(22.dp.toPx(), centerY)) }
        compose.waitForIdle()
        assertEquals(radio.id, c.selectedTabId())
        org.junit.Assert.assertFalse(c.engine.session(radio.id).audioMuted)
        // A mouse click on the badge still mutes.
        compose.onNodeWithContentDescription("Mute tab").performMouseInput { click(center) }
        compose.waitForIdle()
        org.junit.Assert.assertTrue(c.engine.session(radio.id).audioMuted)
    }

    @Test
    fun theCompactTabCountStaysInsideItsSquareAtLargeFontSizes() {
        org.robolectric.RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = WindowController(app, "a11y-tab-count-scale")
        val space = c.currentSpace().id
        repeat(12) { app.store.openTab(space, "https://example.org/$it", TabKind.TEMP, title = "Example $it") }
        val open = app.store.current.tabsIn(space).count { it.kind == TabKind.TEMP }
        var px = 0f
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            px = with(d) { 14.5.dp.toPx() }
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale = 2f)) {
                BrowserScreen(c)
            }
        }
        // Two sp digits at 200% were about 21dp wide on a 15dp square.
        val digits = compose.onNodeWithText("$open", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("count ${digits.width} x ${digits.height} px in a $px px square", digits.width <= px && digits.height <= px)
    }

    @Test
    fun aNoticeStaysWhileThePointerRestsOnIt() {
        val c = WindowController(app, "a11y-notice-hover")
        c.notice = Notice("3 tabs cleared", "Undo") {}
        compose.setContent { BrowserScreen(c) }
        compose.onNodeWithText("3 tabs cleared").performMouseInput { moveTo(center) }
        compose.mainClock.advanceTimeBy(20_000)
        compose.waitForIdle()
        org.junit.Assert.assertNotNull("dismissed while hovered", c.notice)
        compose.onNodeWithText("3 tabs cleared").performMouseInput { moveTo(androidx.compose.ui.geometry.Offset(-2000f, -2000f)) }
        compose.mainClock.advanceTimeBy(20_000)
        compose.waitForIdle()
        org.junit.Assert.assertNull(c.notice)
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    fun paletteArrowKeysScrollOnlyWhenTheRowIsOutOfView() {
        val c = WindowController(app, "a11y-palette-keys")
        val space = c.currentSpace().id
        repeat(6) { app.store.openTab(space, "https://example.org/$it", TabKind.TEMP, title = "Example $it") }
        c.paletteText = ""
        c.palette = PaletteMode.EDIT
        compose.setContent { BrowserScreen(c) }
        val field = compose.onNode(androidx.compose.ui.test.hasSetTextAction())
        val inPalette = androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("palette-sheet"))
        // The second row is already in view: the list stays put, header included.
        field.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionDown) }
        compose.waitForIdle()
        compose.onNodeWithText("Recent Tabs").assertIsDisplayed()
        // Down to the last row: it is scrolled into view, and the list never loses the selection.
        repeat(12) {
            field.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionDown) }
            compose.waitForIdle()
            compose.onNode(androidx.compose.ui.test.isSelected() and inPalette).assertIsDisplayed()
        }
        repeat(12) {
            field.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionUp) }
            compose.waitForIdle()
            compose.onNode(androidx.compose.ui.test.isSelected() and inPalette).assertIsDisplayed()
        }
        compose.onNodeWithText("Recent Tabs").assertIsDisplayed()
    }

    @Test
    fun studioKeepsTheAccentWellInANarrowWindowAtLargeFontSizes() {
        org.robolectric.RuntimeEnvironment.setQualifiers("w400dp-h891dp-port")
        val c = WindowController(app, "a11y-studio-narrow")
        val space = c.currentSpace()
        app.store.updateSpace(space.id) { it.copy(theme = Palettes.themeFor(Palettes.byId("harbor")!!)) }
        c.studioSpaceId = space.id
        var well = 0f
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            well = with(d) { 40.dp.toPx() }
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale = 1.5f)) {
                BrowserScreen(c)
            }
        }
        // Three gradient stops, Remove and Accent no longer fit on one line: the row wraps.
        val accent = compose.onNodeWithContentDescription("Accent").fetchSemanticsNode().boundsInRoot
        assertEquals(well, accent.width, 1f)
    }

    @Test
    fun aCustomTabSheetExpandsAndCollapsesFromItsMenu() {
        val intent = androidx.browser.customtabs.CustomTabsIntent.Builder().setInitialActivityHeightPx(900).build().intent
            .setData(android.net.Uri.parse("https://github.com/explore")).setPackage(app.packageName)
        val built = org.robolectric.Robolectric.buildActivity(CustomTabActivity::class.java, intent).setup()
        try {
            val c = built.get().controller
            org.junit.Assert.assertTrue(c.customTab!!.partial)
            // Not only by dragging the toolbar: from More, for TalkBack, Switch Access and keyboards.
            compose.onNodeWithContentDescription("More").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Expand").performClick()
            compose.waitForIdle()
            org.junit.Assert.assertTrue(c.customTabExpanded)
            compose.onNodeWithContentDescription("More").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Collapse").performClick()
            compose.waitForIdle()
            org.junit.Assert.assertFalse(c.customTabExpanded)
        } finally {
            built.pause().stop().destroy()
        }
    }

    @Test
    fun theNarrowestSidebarKeepsSettingsAndPageActions() {
        app.settings.update { it.copy(sidebarWidthDp = 164) }
        val c = WindowController(app, "a11y-narrow-sidebar")
        val tab = app.store.openTab(c.currentSpace().id, "https://example.org/", TabKind.TEMP, title = "Example page")
        compose.runOnUiThread { c.select(tab.id) }
        c.engine.session(tab.id).url = tab.url
        c.engine.session(tab.id).blocked = 123
        var min = 0f
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            min = with(d) { 28.dp.toPx() }
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale = 2f)) {
                BrowserScreen(c)
            }
        }
        // Settings was 0dp wide below a 184dp sidebar; Page actions gave way to a large blocked count.
        for (label in listOf("Settings", "Page actions", "Private Browsing", "Back")) {
            val b = compose.onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertTrue("$label is ${b.width} px wide", b.width >= min - 0.5f)
        }
    }

    @Test
    fun secondaryTextKeepsItsContrastOnEverySpace() {
        fun ratio(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color) =
            androidx.core.graphics.ColorUtils.calculateContrast(a.compositeOver(b).toArgb(), b.toArgb())
        for (p in Palettes.all) {
            val colors = SpaceThemes.resolve(Palettes.themeFor(p))
            for (stop in colors.paintedBackground) {
                val primary = ratio(colors.content, stop)
                val secondary = ratio(colors.contentSecondary, stop)
                // 4.5:1, or as much as the Space allows its main text (Ocean, Orchid, Harbor's bright end).
                org.junit.Assert.assertTrue("${p.name} secondary on $stop: $secondary (primary $primary)", secondary >= minOf(4.5, primary) - 0.05)
            }
        }
        // Where there's room, it stays lighter than the main text (Lilac, the default Work Space, was 4:1).
        val lilac = SpaceThemes.resolve(Palettes.themeFor(Palettes.byId("lilac")!!))
        org.junit.Assert.assertTrue(lilac.contentSecondary.alpha < 1f)
    }

    @Test
    fun theLoadingFillLeavesTheAddressReadable() {
        fun ratio(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color) =
            androidx.core.graphics.ColorUtils.calculateContrast(a.toArgb(), b.compositeOver(androidx.compose.ui.graphics.Color.Black).toArgb())
        for (p in Palettes.all + Palettes.private) {
            val colors = SpaceThemes.resolve(Palettes.themeFor(p))
            for (stop in colors.paintedBackground) {
                val filled = colors.accent.copy(alpha = colors.loadingFill).compositeOver(stop)
                val base = ratio(colors.content, stop)
                val loading = ratio(colors.content, filled)
                // Ocean and Orchid's near-white accents at 55% took the host to 1.5:1 while a page loaded.
                org.junit.Assert.assertTrue("${p.name}: $loading (without the fill $base)", loading >= minOf(4.5, base) - 0.05 || colors.loadingFill <= 0.15f)
            }
        }
        // Dark accents on light Spaces keep the spec's 55%.
        assertEquals(0.55f, SpaceThemes.resolve(Palettes.themeFor(Palettes.byId("citrus")!!)).loadingFill, 0.001f)
    }

    @Test
    fun slidersSayWhatTheySetAndTheirValue() {
        compose.setContent { SettingsRoot(app, Page.APPEARANCE) {} }
        val width = app.settings.state.value.sidebarWidthDp
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Sidebar width") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "$width dp"))
            .performScrollTo().assertExists()
    }
}
