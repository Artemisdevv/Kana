package com.artemis.ebookreader.pdf.debug

import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.animation.ValueAnimator
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.artemis.ebookreader.pdf.PdfPageSize
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Debug-only, standalone continuous-scroll and zoom qualification harness. */
class PdfDebugActivity : ComponentActivity() {
    private enum class ReadingMode { CONTINUOUS, PAGINATED }

    private lateinit var coordinator: PdfRenderCoordinator
    private lateinit var status: TextView
    private lateinit var modeButton: Button
    private lateinit var pages: ZoomablePdfRecyclerView
    private lateinit var adapter: PageAdapter
    private val layoutManager: LinearLayoutManager
        get() = pages.layoutManager as LinearLayoutManager
    private val main = Handler(Looper.getMainLooper())
    private var pageSizes: List<PdfPageSize> = emptyList()
    private var renderWidth = 0
    private var lastRange = IntRange.EMPTY
    private var openStartedMs = 0L
    private var sharpStartedMs = 0L
    private var modeRestore: androidx.core.view.OneShotPreDrawListener? = null
    private var clampedAnchor: ReadingAnchor? = null
    private var sharpRequested = false
    private var readingMode = ReadingMode.CONTINUOUS
    private var lastBoundsPage = RecyclerView.NO_POSITION
    private var pageTurnAnimator: ValueAnimator? = null
    private var diagnosticPageTurnRequests = mutableListOf<Int>()
    private val pagerSnapHelper = PagerSnapHelper()
    private var pendingSharp = mutableSetOf<PdfRenderCoordinator.RenderRequest>()
    private val sharpPlans = mutableMapOf<Int, SharpPlan>()
    private val settleRequest = Runnable { updateSharpViewport() }
    internal val zoomScaleForDiagnostics get() = pages.zoomScale
    internal val translateXForDiagnostics get() = pages.translateX
    internal val zoomSurfaceWidthForDiagnostics get() = pages.width
    internal val lastPageTurnCandidateForDiagnostics get() = pages.lastPageTurnCandidateForDiagnostics
    internal val lastPageTurnAxisForDiagnostics get() = pages.lastPageTurnAxisForDiagnostics
    internal val lastPageTurnTriggeredForDiagnostics get() = pages.lastPageTurnTriggeredForDiagnostics
    internal val translateYForDiagnostics get() = pages.translateY
    internal val gestureFocusXForDiagnostics get() = pages.gestureFocusX
    internal val gestureFocusYForDiagnostics get() = pages.gestureFocusY
    internal val anchoredDocumentFocusXForDiagnostics get() = pages.anchoredDocumentFocusX
    internal val anchoredDocumentFocusYForDiagnostics get() = pages.anchoredDocumentFocusY
    internal val doubleTapDocumentXForDiagnostics get() = pages.doubleTapDocumentX
    internal val doubleTapDocumentYForDiagnostics get() = pages.doubleTapDocumentY
    internal val doubleTapFocusXForDiagnostics get() = pages.doubleTapFocusX
    internal val doubleTapFocusYForDiagnostics get() = pages.doubleTapFocusY
    internal val horizontalMinForDiagnostics get() = pages.width * (1f - pages.zoomScale)
    internal val readingModeForDiagnostics get() = readingMode.name
    internal val diagnosticPageTurns get() = diagnosticPageTurnRequests.toList()
    internal fun setReadingModeForDiagnostics(paginated: Boolean) =
        setReadingMode(if (paginated) ReadingMode.PAGINATED else ReadingMode.CONTINUOUS)
    internal fun openForDiagnostics(uri: android.net.Uri) = openDocument(uri)
    internal fun readingPointForDiagnostics() = captureReadingAnchor().let { Triple(it.page, it.fractionX, it.fractionY) }
    internal val readyForDiagnostics get() = !lastRange.isEmpty()
    internal val modeReadyForDiagnostics get() = modeRestore == null
    internal fun placeAtRightEdgeForDiagnostics() = pages.placeAtRightEdgeForDiagnostics()
    internal fun preparePanToRightEdgeForDiagnostics(gapPx: Float = 60f) =
        pages.preparePanToRightEdgeForDiagnostics(gapPx)

    private data class SharpPlan(
        val scale: Float,
        val full: PdfRenderCoordinator.RenderRequest? = null,
        val tiles: List<PdfRenderCoordinator.RenderRequest> = emptyList(),
    )

