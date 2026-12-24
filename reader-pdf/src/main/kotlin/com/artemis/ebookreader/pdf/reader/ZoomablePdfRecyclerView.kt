package com.artemis.ebookreader.pdf.reader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.roundToInt

/** Applies a stable content transform over the virtualized list, leaving row geometry untouched. */
internal class ZoomablePdfRecyclerView(context: Context) : RecyclerView(context) {
    var zoomScale: Float = 1f
        private set
    var translateX: Float = 0f
        private set
    var translateY: Float = 0f
        private set
    var onInteraction: (() -> Unit)? = null
    var isTouchInProgress = false
        private set
    var onZoomSettled: (() -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null
    var onFreshPageTurn: ((Int) -> Unit)? = null
    var onSingleTap: (() -> Unit)? = null
    var snapToFitWidth = true
        set(enabled) {
            if (field == enabled) return
            field = enabled
            fitWidthSnap.begin(zoomScale)
            fitWidthScrollRemainder = 0f
        }
    var isPaginatedMode: Boolean = false
    var paginatedPageTop: Float = 0f
    var paginatedPageHeight: Float = 0f
    var documentContentHeight: Float = 0f
        set(value) {
            field = value.coerceAtLeast(0f)
            clampTranslation()
            postInvalidateOnAnimation()
        }
    var gestureFocusX: Float = 0f
        private set
    var gestureFocusY: Float = 0f
        private set
    var anchoredDocumentFocusX: Float = 0f
        private set
    var anchoredDocumentFocusY: Float = 0f
        private set
    var doubleTapDocumentX: Float = 0f
        private set
    var doubleTapDocumentY: Float = 0f
        private set
    var doubleTapFocusX: Float = 0f
        private set
    var doubleTapFocusY: Float = 0f
        private set
    var lastPageTurnCandidateForDiagnostics: Int = 0
        private set
    var lastPageTurnAxisForDiagnostics: String = "UNKNOWN"
        private set
    var lastPageTurnTriggeredForDiagnostics: Boolean = false
        private set

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var lastX = 0f
    private var lastY = 0f
    private var hasLastPoint = false
    private var scaling = false
    private var handledDoubleTap = false
    private var recyclerTouchStarted = false
    private var resetAnimator: ValueAnimator? = null
    private var previousFocusX = 0f
    private var previousFocusY = 0f
    private val fitWidthSnap = FitWidthSnap()
    private var fitWidthScrollRemainder = 0f
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var turnDirectionAtDown = 0
    private var pageTurnStarted = false
    private var ownsGesture = false
    private var gestureAxis = GestureAxis.UNKNOWN

    /** Set when a touch stops an active fling; cleared once the finger moves or lifts. */
    private var touchStoppedFling = false

    /** Callback reporting the document region visible through the zoomed canvas transform. */
    var onZoomedViewportChanged: ((docTop: Float, docBottom: Float) -> Unit)? = null
    /** Set while the RecyclerView is scrolled programmatically to attach zoomed-visible pages. */
    internal var isProgrammaticScroll = false

    private var velocityTracker: VelocityTracker? = null
    private val scroller = OverScroller(context)
    private var lastScrollerX = 0f
    private var lastScrollerY = 0f

    private enum class GestureAxis { UNKNOWN, HORIZONTAL, VERTICAL, DIAGONAL }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            resetAnimator?.cancel()
            settleRunnable?.let(::removeCallbacks)
            fitWidthSnap.begin(zoomScale)
            fitWidthScrollRemainder = 0f
            gestureFocusX = detector.focusX
            gestureFocusY = detector.focusY
            previousFocusX = detector.focusX
            previousFocusY = detector.focusY
            turnDirectionAtDown = 0
            pageTurnStarted = true
            scaling = true
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val scaleFactor = detector.scaleFactor
            val targetScale = if (snapToFitWidth) fitWidthSnap.update(zoomScale, scaleFactor) else zoomScale * scaleFactor
            val heldAtFitWidth = snapToFitWidth && fitWidthSnap.isHeld && zoomScale == FitWidthSnap.FIT_WIDTH
            if (heldAtFitWidth && !isPaginatedMode) {
                // At fit width, move the list so rows entering the viewport can attach normally.
                val delta = previousFocusY - detector.focusY + fitWidthScrollRemainder
                val pixels = delta.roundToInt()
                fitWidthScrollRemainder = delta - pixels
                if (pixels != 0) scrollBy(0, pixels)
            } else {
                fitWidthScrollRemainder = 0f
                applyScale(targetScale, detector.focusX, detector.focusY, previousFocusX, previousFocusY)
            }
            previousFocusX = detector.focusX
            previousFocusY = detector.focusY
            gestureFocusX = detector.focusX
            gestureFocusY = detector.focusY
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scaling = false
            settleLater()
        }
    }).apply { isQuickScaleEnabled = false }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            onSingleTap?.invoke()
            return true
        }

        override fun onDoubleTapEvent(event: MotionEvent): Boolean {
            if (event.actionMasked != MotionEvent.ACTION_DOWN) return handledDoubleTap
            handledDoubleTap = true
            val target = if (zoomScale > 1.05f) 1f else DOUBLE_TAP_ZOOM
            animateTo(target, event.x, event.y)
            return true
        }
    })

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isTouchInProgress = true
                onInteraction?.invoke()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isTouchInProgress = false
        }
        scaleDetector.onTouchEvent(event)
        // A touch that stops an active fling must not be counted as a tap candidate (no double-tap
        // zoom or control toggle from a pure touch-to-stop). Gesture detection resumes on the next
        // event once the scroller is finished.
        val skipGestureTap = event.actionMasked == MotionEvent.ACTION_DOWN && zoomScale > 1f && !scroller.isFinished
        if (!skipGestureTap) gestureDetector.onTouchEvent(event)

        if (event.actionMasked == MotionEvent.ACTION_DOWN) ownsGesture = false
        ownsGesture = ownsGesture || zoomScale > 1f || event.pointerCount > 1 || scaling || handledDoubleTap
        if (ownsGesture) {
            if (recyclerTouchStarted) {
                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                recyclerTouchStarted = false
            }
            handleZoomTouch(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                handledDoubleTap = false
                ownsGesture = false
            }
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) recyclerTouchStarted = true
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            recyclerTouchStarted = false
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (zoomScale > 1.01f || event.pointerCount > 1 || scaling) {
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        return super.onInterceptTouchEvent(event)
    }

    private fun handleZoomTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (!handledDoubleTap) resetAnimator?.cancel()
                if (event.actionMasked == MotionEvent.ACTION_DOWN && !scroller.isFinished) {
                    // Immediate touch-to-stop: kill inertial movement at the current position so the
                    // finger can resume dragging from here without lifting again.
                    scroller.forceFinished(true)
                    touchStoppedFling = true
                }
                lastX = event.x
                lastY = event.y
                hasLastPoint = true
                velocityTracker?.recycle()
                // A pinch's remaining finger carries radial velocity, not pan momentum.
                // Resume fling tracking only on the next fresh single-pointer gesture.
                velocityTracker = if (event.actionMasked == MotionEvent.ACTION_DOWN)
                    VelocityTracker.obtain().apply { addMovement(event) } else null
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    gestureStartX = event.x
                    gestureStartY = event.y
                    gestureAxis = GestureAxis.UNKNOWN
                    pageTurnStarted = false
                    turnDirectionAtDown = pageTurnCandidateAtDown(event.x)
                    lastPageTurnCandidateForDiagnostics = turnDirectionAtDown
                    lastPageTurnAxisForDiagnostics = gestureAxis.name
                    lastPageTurnTriggeredForDiagnostics = false
                } else {
                    turnDirectionAtDown = 0
                    pageTurnStarted = true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                touchStoppedFling = false
                velocityTracker?.addMovement(event)
                if (!scaling && event.pointerCount == 1 && hasLastPoint && !pageTurnStarted) {
                    val x = event.x
                    val y = event.y
                    val dx = x - lastX
                    val dy = y - lastY
                    updateGestureAxis(x - gestureStartX, y - gestureStartY)
                    lastPageTurnAxisForDiagnostics = gestureAxis.name
                    val totalDx = x - gestureStartX
                    if (gestureAxis != GestureAxis.UNKNOWN &&
                        (gestureAxis != GestureAxis.HORIZONTAL || totalDx * turnDirectionAtDown >= 0f)) {
                        turnDirectionAtDown = 0
                    }
                    if (gestureAxis != GestureAxis.UNKNOWN && turnDirectionAtDown == 0) panBy(dx, dy)
                    lastX = x
                    lastY = y
                } else if (event.pointerCount > 1) {
                    lastX = event.x
                    lastY = event.y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (event.actionIndex == 0) 1 else 0
                lastX = event.getX(remaining.coerceAtMost(event.pointerCount - 1))
                lastY = event.getY(remaining.coerceAtMost(event.pointerCount - 1))
                hasLastPoint = true
                turnDirectionAtDown = 0
                pageTurnStarted = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchStoppedFling = false
                hasLastPoint = false
                velocityTracker?.addMovement(event)
                if (event.actionMasked == MotionEvent.ACTION_UP && canTurnPage(event.x - gestureStartX)) {
                    lastPageTurnTriggeredForDiagnostics = true
                    onFreshPageTurn?.invoke(turnDirectionAtDown)
                }
                if (!scaling) {
                    if (event.actionMasked == MotionEvent.ACTION_UP) startFlingIfNeeded()
                    velocityTracker?.recycle()
                    velocityTracker = null
                    settleLater()
                }
                turnDirectionAtDown = 0
                pageTurnStarted = false
                gestureAxis = GestureAxis.UNKNOWN
            }
        }
    }

    private fun applyScale(value: Float, focusX: Float, focusY: Float, oldFocusX: Float, oldFocusY: Float) {
        val newScale = value.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (newScale == zoomScale && focusX == oldFocusX && focusY == oldFocusY) return
        anchoredDocumentFocusX = (oldFocusX - translateX) / zoomScale
        anchoredDocumentFocusY = (oldFocusY - translateY) / zoomScale
        val ratio = newScale / zoomScale
        translateX = focusX - (oldFocusX - translateX) * ratio
        translateY = focusY - (oldFocusY - translateY) * ratio
        zoomScale = newScale
        clampTranslation(newScale)
        onZoomChanged?.invoke(zoomScale)
        postInvalidateOnAnimation()
        fireZoomedViewportChanged()
    }

    /**
     * Pans by [dx]/[dy] screen units. Returns true if any movement was applied.
     *
     * At zoom above 1f the viewport is moved through the canvas transform. To keep pages
     * attached while they pan into view the RecyclerView is scrolled in lockstep and
     * [translateY] is compensated so the visual document position stays exact.
     */
    private fun panBy(dx: Float, dy: Float): Boolean {
        val scale = zoomScale
        var moved = false

        val nextX = translateX + dx
        val (minX, maxX) = horizontalBounds(scale)
        val clampedX = nextX.coerceIn(minX, maxX)
        if (clampedX != translateX) moved = true
        translateX = clampedX

        val yMoved = if (scale > 1f && !isPaginatedMode && !singleContinuousPage) panByZoomed(dy) else panByNormal(dy)
        moved = moved || yMoved

        onZoomChanged?.invoke(zoomScale)
        postInvalidateOnAnimation()
        fireZoomedViewportChanged()
        return moved
    }

    /** Pan within the page, passing overflow to the list only for scrolling documents. */
    private fun panByNormal(dy: Float): Boolean {
        val scale = zoomScale
        val nextY = translateY + dy
        val (minY, maxY) = verticalBounds(scale)
        val overflowY = when {
            nextY < minY -> nextY - minY
            nextY > maxY -> nextY - maxY
            else -> 0f
        }
        val clampedY = nextY.coerceIn(minY, maxY)
        val moved = clampedY != translateY
        translateY = clampedY
        if (!isPaginatedMode && !singleContinuousPage && overflowY != 0f) scrollBy(0, (-overflowY / zoomScale).roundToInt())
        return moved
    }

    /**
     * Scale > 1 continuous: move the visible document region by [dy] screen units while
     * scrolling the RecyclerView to keep newly visible pages attached, compensating
     * [translateY] so the visual document position does not jump.
     */
    private fun panByZoomed(dy: Float): Boolean {
        val scale = zoomScale
        val currentSY = computeVerticalScrollOffset().toFloat()
        val currentDocTop = currentSY - translateY / scale
        val newDocTop = currentDocTop - dy / scale

        val contentHeight = maxOf(documentContentHeight, height.toFloat())
        val maxDocTop = (contentHeight - height / scale).coerceAtLeast(0f)
        val clampedDocTop = newDocTop.coerceIn(0f, maxDocTop)
        val maxSY = (contentHeight - height).coerceAtLeast(0f)
        val newSY = clampedDocTop.coerceIn(0f, maxSY)
        val newTranslateY = (newSY - clampedDocTop) * scale

        val yMoved = abs(newTranslateY - translateY) > 0.001f || abs(newSY - currentSY) > 0.001f
        translateY = newTranslateY

        val syDelta = newSY - currentSY
        if (syDelta.roundToInt() != 0) {
            isProgrammaticScroll = true
            scrollBy(0, syDelta.roundToInt())
            isProgrammaticScroll = false
        }
        return yMoved
    }

    /** Reports the document region currently visible through the zoomed canvas transform. */
    private fun fireZoomedViewportChanged() {
        if (zoomScale <= 1f || isPaginatedMode) return
        val sy = computeVerticalScrollOffset().toFloat()
        val docTop = sy - translateY / zoomScale
        val docBottom = docTop + height / zoomScale
        onZoomedViewportChanged?.invoke(docTop, docBottom)
    }

    /** Starts an inertial fling on ACTION_UP when velocity exceeds the fling threshold. */
    private fun startFlingIfNeeded() {
        velocityTracker?.let { vt ->
            vt.computeCurrentVelocity(1000)
            val vx = vt.xVelocity
            val vy = vt.yVelocity
            if (abs(vx) > minFlingVelocity || abs(vy) > minFlingVelocity) {
                startFling(vx, vy)
            }
        }
    }

    private val minFlingVelocity: Float
        get() = ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()

    private fun startFling(vx: Float, vy: Float) {
        val scale = zoomScale
        val sy = computeVerticalScrollOffset().toFloat()
        val (minX, maxX) = horizontalBounds(scale)
        val (minY, maxY) = verticalBounds(scale, sy)
        scroller.fling(
            translateX.toInt(), translateY.toInt(), vx.toInt(), vy.toInt(),
            minX.toInt(), maxX.toInt(), minY.toInt(), maxY.toInt()
        )
        lastScrollerX = translateX
        lastScrollerY = translateY
        postInvalidateOnAnimation()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val cx = scroller.currX.toFloat()
            val cy = scroller.currY.toFloat()
            val dx = cx - lastScrollerX
            val dy = cy - lastScrollerY
            lastScrollerX = cx
            lastScrollerY = cy
            val moved = panBy(dx, dy)
            if (!moved && (dx != 0f || dy != 0f)) scroller.forceFinished(true)
            postInvalidateOnAnimation()
        } else {
            lastScrollerX = 0f
            lastScrollerY = 0f
            settleLater()
        }
        super.computeScroll()
    }

    private fun clampTranslation(scale: Float = zoomScale) {
        val (minX, maxX) = horizontalBounds(scale)
        val (minY, maxY) = verticalBounds(scale)
        translateX = translateX.coerceIn(minX, maxX)
        translateY = translateY.coerceIn(minY, maxY)
    }

    private fun horizontalBounds(scale: Float): Pair<Float, Float> = if (scale < 1f) {
        val center = width * (1f - scale) / 2f
        center to center
    } else width * (1f - scale) to 0f

    // A short row stays attached even when zoomed. Tall rows keep normal list scrolling
    // at fit width and above, and can become short when pinched below fit width.
    private val singleContinuousPage: Boolean
        get() {
            if (isPaginatedMode || adapter?.itemCount != 1) return false
            val row = getChildAt(0) ?: return false
            return row.height <= height || zoomScale < 1f
        }

    /** Keep the active page or virtual continuous document extent inside the viewport. */
    private fun verticalBounds(scale: Float): Pair<Float, Float> {
        if (isPaginatedMode && paginatedPageHeight > 0f) {
            return pageTranslationBounds(paginatedPageTop, paginatedPageHeight, scale, height)
        }
        if (singleContinuousPage) {
            // The row already includes list scroll in its top. Exclude padding and the trailing gap.
            getChildAt(0)?.let { row ->
                return pageTranslationBounds(row.top.toFloat(), row.height.toFloat(), scale, height)
            }
        }
        val contentHeight = maxOf(documentContentHeight, height.toFloat())
        return if (contentHeight * scale <= height) 0f to 0f else (height - contentHeight * scale) to 0f
    }

    /** Vertical [translateY] bounds when the RecyclerView is scrolled to [sy] document units. */
    private fun verticalBounds(scale: Float, sy: Float): Pair<Float, Float> {
        if (singleContinuousPage || (isPaginatedMode && paginatedPageHeight > 0f)) {
            return verticalBounds(scale)
        }
        val contentHeight = maxOf(documentContentHeight, height.toFloat())
        return if (contentHeight * scale <= height) 0f to 0f else (scale * sy - scale * contentHeight + height) to (scale * sy)
    }

    private fun animateTo(target: Float, focusX: Float, focusY: Float) {
        resetAnimator?.cancel()
        val startScale = zoomScale
        val startX = translateX
        val startY = translateY
        doubleTapDocumentX = (focusX - startX) / startScale
        doubleTapDocumentY = (focusY - startY) / startScale
        doubleTapFocusX = focusX
        doubleTapFocusY = focusY
        resetAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 190L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedValue as Float
                zoomScale = startScale + (target - startScale) * t
                translateX = if (target == 1f) startX * (1f - t) else focusX - doubleTapDocumentX * zoomScale
                translateY = if (target == 1f) startY * (1f - t) else focusY - doubleTapDocumentY * zoomScale
                clampTranslation()
                onZoomChanged?.invoke(zoomScale)
                postInvalidateOnAnimation()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    zoomScale = target
                    if (target == 1f) { translateX = 0f; translateY = 0f }
                    clampTranslation(target)
                    onZoomChanged?.invoke(zoomScale)
                    settleLater()
                }
            })
            start()
        }
    }

    private var settleRunnable: Runnable? = null
    private fun settleLater() {
        settleRunnable?.let(::removeCallbacks)
        val task = Runnable { onZoomSettled?.invoke() }
        settleRunnable = task
        postDelayed(task, SETTLE_DELAY_MS)
    }

    var beforeViewportLayout: ((width: Int, height: Int) -> Unit)? = null

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        beforeViewportLayout?.invoke(right - left, bottom - top)
        super.onLayout(changed, left, top, right, bottom)
        if (singleContinuousPage) clampTranslation()
    }

    override fun onScrolled(dx: Int, dy: Int) {
        super.onScrolled(dx, dy)
        if (dy != 0 && singleContinuousPage) clampTranslation()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val checkpoint = canvas.save()
        // Clip in viewport coordinates before translating or scaling any page.
        canvas.clipRect(0, 0, width, height)
        canvas.translate(translateX, translateY)
        canvas.scale(zoomScale, zoomScale)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(checkpoint)
    }

    fun cancelZoomWork() {
        resetAnimator?.cancel()
        settleRunnable?.let(::removeCallbacks)
        scroller.forceFinished(true)
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun onDetachedFromWindow() {
        cancelZoomWork()
        super.onDetachedFromWindow()
    }

    fun resetZoom() {
        cancelZoomWork()
        scaling = false
        zoomScale = 1f
        translateX = 0f
        translateY = 0f
        onZoomChanged?.invoke(zoomScale)
        invalidate()
    }

    fun setPaginatedPageBounds(top: Float, pageHeight: Float) {
        paginatedPageTop = top
        paginatedPageHeight = pageHeight
        clampTranslation()
        postInvalidateOnAnimation()
    }

    fun restoreTransform(scale: Float, x: Float, y: Float) {
        zoomScale = scale.coerceIn(MIN_ZOOM, MAX_ZOOM)
        translateX = x
        translateY = y
        clampTranslation()
        postInvalidateOnAnimation()
    }

    fun setPageTurnProgress(progress: Float, direction: Int) {
        val leftAligned = horizontalBounds(zoomScale).first
        translateX = if (direction > 0) leftAligned * (1f - progress) else leftAligned * progress
        postInvalidateOnAnimation()
    }

    internal fun placeAtRightEdgeForDiagnostics() {
        translateX = horizontalBounds(zoomScale).first
        postInvalidateOnAnimation()
    }

    internal fun preparePanToRightEdgeForDiagnostics(gapPx: Float) {
        zoomScale = 2f
        translateX = horizontalBounds(zoomScale).first + gapPx
        translateY = 0f
        clampTranslation()
        postInvalidateOnAnimation()
    }

    private fun hasHorizontalOverflow() = zoomScale > 1f && width > 0

    private fun pageTurnCandidateAtDown(x: Float): Int {
        if (!isPaginatedMode || !hasHorizontalOverflow()) return 0
        val edgeTolerance = maxOf(touchSlop * 2f, 48f * resources.displayMetrics.density)
        val (left, right) = horizontalBounds(zoomScale)
        val atLeftEdge = translateX >= right - 2f && x <= edgeTolerance
        val atRightEdge = translateX <= left + 2f && x >= width - edgeTolerance
        return when {
            atLeftEdge -> -1
            atRightEdge -> 1
            else -> 0
        }
    }

    private fun updateGestureAxis(dx: Float, dy: Float) {
        if (gestureAxis != GestureAxis.UNKNOWN || kotlin.math.hypot(dx.toDouble(), dy.toDouble()) < touchSlop) return
        gestureAxis = when {
            kotlin.math.abs(dx) >= kotlin.math.abs(dy) * 1.5f -> GestureAxis.HORIZONTAL
            kotlin.math.abs(dy) >= kotlin.math.abs(dx) * 1.5f -> GestureAxis.VERTICAL
            else -> GestureAxis.DIAGONAL
        }
    }

    private fun canTurnPage(totalDx: Float): Boolean {
        if (pageTurnStarted || gestureAxis != GestureAxis.HORIZONTAL || turnDirectionAtDown == 0) return false
        val outward = (turnDirectionAtDown > 0 && totalDx < 0f) || (turnDirectionAtDown < 0 && totalDx > 0f)
        return outward && kotlin.math.abs(totalDx) >= touchSlop * 1.25f
    }

    companion object {
        const val MIN_ZOOM = 0.8f
        const val MAX_ZOOM = 4f
        const val DOUBLE_TAP_ZOOM = 1.8f
        const val SETTLE_DELAY_MS = 180L
    }
}

internal fun pageTranslationBounds(top: Float, pageHeight: Float, scale: Float, viewportHeight: Int): Pair<Float, Float> {
    if (pageHeight * scale <= viewportHeight) {
        val centered = viewportHeight / 2f - (top + pageHeight / 2f) * scale
        return centered to centered
    }
    return (viewportHeight - (top + pageHeight) * scale) to (-top * scale)
}
