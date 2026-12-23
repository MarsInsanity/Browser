package app.strata.browser.ui.components

import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.strata.browser.StrataApp
import app.strata.browser.ui.theme.SpaceThemes
import app.strata.browser.util.Urls
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How a page's host is cut when one line is too short for it: at its start, because its end names the site
 * (accounts.google.com.example.net is example.net's). An address without a host is cut at its end.
 */
fun hostOverflow(url: String?): TextOverflow = if (Urls.host(url).isNullOrEmpty()) TextOverflow.Ellipsis else TextOverflow.StartEllipsis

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
    /** A click with Ctrl, Meta or Shift held (keyboard and mouse): return true to handle it instead of [onClick]. */
    onModifiedClick: ((androidx.compose.ui.input.pointer.PointerKeyboardModifiers) -> Boolean)? = null,
    /**
     * With [onDrag] and [onContextMenu]: a touch hold opens the menu at once, while the finger is
     * still down; moving on from there closes it (this) and drags instead.
     */
    onMenuDismiss: (() -> Unit)? = null,
    /**
     * Also a keyboard stop: Tab and the arrow keys reach it, Enter or Space clicks, the Menu key or
     * Shift+F10 opens [onContextMenu], and a ring shows focus while the keyboard is in use. For
     * windows without a page (Settings, dialogs): in a browser window, a page that loses focus
     * (detached on a tab switch) would hand it to the first chrome control, so Space clicked it.
     */
    keyboard: Boolean = false,
    /** Read after [label]: the current value of a control whose text is only its value or a glyph. */
    state: String? = null,
    /** The current one of a set (tab, Space, page, choice), otherwise shown only by its fill. */
    selected: Boolean? = null,
    /** Names [onContextMenu]'s accessibility action, for a long press that does something other than open a menu. */
    menuLabel: String = "Show menu",
): Modifier = this
    .pointerHoverIcon(PointerIcon.Hand)
    // One node per control: its label, texts and icons are read together (a nested
    // browserClickable, like a row's close button, stays its own node).
    .semantics(mergeDescendants = true) {
        role = Role.Button
        if (label != null) contentDescription = label
        if (state != null) stateDescription = state
        if (selected != null) this.selected = selected
        // TalkBack, Switch Access and Voice Access only offer a node's actions: without these the
        // row reads as not clickable, and menus that open on a long press can't be reached at all.
        onClick { onClick(); true }
        if (onContextMenu != null) onLongClick(menuLabel) { onContextMenu(Offset.Zero); true }
    }
    .then(if (keyboard) Modifier.keyboardClick(onClick, onContextMenu) else Modifier)
    .then(Modifier.tapGesture(onClick, onContextMenu, onMiddleClick, onDoubleClick, onDrag, onModifiedClick, onMenuDismiss))

/** A row that opens and closes (folders, a Space's tabs): says which, and offers Expand or Collapse. */
fun Modifier.disclosure(expanded: Boolean, toggle: () -> Unit): Modifier = semantics {
    stateDescription = if (expanded) "Expanded" else "Collapsed"
    if (expanded) collapse { toggle(); true } else expand { toggle(); true }
}

/** See browserClickable's `keyboard`. A pointer press doesn't take focus. */
private fun Modifier.keyboardClick(onClick: () -> Unit, onContextMenu: ((Offset) -> Unit)?): Modifier = composed {
    val click = rememberUpdatedState(onClick)
    val menu = rememberUpdatedState(onContextMenu)
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val keyboardInUse = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Keyboard
    val ring = LocalContentColor.current
    Modifier
        .drawWithContent {
            drawContent()
            if (focused && keyboardInUse) {
                val w = 3.dp.toPx()
                drawRoundRect(ring, Offset(w / 2, w / 2), androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
                    androidx.compose.ui.geometry.CornerRadius(8.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(w))
            }
        }
        .onKeyEvent { e ->
            val activate = e.key == Key.Enter || e.key == Key.NumPadEnter || e.key == Key.Spacebar
            val showMenu = menu.value != null && (e.key == Key.Menu || (e.key == Key.F10 && e.isShiftPressed))
            if (e.type == KeyEventType.KeyUp) when {
                activate -> click.value()
                showMenu -> menu.value?.invoke(Offset.Zero)
            }
            activate || showMenu
        }
        .focusable(interactionSource = source)
}

/**
 * For scrims and sheet surfaces: absorbs taps (or runs [onTap], e.g. closing the sheet) with the
 * same gesture as [browserClickable], without turning the surface into a button for accessibility
 * services.
 */
fun Modifier.absorbTaps(onTap: () -> Unit = {}): Modifier = tapGesture(onTap, null, null, null, null, null, null, absorb = true)

private fun Modifier.tapGesture(
    onClick: () -> Unit,
    onContextMenu: ((Offset) -> Unit)?,
    onMiddleClick: (() -> Unit)?,
    onDoubleClick: (() -> Unit)?,
    onDrag: DragHandler?,
    onModifiedClick: ((androidx.compose.ui.input.pointer.PointerKeyboardModifiers) -> Boolean)?,
    onMenuDismiss: (() -> Unit)?,
    absorb: Boolean = false,
): Modifier = this
    .composed {
        // The gesture keeps running across recompositions (hover, drag state and selection all
        // recompose rows and rebuild these callbacks); it always calls the latest ones. Keying the
        // gesture on the callbacks restarted it mid-drag whenever a mouse hovered, losing the drop.
        val click = rememberUpdatedState(onClick)
        val menu = rememberUpdatedState(onContextMenu)
        val middle = rememberUpdatedState(onMiddleClick)
        val double = rememberUpdatedState(onDoubleClick)
        val drag = rememberUpdatedState(onDrag)
        val modified = rememberUpdatedState(onModifiedClick)
        val dismissMenu = rememberUpdatedState(onMenuDismiss)
        // Where this element is on screen: drag deltas are measured in window coordinates, so an
        // element that moves with the drag (a dragged row or Space) still follows the finger 1:1.
        val coords = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
        val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
        Modifier.onGloballyPositioned { coords[0] = it }.pointerInput(onContextMenu != null, onMiddleClick != null, onDoubleClick != null, onDrag != null) {
            // A touch hold that registered (ready to drag, or about to open the menu) is felt, so
            // it's clear when moving will drag rather than scroll the list.
            gesture(click, menu, middle, double, drag, modified, dismissMenu, coords, absorb) { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress) }
        }
    }