    private data class ReadingAnchor(
        val page: Int,
        val fractionX: Float,
        val fractionY: Float,
        val scale: Float,
        val translateX: Float,
        val translateY: Float,
    )

    private val openPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openDocument(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        coordinator = PdfRenderCoordinator(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 12, 20, 8)
            setBackgroundColor(Color.rgb(244, 242, 238))
        }
        column.addView(TextView(this).apply {
            text = "Kana PDF continuous viewer"
            textSize = 20f
            setTextColor(Color.BLACK)
        })
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(Button(this).apply {
            text = "Choose PDF"
            setOnClickListener { openPdf.launch(arrayOf("application/pdf")) }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modeButton = Button(this).apply {
            text = "Mode: Continuous"
            setOnClickListener {
                setReadingMode(if (readingMode == ReadingMode.CONTINUOUS) ReadingMode.PAGINATED else ReadingMode.CONTINUOUS)
            }
        }
        controls.addView(modeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(controls)
        status = TextView(this).apply {
            text = "Choose a PDF. Pinch or double-tap to zoom."
            textSize = 12f
            isSingleLine = true
            setTextColor(Color.DKGRAY)
        }
        column.addView(status)
        pages = ZoomablePdfRecyclerView(this).apply {
            contentDescription = "PDF document pages"
            layoutManager = LinearLayoutManager(this@PdfDebugActivity)
            itemAnimator = null
            setHasFixedSize(false)
            setBackgroundColor(Color.rgb(224, 221, 216))
            clipToPadding = false
            setPadding(0, 8, 0, 8)
            adapter = PageAdapter()
            onFreshPageTurn = ::requestFreshPageTurn
            onZoomSettled = { main.removeCallbacks(settleRequest); updateSharpViewport() }
            onInteraction = { clampedAnchor = null; cancelSharpRequests() }
            onZoomChanged = { cancelSharpRequests() }
        }
        adapter = pages.adapter as PageAdapter
        column.addView(pages, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))
        setContentView(column)
        pages.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val newWidth = right - left
            if (newWidth > 0 && newWidth != renderWidth) {
                renderWidth = newWidth
                adapter.notifyDataSetChanged()
                updateDocumentContentHeight()
                lastRange = IntRange.EMPTY
                updateViewport(true)
            }
        }
        pages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateViewport(false)
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && readingMode == ReadingMode.PAGINATED) {
                    updatePaginatedPageBounds(force = true)
                    updateViewport(true)
                }
            }
        })
    }

    private fun openDocument(uri: android.net.Uri) {
        modeRestore?.removeListener()
        modeRestore = null
        modeButton.isEnabled = true
        clampedAnchor = null
        pageTurnAnimator?.cancel()
        openStartedMs = SystemClock.elapsedRealtime()
        status.text = "Opening PDF and measuring page sizes…"
        pageSizes = emptyList()
        updateDocumentContentHeight()
        sharpPlans.clear()
        pendingSharp.clear()
        coordinator.updateSharpRequests(emptyList(), ::onRendered)
        sharpRequested = false
        adapter.clearAttached()
        adapter.submit(emptyList())
        lastRange = IntRange.EMPTY
        pages.resetZoom()
        pages.scrollToPosition(0)
        coordinator.open(this, uri) { result ->
            result.onSuccess { opened ->
                pageSizes = opened.sizes
                updateDocumentContentHeight()
                adapter.submit(pageSizes)
                pages.post {
                    if (readingMode == ReadingMode.PAGINATED) updatePaginatedPageBounds(0, force = true)
                    updateViewport(true)
                }
                status.text = "Opened ${pageSizes.size} pages · dimensions ${opened.elapsedMs} ms"
            }.onFailure { error ->
                status.text = "Could not open PDF: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    private fun setReadingMode(mode: ReadingMode) {
        if (mode == readingMode) return
        val anchor = clampedAnchor ?: captureReadingAnchor()
        pages.cancelZoomWork()
        cancelSharpRequests()
        pageTurnAnimator?.cancel()
        pages.stopScroll()
        if (readingMode == ReadingMode.PAGINATED) pagerSnapHelper.attachToRecyclerView(null)

        readingMode = mode
        pages.isPaginatedMode = mode == ReadingMode.PAGINATED
        pages.layoutManager = if (pages.isPaginatedMode) {
            LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        } else {
            LinearLayoutManager(this, RecyclerView.VERTICAL, false)
        }
        pages.setPadding(0, if (pages.isPaginatedMode) 0 else 8, 0, if (pages.isPaginatedMode) 0 else 8)
        modeButton.text = if (pages.isPaginatedMode) "Mode: Paginated" else "Mode: Continuous"
        adapter.notifyDataSetChanged()
        lastRange = IntRange.EMPTY
        lastBoundsPage = RecyclerView.NO_POSITION
        updateDocumentContentHeight()
        if (adapter.itemCount == 0) {
            if (pages.isPaginatedMode) pagerSnapHelper.attachToRecyclerView(pages)
            updateViewport(true)
            return
        }

        val page = anchor.page.coerceIn(pageSizes.indices)
        val pageHeight = pageHeight(pageSizes[page])
        val centerY = pages.height / 2f
        val offset = if (pages.isPaginatedMode) 0 else
            (centerY / anchor.scale - anchor.fractionY * pageHeight).roundToInt() - pages.paddingTop
        layoutManager.scrollToPositionWithOffset(page, offset)
        modeButton.isEnabled = false
        modeRestore = androidx.core.view.OneShotPreDrawListener.add(pages) {
            modeRestore = null
            modeButton.isEnabled = true
            if (pages.isPaginatedMode) {
                pagerSnapHelper.attachToRecyclerView(pages)
                updatePaginatedPageBounds(page, force = true)
            }
            val child = layoutManager.findViewByPosition(page) as? PdfPageView
            val frame = child?.pageFrame()
            if (child != null && frame != null) {
                val x = pages.width / 2f - (child.left + frame.left + anchor.fractionX * frame.width()) * anchor.scale
                val y = centerY - (child.top + frame.top + anchor.fractionY * frame.height()) * anchor.scale
                pages.restoreTransform(anchor.scale, x, y)
                // Keep the logical point for an immediate return when the target mode hits an edge.
                clampedAnchor = anchor.takeIf {
                    kotlin.math.abs(pages.translateX - x) > 1f || kotlin.math.abs(pages.translateY - y) > 1f
                }
            }
            updateViewport(true)
            updateSharpViewport()
        }
    }

    private fun captureReadingAnchor(): ReadingAnchor {
        if (adapter.itemCount == 0 || pages.width == 0 || pages.height == 0) {
            return ReadingAnchor(0, 0.5f, 0.5f, pages.zoomScale, pages.translateX, pages.translateY)
        }
        val centerX = pages.width / 2f
        val centerY = pages.height / 2f
        val logicalX = (centerX - pages.translateX) / pages.zoomScale
        val logicalY = (centerY - pages.translateY) / pages.zoomScale
        val child = if (readingMode == ReadingMode.PAGINATED) {
            pagerSnapHelper.findSnapView(layoutManager)
        } else {
            (0 until pages.childCount).map(pages::getChildAt).minByOrNull { candidate ->
                maxOf(candidate.top - logicalY, logicalY - candidate.bottom, 0f)
            }
        } ?: return ReadingAnchor(0, 0.5f, 0.5f, pages.zoomScale, pages.translateX, pages.translateY)
        val page = pages.getChildAdapterPosition(child).coerceIn(0, adapter.itemCount - 1)
        val frame = (child as? PdfPageView)?.pageFrame() ?: android.graphics.RectF(0f, 0f, child.width.toFloat(), child.height.toFloat())
        val fractionX = ((logicalX - child.left - frame.left) / frame.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
        val fractionY = ((logicalY - child.top - frame.top) / frame.height().coerceAtLeast(1f)).coerceIn(0f, 1f)
        return ReadingAnchor(page, fractionX, fractionY, pages.zoomScale, pages.translateX, pages.translateY)
    }

    private fun updatePaginatedPageBounds(preferredPage: Int? = null, force: Boolean = false) {
        if (readingMode != ReadingMode.PAGINATED || pageSizes.isEmpty()) return
        val snapped = pagerSnapHelper.findSnapView(layoutManager)
        val page = preferredPage ?: snapped?.let(pages::getChildAdapterPosition)
            ?: layoutManager.findFirstVisibleItemPosition()
            ?: RecyclerView.NO_POSITION
        if (page !in pageSizes.indices || (!force && page == lastBoundsPage)) return
        lastBoundsPage = page
        val naturalHeight = pageHeight(pageSizes[page]).toFloat()
        val top = (pages.height - naturalHeight) / 2f
        pages.setPaginatedPageBounds(top, naturalHeight)
    }

    private fun requestFreshPageTurn(direction: Int) {
        diagnosticPageTurnRequests += direction
        clampedAnchor = null
        if (readingMode != ReadingMode.PAGINATED || adapter.itemCount == 0) return
        val currentView = pagerSnapHelper.findSnapView(layoutManager)
        val current = currentView?.let(pages::getChildAdapterPosition)
            ?: layoutManager.findFirstVisibleItemPosition()
        val target = (current + direction).coerceIn(0, adapter.itemCount - 1)
        if (current == RecyclerView.NO_POSITION || target == current) return

        pageTurnAnimator?.cancel()
        pages.stopScroll()
        cancelSharpRequests()
        var previousDistance = 0
        pageTurnAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { animator ->
                val progress = animator.animatedValue as Float
                val totalDistance = (progress * pages.width).roundToInt() * direction
                val distance = totalDistance - previousDistance
                if (distance != 0) pages.scrollBy(distance, 0)
                pages.setPageTurnProgress(progress, direction)
                previousDistance = totalDistance
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    layoutManager.scrollToPositionWithOffset(target, 0)
                    pages.setPageTurnProgress(1f, direction)
                    lastRange = IntRange.EMPTY
                    updatePaginatedPageBounds(target, force = true)
                    pages.post { updateViewport(true); updateSharpViewport() }
                }
            })
            start()
        }
    }

    private fun updateViewport(force: Boolean) {
        if (pageSizes.isEmpty() || renderWidth <= 0) return
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return
        val range = first..last
        if (force || range != lastRange) {
            lastRange = range
            coordinator.updateViewport(range, pageSizes.size, renderWidth, ::onRendered)
            updateStatus(first, last)
        }
    }

    private fun updateSharpViewport() {
        if (pageSizes.isEmpty() || renderWidth <= 0) return
        val scale = pages.zoomScale
        if (scale <= 1.03f) {
            sharpRequested = false
            sharpPlans.clear()
            pendingSharp.clear()
            coordinator.updateSharpRequests(emptyList(), ::onRendered)
            adapter.refreshVisible()
            updateViewport(true)
            return
        }

        val renderScale = (ceil(scale * 4f) / 4f).coerceIn(1.25f, ZoomablePdfRecyclerView.MAX_ZOOM)
        val visibleLeft = (-pages.translateX / scale).coerceAtLeast(0f)
        val visibleRight = ((pages.width - pages.translateX) / scale).coerceAtMost(renderWidth.toFloat())
        val visibleTop = -pages.translateY / scale
        val visibleBottom = (pages.height - pages.translateY) / scale
        val requests = ArrayList<PdfRenderCoordinator.RenderRequest>()
        val nextPlans = mutableMapOf<Int, SharpPlan>()

        for (index in 0 until pages.childCount) {
            val child = pages.getChildAt(index)
            val page = pages.getChildAdapterPosition(child)
            if (page !in pageSizes.indices) continue
            val size = pageSizes[page]
            val pageView = child as? PdfPageView ?: continue
            val frame = pageView.pageFrame()
            val localLeft = (visibleLeft - child.left - frame.left).coerceAtLeast(0f)
            val localRight = (visibleRight - child.left - frame.left).coerceAtMost(frame.width())
            val localTop = (visibleTop - child.top - frame.top).coerceAtLeast(0f)
            val localBottom = (visibleBottom - child.top - frame.top).coerceAtMost(frame.height())
            if (localRight <= localLeft || localBottom <= localTop) continue

            val targetWidth = (renderWidth * renderScale).roundToInt().coerceAtLeast(renderWidth)
            val targetHeight = (targetWidth * size.heightPoints / size.widthPoints).toInt().coerceAtLeast(1)
            val fullBytes = targetWidth.toLong() * targetHeight * 4
            if (fullBytes <= FULL_PAGE_UPGRADE_LIMIT_BYTES && targetWidth <= MAX_FULL_PAGE_WIDTH) {
                val request = PdfRenderCoordinator.RenderRequest(page, targetWidth)
                requests += request
                nextPlans[page] = SharpPlan(renderScale, full = request)
            } else {
                val leftPx = (localLeft * renderScale).toInt().coerceAtLeast(0)
                val topPx = (localTop * renderScale).toInt().coerceAtLeast(0)
                val rightPx = (localRight * renderScale).toInt().coerceAtMost(targetWidth)
                val bottomPx = (localBottom * renderScale).toInt().coerceAtMost(targetHeight)
                val firstTileX = (floor(leftPx.toFloat() / TILE_SIZE) * TILE_SIZE).toInt()
                val firstTileY = (floor(topPx.toFloat() / TILE_SIZE) * TILE_SIZE).toInt()
                val tileRequests = ArrayList<PdfRenderCoordinator.RenderRequest>()
                var y = firstTileY
                while (y < bottomPx) {
                    var x = firstTileX
                    while (x < rightPx) {
                        val tileWidth = minOf(TILE_SIZE, targetWidth - x)
                        val tileHeight = minOf(TILE_SIZE, targetHeight - y)
                        if (tileWidth > 0 && tileHeight > 0) {
                            tileRequests += PdfRenderCoordinator.RenderRequest(page, targetWidth, x, y, tileWidth, tileHeight)
                        }
                        x += TILE_SIZE
                    }
                    y += TILE_SIZE
                }
                requests += tileRequests
                nextPlans[page] = SharpPlan(renderScale, tiles = tileRequests)
            }
        }

        sharpPlans.clear()
        sharpPlans.putAll(nextPlans)
        pendingSharp = requests.filterNot(coordinator::isCached).toMutableSet()
        sharpStartedMs = SystemClock.elapsedRealtime()
        sharpRequested = requests.isNotEmpty()
        coordinator.updateSharpRequests(requests, ::onRendered)
        adapter.refreshVisible()
        if (pendingSharp.isEmpty()) status.text = "Zoom ${"%.2f".format(scale)}× · sharp content ready from cache"
        else status.text = "Zoom ${"%.2f".format(scale)}× · restoring sharpness…"
    }

    private fun cancelSharpRequests() {
        main.removeCallbacks(settleRequest)
        if (!sharpRequested) return
        sharpRequested = false
        pendingSharp.clear()
        coordinator.updateSharpRequests(emptyList(), ::onRendered)
    }

    private fun onRendered(request: PdfRenderCoordinator.RenderRequest) {
        if (request.page in 0 until adapter.itemCount) adapter.rendered(request.page)
        if (pendingSharp.remove(request) && pendingSharp.isEmpty()) {
            status.text = "Zoom ${"%.2f".format(pages.zoomScale)}× · sharpness restored in " +
                "${SystemClock.elapsedRealtime() - sharpStartedMs} ms"
        }
    }

    private fun updateStatus(first: Int, last: Int) {
        val stats = coordinator.stats()
        val elapsed = SystemClock.elapsedRealtime() - openStartedMs
        val zoom = "%.2f".format(pages.zoomScale)
        status.text = "Page ${first + 1}–${last + 1} / ${pageSizes.size} · ${zoom}× · open ${elapsed} ms · " +
            "cache ${stats.cachedBytes / 1_048_576} / ${stats.cacheLimitBytes / 1_048_576} MB · " +
            "renders ${stats.renders}, avg ${if (stats.renders == 0L) 0 else stats.renderMs / stats.renders} ms"
    }

    private fun updateDocumentContentHeight() {
        if (readingMode == ReadingMode.PAGINATED) {
            pages.documentContentHeight = pages.height.toFloat()
            updatePaginatedPageBounds(force = true)
            return
        }
        val rowsHeight = pageSizes.fold(0f) { total, size ->
            val pageHeight = if (renderWidth > 0 && size.widthPoints > 0f)
                (renderWidth * size.heightPoints / size.widthPoints).toInt().coerceAtLeast(1)
            else 0
            total + pageHeight + dp(10)
        }
        pages.documentContentHeight = rowsHeight + pages.paddingTop + pages.paddingBottom
    }

    override fun onDestroy() {
        modeRestore?.removeListener()
        pageTurnAnimator?.cancel()
        pages.cancelZoomWork()
        main.removeCallbacks(settleRequest)
        pages.adapter = null
        coordinator.shutdown()
        super.onDestroy()
    }

    private inner class PageAdapter : RecyclerView.Adapter<PageHolder>() {
        private var sizes: List<PdfPageSize> = emptyList()
        init { setHasStableIds(true) }
        override fun getItemCount() = sizes.size
        override fun getItemId(position: Int) = position.toLong()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder = PageHolder(PdfPageView(parent.context))
        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val size = sizes[position]
            val pageHeight = if (renderWidth > 0 && size.widthPoints > 0f)
                (renderWidth * size.heightPoints / size.widthPoints).toInt().coerceAtLeast(1)
            else holder.itemView.resources.displayMetrics.heightPixels
            val paginated = pages.isPaginatedMode
            val slotHeight = if (paginated) pages.height.coerceAtLeast(1) else pageHeight
            holder.itemView.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, slotHeight,
            ).apply { if (!paginated) bottomMargin = dp(10) }
            if (holder.page != position) holder.clear(coordinator)
            holder.page = position
            val frameTop = if (paginated) (slotHeight - pageHeight) / 2f else 0f
            holder.pageView.setPageFrame(0f, frameTop, renderWidth.toFloat(), pageHeight.toFloat())
            showBitmaps(holder)
        }
        override fun onViewRecycled(holder: PageHolder) {
            holder.clear(coordinator)
            super.onViewRecycled(holder)
        }
        override fun onViewDetachedFromWindow(holder: PageHolder) {
            holder.clear(coordinator)
            super.onViewDetachedFromWindow(holder)
        }
        override fun onViewAttachedToWindow(holder: PageHolder) {
            super.onViewAttachedToWindow(holder)
            showBitmaps(holder)
        }
        private fun showBitmaps(holder: PageHolder) {
            val page = holder.page
            val base = coordinator.bitmap(page, renderWidth) ?: holder.base?.takeIf { it.width == renderWidth }
            val plan = sharpPlans[page]
            val sharp = plan?.full?.let(coordinator::bitmap)
            val tiles = plan?.tiles.orEmpty().mapNotNull { request ->
                coordinator.bitmap(request)?.let { bitmap ->
                    PdfPageView.Tile(request.tileLeft, request.tileTop, request.tileWidth, request.tileHeight, plan!!.scale, bitmap)
                }
            }
            val next = listOfNotNull(base, sharp) + tiles.map { it.bitmap }
            holder.pageView.display(base, sharp, tiles)
            if (next == holder.displayed) return
            next.forEach(coordinator::pin)
            holder.displayed.forEach(coordinator::unpin)
            holder.base = base
            holder.displayed = next
        }
        fun clearAttached() {
            for (index in 0 until pages.childCount) {
                (pages.getChildViewHolder(pages.getChildAt(index)) as PageHolder).clear(coordinator)
            }
        }
        fun submit(value: List<PdfPageSize>) { sizes = value; notifyDataSetChanged() }
        fun rendered(page: Int) {
            if (page !in 0 until itemCount) return
            (pages.findViewHolderForAdapterPosition(page) as? PageHolder)?.let(::showBitmaps)
        }
        fun refreshVisible() {
            val first = layoutManager.findFirstVisibleItemPosition()
            val last = layoutManager.findLastVisibleItemPosition()
            if (first == RecyclerView.NO_POSITION || last < first) return
            for (position in first..last) {
                (pages.findViewHolderForAdapterPosition(position) as? PageHolder)?.let(::showBitmaps)
            }
        }
    }

    private class PageHolder(val pageView: PdfPageView) : RecyclerView.ViewHolder(pageView) {
        var page = -1
        var base: android.graphics.Bitmap? = null
        var displayed: List<android.graphics.Bitmap> = emptyList()
        fun clear(coordinator: PdfRenderCoordinator) {
            displayed.forEach(coordinator::unpin)
            displayed = emptyList()
            base = null
            pageView.display(null, null, emptyList())
        }
    }

    private fun pageHeight(size: PdfPageSize) =
        (renderWidth * size.heightPoints / size.widthPoints).toInt().coerceAtLeast(1)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TILE_SIZE = 512
        private const val FULL_PAGE_UPGRADE_LIMIT_BYTES = 12L * 1024 * 1024
        private const val MAX_FULL_PAGE_WIDTH = 3072
    }
}
