package com.artemis.ebookreader.pdf.reader

/** The page origin already includes padding. A centred point needs no top alignment inset. */
internal fun continuousAnchorScroll(
    pageTop: Float, pageHeight: Int, fractionY: Float, viewportHeight: Float, scale: Float, contentHeight: Float,
): Float {
    val desired = pageTop + fractionY * pageHeight - viewportHeight / (2f * scale)
    return continuousPageScrollStart(desired, 0f, viewportHeight, scale, contentHeight)
}

/** Returns the logical document scroll position that top-aligns a page when possible. */
internal fun continuousPageScrollStart(
    pageTop: Float,
    topPadding: Float,
    viewportHeight: Float,
    scale: Float,
    contentHeight: Float,
): Float {
    val logicalViewport = viewportHeight / scale.coerceAtLeast(0.01f)
    val maximumScroll = (contentHeight - logicalViewport).coerceAtLeast(0f)
    val topAligned = pageTop - topPadding
    return topAligned.coerceIn(0f, maximumScroll)
}
