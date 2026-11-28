package app.strata.browser.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.StrataApp
import app.strata.browser.util.Urls
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Click handling for sidebar items and chrome: tap, long press (touch), right click (mouse or
 * trackpad two-finger click), and middle click. Long press and secondary click both open the
 * item's context menu at the pointer position.
 */
fun Modifier.browserClickable(
    onClick: () -> Unit,
    onContextMenu: ((Offset) -> Unit)? = null,
    onMiddleClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    label: String? = null,
): Modifier = this
    .pointerHoverIcon(PointerIcon.Hand)
    .semantics {
        role = Role.Button
        if (label != null) contentDescription = label
    }
    .pointerInput(onClick, onContextMenu, onMiddleClick, onDoubleClick) {
        val longPress = viewConfiguration.longPressTimeoutMillis
        var lastTap = 0L
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            val event = currentEvent
            if (event.buttons.isSecondaryPressed) {
                down.consume()
                onContextMenu?.invoke(down.position)
                return@awaitEachGesture
            }
            if (event.buttons.isTertiaryPressed) {
                down.consume()
                (onMiddleClick ?: onClick).invoke()
                return@awaitEachGesture
            }
            val isMouse = down.type == PointerType.Mouse
            var moved = false
            val up = withTimeoutOrNull(if (isMouse || onContextMenu == null) Long.MAX_VALUE / 2 else longPress) {
                while (true) {
                    val e = awaitPointerEvent()
                    val change = e.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull null
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                    if (!change.pressed) return@withTimeoutOrNull change
                }
                @Suppress("UNREACHABLE_CODE") null
            }
            if (up == null) {
                if (!moved && onContextMenu != null && !isMouse) onContextMenu(down.position)
                return@awaitEachGesture
            }
            if (moved) return@awaitEachGesture
            up.consume()
            val now = up.uptimeMillis
            if (onDoubleClick != null && now - lastTap < 300) {
                lastTap = 0
                onDoubleClick()
            } else {
                lastTap = now
                onClick()
            }
        }
    }

/** Favicon with a letter-tile fallback tinted with [tint]. */
@Composable
fun Favicon(url: String?, bitmap: Bitmap?, size: Dp, tint: Color, modifier: Modifier = Modifier, corner: Dp = size * 0.2f) {
    val app = StrataApp.instance
    val version = app.favicons.version.intValue
    val icon = bitmap ?: remember(url, version) { app.favicons.get(url) }
    if (icon != null) {
        val image = remember(icon) { icon.asImageBitmap() }
        Image(image, contentDescription = null, modifier = modifier.size(size).clip(RoundedCornerShape(corner)))
    } else {
        val letter = Urls.displayHost(url).firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"
        Box(
            modifier.size(size).clip(RoundedCornerShape(corner)).background(tint.copy(alpha = 0.85f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(letter, color = Color.White, fontSize = (size.value * 0.55f).sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Space icon: emoji or a symbol. */
@Composable
fun SpaceIcon(icon: String, name: String, size: Dp, color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        val glyph = icon.ifBlank { name.take(1).uppercase() }
        val sym = Symbols.vector(glyph)
        if (sym != null) Icon(sym, null, tint = color, modifier = Modifier.size(size * 0.8f))
        else Text(glyph, fontSize = (size.value * if (icon.isBlank()) 0.6f else 0.78f).sp, color = color, fontWeight = FontWeight.Bold)
    }
}

/** A 44dp chrome button with hover feedback, as used in the sidebar strips. */
@Composable
fun ChromeButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = LocalContentColor.current,
    size: Dp = 40.dp,
    iconSize: Dp = 20.dp,
    onLongPress: ((Offset) -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        modifier
            .size(size)
            .clip(RoundedCornerShape(size / 3))
            .background(if (hovered && enabled) tint.copy(alpha = 0.10f) else Color.Transparent)
            .hoverable(interaction)
            .then(if (enabled) Modifier.browserClickable(onClick, onLongPress, label = label) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = label, tint = tint.copy(alpha = if (enabled) 1f else 0.35f), modifier = Modifier.size(iconSize))
    }
}

@Composable
fun rememberHover(): Pair<MutableInteractionSource, Boolean> {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    return interaction to hovered
}

@Composable
fun longPressMs(): Long = LocalViewConfiguration.current.longPressTimeoutMillis
