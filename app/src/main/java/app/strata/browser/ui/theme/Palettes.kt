package app.strata.browser.ui.theme

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.strata.browser.model.SpaceTheme
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class Palette(
    val id: String,
    val name: String,
    val background: List<Long>,
    val accent: List<Long>,
    val angle: Float = 90f,
    val texture: Float = 0f,
)

/** The Space color sets (the last follows the device's Material You colors) plus the private browsing look. */
object Palettes {
    const val MATERIAL_ID = "material"

    /** Follows the device's Material You colors: the stored colors are only a snapshot (see [SystemPalette]). */
    val material: Palette get() {
        val t = SystemPalette.tones
        return Palette(MATERIAL_ID, "Material You", t.light, listOf(t.lightAccent))
    }

    private val fixed = listOf(
        Palette("harbor", "Harbor", listOf(0xFF172238, 0xFF2E4B68, 0xFF5A9BC8), listOf(0xFFF2C14E), angle = 75f),
        Palette("blossom", "Blossom", listOf(0xFFFED0DC, 0xFFFFD8C6), listOf(0xFFC76174)),
        Palette("lagoon", "Lagoon", listOf(0xFFC0EDDF, 0xFFBAE7F5), listOf(0xFF0089A0)),
        Palette("lilac", "Lilac", listOf(0xFFDFD4F8, 0xFFCCDFFF), listOf(0xFF8168BE)),
        Palette("linen", "Linen", listOf(0xFFF6E5CF, 0xFFFDDDCF), listOf(0xFFBF6E3E), texture = 0.5f),
        Palette("sunset", "Sunset", listOf(0xFFF6886C, 0xFFF3AE58), listOf(0xFFFFF7EB), texture = 0.2f),
        Palette("ocean", "Ocean", listOf(0xFF359BD9, 0xFF36BABA), listOf(0xFFDFFCFD)),
        Palette("orchid", "Orchid", listOf(0xFFA563D1, 0xFFDF6AA6), listOf(0xFFFFF0FD)),
        Palette("citrus", "Citrus", listOf(0xFFB4DB68, 0xFFEDDA63), listOf(0xFF34622A)),
        Palette("midnight", "Midnight", listOf(0xFF17274B, 0xFF362B60), listOf(0xFFB4D5F8), texture = 0.2f),
        Palette("forest", "Forest", listOf(0xFF0A3723, 0xFF004442), listOf(0xFFB9DDB1), texture = 0.25f),
        Palette("ember", "Ember", listOf(0xFF52151A, 0xFF6F1B0D), listOf(0xFFF3C898), texture = 0.35f),
        Palette("plum", "Plum", listOf(0xFF411A3E, 0xFF3F2B5F), listOf(0xFFEBCCE8)),
    )

    val all: List<Palette> get() = fixed + material

    val private = Palette("private", "Private", listOf(0xFF3B1F52, 0xFF5A2E7A), listOf(0xFF944CC2))

    /** Colors offered in the custom color wells. */
    val tinctures = listOf(
        0xFF14263B, 0xFF4A4094, 0xFF386BA3, 0xFF59A8D6, 0xFF1F7D85, 0xFF638F6B,
        0xFFE0AB40, 0xFFD94533, 0xFFB8406B, 0xFFD1B88F, 0xFF172238, 0xFFFBF5E6,
    )

    private val tinctureNames = mapOf(
        0xFF14263B to "Ink", 0xFF4A4094 to "Indigo", 0xFF386BA3 to "Ocean", 0xFF59A8D6 to "Sky", 0xFF1F7D85 to "Teal", 0xFF638F6B to "Sage",
        0xFFE0AB40 to "Gold", 0xFFD94533 to "Ember", 0xFFB8406B to "Rose", 0xFFD1B88F to "Sand", 0xFF172238 to "Midnight", 0xFFFBF5E6 to "Paper",
    )

    /** What a custom color well or accent chip is called, for its label and for screen readers. */
    fun tinctureName(color: Long): String = tinctureNames[color] ?: "#%06X".format(color and 0xFFFFFF)

    val folderColors = listOf(
        "Slate" to 0xFF6E7A8A, "Ink" to 0xFF14263B, "Indigo" to 0xFF4A4094, "Ocean" to 0xFF386BA3,
        "Sky" to 0xFF59A8D6, "Teal" to 0xFF1F7D85, "Sage" to 0xFF638F6B, "Gold" to 0xFFE0AB40,
        "Ember" to 0xFFD94533, "Rose" to 0xFFB8406B, "Sand" to 0xFFD1B88F,
    )

