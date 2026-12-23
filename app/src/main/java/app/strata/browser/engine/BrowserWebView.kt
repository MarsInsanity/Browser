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
        /** Whether a typed key belongs to the palette, which is about to take the keyboard from the page. */
        fun holdKey(event: KeyEvent): Boolean = false
        fun canPullToRefresh(): Boolean = false
        /** Whether the page must stay "visible" to WebView (media playing, or just played). */
        fun keepVisibleForMedia(): Boolean = false
        fun onPullProgress(progress: Float) {}
        fun onPullRefresh() {}
    }

    var input: InputListener? = null
    var swipeEnabled = true

    var lastTouchX = 0f
        private set
    var lastTouchY = 0f
        private set
    @Volatile var lastInputAt = 0L
        private set
    /** A private tab: the keyboard doesn't learn what is typed into its pages, as in Chrome's Incognito. */
    var incognito = false

    override fun onCreateInputConnection(outAttrs: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs)
        if (incognito) outAttrs.imeOptions = outAttrs.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        return connection
    }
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
    private var overscrolled = false  // the page had nothing left to scroll sideways in this gesture
    private var swipeFrom = 0f        // where the swipe took over from the page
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
    private var pullTouchpad = false  // a two-finger trackpad scroll rather than a finger on the screen
    private var pullGestureY = 0f     // trackpad position, accumulated from the gesture's scroll distance
    // Pull to refresh from trackpad scroll-wheel events (no finger-up: ends when they stop)
    private var wheelPullLastAt = 0L
    private var wheelPullArmed = false
    private var wheelPull = 0f
    private val wheelPullEnd = Runnable { endWheelPull() }
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // Scroll-event (wheel/legacy) tracking
    private var wheelAccum = 0f
    private var wheelLastAt = 0L
    private var wheelNavigating = false
    private var wheelOverscrolled = false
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
                pullTouchpad = isTouchpadSwipe(ev)
                val screenFinger = ev.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
                pullArmed = (screenFinger || pullTouchpad) && scrollY == 0 && input?.canPullToRefresh() == true
                pullPending = false
                pulling = false
                pullPassed = false
                pullGestureY = ev.y
                pullLastY = ev.y
            }
            // A second finger on the screen is a pinch, not a pull (a trackpad stream may carry two).
            MotionEvent.ACTION_POINTER_DOWN -> if (!pulling && !pullTouchpad) { pullArmed = false; pullPending = false }
            MotionEvent.ACTION_MOVE -> {
                val y = pullY(ev)
                if (pulling) {
                    // A trackpad covers less distance than a finger on the screen: less resistance.
                    val resistance = if (pullTouchpad) 0.9f else 0.5f
                    val progress = ((y - pullAnchorY) * resistance / pullCommit).coerceIn(0f, 1.5f)
                    if (progress >= 1f && !pullPassed) { pullPassed = true; performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) }
                    if (progress < 1f) pullPassed = false
                    input?.onPullProgress(progress)
                    return true
                }
                if (pullPending && y > pullLastY) {
                    // Hand the gesture over: the page sees a cancel, we track the rest.
                    pulling = true
                    pullAnchorY = pullLastY
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    return true
                }
                pullLastY = y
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

    /** Vertical position of the gesture; a trackpad swipe reports it as scroll distance (Android 14+). */
    private fun pullY(ev: MotionEvent): Float {
        if (pullTouchpad && Build.VERSION.SDK_INT >= 34 && ev.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
            pullGestureY -= ev.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE)
            return pullGestureY
        }
        return ev.y
    }

    override fun onOverScrolled(scrollX: Int, scrollY: Int, clampedX: Boolean, clampedY: Boolean) {
        super.onOverScrolled(scrollX, scrollY, clampedX, clampedY)
        if (clampedX) {
            if (tracking) overscrolled = true
            if (SystemClock.uptimeMillis() - wheelLastAt < 200) wheelOverscrolled = true
        }
        if (!clampedY || scrollY != 0) return
        if (pullArmed && !pulling) pullPending = true
        if (SystemClock.uptimeMillis() - wheelPullLastAt < 200) wheelPullArmed = true
    }

    /**
     * Trackpads that scroll with wheel events: scrolling up past the top (the page reports the
     * overscroll) pulls; the pull ends when the events stop. [v] > 0 scrolls towards the top.
     */
    private fun handleWheelPull(v: Float) {
        val now = SystemClock.uptimeMillis()
        if (now - wheelPullLastAt > 300) { wheelPull = 0f; wheelPullArmed = false; pullPassed = false }
        wheelPullLastAt = now
        if (v < 0f) { cancelWheelPull(); return }
        if (!wheelPullArmed || scrollY != 0) return
        wheelPull += v
        val progress = (wheelPull / WHEEL_PULL_COMMIT).coerceIn(0f, 1.5f)
        if (progress >= 1f && !pullPassed) { pullPassed = true; performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) }
        if (progress < 1f) pullPassed = false
        input?.onPullProgress(progress)
        mainHandler.removeCallbacks(wheelPullEnd)
        mainHandler.postDelayed(wheelPullEnd, 220)
    }

    private fun endWheelPull() {
        val commit = wheelPull >= WHEEL_PULL_COMMIT
        cancelWheelPull()
        if (commit) input?.onPullRefresh()
    }

    private fun cancelWheelPull() {
        mainHandler.removeCallbacks(wheelPullEnd)
        if (wheelPull > 0f) input?.onPullProgress(0f)
        wheelPull = 0f
        wheelPullArmed = false
        pullPassed = false
    }

    @androidx.annotation.VisibleForTesting
    internal fun onOverScrolledForTest(sideways: Boolean = false) = onOverScrolled(0, 0, sideways, !sideways)

    /**
     * The page scrolls first: a swipe navigates once the page has nothing left to scroll that way, which
     * Chromium reports through [onOverScrolled]. Carousels, wide tables and maps keep theirs.
     */
    private fun trackSwipe(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = isTouchpadSwipe(ev)
                decided = false
                navigating = false
                overscrolled = false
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
                    if (!horizontal || canScrollHorizontally(if (back) -1 else 1) || input?.canSwipeNavigate(back) != true) {
                        tracking = false
                        return
                    }
                }
                if (!navigating) {
                    if (!overscrolled) return
                    navigating = true
                    swipeFrom = totalDx - sign(totalDx) * slop * 2
                }
                input?.onSwipeProgress(((totalDx - swipeFrom) / commitDistance).coerceIn(-1.2f, 1.2f))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (navigating) {
                    val swiped = totalDx - swipeFrom
                    val commit = ev.actionMasked == MotionEvent.ACTION_UP && abs(swiped) >= commitDistance
                    input?.onSwipeProgress(0f)
                    if (commit) input?.onSwipeNavigate(back = swiped > 0)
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
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            // Fingers on a trackpad only: a mouse wheel scrolling to the top shouldn't reload.
            val fromTrackpad = event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER ||
                (event.source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
            if (fromTrackpad && v != 0f && abs(v) > abs(h) && (wheelPull > 0f || input?.canPullToRefresh() == true)) handleWheelPull(v)
        }
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
            lastInputAt = SystemClock.uptimeMillis()
            lastTouchX = event.x; lastTouchY = event.y
            input?.onUserInput()
            if (event.actionButton == MotionEvent.BUTTON_SECONDARY) markSecondary(event.x, event.y)
            if (event.actionButton == MotionEvent.BUTTON_FORWARD) input?.onSwipeNavigate(back = false)
        }
        // The side buttons are kept from the page, which would go back or forward as well. Android also sends
        // the Back key for the back button, so that one is system Back; nothing handles a Forward key.
        if ((event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS || event.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE) &&
            (event.actionButton == MotionEvent.BUTTON_BACK || event.actionButton == MotionEvent.BUTTON_FORWARD)
        ) return true
        if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
            lastTouchX = event.x; lastTouchY = event.y
        }
        return super.onGenericMotionEvent(event)
    }

    /** [delta] > 0 means content should move right, i.e. "go back". Counts once the page has overscrolled, as in [trackSwipe]. */
    private fun handleWheel(delta: Float) {
        val now = SystemClock.uptimeMillis()
        if (now - wheelLastAt > 350) { wheelAccum = 0f; wheelNavigating = false; wheelOverscrolled = false }
        wheelLastAt = now
        if (wheelAccum != 0f && sign(delta) != sign(wheelAccum)) { wheelAccum = 0f; wheelOverscrolled = false }
        wheelAccum = if (wheelOverscrolled || wheelNavigating) wheelAccum + delta else delta
        val back = wheelAccum > 0
        if (!wheelNavigating) {
            if (!wheelOverscrolled || abs(wheelAccum) < 0.6f || canScrollHorizontally(if (back) -1 else 1) || input?.canSwipeNavigate(back) != true) return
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

    /** The keyboard app gets keys before the activity does: one typed for the opening palette mustn't become text in the page. */
    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (!event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed && input?.holdKey(event) == true) return true
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed)) {
            if (input?.onKeyShortcut(event) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    // Window visibility as told to WebView (-1: nothing told since attaching).
    private var actualWindowVisibility = View.VISIBLE
    private var reportedWindowVisibility = -1

    /**
     * Chromium pauses video (sound or not) as soon as its page is hidden, and WebView hides the
     * page when the window does (home, app switcher, screen off). While media plays, WebView keeps
     * being told the window is visible, so playback carries on in the background.
     */
    override fun onWindowVisibilityChanged(visibility: Int) {
        actualWindowVisibility = visibility
        syncMediaVisibility()
        if (visibility == View.VISIBLE) setLayerType(LAYER_TYPE_NONE, null)
    }

    /** Re-evaluates what WebView is told about the window, e.g. after the media state changed. */
    fun syncMediaVisibility() {
        val desired = if (actualWindowVisibility == View.VISIBLE || input?.keepVisibleForMedia() == true) View.VISIBLE else actualWindowVisibility
        if (desired == reportedWindowVisibility) return
        reportedWindowVisibility = desired
        super.onWindowVisibilityChanged(desired)
    }

    @androidx.annotation.VisibleForTesting
    internal val reportedVisibilityForTest: Int get() = reportedWindowVisibility

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        reportedWindowVisibility = -1 // WebView reads the window state itself on attach
        actualWindowVisibility = windowVisibility
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        reportedWindowVisibility = -1
    }

    companion object {
        private const val WHEEL_COMMIT = 6f
        private const val WHEEL_PULL_COMMIT = 6f
    }
}
