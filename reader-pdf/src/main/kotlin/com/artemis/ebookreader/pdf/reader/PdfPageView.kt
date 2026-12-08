package com.artemis.ebookreader.pdf.reader

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Draws the fit-width page first, then resolution upgrades in identical page coordinates. */
internal class PdfPageView(context: Context) : View(context) {
    data class Tile(val left: Int, val top: Int, val width: Int, val height: Int, val scale: Float, val bitmap: Bitmap)

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var base: Bitmap? = null
    private var sharp: Bitmap? = null
    private var tiles: List<Tile> = emptyList()
    private val pageBounds = RectF()
    private val tileBounds = RectF()
    private val searchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(105, 255, 223, 0) }
    private val selectedSearchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 255, 112, 0) }
    private var searchRects: List<RectF> = emptyList()
    private var selectedRects: List<RectF> = emptyList()
    private var searchPageWidth = 1f
    private var searchPageHeight = 1f

    /** True when the device is in system dark mode; used for theme-aware page backgrounds. */
    private val isDarkContext: Boolean
        get() = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    init { setBackgroundColor(if (isDarkContext) Color.BLACK else Color.rgb(252, 251, 249)) }

    fun display(base: Bitmap?, sharp: Bitmap?, tiles: List<Tile>) {
        if (this.base === base && this.sharp === sharp && this.tiles == tiles) return
        this.base = base
        this.sharp = sharp
        this.tiles = tiles
        val emptyBg = if (isDarkContext) Color.BLACK else Color.rgb(252, 251, 249)
        val pageBg = if (isDarkContext) Color.BLACK else Color.WHITE
        setBackgroundColor(if (base == null) emptyBg else pageBg)
        invalidate()
    }

    fun setPageFrame(left: Float, top: Float, width: Float, height: Float) {
        if (pageBounds.left == left && pageBounds.top == top &&
            pageBounds.width() == width && pageBounds.height() == height) return
        pageBounds.set(left, top, left + width, top + height)
        invalidate()
    }

    fun setSearchHighlights(all: List<RectF>, selected: List<RectF>, pageWidth: Float, pageHeight: Float) {
        if (searchRects == all && selectedRects == selected && searchPageWidth == pageWidth && searchPageHeight == pageHeight) return
        searchRects = all
        selectedRects = selected
        searchPageWidth = pageWidth.coerceAtLeast(1f)
        searchPageHeight = pageHeight.coerceAtLeast(1f)
        invalidate()
    }

    fun pageFrame(): RectF = RectF(pageBounds)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        base?.let { canvas.drawBitmap(it, null, pageBounds, paint) }
        sharp?.let { canvas.drawBitmap(it, null, pageBounds, paint) }
        tiles.forEach { tile ->
            val scale = tile.scale.coerceAtLeast(0.01f)
            tileBounds.set(
                pageBounds.left + tile.left / scale,
                pageBounds.top + tile.top / scale,
                pageBounds.left + (tile.left + tile.width) / scale,
                pageBounds.top + (tile.top + tile.height) / scale,
            )
            canvas.drawBitmap(tile.bitmap, null, tileBounds, paint)
        }
        val sx = pageBounds.width() / searchPageWidth
        val sy = pageBounds.height() / searchPageHeight
        searchRects.forEach { drawSearchRect(canvas, it, sx, sy, searchPaint) }
        selectedRects.forEach { drawSearchRect(canvas, it, sx, sy, selectedSearchPaint) }
    }

    private fun drawSearchRect(canvas: Canvas, source: RectF, sx: Float, sy: Float, paint: Paint) {
        tileBounds.set(
            pageBounds.left + source.left * sx,
            pageBounds.top + source.top * sy,
            pageBounds.left + source.right * sx,
            pageBounds.top + source.bottom * sy,
        )
        canvas.drawRoundRect(tileBounds, 2f, 2f, paint)
    }
}
