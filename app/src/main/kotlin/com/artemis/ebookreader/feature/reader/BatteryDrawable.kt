package com.artemis.ebookreader.feature.reader

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable

internal class BatteryDrawable private constructor(
    private var foregroundColor: Int,
    private val density: Float,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var backgroundColor = 0xFF000000.toInt()
    private var fillLevel = 0
    private var charging = false

    fun setColor(color: Int) {
        this.foregroundColor = color
        invalidateSelf()
    }

    fun setBackgroundColor(color: Int) {
        this.backgroundColor = color
        invalidateSelf()
    }

    override fun onLevelChange(level: Int): Boolean {
        fillLevel = level.coerceIn(0, 10_000)
        invalidateSelf()
        return true
    }

    fun setCharging(charging: Boolean) {
        if (this.charging == charging) return
        this.charging = charging
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = (22f * density).toInt()
    override fun getIntrinsicHeight(): Int = (12f * density).toInt()

    private val strokeWidth = 1.25f * density
    private val bodyRadius = 1.5f * density
    private val fillRadius = 0.5f * density
    private val inset = 0.5f * density
    private val terminalWidth = 2.2f * density
    private val terminalHeight = 4.0f * density
    private val terminalRadius = 0.25f * density

    override fun draw(canvas: Canvas) {
        val bounds = copyBounds()

        // Battery body dimensions (excluding terminal protrusion on right),
        // inset by half stroke width so the full centered stroke stays in bounds
        val halfStroke = strokeWidth / 2f
        val bodyLeft = bounds.left.toFloat() + halfStroke
        val bodyRight = bounds.right.toFloat() - terminalWidth - halfStroke
        val bodyTop = bounds.top.toFloat() + halfStroke
        val bodyBottom = bounds.bottom.toFloat() - halfStroke
        val bodyRect = RectF(bodyLeft, bodyTop, bodyRight, bodyBottom)

        // 1. Battery body outline - thin stroke, slightly rounded corners
        paint.color = foregroundColor
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = strokeWidth
        canvas.drawRoundRect(bodyRect, bodyRadius, bodyRadius, paint)

        // 2. Solid positive terminal - protrudes outside right edge of body
        paint.style = Paint.Style.FILL
        val terminalLeft = bodyRight - strokeWidth / 2f
        val terminalRight = bodyRight + terminalWidth - strokeWidth / 2f
        val terminalTop = bounds.centerY().toFloat() - terminalHeight / 2f
        val terminalBottom = terminalTop + terminalHeight
        val terminalRect = RectF(terminalLeft, terminalTop, terminalRight, terminalBottom)
        canvas.drawRoundRect(terminalRect, terminalRadius, terminalRadius, paint)

        // 3. Proportional battery fill using foreground color
        if (fillLevel > 0) {
            fillPaint.color = foregroundColor
            val fillLeft = bodyRect.left + strokeWidth + inset
            val fillRightLimit = bodyRect.right - strokeWidth - inset
            val fillWidth = (fillRightLimit - fillLeft) * fillLevel / 10_000f
            val fillRight = fillLeft + fillWidth
            val fillTop = bodyRect.top + strokeWidth + inset
            val fillBottom = bodyRect.bottom - strokeWidth - inset
            canvas.drawRoundRect(
                RectF(fillLeft, fillTop, kotlin.math.min(fillRight, fillRightLimit), fillBottom),
                fillRadius, fillRadius, fillPaint
            )
        }

        // 4-8. Lightning bolt with two-tone contrast when charging
        if (charging) {
            val boltPath = createLightningPath(bodyRect)

            // Draw bolt in foreground color first
            fillPaint.color = foregroundColor
            canvas.drawPath(boltPath, fillPaint)

            // Clip to fill geometry and draw bolt again in background color
            val clipPath = createFillClipPath(bodyRect)
            if (!clipPath.isEmpty) {
                canvas.save()
                canvas.clipPath(clipPath)
                fillPaint.color = backgroundColor
                canvas.drawPath(boltPath, fillPaint)
                canvas.restore()
            }
        }
    }

    private fun createLightningPath(bodyRect: RectF): Path {
        // Horizontal lightning bolt centered within body interior, excluding terminal
        val path = Path()
        val interiorLeft = bodyRect.left + strokeWidth + inset
        val interiorRight = bodyRect.right - strokeWidth - inset
        val interiorTop = bodyRect.top + strokeWidth + inset
        val interiorBottom = bodyRect.bottom - strokeWidth - inset
        val cx = (interiorLeft + interiorRight) / 2f
        val cy = (interiorTop + interiorBottom) / 2f
        val w = (interiorRight - interiorLeft) * 0.70f
        val h = (interiorBottom - interiorTop) * 0.80f

        path.moveTo(cx - w * 0.45f, cy - h * 0.45f)
        path.lineTo(cx + w * 0.30f, cy - h * 0.05f)
        path.lineTo(cx - w * 0.30f, cy + h * 0.05f)
        path.lineTo(cx + w * 0.45f, cy + h * 0.45f)
        path.close()
        return path
    }

    private fun createFillClipPath(bodyRect: RectF): Path {
        val fillLeft = bodyRect.left + strokeWidth + inset
        val fillRightLimit = bodyRect.right - strokeWidth - inset
        val fillWidth = (fillRightLimit - fillLeft) * fillLevel / 10_000f
        val fillRight = fillLeft + fillWidth
        val fillTop = bodyRect.top + strokeWidth + inset
        val fillBottom = bodyRect.bottom - strokeWidth - inset

        val path = Path()
        path.addRoundRect(
            RectF(fillLeft, fillTop, kotlin.math.min(fillRight, fillRightLimit), fillBottom),
            fillRadius, fillRadius,
            Path.Direction.CW
        )
        return path
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        fillPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        fun create(color: Int, density: Float): BatteryDrawable = BatteryDrawable(color, density)
    }
}