    fun themeFor(p: Palette) = SpaceTheme(background = p.background, accent = p.accent, texture = p.texture, paletteId = p.id, angle = p.angle)

    fun byId(id: String?) = all.firstOrNull { it.id == id }
}

/**
 * The device's Material You colors (Android 12+, from the wallpaper or the chosen system colors),
 * as the tones Material 3 uses for containers and the primary color. Elsewhere, and until read,
 * the Material 3 baseline. Snapshot state, so whatever shows them redraws when they change.
 */
object SystemPalette {
    data class Tones(val light: List<Long>, val lightAccent: Long, val dark: List<Long>, val darkAccent: Long)

    val BASELINE = Tones(
        light = listOf(0xFFEADDFF, 0xFFE8DEF8), lightAccent = 0xFF6750A4,
        dark = listOf(0xFF381E72, 0xFF332D41), darkAccent = 0xFFD0BCFF,
    )

    var tones by mutableStateOf(BASELINE)
        private set

    /** True once the device's own colors were read. */
    var dynamic by mutableStateOf(false)
        private set

    fun refresh(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val read = runCatching {
            fun c(id: Int) = context.getColor(id).toLong() and 0xFFFFFFFFL
            Tones(
                // Light: primary and secondary containers (tone 90), primary (tone 40).
                light = listOf(c(android.R.color.system_accent1_100), c(android.R.color.system_accent2_100)),
                lightAccent = c(android.R.color.system_accent1_600),
                // Dark: tone 20 surfaces, primary (tone 80).
                dark = listOf(c(android.R.color.system_accent1_800), c(android.R.color.system_accent2_800)),
                darkAccent = c(android.R.color.system_accent1_200),
            )
        }.getOrNull() ?: return
        set(read)
    }

    internal fun set(t: Tones, isDynamic: Boolean = true) {
        if (t != tones) tones = t
        if (dynamic != isDynamic) dynamic = isDynamic
    }
}

/** Resolved colors for drawing a Space's chrome. */
data class SpaceColors(
    val background: List<Color>,
    val accent: Color,
    val angle: Float,
    val texture: Float,
    /** True when sidebar content should use light (white) ink. */
    val lightContent: Boolean,
    val fade: Float,
    /** Set while animating between Spaces; otherwise follows [lightContent]. */
    val contentColor: Color? = null,
) {
    val content: Color get() = contentColor ?: if (lightContent) Color(0xFFFFFDF7) else Color(0xFF172238)
    val contentSecondary: Color get() = content.copy(alpha = secondaryAlpha)

    /**
     * Secondary text (hosts, placeholders, counts, section labels) is the text colour at 62%, or
     * as much more as keeps it at 4.5:1 on the Space's weakest painted color (full strength when
     * even that can't): a fixed 62% read 1.7-2.5:1 on Ocean and Orchid and under 4:1 on the pastels.
     */
    private val secondaryAlpha: Float by lazy {
        val stops = paintedBackground
        var a = 0.62f
        while (a < 1f && stops.any { wcagContrast(blend(it, content, a), it) < 4.5f }) a += 0.02f
        a.coerceAtMost(1f)
    }

    /**
     * Opacity of the accent fill that sweeps under the address text while a page loads: the spec's
     * 55%, or less where that would take the text under 4.5:1 (or under what the Space itself gives
     * it). A light accent at 55% left the host at 1.5:1 on Ocean and Orchid.
     */
    val loadingFill: Float by lazy {
        val stops = paintedBackground
        val floor = min(4.5f, stops.minOf { wcagContrast(content, it) }) - 0.01f
        var a = 0.55f
        while (a > 0.15f && stops.any { wcagContrast(content, blend(it, accent, a)) < floor }) a -= 0.05f
        a
    }

    val base: Color get() = background.first()
    val onAccent: Color get() = SpaceThemes.inkOn(accent)

    /**
     * The accent where it stands out from [surface] by at least [min]:1 (WCAG), else [fallback]:
     * for carets, selection marks and icons drawn on menus and sheets, where a light accent
     * (Sunset, Ocean, Orchid, Harbor's butter) would vanish on a light surface.
     */
    fun accentOn(surface: Color, fallback: Color, min: Float = 3f): Color {
        val a = accent.luminance()
        val s = surface.luminance()
        return if ((max(a, s) + 0.05f) / (min(a, s) + 0.05f) >= min) accent else fallback
    }
}

