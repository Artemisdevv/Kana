package com.artemis.ebookreader.pdf.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FitWidthSnapTest {
    @Test
    fun approachesFitWidthFromBelowAndReleasesContinuouslyAbove() {
        val pinch = Pinch(.8f)
        assertEquals(.949f, pinch.moveTo(.949f), TOLERANCE)
        assertEquals(1f, pinch.moveTo(.952f), 0f)
        assertEquals(1f, pinch.moveTo(1.119f), 0f)
        assertEquals(1.121f / 1.12f, pinch.moveTo(1.121f), TOLERANCE)
        assertFalse(pinch.snap.isHeld)
        assertEquals(1.16f / 1.12f, pinch.moveTo(1.16f), TOLERANCE)
    }

    @Test
    fun approachesFitWidthFrom150And200AndReleasesContinuouslyBelow() {
        for (start in listOf(1.5f, 2f)) {
            val pinch = Pinch(start)
            assertEquals(1.051f, pinch.moveTo(1.051f), TOLERANCE)
            assertEquals(1f, pinch.moveTo(1.048f), 0f)
            assertEquals(1f, pinch.moveTo(.881f), 0f)
            assertEquals(.879f / .88f, pinch.moveTo(.879f), TOLERANCE)
            assertFalse(pinch.snap.isHeld)
            assertEquals(.84f / .88f, pinch.moveTo(.84f), TOLERANCE)
        }
    }

    @Test
    fun startingAtFitWidthHoldsThroughSmallMotionsAndDirectionReversals() {
        for (release in listOf(.879f, 1.121f)) {
            val pinch = Pinch(1f)
            for (position in listOf(1.04f, 1.07f, 1.049f, .91f, .949f, 1f)) {
                assertEquals(1f, pinch.moveTo(position), 0f)
                assertTrue(pinch.snap.isHeld)
            }
            val edge = if (release < 1f) .88f else 1.12f
            assertEquals(release / edge, pinch.moveTo(release), TOLERANCE)
            assertFalse(pinch.snap.isHeld)
        }
    }

    @Test
    fun releasesBackTowardOriginalScaleAndCanSnapRepeatedlyInOneGesture() {
        val pinch = Pinch(.8f)
        assertEquals(1f, pinch.moveTo(.98f), 0f)
        assertEquals(.87f / .88f, pinch.moveTo(.87f), TOLERANCE)
        assertEquals(.82f / .88f, pinch.moveTo(.82f), TOLERANCE)
        assertEquals(1f, pinch.moveTo(.85f), 0f)
        assertEquals(1f, pinch.moveTo(.98f), 0f)
        assertEquals(.99f / .88f / 1.12f, pinch.moveTo(.99f), TOLERANCE)
        assertEquals(1f, pinch.moveTo(.98f), 0f)
        assertTrue(pinch.snap.isHeld)
    }

    @Test
    fun fastCrossingsConsumeTheDetentEvenWhenOneEventSpansBothThresholds() {
        assertEquals(1.2f / 1.12f, Pinch(.8f).moveTo(1.2f), TOLERANCE)
        assertEquals(.85f / .88f, Pinch(2f).moveTo(.85f), TOLERANCE)
    }

    @Test
    fun smallDirectionReversalsImmediatelyAfterReleaseDoNotGrabAgain() {
        val outward = Pinch(1f)
        outward.moveTo(1.13f)
        assertEquals(1.126f / 1.12f, outward.moveTo(1.126f), TOLERANCE)
        assertFalse(outward.snap.isHeld)
        assertEquals(1f, outward.moveTo(1.119f), 0f)

        val inward = Pinch(1f)
        inward.moveTo(.87f)
        assertEquals(.878f / .88f, inward.moveTo(.878f), TOLERANCE)
        assertFalse(inward.snap.isHeld)
        assertEquals(1f, inward.moveTo(.881f), 0f)
    }

    @Test
    fun hittingTheExactReleaseEdgeDoesNotTrapContinuingMotion() {
        val outward = Pinch(1f)
        assertEquals(1f, outward.moveTo(1.12f), 0f)
        assertFalse(outward.snap.isHeld)
        assertEquals(1.13f / 1.12f, outward.moveTo(1.13f), TOLERANCE)

        val inward = Pinch(1f)
        assertEquals(1f, inward.moveTo(.88f), 0f)
        assertFalse(inward.snap.isHeld)
        assertEquals(.87f / .88f, inward.moveTo(.87f), TOLERANCE)
    }

    @Test
    fun aNewGestureForgetsUnreleasedTravelAndOnlyExactFitStartsHeld() {
        val snap = FitWidthSnap()
        snap.begin(.8f)
        assertEquals(1f, snap.update(.8f, .98f / .8f), 0f)
        snap.begin(1.02f)
        assertFalse(snap.isHeld)
        assertEquals(1.02f * 1.02f, snap.update(1.02f, 1.02f), TOLERANCE)
        snap.begin(1f)
        assertEquals(1f, snap.update(1f, 1.05f), 0f)
    }

    private class Pinch(start: Float) {
        val snap = FitWidthSnap().apply { begin(start) }
        private var motion = start
        private var displayed = start

        fun moveTo(position: Float): Float {
            displayed = snap.update(displayed, position / motion)
            motion = position
            return displayed
        }
    }

    companion object {
        private const val TOLERANCE = .0001f
    }
}
