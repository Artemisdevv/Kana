package com.artemis.ebookreader.pdf.reader

/** Tracks pinch travel independently of the displayed scale while held at fit width. */
internal class FitWidthSnap {
    var isHeld = false
        private set

    private var pinchScale = FIT_WIDTH
    private var releasedOn: Side? = null

    private enum class Side { BELOW, ABOVE }

    fun begin(scale: Float) {
        isHeld = scale == FIT_WIDTH
        pinchScale = scale
        releasedOn = null
    }

    fun update(displayedScale: Float, scaleFactor: Float): Float {
        val candidate = (if (isHeld) pinchScale else displayedScale) * scaleFactor
        if (!isHeld) {
            if (displayedScale <= SNAP_LOW || displayedScale >= SNAP_HIGH) releasedOn = null
            // A small reversal just after release must cross fit width before it can grab again.
            val entryFromBelow = if (releasedOn == Side.BELOW) FIT_WIDTH else SNAP_LOW
            val entryFromAbove = if (releasedOn == Side.ABOVE) FIT_WIDTH else SNAP_HIGH
            val below = displayedScale < FIT_WIDTH || (displayedScale == FIT_WIDTH && releasedOn == Side.BELOW)
            val above = displayedScale > FIT_WIDTH || (displayedScale == FIT_WIDTH && releasedOn == Side.ABOVE)
            val approachingFromBelow = below && scaleFactor > 1f && candidate >= entryFromBelow
            val approachingFromAbove = above && scaleFactor < 1f && candidate <= entryFromAbove
            if (!approachingFromBelow && !approachingFromAbove) return candidate
        }

        pinchScale = candidate
        val releaseScale = when {
            candidate <= RELEASE_LOW -> RELEASE_LOW
            candidate >= RELEASE_HIGH -> RELEASE_HIGH
            else -> {
                isHeld = true
                return FIT_WIDTH
            }
        }
        isHeld = false
        releasedOn = if (releaseScale < FIT_WIDTH) Side.BELOW else Side.ABOVE
        // Consume the travel through the detent and apply only the motion beyond its edge.
        return candidate / releaseScale
    }

    companion object {
        const val FIT_WIDTH = 1f
        private const val SNAP_LOW = .95f
        private const val SNAP_HIGH = 1.05f
        private const val RELEASE_LOW = .88f
        private const val RELEASE_HIGH = 1.12f
    }
}
