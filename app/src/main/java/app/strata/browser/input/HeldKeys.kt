package app.strata.browser.input

import android.os.SystemClock
import android.view.KeyEvent

/**
 * Keys pressed after the palette opens and before its field has the keyboard: a frame or two, longer
 * for the first palette after a start. They are held here and handed to the field in order instead of
 * going to the page behind it. Main thread only.
 */
class HeldKeys {
    private val keys = ArrayDeque<KeyEvent>()
    private var until = 0L

    /** Whether keys are being held now. */
    var active = false
        private set

    fun start() {
        keys.clear()
        active = true
        until = SystemClock.uptimeMillis() + HOLD_MS
    }

    fun stop() {
        keys.clear()
        active = false
    }

    /** Takes [e] for the field. False when it isn't the field's: nothing is waiting for keys, or it's Esc, Back, a volume key… */
    fun hold(e: KeyEvent): Boolean {
        // A field that never got the keyboard must not swallow it for good.
        if (active && SystemClock.uptimeMillis() > until) stop()
        if (!active || e.isSystem || KeyEvent.isModifierKey(e.keyCode) || e.keyCode == KeyEvent.KEYCODE_ESCAPE) return false
        // The release of a key pressed before goes where its press went.
        if (e.action == KeyEvent.ACTION_UP && keys.none { it.keyCode == e.keyCode }) return false
        keys += KeyEvent(e)
        return true
    }

    /** The next press and what follows it up to the one after; empty when there are no more. */
    fun next(): List<KeyEvent> = buildList {
        do add(keys.removeFirstOrNull() ?: break) while (keys.firstOrNull()?.action == KeyEvent.ACTION_UP)
    }

    private companion object {
        const val HOLD_MS = 1000L
    }
}
