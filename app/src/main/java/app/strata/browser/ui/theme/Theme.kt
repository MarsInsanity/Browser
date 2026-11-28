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

// Not static: the colors animate when switching Spaces, and only what reads them should redraw.
val LocalSpaceColors = androidx.compose.runtime.compositionLocalOf { SpaceThemes.resolve(Palettes.themeFor(Palettes.all[0])) }

/**
 * [target] reached by a short color transition: switching Spaces (or the device's Material You
 * colors changing) fades the sidebar background, accent and text instead of jumping.
 */
@Composable
fun animateSpaceColors(target: SpaceColors): SpaceColors {
    val spec = androidx.compose.animation.core.tween<Color>(450, easing = androidx.compose.animation.core.FastOutSlowInEasing)
    // Always three stops (a shorter gradient repeats its last color), so stops can fade in and out.
    val stops = List(3) { i -> target.background.getOrElse(i) { target.background.last() } }
    val b0 = androidx.compose.animation.animateColorAsState(stops[0], spec, label = "bg0").value
    val b1 = androidx.compose.animation.animateColorAsState(stops[1], spec, label = "bg1").value
    val b2 = androidx.compose.animation.animateColorAsState(stops[2], spec, label = "bg2").value
    val accent = androidx.compose.animation.animateColorAsState(target.accent, spec, label = "accent").value
    val content = androidx.compose.animation.animateColorAsState(target.content, spec, label = "content").value
    val angle = androidx.compose.animation.core.animateFloatAsState(target.angle, androidx.compose.animation.core.tween(450), label = "angle").value
    val fade = androidx.compose.animation.core.animateFloatAsState(target.fade, androidx.compose.animation.core.tween(450), label = "fade").value
    val settled = b0 == stops[0] && b1 == stops[1] && b2 == stops[2] && accent == target.accent && content == target.content && angle == target.angle && fade == target.fade
    return if (settled) target else target.copy(background = listOf(b0, b1, b2), accent = accent, angle = angle, contentColor = content, fade = fade)
}
val LocalMetrics = staticCompositionLocalOf { Metrics.from(AppSettings()) }
val LocalAppSettings = staticCompositionLocalOf { AppSettings() }

/**
 * The Space's colors as painted, under the readability fade: a black (light text) or white (dark
 * text) veil of up to 70%, the same one prefersLightText picks the text tone against.
 */
val SpaceColors.paintedBackground: List<Color> get() {
    val veil = kotlin.math.min(fade * 0.55f, 0.7f)
    return if (veil <= 0f) background else background.map { if (lightContent) SpaceThemes.darken(it, veil) else SpaceThemes.lighten(it, veil) }
}

fun SpaceColors.backgroundBrush(): Brush {
    val background = paintedBackground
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
    // Neutral greys (no warm tint) for menus, dialogs and Settings. outline draws an off Switch and
    // text field borders: opaque and at least 3:1 on every surface (hairlines use outlineVariant).
    // Dark primary is light enough for text on the surfaces, with dark text on it.
    val scheme = if (dynamic && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
        if (dark) androidx.compose.material3.dynamicDarkColorScheme(context) else androidx.compose.material3.dynamicLightColorScheme(context)
    } else if (dark) {
        darkColorScheme(
            primary = Color(0xFF6FA3EA), onPrimary = Ink.ink, background = Color(0xFF111214), surface = Color(0xFF1B1C1F),
            onSurface = Color(0xFFF1F2F4), onBackground = Color(0xFFF1F2F4), surfaceVariant = Color(0xFF2B2D31), onSurfaceVariant = Color(0xFFC6C8CE),
            secondaryContainer = Color(0xFF2C3340), onSecondaryContainer = Color(0xFFF1F2F4), error = Ink.dangerDark,
            surfaceContainer = Color(0xFF1F2023), surfaceContainerHigh = Color(0xFF26272B), surfaceContainerHighest = Color(0xFF2F3034),
            outline = Color(0xFF8E9199), outlineVariant = Color(0x22FFFFFF),
        )
    } else {
        lightColorScheme(
            primary = Ink.blue, onPrimary = Color.White, background = Color(0xFFF3F4F6), surface = Color.White,
            onSurface = Ink.ink, onBackground = Ink.ink, surfaceVariant = Color(0xFFECEEF1), onSurfaceVariant = Color(0xFF4A5162),
            secondaryContainer = Color(0xFFE6ECF7), onSecondaryContainer = Ink.ink, error = Ink.danger,
            surfaceContainer = Color(0xFFF1F2F4), surfaceContainerHigh = Color(0xFFEBECEF), surfaceContainerHighest = Color(0xFFE4E6EA),
            outline = Color(0xFF717782), outlineVariant = Color(0xFFE0E2E7),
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
