package com.artemis.ebookreader

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.MotionDurationScale
import com.artemis.ebookreader.ui.rememberSelectionMotion
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationMotionTest {
    @Test
    fun selectionPlaysOnceCancelsOnDeselectionAndSkipsRecreation() = runBlocking(Dispatchers.Main) {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val selected = mutableStateOf(true)
        val unrelated = mutableIntStateOf(0)
        var plays = 0
        var interrupted = 0
        var motion: Animatable<Float, AnimationVector1D>? = null
        var composition = Composition(NoNodes, recomposer)
        fun attach() = composition.setContent {
            // Change a captured parameter to force recomposition with the same selection.
            val duration = 200 + unrelated.intValue
            motion = rememberSelectionMotion(selected.value, idle = 0f) {
                plays++
                try {
                    animateTo(1f, tween(duration, easing = LinearEasing))
                } finally {
                    if (value < 1f) interrupted++
                }
            }
        }

        try {
            attach()
            clock.advance(0)
            assertEquals(0, plays)

            selected.value = false
            clock.advance(16)
            selected.value = true
            clock.advance(32)
            clock.advance(112)
            assertEquals(1, plays)
            assertTrue(checkNotNull(motion).value in 0.1f..0.9f)

            unrelated.intValue++
            selected.value = true
            clock.advance(144)
            assertEquals(1, plays)
            assertTrue(checkNotNull(motion).value > 0f)

            selected.value = false
            clock.advance(160)
            assertEquals(1, interrupted)
            assertEquals(0f, checkNotNull(motion).value)

            selected.value = true
            clock.advance(176)
            clock.advance(400)
            assertEquals(2, plays)
            assertEquals(0f, checkNotNull(motion).value)

            composition.dispose()
            composition = Composition(NoNodes, recomposer)
            attach()
            clock.advance(416)
            assertEquals(2, plays)
            assertEquals(0f, checkNotNull(motion).value)
        } finally {
            composition.dispose()
            recomposer.cancel()
            runner.join()
        }
    }

    @Test
    fun durationScaleZeroKeepsTheIconIdle() = runBlocking(Dispatchers.Main) {
        val clock = BroadcastFrameClock()
        val scale = object : MotionDurationScale {
            override val scaleFactor = 0f
        }
        val recomposer = Recomposer(coroutineContext + clock + scale)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes, recomposer)
        val selected = mutableStateOf(false)
        var completed = 0
        var motion: Animatable<Float, AnimationVector1D>? = null
        try {
            composition.setContent {
                motion = rememberSelectionMotion(selected.value, idle = 0f) {
                    animateTo(1f, tween(750))
                    completed++
                }
            }
            clock.advance(0)
            selected.value = true
            clock.advance(16)
            assertEquals(1, completed)
            assertEquals(0f, checkNotNull(motion).value)
        } finally {
            composition.dispose()
            recomposer.cancel()
            runner.join()
        }
    }

    private suspend fun BroadcastFrameClock.advance(milliseconds: Long) {
        Snapshot.sendApplyNotifications()
        // Recomposition and the new effect can each request a frame.
        repeat(4) {
            yield()
            sendFrame(milliseconds * 1_000_000L)
        }
        yield()
    }

    private object NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}
