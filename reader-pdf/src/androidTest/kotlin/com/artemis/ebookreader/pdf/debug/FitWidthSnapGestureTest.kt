package com.artemis.ebookreader.pdf.debug

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiSelector
import com.artemis.ebookreader.pdf.reader.PdfReaderActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ceil

class FitWidthSnapGestureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun realPinchesSnapReleaseAndPreserveReadingPositionInBothModes() = withReader { activity ->
        for (paginated in listOf(false, true)) {
            setMode(activity, paginated)
            val bounds = viewportBounds()
            for (start in listOf(.8f, 1.5f, 2f)) {
                val outward = start < 1f
                pinch(activity, bounds, start, outward) { fingers ->
                    val before = onMain { activity.readingPointForDiagnostics() }
                    fingers.moveTo(if (outward) .955f else 1.045f)
                    assertAtFitWidth(activity, "entry from $start, paginated=$paginated")
                    val after = onMain { activity.readingPointForDiagnostics() }
                    assertEquals("Same page from $start, paginated=$paginated", before.first, after.first)
                    assertEquals("Vertical anchor from $start, paginated=$paginated", before.third, after.third, .015f)

                    fingers.moveTo(if (outward) 1.10f else .90f)
                    assertAtFitWidth(activity)
                    fingers.moveTo(if (outward) 1.126f else .874f)
                    val nearRelease = onMain { activity.zoomScaleForDiagnostics }
                    assertTrue("Gradual release from $start was $nearRelease",
                        if (outward) nearRelease in 1.001f..1.015f else nearRelease in 0.985f..0.999f)

                    fingers.moveTo(if (outward) 1.20f else .82f)
                    val scaleAfterRelease = onMain { activity.zoomScaleForDiagnostics }
                    assertTrue("Pinch crosses fit width from $start", if (outward) scaleAfterRelease > 1.06f else scaleAfterRelease < .94f)

                    // Reverse and cross the magnetic zone again without lifting either finger.
                    fingers.moveTo(if (outward) 1.16f else .86f)
                    assertAtFitWidth(activity)
                    fingers.moveTo(if (outward) .97f else 1.00f)
                    val afterReverse = onMain { activity.zoomScaleForDiagnostics }
                    assertTrue("The re-entered detent releases in the opposite direction",
                        if (outward) afterReverse < 1f else afterReverse > 1f)
                }
            }

            pinch(activity, bounds, 1f, outward = true) { fingers ->
                for (position in listOf(1.04f, 1.07f, 1.049f, .949f, .91f, 1f)) {
                    fingers.moveTo(position)
                    assertAtFitWidth(activity)
                }

                val beforePan = onMain { activity.readingPointForDiagnostics() }
                fingers.moveTo(1f, offsetY = -95f)
                assertAtFitWidth(activity)
                val panned = onMain { activity.readingPointForDiagnostics() }
                assertEquals(beforePan.first, panned.first)
                assertTrue("Midpoint movement pans the document at fit width",
                    panned.third > beforePan.third + .015f)
                fingers.moveTo(1f)
                val returned = onMain { activity.readingPointForDiagnostics() }
                assertEquals(beforePan.first, returned.first)
                assertEquals("Reversing the midpoint returns to the original reading point", beforePan.third, returned.third, .005f)

                fingers.moveTo(1.16f)
                assertTrue(onMain { activity.zoomScaleForDiagnostics } > 1.025f)
            }

            onMain { activity.setZoomForDiagnostics(1f) }
            doubleTap(bounds)
            await { activity.zoomScaleForDiagnostics == 1.8f }
            doubleTap(bounds)
            await { activity.zoomScaleForDiagnostics == 1f }
            assertAtFitWidth(activity)
        }
    }

    @Test
    fun preferenceImmediatelySwitchesPinchBehaviorInBothModes() = withReader { activity ->
        assertTrue(onMain { activity.snapToFitWidthForDiagnostics })
        try {
            onMain { activity.updateSnapPreference(false) }
            assertFalse(onMain { activity.snapToFitWidthForDiagnostics })
            for (paginated in listOf(false, true)) {
                setMode(activity, paginated)
                pinch(activity, viewportBounds(), .8f, outward = true) { fingers ->
                    fingers.moveTo(.985f)
                    assertEquals(.985f, onMain { activity.zoomScaleForDiagnostics }, .006f)
                    fingers.moveTo(1.025f)
                    assertEquals(1.025f, onMain { activity.zoomScaleForDiagnostics }, .006f)
                }
            }
        } finally {
            onMain { activity.updateSnapPreference(true) }
        }
        assertTrue(onMain { activity.snapToFitWidthForDiagnostics })
        for (paginated in listOf(true, false)) {
            setMode(activity, paginated)
            pinch(activity, viewportBounds(), .8f, outward = true) { fingers ->
                fingers.moveTo(.985f)
                assertAtFitWidth(activity)
            }
        }
    }

    private fun withReader(test: (PdfReaderActivity) -> Unit) {
        val context = instrumentation.targetContext
        val fixture = File.createTempFile("snap-tall-pages", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            val paint = Paint().apply { textSize = 24f }
            repeat(3) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(400, 1200, index + 1).create())
                page.canvas.drawText("Pinch test page ${index + 1}", 40f, 100f, paint)
                document.finishPage(page)
            }
            fixture.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java)
                .setData(Uri.fromFile(fixture))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        try {
            await { activity.readyForDiagnostics && activity.modeReadyForDiagnostics }
            test(activity)
        } finally {
            onMain { activity.finish() }
            fixture.delete()
        }
    }

    private fun setMode(activity: PdfReaderActivity, paginated: Boolean) {
        onMain { activity.setReadingModeForDiagnostics(paginated) }
        await { activity.readyForDiagnostics && activity.modeReadyForDiagnostics }
    }

    private fun viewportBounds(): Rect = device.findObject(UiSelector().description("PDF document pages")).bounds

    private fun doubleTap(bounds: Rect) {
        repeat(2) { tap ->
            if (tap == 1) SystemClock.sleep(75)
            val time = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action,
                    bounds.centerX().toFloat(), bounds.centerY().toFloat(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try {
                    instrumentation.sendPointerSync(event)
                } finally {
                    event.recycle()
                }
            }
        }
    }

    private fun assertAtFitWidth(activity: PdfReaderActivity, stage: String = "hold") {
        assertEquals("Scale is exactly fit width at $stage", 1f, onMain { activity.zoomScaleForDiagnostics }, 0f)
        assertEquals("Page aligns to the viewport at fit width", 0f, onMain { activity.translateXForDiagnostics }, 0f)
    }

    private fun pinch(
        activity: PdfReaderActivity,
        bounds: Rect,
        start: Float,
        outward: Boolean,
        check: (Fingers) -> Unit,
    ) {
        // Start zoomed-out approaches with enough preceding content to preserve the focal point.
        val panY = if (start > 1f) -bounds.height() * .6f else 0f
        onMain { activity.setZoomForDiagnostics(start, panY) }
        Fingers(instrumentation, bounds, outward).use { fingers ->
            val startAfterTouchSlop = onMain { activity.zoomScaleForDiagnostics }
            assertTrue("Initial pointer motion should only clear touch slop: $startAfterTouchSlop",
                abs(startAfterTouchSlop - start) < .015f)
            fingers.referenceScale = startAfterTouchSlop
            check(fingers)
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            if (onMain(condition)) return
            SystemClock.sleep(20)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Reader layout did not become ready")
    }

    private fun <T> onMain(read: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(read) }
        return checkNotNull(result).getOrThrow()
    }

    /** Injects one real two-pointer stream and samples it between native detector events. */
    internal class Fingers(
        private val instrumentation: Instrumentation,
        private val bounds: Rect,
        private val outward: Boolean,
    ) : AutoCloseable {
        private val downTime = SystemClock.uptimeMillis()
        // Use the longer vertical axis for closing pinches so the native minimum span
        // does not terminate the 200% pinch before it can move below fit width.
        private val axisLength = if (outward) bounds.width() else bounds.height()
        private val startHalfSpan = axisLength * if (outward) .28f else .35f
        private val referenceHalfSpan = startHalfSpan + axisLength * if (outward) .04f else -.04f
        private var halfSpan = startHalfSpan
        private var offsetY = 0f
        var referenceScale = 1f

        init {
            send(MotionEvent.ACTION_DOWN, 1)
            send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
            // Clear Android's initial span slop, then let the motion settle at the reference.
            SystemClock.sleep(18)
            halfSpan = referenceHalfSpan
            send(MotionEvent.ACTION_MOVE, 2)
            holdPosition()
        }

        fun moveTo(scale: Float, offsetY: Float = 0f) {
            val spanAtStart = halfSpan
            val yAtStart = this.offsetY
            val targetSpan = referenceHalfSpan * scale / referenceScale
            val spanChange = targetSpan - spanAtStart
            val yChange = offsetY - yAtStart
            val steps = ceil(maxOf(abs(spanChange), abs(yChange)) / 5f).toInt().coerceAtLeast(1)
            for (step in 1..steps) {
                SystemClock.sleep(16)
                val progress = step / steps.toFloat()
                halfSpan = spanAtStart + spanChange * progress
                this.offsetY = yAtStart + yChange * progress
                send(MotionEvent.ACTION_MOVE, 2)
            }
            holdPosition()
        }

        private fun holdPosition() {
            repeat(2) {
                SystemClock.sleep(18)
                send(MotionEvent.ACTION_MOVE, 2)
            }
        }

        override fun close() {
            send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
            send(MotionEvent.ACTION_UP, 1)
        }

        private fun send(action: Int, count: Int) {
            val properties = Array(count) { index ->
                MotionEvent.PointerProperties().apply {
                    id = index
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coordinates = Array(count) { index ->
                val distance = if (index == 0) -halfSpan else halfSpan
                MotionEvent.PointerCoords().apply {
                    x = bounds.centerX() + if (outward) distance else 0f
                    y = bounds.centerY() + offsetY + if (outward) 0f else distance
                    pressure = 1f
                    size = 1f
                }
            }
            val event = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action, count, properties, coordinates,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }
}
