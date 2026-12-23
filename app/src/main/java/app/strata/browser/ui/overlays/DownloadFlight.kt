package app.strata.browser.ui.overlays

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.theme.LocalSpaceColors
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Downloads show where they went: a card with the file's icon and name pops up where the download
 * began (the tap on the page, or the page's middle) and arcs into the button that leads to it, the
 * Archive button (the Tabs button in the compact layout, whose viewer holds it). There it shrinks
 * into the button, which bumps and counts it on its badge until Downloads is opened. The card
 * follows the button if it moves on the way (the sidebar sliding in or out).
 */
@Composable
fun DownloadFlights(c: WindowController) {
    if (c.downloadFlights.isEmpty()) return
    var origin by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    Box(
        Modifier.fillMaxSize()
            .onGloballyPositioned { origin = it.positionInWindow(); size = it.size }
            // Read out once; the card itself says nothing to accessibility services.
            .clearAndSetSemantics { },
    ) {
        // Cards start once the layer knows where it is and how big (the page's middle is the default start).
        if (size != androidx.compose.ui.unit.IntSize.Zero) {
            for (flight in c.downloadFlights.toList()) {
                key(flight.id) { Flight(c, flight, origin, Offset(size.width / 2f, size.height / 2f)) }
            }
        }
    }
}

@Composable
private fun Flight(c: WindowController, flight: WindowController.DownloadFlight, layer: Offset, middle: Offset) {
    val progress = remember { Animatable(0f) }
    val pop = remember { Animatable(0.6f) }
    var cardSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    LaunchedEffect(flight.id) {
        pop.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium))
        progress.animateTo(1f, tween(FLIGHT_MS, easing = CubicBezierEasing(0.45f, 0f, 0.25f, 1f)))
        c.downloadLanded(flight)
    }
    val t = progress.value
    val start = (flight.from ?: (layer + middle)) - layer
    val target = c.downloadTarget()
    val end = target?.center?.minus(layer) ?: start
    // A quadratic arc that rises before it falls into the button.
    val lift = hypot(end.x - start.x, end.y - start.y) * 0.35f
    val control = Offset((start.x + end.x) / 2f, minOf(start.y, end.y) - lift)
    val u = 1 - t
    val at = start * (u * u) + control * (2 * u * t) + end * (t * t)
    val scale = pop.value * (1f - 0.8f * FastOutSlowInEasing.transform(t))
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shadowElevation = 8.dp,
        modifier = Modifier
            .offset { IntOffset((at.x - cardSize.width / 2f).roundToInt(), (at.y - cardSize.height / 2f).roundToInt()) }
            .onGloballyPositioned { cardSize = it.size }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (t < 0.85f) 1f else (1f - (t - 0.85f) / 0.15f).coerceIn(0f, 1f)
            },
    ) {
        Row(Modifier.padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(32.dp).clip(CircleShape).background(LocalSpaceColors.current.accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(iconFor(flight.mime, flight.name), null, Modifier.size(18.dp), tint = LocalSpaceColors.current.onAccent)
            }
            Spacer(Modifier.width(8.dp))
            // The name fades as the card heads off; the icon is what lands.
            Text(
                flight.name, Modifier.widthIn(max = 200.dp).graphicsLayer { alpha = (1f - t * 2.5f).coerceIn(0f, 1f) },
                fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val FLIGHT_MS = 700

private fun iconFor(mime: String?, name: String): ImageVector {
    val m = mime.orEmpty()
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        m == "application/pdf" || ext == "pdf" -> Icons.Rounded.PictureAsPdf
        m.startsWith("image/") -> Icons.Rounded.Image
        m.startsWith("video/") -> Icons.Rounded.Movie
        m.startsWith("audio/") -> Icons.Rounded.Audiotrack
        ext in setOf("zip", "rar", "7z", "gz", "tar", "apk", "xz") -> Icons.Rounded.Archive
        m.startsWith("text/") || ext in setOf("doc", "docx", "odt", "txt", "rtf", "md", "mht") -> Icons.Rounded.Description
        else -> Icons.Rounded.InsertDriveFile
    }
}

/**
 * Makes this button somewhere downloads land ([key]: "archive" or "tabs", see
 * WindowController.downloadTargets) while it is on screen, and bumps it when a file lands on it.
 */
fun Modifier.downloadTarget(c: WindowController, key: String): Modifier = composed {
    androidx.compose.runtime.DisposableEffect(c, key) { onDispose { c.downloadTargets.remove(key) } }
    val bump = remember { Animatable(1f) }
    val landings = c.downloadLandings
    LaunchedEffect(landings) {
        if (landings > 0 && c.downloadTarget() == c.downloadTargets[key]) {
            bump.animateTo(1.3f, tween(110))
            bump.animateTo(1f, spring(dampingRatio = 0.35f, stiffness = Spring.StiffnessMediumLow))
        }
    }
    this
        .onGloballyPositioned { c.downloadTargets[key] = it.boundsInWindow() }
        .graphicsLayer { scaleX = bump.value; scaleY = bump.value }
}

/** The count of downloads not yet looked at, on the Archive button's corner. */
@Composable
fun DownloadBadge(count: Int, modifier: Modifier = Modifier) {
    if (count <= 0) return
    val colors = LocalSpaceColors.current
    Box(
        modifier.size(16.dp).clip(CircleShape).background(colors.accent).clearAndSetSemantics { },
        contentAlignment = Alignment.Center,
    ) {
        // Sized in dp with a line of its own height, as the Tabs button's count: the theme's 24sp line pushed
        // the number down past the badge's edge, more so at a large font size.
        val digits = with(LocalDensity.current) { 9.dp.toSp() }
        Text(
            if (count > 9) "9+" else "$count", color = colors.onAccent, maxLines = 1, softWrap = false,
            style = TextStyle(
                fontSize = digits, lineHeight = digits, fontWeight = FontWeight.Bold,
                lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
            ),
        )
    }
}
