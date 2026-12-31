package com.artemis.ebookreader.pdf.isolation

import com.artemis.ebookreader.pdf.PdfPageSize
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun PdfPageSize.heightAt(width: Int): Int {
    require(width in 1..1_000_000)
    val height = width.toDouble() * heightPoints / widthPoints
    require(height.isFinite() && height <= Int.MAX_VALUE)
    return height.toInt().coerceAtLeast(1)
}

// Android View reserves the high eight measured-size bits for state flags.
internal fun PdfPageSize.layoutHeight(width: Int): Int =
    heightAt(width.coerceIn(1, 1_000_000)).coerceAtMost(0x00ffffff)

internal fun PdfPageSize.thumbnail(): Pair<Int, Int> {
    val scale = 512.0 / maxOf(widthPoints, heightPoints)
    return (widthPoints * scale).roundToInt().coerceAtLeast(1) to
        (heightPoints * scale).roundToInt().coerceAtLeast(1)
}

internal fun PdfPageSize.fitWidth(width: Int, bytes: Int): Int {
    val limit = sqrt(bytes.toDouble() / 4 * widthPoints / heightPoints).toInt()
    val heightLimit = (32768.0 * widthPoints / heightPoints).toInt()
    return minOf(width, limit, heightLimit, 32768).coerceAtLeast(1)
}
