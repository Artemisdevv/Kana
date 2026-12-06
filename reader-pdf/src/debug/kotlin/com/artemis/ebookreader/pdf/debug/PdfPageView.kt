package com.artemis.ebookreader.pdf.debug

import android.content.Context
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

    init { setBackgroundColor(Color.rgb(252, 251, 249)) }

    fun display(base: Bitmap?, sharp: Bitmap?, tiles: List<Tile>) {
        if (this.base === base && this.sharp === sharp && this.tiles == tiles) return
        this.base = base
        this.sharp = sharp
        this.tiles = tiles
        setBackgroundColor(if (base == null) Color.rgb(252, 251, 249) else Color.WHITE)
        invalidate()
    }

    fun setPageFrame(left: Float, top: Float, width: Float, height: Float) {
        if (pageBounds.left == left && pageBounds.top == top &&
            pageBounds.width() == width && pageBounds.height() == height) return
        pageBounds.set(left, top, left + width, top + height)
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
    }
}