/**
 * [down] is a mouse's or a trackpad's click. Android sends a trackpad's pointer as a finger's, but with the
 * button it clicked; a finger on the screen presses none.
 */
internal fun androidx.compose.ui.input.pointer.PointerEvent.isMousePress(down: androidx.compose.ui.input.pointer.PointerInputChange): Boolean =
    down.type == PointerType.Mouse || (down.type == PointerType.Touch && buttons.isPrimaryPressed)

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.gesture(
    clickRef: androidx.compose.runtime.State<() -> Unit>,
    menuRef: androidx.compose.runtime.State<((Offset) -> Unit)?>,
    middleRef: androidx.compose.runtime.State<(() -> Unit)?>,
    doubleRef: androidx.compose.runtime.State<(() -> Unit)?>,
    dragRef: androidx.compose.runtime.State<DragHandler?>,
    modifiedRef: androidx.compose.runtime.State<((androidx.compose.ui.input.pointer.PointerKeyboardModifiers) -> Boolean)?>,
    dismissMenuRef: androidx.compose.runtime.State<(() -> Unit)?>,
    coordsRef: Array<androidx.compose.ui.layout.LayoutCoordinates?>,
    absorb: Boolean,
    onLongPressed: () -> Unit,
) {
        val onClick: () -> Unit = { clickRef.value() }
        val onContextMenu: ((Offset) -> Unit)? = if (menuRef.value != null) { p -> menuRef.value?.invoke(p) } else null
        val onMiddleClick: (() -> Unit)? = if (middleRef.value != null) { { middleRef.value?.invoke() } } else null
        val onDoubleClick: (() -> Unit)? = if (doubleRef.value != null) { { doubleRef.value?.invoke() } } else null
        val longPress = viewConfiguration.longPressTimeoutMillis
        val slop = viewConfiguration.touchSlop
        var lastTap = 0L
        awaitEachGesture {
            // Children (buttons, rows, embedded WebViews) see events first; anything they handled is
            // consumed and must not also trigger this element (e.g. a sheet's close-on-backdrop).
            val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Main)
            val event = currentEvent
            val mods = event.keyboardModifiers
            fun inWindow(p: Offset): Offset = coordsRef[0]?.takeIf { it.isAttached }?.localToWindow(p) ?: p
            val downInWindow = inWindow(down.position)
            if (event.buttons.isSecondaryPressed) {
                // With no menu of its own (a tab's close button), a right click is for what it sits in.
                if (onContextMenu != null || absorb) down.consume()
                onContextMenu?.invoke(down.position)
                return@awaitEachGesture
            }
            if (event.buttons.isTertiaryPressed) {
                down.consume()
                (onMiddleClick ?: onClick).invoke()
                return@awaitEachGesture
            }
            val isMouse = event.isMousePress(down)
            // One handler for the whole gesture, even if the row recomposes meanwhile.
            val onDrag = dragRef.value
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
                // From where the finger went down (so the slop travelled before the drag began counts),
                // in window coordinates (so the element moving under the finger doesn't eat the motion).
                var last = downInWindow
                while (true) {
                    val e = awaitPointerEvent()
                    val ch = e.changes.firstOrNull { it.id == down.id }
                    if (ch == null) { handler.onEnd(cancelled = true); return }
                    if (!ch.pressed) {
                        // Compose reports a touch the system took over, or an element that went away, as an
                        // already consumed lift: nothing was dropped.
                        val cancelled = ch.isConsumed
                        ch.consume()
                        handler.onEnd(cancelled)
                        return
                    }
                    val now = inWindow(ch.position)
                    val delta = now - last
                    last = now
                    if (delta != Offset.Zero) handler.onMove(delta)
                    ch.consume()
                }
            }

            when (phase) {
                PHASE_CANCEL -> return@awaitEachGesture
                PHASE_UP -> {
                    val change = up ?: return@awaitEachGesture
                    change.consume()
                    if ((mods.isCtrlPressed || mods.isMetaPressed || mods.isShiftPressed) && modifiedRef.value?.invoke(mods) == true) {
                        return@awaitEachGesture
                    }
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
                    onLongPressed()
                    // Armed. Where nothing can be dragged, or the menu can be closed again, it opens now, under
                    // the still-held finger (moving on closes it and drags); otherwise it opens on lifting.
                    val dismiss = dismissMenuRef.value
                    val menuNow = onContextMenu != null && (onDrag == null || dismiss != null)
                    if (menuNow) onContextMenu?.invoke(down.position)
                    // The rest of this touch belongs to the hold. It is taken in the Initial pass, before a
                    // button inside sees it: holding a tab by its Close button also closed the tab on lifting.
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        val ch = e.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                        if (ch.isConsumed) return@awaitEachGesture
                        ch.consume()
                        if (!ch.pressed) {
                            if (!menuNow) onContextMenu?.invoke(down.position)
                            return@awaitEachGesture
                        }
                        if (onDrag != null && (ch.position - down.position).getDistance() > slop) {
                            if (menuNow) dismiss?.invoke()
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
            // White on dark tints, dark ink on light ones (Harbor, Sunset, Ocean, Orchid…).
            // Decorative, like the icon it stands in for: kept out of the row or button around it.
            Text(letter, Modifier.semantics(mergeDescendants = true) { hideFromAccessibility() }, maxLines = 1, softWrap = false, style = tileGlyphStyle(size * 0.55f, SpaceThemes.inkOn(tint)))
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
        // Overflows evenly (an emoji wider than the box) instead of being cut on one side.
        else Text(glyph, Modifier.wrapContentSize(unbounded = true), maxLines = 1, softWrap = false, style = tileGlyphStyle(size * if (icon.isBlank()) 0.6f else 0.78f, color))
    }
}

/**
 * A glyph sized to its tile, not to the font size setting, on a line no taller than itself: with
 * the inherited 24sp line height a large font scale pushed it down and out of the tile.
 */
@Composable
private fun tileGlyphStyle(size: Dp, color: Color): TextStyle {
    val fs = with(LocalDensity.current) { size.toSp() }
    return TextStyle(
        color = color, fontSize = fs, lineHeight = fs, fontWeight = FontWeight.Bold,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
    )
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
            .then(
                if (enabled) Modifier.browserClickable(onClick, onLongPress, label = label)
                // Still a button, read as unavailable (Back with no history), not as a picture.
                else Modifier.semantics(mergeDescendants = true) { role = Role.Button; contentDescription = label; disabled() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        // The button carries the label; the icon would be read again as an image.
        Icon(icon, contentDescription = null, tint = tint.copy(alpha = if (enabled) 1f else 0.35f), modifier = Modifier.size(iconSize))
    }
}

/**
 * A FilterChip whose selection also shows as a check, not only as a fill barely lighter or darker
 * than the surface. With [swatch], the chip leads with that color and the check moves to the end.
 */
@Composable
fun CheckChip(selected: Boolean, onClick: () -> Unit, label: @Composable () -> Unit, modifier: Modifier = Modifier, swatch: Color? = null, enabled: Boolean = true) {
    val check: @Composable () -> Unit = { Icon(androidx.compose.material.icons.Icons.Rounded.Check, null, Modifier.size(androidx.compose.material3.FilterChipDefaults.IconSize)) }
    androidx.compose.material3.FilterChip(
        selected, onClick, label, modifier, enabled = enabled,
        leadingIcon = when {
            swatch != null -> { {
                Box(
                    Modifier.size(androidx.compose.material3.FilterChipDefaults.IconSize).clip(androidx.compose.foundation.shape.CircleShape).background(swatch)
                        .border(1.dp, androidx.compose.material3.MaterialTheme.colorScheme.outline, androidx.compose.foundation.shape.CircleShape),
                )
            } }
            selected -> check
            else -> null
        },
        trailingIcon = if (swatch != null && selected) check else null,
    )
}

@Composable
fun rememberHover(): Pair<MutableInteractionSource, Boolean> {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    return interaction to hovered
}

@Composable
fun longPressMs(): Long = LocalViewConfiguration.current.longPressTimeoutMillis
