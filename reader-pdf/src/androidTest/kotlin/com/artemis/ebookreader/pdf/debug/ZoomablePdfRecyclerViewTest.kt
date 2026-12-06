package com.artemis.ebookreader.pdf.debug

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiSelector
import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomablePdfRecyclerViewTest {
    @Test
    fun realMultiTouchPinchPreservesFocusAndSupportsPanAndDoubleTapReset() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfDebugActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfDebugActivity
        val device = UiDevice.getInstance(instrumentation)
        try {
            val zoomSurface = device.findObject(UiSelector().description("PDF document pages"))
            assertTrue("Zoomable document surface must be on screen", zoomSurface.waitForExists(3_000))
            val bounds = zoomSurface.bounds
            val centerX = bounds.centerX().toFloat()
            val centerY = bounds.centerY().toFloat()
            val startSpan = 160f
            val endSpan = 340f
            val steps = 18
            val minimumFirst = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX - 340f + 290f * progress, centerY)
            }
            val minimumSecond = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX + 340f - 290f * progress, centerY)
            }
            assertTrue("Minimum-scale pinch should be injected", zoomSurface.performMultiPointerGesture(minimumFirst, minimumSecond))
            device.waitForIdle()
            Thread.sleep(250)
            assertEquals("Pinch should clamp at the approved minimum", 0.8f, activity.zoomScaleForDiagnostics, 0.03f)

            val firstFinger = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX - startSpan + (startSpan - endSpan) * progress, centerY)
            }
            val secondFinger = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX + startSpan + (endSpan - startSpan) * progress, centerY)
            }
            assertTrue("Pinch gesture should be injected", zoomSurface.performMultiPointerGesture(firstFinger, secondFinger))
            device.waitForIdle()
            Thread.sleep(250)

            val scale = activity.zoomScaleForDiagnostics
            assertTrue("Pinch should increase scale; got $scale", scale > 1.1f)
            val focusX = activity.gestureFocusXForDiagnostics
            val focusY = activity.gestureFocusYForDiagnostics
            assertEquals(focusX, activity.anchoredDocumentFocusXForDiagnostics * scale + activity.translateXForDiagnostics, 1f)
            assertEquals(focusY, activity.anchoredDocumentFocusYForDiagnostics * scale + activity.translateYForDiagnostics, 1f)

            val movingFirst = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX - 150f - 50f * progress, centerY - 120f - 40f * progress)
            }
            val movingSecond = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX + 150f + 290f * progress, centerY + 120f - 60f * progress)
            }
            assertTrue("Moving-focal pinch should be injected", zoomSurface.performMultiPointerGesture(movingFirst, movingSecond))
            device.waitForIdle()
            Thread.sleep(250)
            val movingScale = activity.zoomScaleForDiagnostics
            assertTrue("Moving midpoint should still zoom", movingScale > scale)
            assertEquals(activity.gestureFocusXForDiagnostics,
                activity.anchoredDocumentFocusXForDiagnostics * movingScale + activity.translateXForDiagnostics, 2f)
            assertEquals(activity.gestureFocusYForDiagnostics,
                activity.anchoredDocumentFocusYForDiagnostics * movingScale + activity.translateYForDiagnostics, 2f)

            val inwardFirst = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX - endSpan + (endSpan - 210f) * progress, centerY)
            }
            val inwardSecond = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX + endSpan - (endSpan - 210f) * progress, centerY)
            }
            assertTrue("Reverse pinch gesture should be injected", zoomSurface.performMultiPointerGesture(inwardFirst, inwardSecond))
            device.waitForIdle()
            Thread.sleep(250)
            val reversedScale = activity.zoomScaleForDiagnostics
            assertTrue("Reversing pinch should reduce scale; got $reversedScale after $movingScale", reversedScale < movingScale)

            val outwardFirst = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX - 210f + (210f - endSpan) * progress, centerY)
            }
            val outwardSecond = Array(steps) { step ->
                val progress = step / (steps - 1f)
                pointer(centerX + 210f + (endSpan - 210f) * progress, centerY)
            }
            assertTrue("Repeated outward pinch gesture should be injected", zoomSurface.performMultiPointerGesture(outwardFirst, outwardSecond))
            device.waitForIdle()
            Thread.sleep(250)
            assertTrue("Repeated pinch should zoom in again", activity.zoomScaleForDiagnostics > reversedScale)

            device.swipe(bounds.centerX() + 180, bounds.centerY(), bounds.centerX() - 120, bounds.centerY(), 16)
            device.waitForIdle()
            assertTrue("One-finger drag should pan horizontally", activity.translateXForDiagnostics < -100f)

            injectTap(instrumentation, bounds.centerX().toFloat(), bounds.centerY().toFloat(), 0)
            injectTap(instrumentation, bounds.centerX().toFloat(), bounds.centerY().toFloat(), 100)
            Thread.sleep(450)
            device.waitForIdle()
            assertEquals("Double tap should return to fit-width", 1f, activity.zoomScaleForDiagnostics, 0.01f)

            injectTap(instrumentation, bounds.centerX().toFloat(), bounds.centerY().toFloat(), 0)
            injectTap(instrumentation, bounds.centerX().toFloat(), bounds.centerY().toFloat(), 100)
            Thread.sleep(450)
            device.waitForIdle()
            assertEquals("Double tap should zoom in from fit-width", 1.8f, activity.zoomScaleForDiagnostics, 0.01f)
            assertEquals(activity.doubleTapFocusXForDiagnostics,
                activity.doubleTapDocumentXForDiagnostics * activity.zoomScaleForDiagnostics + activity.translateXForDiagnostics, 2f)
            assertEquals(activity.doubleTapFocusYForDiagnostics,
                activity.doubleTapDocumentYForDiagnostics * activity.zoomScaleForDiagnostics + activity.translateYForDiagnostics, 2f)

            injectTap(instrumentation, bounds.centerX().toFloat(), bounds.centerY().toFloat(), 0)
            injectTap(instrumentation, bounds.centerX().toFloat(), bounds.centerY().toFloat(), 100)
            Thread.sleep(450)
            device.waitForIdle()
            assertEquals("A second double tap should settle back to fit-width", 1f, activity.zoomScaleForDiagnostics, 0.01f)

            val cornerX = (bounds.left + 80).toFloat()
            val cornerY = (bounds.top + 90).toFloat()
            injectTap(instrumentation, cornerX, cornerY, 0)
            injectTap(instrumentation, cornerX + 24, cornerY + 15, 100)
            Thread.sleep(450)
            device.waitForIdle()
            assertEquals("Corner double tap should reach target zoom", 1.8f, activity.zoomScaleForDiagnostics, 0.01f)
            assertEquals("Use the second tap's actual position", cornerX + 24 - bounds.left,
                activity.doubleTapFocusXForDiagnostics, 1f)
            assertEquals(activity.doubleTapFocusXForDiagnostics,
                activity.doubleTapDocumentXForDiagnostics * activity.zoomScaleForDiagnostics + activity.translateXForDiagnostics, 2f)
            injectTap(instrumentation, (bounds.right - 80).toFloat(), (bounds.bottom - 90).toFloat(), 0)
            injectTap(instrumentation, (bounds.right - 80).toFloat(), (bounds.bottom - 90).toFloat(), 100)
            Thread.sleep(450)
            device.waitForIdle()
            assertEquals("Double tap at the opposite edge should reset", 1f, activity.zoomScaleForDiagnostics, 0.01f)
            injectTap(instrumentation, (bounds.right - 80).toFloat(), (bounds.bottom - 90).toFloat(), 0)
            injectTap(instrumentation, (bounds.right - 80).toFloat(), (bounds.bottom - 90).toFloat(), 100)
            Thread.sleep(450)
            device.waitForIdle()
            assertEquals("Double tap at the opposite edge should reach target zoom", 1.8f, activity.zoomScaleForDiagnostics, 0.01f)
            assertEquals(activity.doubleTapFocusYForDiagnostics,
                activity.doubleTapDocumentYForDiagnostics * activity.zoomScaleForDiagnostics + activity.translateYForDiagnostics, 2f)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun paginatedZoomPanRequiresASeparateFreshOutwardSwipeAtTheEdge() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfDebugActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfDebugActivity
        val device = UiDevice.getInstance(instrumentation)
        try {
            val zoomSurface = device.findObject(UiSelector().description("PDF document pages"))
            assertTrue("Zoomable document surface must be on screen", zoomSurface.waitForExists(3_000))
            device.waitForIdle()
            instrumentation.runOnMainSync { activity.setReadingModeForDiagnostics(true) }
            device.waitForIdle()
            assertEquals("Paginated mode should be active", "PAGINATED", activity.readingModeForDiagnostics)
            instrumentation.runOnMainSync { activity.preparePanToRightEdgeForDiagnostics(80f) }
            assertEquals("Diagnostic setup should place the surface at 2x", 2f, activity.zoomScaleForDiagnostics, 0.01f)
            assertTrue("Paginated surface should have width ${activity.zoomSurfaceWidthForDiagnostics}", activity.zoomSurfaceWidthForDiagnostics > 0)

            val bounds = zoomSurface.bounds
            val centerY = bounds.centerY()
            device.swipe(bounds.centerX(), centerY, bounds.centerX() - 180, centerY, 16)
            device.waitForIdle()
            assertTrue("A pan reaching the page edge must not turn it", activity.diagnosticPageTurns.isEmpty())
            assertEquals("The pan should stop at the right edge", activity.horizontalMinForDiagnostics, activity.translateXForDiagnostics, 2f)

            device.swipe(bounds.right - 80, centerY, bounds.right - 8, centerY, 12)
            device.waitForIdle()
            assertTrue("An inward edge swipe must not turn the page", activity.diagnosticPageTurns.isEmpty())
            assertTrue("The inward swipe should leave the edge (x=${activity.translateXForDiagnostics}, min=${activity.horizontalMinForDiagnostics})",
                activity.translateXForDiagnostics > activity.horizontalMinForDiagnostics + 20f)

            instrumentation.runOnMainSync { activity.placeAtRightEdgeForDiagnostics() }
            device.swipe(arrayOf(
                android.graphics.Point(bounds.right - 90, centerY),
                android.graphics.Point(bounds.right - 53, centerY),
                android.graphics.Point(bounds.right - 270, centerY),
            ), 15)
            device.waitForIdle()
            assertTrue("An inward pan that reverses before release cannot turn a page",
                activity.diagnosticPageTurns.isEmpty())

            instrumentation.runOnMainSync { activity.placeAtRightEdgeForDiagnostics() }
            device.swipe(bounds.right - 80, centerY, bounds.right - 240, centerY, 16)
            device.waitForIdle()
            assertEquals("A separate fresh outward edge swipe may turn the page " +
                "(candidate=${activity.lastPageTurnCandidateForDiagnostics}, axis=${activity.lastPageTurnAxisForDiagnostics}, " +
                "triggered=${activity.lastPageTurnTriggeredForDiagnostics}, x=${activity.translateXForDiagnostics}, " +
                "min=${activity.horizontalMinForDiagnostics})", listOf(1), activity.diagnosticPageTurns)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun modeSwitchPreservesZoomedDocumentPointOnSecondPage() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = java.io.File.createTempFile("pdf-anchor", ".pdf", context.cacheDir)
        instrumentation.context.assets.open("text.pdf").use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfDebugActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfDebugActivity
        val device = UiDevice.getInstance(instrumentation)
        fun awaitState(condition: () -> Boolean) {
            repeat(50) {
                var ready = false
                instrumentation.runOnMainSync { ready = condition() }
                if (ready) return
                Thread.sleep(50)
            }
            error("PDF viewer did not reach the expected state")
        }
        try {
            instrumentation.runOnMainSync {
                activity.setReadingModeForDiagnostics(true)
                activity.openForDiagnostics(android.net.Uri.fromFile(file))
            }
            awaitState { activity.readyForDiagnostics }
            val bounds = device.findObject(UiSelector().description("PDF document pages")).bounds
            device.swipe(bounds.right - 150, bounds.centerY(), bounds.left + 150, bounds.centerY(), 25)
            awaitState { activity.readingPointForDiagnostics().first == 1 }
            device.waitForIdle()
            injectTap(instrumentation, bounds.centerX() - 120f, bounds.centerY() + 100f, 0)
            injectTap(instrumentation, bounds.centerX() - 120f, bounds.centerY() + 100f, 100)
            awaitState { activity.zoomScaleForDiagnostics == 1.8f }
            instrumentation.runOnMainSync {
                assertEquals(1, activity.readingPointForDiagnostics().first)
            }
            var before = Triple(0, 0f, 0f)
            instrumentation.runOnMainSync {
                before = activity.readingPointForDiagnostics()
                activity.setReadingModeForDiagnostics(false)
            }
            awaitState { activity.modeReadyForDiagnostics }
            instrumentation.runOnMainSync {
                val continuous = activity.readingPointForDiagnostics()
                assertEquals(before.first, continuous.first)
                assertEquals(before.second, continuous.second, 0.002f)
                assertEquals(before.third, continuous.third, 0.002f)
                activity.setReadingModeForDiagnostics(true)
            }
            awaitState { activity.modeReadyForDiagnostics }
            instrumentation.runOnMainSync {
                val paginated = activity.readingPointForDiagnostics()
                assertEquals(before.first, paginated.first)
                assertEquals(before.second, paginated.second, 0.002f)
                assertEquals(before.third, paginated.third, 0.002f)
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    private fun pointer(x: Float, y: Float) = android.view.MotionEvent.PointerCoords().apply {
        this.x = x
        this.y = y
        pressure = 1f
        size = 1f
    }

    private fun injectTap(
        instrumentation: android.app.Instrumentation,
        x: Float,
        y: Float,
        offsetMs: Long,
    ) {
        val downTime = android.os.SystemClock.uptimeMillis() + offsetMs
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val up = MotionEvent.obtain(downTime, downTime + 40, MotionEvent.ACTION_UP, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        instrumentation.sendPointerSync(down)
        instrumentation.sendPointerSync(up)
        down.recycle()
        up.recycle()
    }
}