private fun blend(bg: Color, fg: Color, a: Float) = Color(
    red = bg.red + (fg.red - bg.red) * a, green = bg.green + (fg.green - bg.green) * a, blue = bg.blue + (fg.blue - bg.blue) * a,
)

private fun wcagContrast(a: Color, b: Color): Float {
    val la = a.luminance()
    val lb = b.luminance()
    return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
}

object SpaceThemes {
    /** [dark]: the app's dark mode, which a Material You theme follows (the others look the same in both). */
    fun resolve(theme: SpaceTheme, customAccent: Long? = null, dark: Boolean = false): SpaceColors {
        val tones = if (theme.paletteId == Palettes.MATERIAL_ID) SystemPalette.tones else null
        val stops = when {
            tones == null -> theme.background
            dark -> tones.dark
            else -> tones.light
        }
        val bg = stops.ifEmpty { listOf(0xFF2B3A5C) }.map { Color(it) }
        val themeAccent = when {
            tones == null -> theme.accent.firstOrNull()
            dark -> tones.darkAccent
            else -> tones.lightAccent
        }
        val accent = Color(customAccent ?: themeAccent ?: 0xFF2B6CC4)
        val light = theme.lightText ?: prefersLightText(bg, theme.readabilityFade)
        // The readability fade is drawn over the Space's colors (black under light text, white under
        // dark text), so everything that paints the background shows it.
        val o = min(theme.readabilityFade * 0.55f, 0.7f)
        val painted = if (o > 0f) bg.map { mix(it, if (light) Color.Black else Color.White, o) } else bg
        return SpaceColors(painted, accent, theme.angle, theme.texture, light, theme.readabilityFade)
    }

    /**
     * Picks the text tone whose weakest contrast against every painted background color is
     * highest (ties favor light text). The accent never affects sidebar text.
     */
    fun prefersLightText(colors: List<Color>, fade: Float): Boolean {
        val o = min(fade * 0.55f, 0.7f)
        var minWhite = Double.MAX_VALUE
        var minBlack = Double.MAX_VALUE
        for (c in colors) {
            val underLight = mix(c, Color.Black, o)
            val underDark = mix(c, Color.White, o)
            minWhite = min(minWhite, contrast(Color.White, underLight))
            minBlack = min(minBlack, contrast(Color(0xFF172238), underDark))
        }
        return minWhite >= minBlack
    }

    private fun mix(a: Color, b: Color, t: Float) = Color(
        red = a.red + (b.red - a.red) * t, green = a.green + (b.green - a.green) * t, blue = a.blue + (b.blue - a.blue) * t,
    )

    /** APCA-style lightness contrast (absolute Lc). */
    fun contrast(text: Color, bg: Color): Double {
        fun y(c: Color): Double {
            fun ch(v: Float) = v.toDouble().pow(2.4)
            return 0.2126729 * ch(c.red) + 0.7151522 * ch(c.green) + 0.0721750 * ch(c.blue)
        }
        fun clamp(v: Double) = if (v > 0.022) v else v + (0.022 - v).pow(1.414)
        val yt = clamp(y(text))
        val yb = clamp(y(bg))
        val lc = if (yb > yt) (yb.pow(0.56) - yt.pow(0.57)) * 1.14 else (yb.pow(0.65) - yt.pow(0.62)) * 1.14
        return kotlin.math.abs(lc * 100)
    }

    /**
     * White or [dark] text on [bg], whichever contrasts more (WCAG). A fixed luminance threshold
     * (0.45-0.5) put white text on mid-tone colours where dark text reads twice as well.
     */
    fun inkOn(bg: Color, dark: Color = Color(0xFF172238)): Color {
        val l = bg.luminance()
        return if ((l + 0.05f) / (dark.luminance() + 0.05f) > 1.05f / (l + 0.05f)) dark else Color.White
    }

    fun lighten(c: Color, amount: Float) = mix(c, Color.White, amount)
    fun darken(c: Color, amount: Float) = mix(c, Color.Black, amount)

    fun clamp01(v: Float) = max(0f, min(1f, v))
}
