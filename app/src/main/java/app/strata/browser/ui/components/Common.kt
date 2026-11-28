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

/** Receives a drag that started on a sidebar item. Positions are relative to the item. */
interface DragHandler {
    fun onStart(position: Offset)
    fun onMove(delta: Offset)
    fun onEnd(cancelled: Boolean)
}

/**
 * Click handling for sidebar items and chrome: tap, long press (touch), right click (mouse or
 * trackpad two-finger click), middle click and double click. With [onDrag], a touch long press
 * arms a drag (moving drags, releasing opens the context menu) and a mouse press-and-move drags.
 */
fun Modifier.browserClickable(
    onClick: () -> Unit,
    onContextMenu: ((Offset) -> Unit)? = null,
    onMiddleClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    label: String? = null,
    onDrag: DragHandler? = null,
): Modifier = this
    .pointerHoverIcon(PointerIcon.Hand)
    .semantics {
        role = Role.Button
        if (label != null) contentDescription = label
    }
    .pointerInput(onClick, onContextMenu, onMiddleClick, onDoubleClick, onDrag) {
        val longPress = viewConfiguration.longPressTimeoutMillis
        val slop = viewConfiguration.touchSlop
        var lastTap = 0L
        awaitEachGesture {
            // Children (buttons, rows, embedded WebViews) see events first; anything they handled is
            // consumed and must not also trigger this element (e.g. a sheet's close-on-backdrop).
            val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Main)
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
            val waitsForLongPress = !isMouse && (onContextMenu != null || onDrag != null)
            var phase = PHASE_TIMEOUT
            var up: androidx.compose.ui.input.pointer.PointerInputChange? = null
            withTimeoutOrNull(if (waitsForLongPress) longPress else Long.MAX_VALUE / 2) {
                while (true) {
                    val e = awaitPointerEvent()
                    val ch = e.changes.firstOrNull { it.id == down.id }
                    if (ch == null) { phase = PHASE_CANCEL; break }
                    if (ch.isConsumed) { phase = PHASE_CANCEL; break }
                    if (!ch.pressed) { phase = PHASE_UP; up = ch; break }
                    if ((ch.position - down.position).getDistance() > slop) {
                        if (isMouse && onDrag != null) ch.consume()
                        phase = PHASE_MOVED
                        break
                    }
                }
            }

            suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.dragLoop(handler: DragHandler, from: Offset) {
                handler.onStart(from)
                while (true) {
                    val e = awaitPointerEvent()
                    val ch = e.changes.firstOrNull { it.id == down.id }
                    if (ch == null) { handler.onEnd(cancelled = true); return }
                    if (!ch.pressed) { ch.consume(); handler.onEnd(cancelled = false); return }
                    val delta = ch.position - ch.previousPosition
                    if (delta != Offset.Zero) handler.onMove(delta)
                    ch.consume()
                }
            }

            when (phase) {
                PHASE_CANCEL -> return@awaitEachGesture
                PHASE_UP -> {
                    val change = up ?: return@awaitEachGesture
                    change.consume()
                    val now = change.uptimeMillis
                    if (onDoubleClick != null && now - lastTap < 300) {
                        lastTap = 0
                        onDoubleClick()
                    } else {
                        lastTap = now
                        onClick()
                    }
                }
                PHASE_MOVED -> if (isMouse && onDrag != null) dragLoop(onDrag, down.position)
                PHASE_TIMEOUT -> {
                    if (onDrag == null) {
                        onContextMenu?.invoke(down.position)
                        return@awaitEachGesture
                    }
                    // Armed: moving starts a drag, lifting opens the menu.
                    while (true) {
                        val e = awaitPointerEvent()
                        val ch = e.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                        if (ch.isConsumed) return@awaitEachGesture
                        if (!ch.pressed) { ch.consume(); onContextMenu?.invoke(down.position); return@awaitEachGesture }
                        if ((ch.position - down.position).getDistance() > slop) {
                            ch.consume()
                            dragLoop(onDrag, down.position)
                            return@awaitEachGesture
                        }
                    }
                }
            }
        }
    }

private const val PHASE_TIMEOUT = 0
private const val PHASE_UP = 1
private const val PHASE_MOVED = 2
private const val PHASE_CANCEL = 3

/** Favicon with a letter-tile fallback tinted with [tint]. */
@Composable
fun Favicon(url: String?, bitmap: Bitmap?, size: Dp, tint: Color, modifier: Modifier = Modifier, corner: Dp = size * 0.2f, fetch: Boolean = false) {
    val app = StrataApp.instance
    val version = app.favicons.version.intValue
    val icon = bitmap ?: remember(url, version) { app.favicons.memory(url) }
    if (icon == null) androidx.compose.runtime.LaunchedEffect(url) { app.favicons.ensureLoaded(url, allowNetwork = fetch) }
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
