package app.strata.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.model.TabKind
import app.strata.browser.ui.BrowserScreen
import app.strata.browser.ui.PaletteMode
import app.strata.browser.ui.WindowController
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Renders the real browser chrome on the JVM so layout changes can be reviewed as images. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-mdpi")
class ScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun seeded(): WindowController {
        val app = ApplicationProvider.getApplicationContext<StrataApp>()
        val store = app.store
        val space = store.current.orderedSpaces().first()
        if (store.current.tabsIn(space.id).isEmpty()) {
            listOf("https://mail.google.com" to "Gmail", "https://calendar.google.com" to "Calendar", "https://github.com" to "GitHub",
                "https://news.ycombinator.com" to "Hacker News", "https://www.figma.com" to "Figma")
                .forEach { (u, t) -> store.openTab(space.id, u, TabKind.PIN, title = t) }
            store.openTab(space.id, "https://en.wikipedia.org/wiki/Android", TabKind.SAVED, title = "Android — Wikipedia")
            val folder = store.createFolder(space.id, "Weekend trip")
            store.openTab(space.id, "https://www.alltrails.com/trail/us/california", TabKind.SAVED, title = "Best trails in California", folderId = folder.id)
            store.openTab(space.id, "https://www.booking.com", TabKind.SAVED, title = "Cabin booking", folderId = folder.id)
            val a = store.openTab(space.id, "https://developer.android.com/develop/ui/compose", title = "Jetpack Compose | Android Developers")
            store.openTab(space.id, "https://www.theverge.com", title = "The Verge")
            val b = store.openTab(space.id, "https://docs.rs/adblock", title = "adblock — Rust")
            store.openTab(space.id, "https://kotlinlang.org/docs/coroutines-overview.html", title = "Coroutines | Kotlin Documentation")
            store.createSplit(listOf(a.id, b.id))
        }
        return WindowController(app, "screenshot-window")
    }

    @Test
    fun wideSidebar() {
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-sidebar.png")
    }

    @Test
    fun widePalette() {
        val c = seeded()
        c.paletteText = ""
        c.palette = PaletteMode.EDIT
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-palette.png")
    }

    @Test
    fun wideStudio() {
        val c = seeded()
        c.studioSpaceId = c.currentSpace().id
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-studio.png")
    }

    @Test
    fun secondSpace() {
        val c = seeded()
        c.switchSpace(c.store.current.orderedSpaces()[1].id)
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/wide-work-space.png")
    }

    @Test
    fun compactTabViewer() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        c.tabViewer = true
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/compact-tabs.png")
    }

    @Test
    fun compactPage() {
        RuntimeEnvironment.setQualifiers("w411dp-h891dp-port")
        val c = seeded()
        compose.setContent { BrowserScreen(c) }
        compose.onRoot().captureRoboImage("screenshots/compact-page.png")
    }
}
