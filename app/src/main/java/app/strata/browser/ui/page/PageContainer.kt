package app.strata.browser.ui.page

import android.content.Context
import android.os.SystemClock
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Hosts a page's WebView. While the page area keeps changing size (dragging the sidebar edge or a
 * Split View divider, the sidebar sliding in or out, the keyboard animating, a window being
 * resized), the WebView keeps the size it had, clipped and pinned to the edge that isn't moving,
 * and only takes the new size once the changes stop for [QUIET_MS].
 *
 * WebView lays out and redraws the whole page on every size change. On heavy pages that could
 * stall every frame of a drag, so the window only showed where the drag started and where it ended.
 */
class PageContainer(context: Context) : FrameLayout(context) {
    /** Size the page was last given; -1 until the first layout. */
    private var pageW = -1
    private var pageH = -1
    private var lastChangeAt = Long.MIN_VALUE / 2
    private var frozen = false
    private var appliedAt = Long.MIN_VALUE / 2
    private var anchorEnd = false
    private var lastLeft = Int.MIN_VALUE
    private var lastRight = Int.MIN_VALUE
    private val location = IntArray(2)
    // Not View.postDelayed: that never runs while the view is detached.
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private val settle = Runnable {
        frozen = false
        lastChangeAt = Long.MIN_VALUE / 2
        requestLayout()
    }

    /** For tests: whether the page is currently held at an earlier size. */
    val holdingSize: Boolean get() = frozen

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        if (w != pageW || h != pageH) {
            val now = SystemClock.uptimeMillis()
            // A single change (rotation, the first layout) applies at once; one that follows
            // closely on another is part of a drag or an animation, and waits for it to end.
            // (A page with no size yet, e.g. measured empty before its first real layout, takes
            // the next size straight away.)
            val burst = pageW > 0 && pageH > 0 && now - lastChangeAt < QUIET_MS
            lastChangeAt = now
            if ((burst || frozen) && now - appliedAt >= MAX_HOLD_MS) {
                // A long drag still reflows the page now and then (a few times a second), so it
                // doesn't look stuck until the pointer stops.
                pageW = w
                pageH = h
                appliedAt = now
                frozen = true
                handler.removeCallbacks(settle)
                handler.postDelayed(settle, QUIET_MS)
            } else if (burst || frozen) {
                frozen = true
                handler.removeCallbacks(settle)
                handler.postDelayed(settle, QUIET_MS)
            } else {
                pageW = w
                pageH = h
                appliedAt = now
            }
        }
        val cw = MeasureSpec.makeMeasureSpec(pageW.coerceAtLeast(0), MeasureSpec.EXACTLY)
        val ch = MeasureSpec.makeMeasureSpec(pageH.coerceAtLeast(0), MeasureSpec.EXACTLY)
        for (i in 0 until childCount) getChildAt(i).measure(cw, ch)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        // Where the area sits in the window: its host's position plus its own offset in it.
        val hostX = (parent as? android.view.View)?.let { it.getLocationInWindow(location); location[0] } ?: 0
        val l = hostX + left
        val r = l + (right - left)
        if (lastLeft != Int.MIN_VALUE) {
            // Keep the page still against whichever edge isn't moving (the far side from a sidebar
            // or divider being dragged).
            val movedLeft = abs(l - lastLeft)
            val movedRight = abs(r - lastRight)
            if (movedLeft != movedRight) anchorEnd = movedLeft > movedRight
        }
        lastLeft = l
        lastRight = r
        val x = if (frozen && anchorEnd) (right - left) - pageW else 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.layout(x, 0, x + child.measuredWidth, child.measuredHeight)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        handler.removeCallbacks(settle)
        frozen = false
    }

    companion object {
        const val QUIET_MS = 140L
        const val MAX_HOLD_MS = 120L
    }
}
