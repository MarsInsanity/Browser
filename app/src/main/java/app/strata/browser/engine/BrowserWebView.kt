package app.strata.browser.engine

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.webkit.WebView
import kotlin.math.abs
import kotlin.math.sign

/**
 * WebView with desktop-class input:
 * - Two-finger trackpad swipes navigate back/forward with live feedback (Android 14+ classified
 *   touchpad swipes, Android 13 legacy touchpad drags, and horizontal wheel/scroll events).
 * - Right click and long press route to the browser's own context menu.
 * - Middle click and modifier clicks are handled by the content script via the bridge.
 */
@SuppressLint("ViewConstructor")
class BrowserWebView(context: MutableContextWrapper, val tabId: String) : WebView(context) {

    interface InputListener {
        fun canSwipeNavigate(back: Boolean): Boolean
        fun onSwipeProgress(progress: Float)
        fun onSwipeNavigate(back: Boolean)
        fun onContextMenu(view: BrowserWebView, x: Float, y: Float, fromMouse: Boolean): Boolean
        fun onUserInput()
        fun onKeyShortcut(event: KeyEvent): Boolean
        fun canPullToRefresh(): Boolean = false
        fun onPullProgress(progress: Float) {}
        fun onPullRefresh() {}
    }

    var input: InputListener? = null
    var swipeEnabled = true

    /** Uptime of the last horizontal scroll inside the page (reported by the content script). */
    @Volatile var lastInnerHScroll: Long = 0
    var lastTouchX = 0f
        private set
    var lastTouchY = 0f
        private set
    @Volatile var lastInputAt = 0L
        private set
    /** Uptime of the last secondary (right / two-finger) click, for the page context menu. */
    @Volatile var lastSecondaryAt = 0L
        private set
    @Volatile var lastSecondaryX = 0f
        private set
    @Volatile var lastSecondaryY = 0f
        private set

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val commitDistance = 150 * density

    // Touch-stream (two-finger swipe) tracking
    private var tracking = false
    private var decided = false
    private var navigating = false
    private var startX = 0f
    private var startY = 0f
    private var totalDx = 0f
    private var totalDy = 0f

    // Pull to refresh (touch screen)
    private val pullCommit = 80 * density
    private var pullArmed = false     // a single finger went down at the top of a pullable page
    private var pullPending = false   // the page overscrolled at the top: take over on the next move
    private var pulling = false       // we own the gesture (the page got ACTION_CANCEL)
    private var pullAnchorY = 0f
    private var pullLastY = 0f
    private var pullPassed = false

    // Scroll-event (wheel/legacy) tracking
    private var wheelAccum = 0f
    private var wheelLastAt = 0L
    private var wheelNavigating = false
    private val wheelReset = Runnable { endWheel(commit = true) }

    private fun markSecondary(x: Float, y: Float) {
        lastSecondaryAt = SystemClock.uptimeMillis()
        lastSecondaryX = x
        lastSecondaryY = y
    }

    /** A point inside this view in window coordinates (where overlays are placed). */
    fun toWindow(x: Float, y: Float): Pair<Float, Float> {
        val loc = IntArray(2)
        getLocationInWindow(loc)
        return (loc[0] + x) to (loc[1] + y)
    }

    fun setBaseContext(ctx: Context) {
        (context as? MutableContextWrapper)?.baseContext = ctx
    }

