package app.strata.browser.ui.theme

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import app.strata.browser.data.AppSettings
import app.strata.browser.data.ThemeMode
import kotlin.math.cos
import kotlin.math.sin

object Ink {
    val ink = Color(0xFF172238)
    val slate = Color(0xFF2B3A5C)
    val charcoal = Color(0xFF28251F)
    val cinder = Color(0xFF181612)
    val cream = Color(0xFFFBF5E6)
    val paper = Color(0xFFFFFDF7)
    val parchment = Color(0xFFF6EEDB)
    val blue = Color(0xFF2B6CC4)
    val blueDark = Color(0xFF4F8EE0)
    val butter = Color(0xFFF2C14E)
    val coral = Color(0xFFE9604B)
    val sky = Color(0xFF62A9D8)
    val sage = Color(0xFF8DBF9A)
    val gold = Color(0xFF8A6A22)
    val hairline = Color(0xFFEADFC6)
    val danger = Color(0xFFB23225)
    val dangerDark = Color(0xFFEE6A5C)
    val success = Color(0xFF2F7042)
}

/** Sizes from the design tokens, scaled by the user's tab size and spacing settings. */
data class Metrics(
    val rowHeight: Dp,
    val pinHeight: Dp,
    val layerInset: Dp = 8.dp,
    val rowCorner: Dp,
    val nestedCorner: Dp,
    val rowGap: Dp,
    val textScale: Float,
    val sidebarWidth: Dp,
    val border: Dp,
    val pageCorner: Dp = 13.dp,
) {
    companion object {
        fun from(s: AppSettings, pointer: Boolean = false): Metrics {
            val scale = s.tabScale.coerceIn(0.6f, 1.4f)
            val row = if (pointer) maxOf(36f, 40f * scale) else maxOf(44f, 44f * scale)
            val r = s.cornerRadius.toFloat()
            val capsule = row / 2
            val outer = minOf(r + minOf(r, 4f), capsule)
            val top = maxOf(minOf(r, capsule), outer)
            val nested = maxOf(minOf(r, capsule), outer - 4f)
            return Metrics(
                rowHeight = row.dp,
                pinHeight = maxOf(44f, 47f * scale).dp,
                rowCorner = top.dp,
                nestedCorner = nested.dp,
                rowGap = (2f * s.spacing).dp,
                textScale = 1f + (scale - 1f) / 2f,
                sidebarWidth = s.sidebarWidthDp.coerceIn(164, 380).dp,
                border = s.borderDp.coerceIn(0, 10).dp,
            )
        }
    }
}

val LocalSpaceColors = staticCompositionLocalOf { SpaceThemes.resolve(Palettes.themeFor(Palettes.all[0])) }
val LocalMetrics = staticCompositionLocalOf { Metrics.from(AppSettings()) }
val LocalAppSettings = staticCompositionLocalOf { AppSettings() }

fun SpaceColors.backgroundBrush(): Brush {
    if (background.size == 1) return Brush.linearGradient(listOf(background[0], background[0]))
    // Angle in degrees, 90 = top to bottom.
    val rad = Math.toRadians(angle.toDouble())
    val dx = cos(rad).toFloat()
    val dy = sin(rad).toFloat()
    return object : androidx.compose.ui.graphics.ShaderBrush() {
        override fun createShader(size: androidx.compose.ui.geometry.Size): androidx.compose.ui.graphics.Shader {
            val cx = size.width / 2
            val cy = size.height / 2
            val half = (kotlin.math.abs(dx) * size.width + kotlin.math.abs(dy) * size.height) / 2
            return androidx.compose.ui.graphics.LinearGradientShader(
                from = androidx.compose.ui.geometry.Offset(cx - dx * half, cy - dy * half),
                to = androidx.compose.ui.geometry.Offset(cx + dx * half, cy + dy * half),
                colors = background,
            )
        }
    }
}

@Composable
fun isDark(settings: AppSettings): Boolean = when (settings.themeMode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

/** [dynamic]: menus and dialogs take the device's Material You colors too (Android 12+). */
@Composable
fun StrataTheme(settings: AppSettings, dynamic: Boolean = false, content: @Composable () -> Unit) {
    val dark = isDark(settings)
    val context = androidx.compose.ui.platform.LocalContext.current
    val scheme = if (dynamic && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
        if (dark) androidx.compose.material3.dynamicDarkColorScheme(context) else androidx.compose.material3.dynamicLightColorScheme(context)
    } else if (dark) {
        darkColorScheme(
            primary = Ink.blueDark, onPrimary = Color.White, background = Ink.cinder, surface = Ink.charcoal,
            onSurface = Ink.paper, onBackground = Ink.paper, surfaceVariant = Color(0xFF353128), onSurfaceVariant = Color(0xFFD9D2C3),
            secondaryContainer = Color(0xFF3A3528), onSecondaryContainer = Ink.paper, error = Ink.dangerDark,
            surfaceContainer = Color(0xFF2E2A23), surfaceContainerHigh = Color(0xFF35312A), surfaceContainerHighest = Color(0xFF3D3830),
            outline = Color(0x38FFFDF7), outlineVariant = Color(0x22FFFDF7),
        )
    } else {
        lightColorScheme(
            primary = Ink.blue, onPrimary = Color.White, background = Ink.cream, surface = Ink.paper,
            onSurface = Ink.ink, onBackground = Ink.ink, surfaceVariant = Ink.parchment, onSurfaceVariant = Color(0xFF4A5468),
            secondaryContainer = Color(0xFFE8EEF8), onSecondaryContainer = Ink.ink, error = Ink.danger,
            surfaceContainer = Color(0xFFF8F2E4), surfaceContainerHigh = Color(0xFFF4EDDD), surfaceContainerHighest = Color(0xFFEFE7D5),
            outline = Color(0x1F172238), outlineVariant = Ink.hairline,
        )
    }
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalAppSettings provides settings, content = content)
    }
}

@Composable
fun SystemBars(lightIcons: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val c = WindowCompat.getInsetsController(window, view)
        c.isAppearanceLightStatusBars = !lightIcons
        c.isAppearanceLightNavigationBars = !lightIcons
        window.decorView.setBackgroundColor(Color.Transparent.toArgb())
    }
}

/**
 * Space the browser chrome keeps clear. [top] and [bottom]: the system bars, display cutout and a
 * desktop window's caption (as reported), and in a floating window at least room for the window
 * handle that some systems (HyperOS) draw over the top of the content without reporting it, and
 * their resize bar. [keyboard]: how much more the on-screen keyboard covers beyond [bottom], which
 * whatever must stay above the keyboard adds on top of [bottom].
 */
@androidx.compose.runtime.Immutable
data class ChromeInsets(val top: Dp, val bottom: Dp, val keyboard: Dp)

@androidx.compose.runtime.Composable
fun windowChromeInsets(floating: Boolean): ChromeInsets {
    val density = androidx.compose.ui.platform.LocalDensity.current
    // Not safeDrawing: that includes the keyboard, which is added separately (counting it in both
    // collapsed the page to nothing whenever the keyboard opened).
    val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val top = with(density) { bars.getTop(this).toDp() }
    val barBottom = with(density) { bars.getBottom(this).toDp() }
    val bottom = if (floating) maxOf(barBottom, 14.dp) else barBottom
    val ime = with(density) { WindowInsets.ime.getBottom(this).toDp() }
    return ChromeInsets(if (floating) maxOf(top, 30.dp) else top, bottom, (ime - bottom).coerceAtLeast(0.dp))
}
