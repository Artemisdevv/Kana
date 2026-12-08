package com.artemis.ebookreader.pdf.debug

import android.content.Intent
import com.artemis.ebookreader.pdf.reader.PdfReaderActivity
import com.artemis.ebookreader.pdf.reader.PdfReaderPreferences
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiSelector
import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ZoomablePdfRecyclerViewTest {
    @Before
    fun startWithContinuousMode() {
        PdfReaderPreferences(InstrumentationRegistry.getInstrumentation().targetContext).paginated = false
    }

    @Test
    fun realMultiTouchPinchPreservesFocusAndSupportsPanAndDoubleTapReset() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        val device = UiDevice.getInstance(instrumentation)
        val file = java.io.File.createTempFile("pdf-gestures", ".pdf", context.cacheDir)
        instrumentation.context.assets.open("text.pdf").use { input -> file.outputStream().use(input::copyTo) }
        try {
            instrumentation.runOnMainSync { activity.openForDiagnostics(android.net.Uri.fromFile(file)) }
            assertTrue("Document should be laid out", device.findObject(UiSelector().text("Page 1 of 2")).waitForExists(5_000))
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
            file.delete()
        }
    }

    @Test
    fun paginatedZoomPanRequiresASeparateFreshOutwardSwipeAtTheEdge() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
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
            Intent(context, PdfReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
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
                activity.setReadingModeForDiagnostics(false)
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

    @Test
    fun searchResultsSurviveModeSwitchAndObsoleteResultsDoNotReturnAfterReplacement() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val textFile = java.io.File.createTempFile("pdf-search-text", ".pdf", context.cacheDir)
        val scanFile = java.io.File.createTempFile("pdf-search-scan", ".pdf", context.cacheDir)
        instrumentation.context.assets.open("text.pdf").use { input -> textFile.outputStream().use(input::copyTo) }
        instrumentation.context.assets.open("scan-like-image.pdf").use { input -> scanFile.outputStream().use(input::copyTo) }
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        fun awaitState(condition: () -> Boolean) {
            repeat(100) {
                var ready = false
                instrumentation.runOnMainSync { ready = condition() }
                if (ready) return
                Thread.sleep(25)
            }
            error("PDF search did not reach the expected state")
        }
        try {
            instrumentation.runOnMainSync { activity.openForDiagnostics(android.net.Uri.fromFile(textFile)) }
            awaitState { activity.readyForDiagnostics }
            instrumentation.runOnMainSync { activity.searchForDiagnostics("fixture") }
            instrumentation.runOnMainSync { activity.searchForDiagnostics("searchable") }
            awaitState { activity.searchCompleteForDiagnostics }
            instrumentation.runOnMainSync {
                assertEquals("1 of 1 match", activity.searchCountForDiagnostics)
                assertEquals(1, activity.searchMatchCountForDiagnostics)
                assertEquals(1, activity.selectedSearchPageForDiagnostics)
                activity.setReadingModeForDiagnostics(true)
            }
            awaitState { activity.modeReadyForDiagnostics }
            instrumentation.runOnMainSync {
                assertEquals(1, activity.selectedSearchPageForDiagnostics)
                assertEquals("PAGINATED", activity.readingModeForDiagnostics)
                activity.setReadingModeForDiagnostics(false)
            }
            awaitState { activity.modeReadyForDiagnostics }
            instrumentation.runOnMainSync {
                assertEquals(1, activity.selectedSearchPageForDiagnostics)
                activity.searchForDiagnostics("page")
                activity.openForDiagnostics(android.net.Uri.fromFile(scanFile))
            }
            awaitState { activity.readyForDiagnostics && activity.pageCountForDiagnostics == 1 }
            Thread.sleep(150)
            instrumentation.runOnMainSync {
                assertEquals("", activity.searchCountForDiagnostics)
                assertEquals(0, activity.searchMatchCountForDiagnostics)
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            textFile.delete()
            scanFile.delete()
        }
    }

    @Test
    fun recreationRestoresZoomAndPositionOnSecondPage() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = java.io.File.createTempFile("pdf-recreate", ".pdf", context.cacheDir)
        instrumentation.context.assets.open("text.pdf").use { input -> file.outputStream().use(input::copyTo) }
        var activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java)
                .setData(android.net.Uri.fromFile(file))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        val original = activity
        val device = UiDevice.getInstance(instrumentation)
        try {
            val surface = device.findObject(UiSelector().description("PDF document pages"))
            awaitMain { activity.readyForDiagnostics }
            instrumentation.runOnMainSync { activity.setReadingModeForDiagnostics(true) }
            awaitMain { activity.modeReadyForDiagnostics }
            val bounds = surface.bounds
            assertTrue(device.swipe(bounds.right - 120, bounds.centerY(), bounds.left + 120, bounds.centerY(), 24))
            awaitMain { activity.readingPointForDiagnostics().first == 1 }
            device.waitForIdle()
            injectTap(instrumentation, bounds.centerX() - 95f, bounds.centerY() + 95f, 0)
            injectTap(instrumentation, bounds.centerX() - 95f, bounds.centerY() + 95f, 100)
            awaitMain { activity.zoomScaleForDiagnostics == 1.8f }
            var before = Triple(0, 0f, 0f)
            instrumentation.runOnMainSync {
                before = activity.readingPointForDiagnostics()
                activity.recreate()
            }
            awaitMain {
                val replacement = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<PdfReaderActivity>().firstOrNull { it !== original }
                if (replacement != null) activity = replacement
                replacement != null && replacement.readyForDiagnostics && replacement.modeReadyForDiagnostics
            }
            instrumentation.runOnMainSync {
                val after = activity.readingPointForDiagnostics()
                assertEquals("PAGINATED", activity.readingModeForDiagnostics)
                assertEquals(1.8f, activity.zoomScaleForDiagnostics, .01f)
                assertEquals(before.first, after.first)
                assertEquals(before.second, after.second, .005f)
                assertEquals(before.third, after.third, .005f)
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    @Test
    fun pinchChangesZoomWhileNativeSearchIsStillRunning() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = java.io.File.createTempFile("pdf-live-search", ".pdf", context.cacheDir)
        val document = android.graphics.pdf.PdfDocument()
        try {
            val paint = android.graphics.Paint().apply { textSize = 20f }
            repeat(1_500) { index ->
                val page = document.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(612, 792, index + 1).create())
                page.canvas.drawText("Searchable PDF page", 72f, 100f, paint)
                document.finishPage(page)
            }
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java).setData(android.net.Uri.fromFile(file))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        val device = UiDevice.getInstance(instrumentation)
        val gestureWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            awaitMain { activity.readyForDiagnostics }
            val surface = device.findObject(UiSelector().description("PDF document pages"))
            val bounds = surface.bounds
            val startX = bounds.width() * .12f
            val growth = bounds.width() * .19f
            val fingers = listOf(-1, 1).map { direction ->
                Array(60) { step ->
                    pointer(bounds.centerX() + direction * (startX + growth * step / 59f), bounds.centerY().toFloat())
                }
            }
            instrumentation.runOnMainSync { activity.searchForDiagnostics("searchable") }
            val gesture = gestureWorker.submit<Boolean> { surface.performMultiPointerGesture(fingers[0], fingers[1]) }
            awaitMain {
                activity.searchRunningForDiagnostics && activity.searchCountForDiagnostics.endsWith(" found") &&
                    activity.zoomScaleForDiagnostics > 1.15f
            }
            assertTrue(gesture.get(5, java.util.concurrent.TimeUnit.SECONDS))
            awaitMain { activity.searchCompleteForDiagnostics }
            instrumentation.runOnMainSync {
                assertEquals(1_500, activity.searchMatchCountForDiagnostics)
                assertTrue(activity.zoomScaleForDiagnostics > 1.15f)
            }
        } finally {
            gestureWorker.shutdownNow()
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    private fun awaitMain(condition: () -> Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = android.os.SystemClock.uptimeMillis() + 8_000
        do {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            android.os.SystemClock.sleep(20)
        } while (android.os.SystemClock.uptimeMillis() < deadline)
        error("PDF reader did not reach the expected state")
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