    private fun isTouchpadSwipe(ev: MotionEvent): Boolean {
        if (Build.VERSION.SDK_INT >= 34 && ev.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) return true
        // Android 13 and older touchpad stacks deliver two-finger scrolls as finger-tool events
        // from a mouse/touchpad source with no buttons pressed.
        val src = ev.source
        val fromPad = (src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (src and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
        return fromPad && ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER && ev.buttonState == 0 && Build.VERSION.SDK_INT < 34
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            lastTouchX = ev.x
            lastTouchY = ev.y
            lastInputAt = SystemClock.uptimeMillis()
            if (ev.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) markSecondary(ev.x, ev.y)
            input?.onUserInput()
        }
        if (swipeEnabled) trackSwipe(ev)
        if (navigating) {
            // Keep the page from also scrolling sideways while we drive the gesture.
            if (ev.actionMasked == MotionEvent.ACTION_MOVE) return true
        }
        if (trackPull(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Pull to refresh, as in Chrome: it starts only when the page itself overscrolls at the top
     * (Chromium reports that through [onOverScrolled]), so inner scroll areas, maps and pages that
     * opt out with overscroll-behavior keep their own gestures. Returns true while we own it.
     */
    private fun trackPull(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullArmed = ev.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
                    scrollY == 0 && input?.canPullToRefresh() == true
                pullPending = false
                pulling = false
                pullPassed = false
                pullLastY = ev.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (!pulling) { pullArmed = false; pullPending = false }
            MotionEvent.ACTION_MOVE -> {
                if (pulling) {
                    val progress = ((ev.y - pullAnchorY) * 0.5f / pullCommit).coerceIn(0f, 1.5f)
                    if (progress >= 1f && !pullPassed) { pullPassed = true; performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) }
                    if (progress < 1f) pullPassed = false
                    input?.onPullProgress(progress)
                    return true
                }
                if (pullPending && ev.y > pullLastY) {
                    // Hand the gesture over: the page sees a cancel, we track the rest.
                    pulling = true
                    pullAnchorY = pullLastY
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    return true
                }
                pullLastY = ev.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasPulling = pulling
                val commit = pulling && pullPassed && ev.actionMasked == MotionEvent.ACTION_UP
                pullArmed = false; pullPending = false; pulling = false; pullPassed = false
                if (wasPulling) {
                    input?.onPullProgress(0f)
                    if (commit) input?.onPullRefresh()
                    return true
                }
            }
        }
        return false
    }

    override fun onOverScrolled(scrollX: Int, scrollY: Int, clampedX: Boolean, clampedY: Boolean) {
        super.onOverScrolled(scrollX, scrollY, clampedX, clampedY)
        if (pullArmed && !pulling && clampedY && scrollY == 0) pullPending = true
    }

    @androidx.annotation.VisibleForTesting
    internal fun onOverScrolledForTest() = onOverScrolled(0, 0, false, true)

    private fun trackSwipe(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = isTouchpadSwipe(ev)
                decided = false
                navigating = false
                startX = ev.x; startY = ev.y
                totalDx = 0f; totalDy = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return
                if (Build.VERSION.SDK_INT >= 34 && ev.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
                    // Distances are reported as scroll deltas: positive X means fingers moved left.
                    totalDx -= ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE)
                    totalDy -= ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE)
                } else {
                    totalDx = ev.x - startX
                    totalDy = ev.y - startY
                }
                if (!decided) {
                    if (abs(totalDx) < slop * 2 && abs(totalDy) < slop * 2) return
                    decided = true
                    val horizontal = abs(totalDx) > abs(totalDy) * 1.8f
                    val back = totalDx > 0
                    val innerScrolled = SystemClock.uptimeMillis() - lastInnerHScroll < 250
                    navigating = horizontal && !innerScrolled &&
                        !canScrollHorizontally(if (back) -1 else 1) &&
                        input?.canSwipeNavigate(back) == true
                    if (!navigating) tracking = false
                }
                if (navigating) input?.onSwipeProgress((totalDx / commitDistance).coerceIn(-1.2f, 1.2f))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (navigating) {
                    val commit = ev.actionMasked == MotionEvent.ACTION_UP && abs(totalDx) >= commitDistance
                    input?.onSwipeProgress(0f)
                    if (commit) input?.onSwipeNavigate(back = totalDx > 0)
                }
                tracking = false; decided = false; navigating = false
            }
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL && swipeEnabled) {
            val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (h != 0f && abs(h) > abs(v) * 1.5f) {
                handleWheel(-h)
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
            lastInputAt = SystemClock.uptimeMillis()
            lastTouchX = event.x; lastTouchY = event.y
            input?.onUserInput()
            if (event.actionButton == MotionEvent.BUTTON_SECONDARY) markSecondary(event.x, event.y)
            if (event.actionButton == MotionEvent.BUTTON_BACK) { input?.onSwipeNavigate(back = true); return true }
            if (event.actionButton == MotionEvent.BUTTON_FORWARD) { input?.onSwipeNavigate(back = false); return true }
        }
        if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
            lastTouchX = event.x; lastTouchY = event.y
        }
        return super.onGenericMotionEvent(event)
    }

    /** [delta] > 0 means content should move right, i.e. "go back". */
    private fun handleWheel(delta: Float) {
        val now = SystemClock.uptimeMillis()
        if (now - wheelLastAt > 350) { wheelAccum = 0f; wheelNavigating = false }
        wheelLastAt = now
        if (wheelAccum != 0f && sign(delta) != sign(wheelAccum)) wheelAccum = 0f
        wheelAccum += delta
        val back = wheelAccum > 0
        if (!wheelNavigating) {
            val innerScrolled = now - lastInnerHScroll < 250
            if (abs(wheelAccum) < 0.6f || innerScrolled || canScrollHorizontally(if (back) -1 else 1) || input?.canSwipeNavigate(back) != true) return
            wheelNavigating = true
        }
        input?.onSwipeProgress((wheelAccum / WHEEL_COMMIT).coerceIn(-1.2f, 1.2f))
        removeCallbacks(wheelReset)
        postDelayed(wheelReset, 180)
    }

    private fun endWheel(commit: Boolean) {
        if (!wheelNavigating) return
        val back = wheelAccum > 0
        val done = commit && abs(wheelAccum) >= WHEEL_COMMIT
        wheelNavigating = false
        wheelAccum = 0f
        input?.onSwipeProgress(0f)
        if (done) input?.onSwipeNavigate(back)
    }

    override fun showContextMenu(): Boolean =
        input?.onContextMenu(this, lastTouchX, lastTouchY, fromMouse = true) ?: super.showContextMenu()

    override fun showContextMenu(x: Float, y: Float): Boolean =
        input?.onContextMenu(this, x, y, fromMouse = true) ?: super.showContextMenu(x, y)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed)) {
            if (input?.onKeyShortcut(event) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) setLayerType(LAYER_TYPE_NONE, null)
    }

    companion object {
        private const val WHEEL_COMMIT = 6f
    }
}
