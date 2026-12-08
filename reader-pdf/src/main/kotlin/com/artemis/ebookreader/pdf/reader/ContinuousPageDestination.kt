package com.artemis.ebookreader.pdf.reader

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
