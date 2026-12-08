package com.artemis.ebookreader.pdf.debug

import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.SystemClock
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiSelector
import com.artemis.ebookreader.pdf.reader.PdfReaderActivity
import com.artemis.ebookreader.pdf.reader.PdfReaderPreferences
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PdfReaderUiTest {
    @Before
    fun startWithContinuousMode() {
        PdfReaderPreferences(InstrumentationRegistry.getInstrumentation().targetContext).apply {
            paginated = false
            fullscreen = false
        }
    }

    @Test
    fun searchOpensKeyboardAndNavigatesThenClearsInBothModes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-search-ui", ".pdf", context.cacheDir)
        instrumentation.context.assets.open("text.pdf").use { input -> file.outputStream().use(input::copyTo) }
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java).setData(Uri.fromFile(file))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        val device = UiDevice.getInstance(instrumentation)
        val field = device.findObject(UiSelector().className("android.widget.EditText"))
        val search = device.findObject(UiSelector().description("Search document"))
        val close = device.findObject(UiSelector().description("Close search"))
        val clear = device.findObject(UiSelector().description("Clear search"))
        val viewport = device.findObject(UiSelector().description("PDF document pages"))
        val previous = device.findObject(UiSelector().description("Previous match"))
        val next = device.findObject(UiSelector().description("Next match"))
        fun awaitText(text: String) = assertTrue(text, device.findObject(UiSelector().text(text)).waitForExists(5_000))

        fun openSearch() {
            search.click()
            assertTrue(field.waitForExists(3_000))
            awaitIme(activity, visible = true)
            assertTrue(field.isFocused)
            assertTrue(close.exists())
            assertFalse(search.exists())
        }

        fun assertHighlight(selected: Boolean) {
            val end = SystemClock.uptimeMillis() + 4_000
            do {
                val bounds = viewport.bounds
                val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    for (y in bounds.top until bounds.bottom step 3) {
                        for (x in bounds.left until bounds.right step 3) {
                            val color = screenshot.getPixel(x, y)
                            val orange = Color.red(color) > 245 && Color.green(color) in 130..185 && Color.blue(color) < 95
                            val yellow = Color.red(color) > 245 && Color.green(color) in 228..248 && Color.blue(color) in 140..165
                            if (if (selected) orange else yellow) return
                        }
                    }
                } finally {
                    screenshot.recycle()
                }
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < end)
            error(if (selected) "Selected match was not drawn in orange" else "Ordinary match was not drawn in yellow")
        }

        try {
            awaitMain { activity.readyForDiagnostics }
            for (paginated in listOf(false, true)) {
                instrumentation.runOnMainSync {
                    activity.setZoomForDiagnostics(1f)
                    activity.setReadingModeForDiagnostics(paginated)
                }
                awaitMain { activity.modeReadyForDiagnostics }
                openSearch()
                assertFalse(clear.exists())
                assertTrue(field.setText("text"))
                awaitText("1 of 2 matches")
                device.pressBack()
                awaitIme(activity, visible = false)
                assertTrue(close.exists())
                assertHighlight(selected = true)
                if (!paginated) assertHighlight(selected = false)

                instrumentation.runOnMainSync { activity.setZoomForDiagnostics(2f) }
                next.click()
                awaitText("2 of 2 matches")
                awaitMain { activity.modeReadyForDiagnostics && activity.selectedSearchPageForDiagnostics == 1 }
                assertHighlight(selected = true)
                previous.click()
                awaitText("1 of 2 matches")
                awaitMain { activity.modeReadyForDiagnostics && activity.selectedSearchPageForDiagnostics == 0 }
                instrumentation.runOnMainSync { assertEquals(2f, activity.zoomScaleForDiagnostics, .01f) }

                clear.click()
                awaitMain { activity.searchMatchCountForDiagnostics == 0 && activity.searchCountForDiagnostics.isEmpty() }
                assertTrue(clear.waitUntilGone(3_000))
                assertTrue(field.setText("missingword"))
                awaitText("No matches")
                assertFalse(next.isEnabled)
                close.click()
                awaitIme(activity, visible = false)
                assertTrue(search.waitForExists(3_000))
            }

            device.findObject(UiSelector().description("More PDF options")).click()
            device.findObject(UiSelector().text("Fullscreen")).click()
            assertTrue(search.waitUntilGone(3_000))
            val bounds = viewport.bounds
            device.click(bounds.centerX(), bounds.centerY())
            assertTrue(search.waitForExists(3_000))
            openSearch()
            device.pressBack()
            awaitIme(activity, visible = false)
            assertTrue(close.exists())
            device.pressBack()
            assertTrue(search.waitForExists(3_000))
            awaitMain { activity.fullscreenForDiagnostics }
            device.pressBack()
            awaitMain { !activity.fullscreenForDiagnostics }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    @Test
    fun goToTopKeepsZoomAndFollowsReaderControlsInBothModes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-go-to-top", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            repeat(3) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(400, 950, index + 1).create())
                page.canvas.drawColor(Color.WHITE)
                document.finishPage(page)
            }
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java)
                .setData(Uri.fromFile(file))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        val device = UiDevice.getInstance(instrumentation)
        val viewport = device.findObject(UiSelector().description("PDF document pages"))
        val goToTop = device.findObject(UiSelector().description("Go to top"))
        val search = device.findObject(UiSelector().description("Search document"))
        val menu = device.findObject(UiSelector().description("More PDF options"))
        fun pageCounter(page: Int) = device.findObject(UiSelector().text("Page $page of 3"))
        fun requirePage(page: Int) = assertTrue(pageCounter(page).waitForExists(5_000))
        fun assertZoom() = instrumentation.runOnMainSync {
            assertEquals(2f, activity.zoomScaleForDiagnostics, .01f)
        }
        fun goToSecondPage() {
            pageCounter(1).click()
            assertTrue(device.findObject(UiSelector().text("Go to page")).waitForExists(3_000))
            assertTrue(device.findObject(UiSelector().className("android.widget.EditText")).setText("2"))
            device.findObject(UiSelector().text("Go")).click()
            requirePage(2)
            assertTrue(goToTop.waitForExists(3_000))
        }

        try {
            requirePage(1)
            for (paginated in listOf(false, true)) {
                instrumentation.runOnMainSync {
                    activity.setReadingModeForDiagnostics(paginated)
                }
                requirePage(1)
                assertTrue(goToTop.waitUntilGone(3_000))
                goToSecondPage()
                val before = viewport.bounds
                instrumentation.runOnMainSync { activity.setZoomForDiagnostics(2f) }
                goToTop.click()
                requirePage(1)
                assertTrue(goToTop.waitUntilGone(3_000))
                assertZoom()
                assertEquals(before, viewport.bounds)

                // Pan within page one. The page number stays the same as the control appears.
                assertTrue(device.swipe(before.centerX(), before.centerY() + 140, before.centerX(), before.centerY() - 140, 24))
                requirePage(1)
                assertTrue(goToTop.waitForExists(3_000))
                search.click()
                val closeSearch = device.findObject(UiSelector().description("Close search"))
                assertTrue(closeSearch.waitForExists(3_000))
                assertTrue(device.findObject(UiSelector().className("android.widget.EditText")).setText("test"))
                assertTrue(goToTop.waitUntilGone(3_000))
                closeSearch.click()
                awaitIme(activity, visible = false)
                assertTrue(goToTop.waitForExists(3_000))
                var point = Triple(0, 0f, 0f)
                instrumentation.runOnMainSync { point = activity.readingPointForDiagnostics() }

                menu.click()
                device.findObject(UiSelector().text("Fullscreen")).click()
                assertTrue(search.waitUntilGone(3_000))
                assertTrue(goToTop.waitUntilGone(3_000))
                val fullscreenBounds = viewport.bounds
                device.click(fullscreenBounds.centerX(), fullscreenBounds.centerY())
                assertTrue(search.waitForExists(3_000))
                assertTrue(goToTop.waitForExists(3_000))
                assertZoom()
                instrumentation.runOnMainSync {
                    val revealed = activity.readingPointForDiagnostics()
                    assertEquals(point.first, revealed.first)
                    assertEquals(point.second, revealed.second, .02f)
                    assertEquals(point.third, revealed.third, .02f)
                }
                goToTop.click()
                requirePage(1)
                assertTrue(goToTop.waitUntilGone(3_000))
                assertZoom()
                menu.click()
                device.findObject(UiSelector().text("Exit fullscreen")).click()
                assertTrue(search.waitForExists(3_000))
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    @Test
    fun productionToolbarAndViewportRenderWithoutDebugControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-ui", ".pdf", context.cacheDir)
        instrumentation.context.assets.open("text.pdf").use { input -> file.outputStream().use(input::copyTo) }
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        val device = UiDevice.getInstance(instrumentation)
        fun await(condition: () -> Boolean) {
            repeat(60) {
                var ready = false
                instrumentation.runOnMainSync { ready = condition() }
                if (ready) return
                Thread.sleep(50)
            }
            error("PDF UI did not reach the expected state")
        }
        try {
            instrumentation.runOnMainSync { activity.openForDiagnostics(Uri.fromFile(file)) }
            await { activity.readyForDiagnostics }
            assertTrue(device.findObject(UiSelector().text("Page 1 of 2")).exists())
            assertTrue(device.findObject(UiSelector().description("Search document")).exists())
            assertTrue(device.findObject(UiSelector().description("More PDF options")).exists())
            assertTrue(device.findObject(UiSelector().description("PDF document pages")).exists())
            assertFalse(device.findObject(UiSelector().textContains("Mode:")).exists())
            assertFalse(device.findObject(UiSelector().textContains("Choose PDF")).exists())
        } finally {
            instrumentation.runOnMainSync { if (!activity.isFinishing) activity.finish() }
            file.delete()
        }
    }

    @Test
    fun pagePixelsStayBelowReaderAndSearchToolbarsInBothModes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-viewport-clip", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            repeat(6) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(400, 950, index + 1).create())
                page.canvas.drawColor(Color.MAGENTA)
                document.finishPage(page)
            }
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java).setData(Uri.fromFile(file))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        val device = UiDevice.getInstance(instrumentation)
        val viewport = device.findObject(UiSelector().description("PDF document pages"))

        fun countPagePixels(bitmap: android.graphics.Bitmap, bounds: Rect): Int {
            var count = 0
            for (y in bounds.top until bounds.bottom step 8) {
                for (x in bounds.left until bounds.right step 8) {
                    val pixel = bitmap.getPixel(x, y)
                    if (Color.red(pixel) > 220 && Color.blue(pixel) > 220 && Color.green(pixel) < 32) count++
                }
            }
            return count
        }

        fun assertClipped(label: String) {
            val bounds = viewport.bounds
            val start = android.os.SystemClock.uptimeMillis()
            do {
                val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    assertTrue("$label: viewport must have a toolbar above it", bounds.top > 0)
                    assertTrue("$label: PDF pixels leaked above the viewport",
                        countPagePixels(screenshot, Rect(bounds.left, 0, bounds.right, bounds.top)) == 0)
                    if (countPagePixels(screenshot, bounds) > 0) return
                } finally {
                    screenshot.recycle()
                }
                android.os.SystemClock.sleep(25)
            } while (android.os.SystemClock.uptimeMillis() - start < 3_000)
            error("$label: colored document pixels never rendered inside the viewport")
        }

        fun scrollAndZoom(paginated: Boolean, label: String) {
            val bounds = viewport.bounds
            if (paginated) {
                assertTrue(device.swipe(bounds.right - 100, bounds.centerY(), bounds.left + 100, bounds.centerY(), 12))
            } else {
                assertTrue(device.swipe(bounds.centerX(), bounds.bottom - 100, bounds.centerX(), bounds.top + 100, 12))
            }
            assertClipped("$label after fling")
            assertTrue(viewport.pinchOut(65, 30))
            assertTrue(device.swipe(bounds.centerX(), bounds.centerY() + 180, bounds.centerX(), bounds.centerY() - 250, 20))
            assertClipped("$label after zoom and pan")
        }

        try {
            assertTrue(device.findObject(UiSelector().text("Page 1 of 6")).waitForExists(5_000))
            assertClipped("Continuous before interaction")
            scrollAndZoom(false, "Continuous under reader toolbar")
            device.findObject(UiSelector().description("Search document")).click()
            assertTrue(device.findObject(UiSelector().description("Close search")).waitForExists(3_000))
            awaitIme(activity, visible = true)
            device.pressBack()
            awaitIme(activity, visible = false)
            scrollAndZoom(false, "Continuous under search toolbar")
            device.findObject(UiSelector().description("Close search")).click()

            instrumentation.runOnMainSync { activity.setReadingModeForDiagnostics(true) }
            assertTrue(device.findObject(UiSelector().description("Search document")).waitForExists(3_000))
            scrollAndZoom(true, "Paginated under reader toolbar")
            device.findObject(UiSelector().description("Search document")).click()
            assertTrue(device.findObject(UiSelector().description("Close search")).waitForExists(3_000))
            awaitIme(activity, visible = true)
            device.pressBack()
            awaitIme(activity, visible = false)
            scrollAndZoom(true, "Paginated under search toolbar")
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    private fun awaitIme(activity: PdfReaderActivity, visible: Boolean) = awaitMain {
        ViewCompat.getRootWindowInsets(activity.window.decorView)
            ?.isVisible(WindowInsetsCompat.Type.ime()) == visible
    }

    private fun awaitMain(condition: () -> Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val end = SystemClock.uptimeMillis() + 5_000
        do {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(25)
        } while (SystemClock.uptimeMillis() < end)
        error("PDF UI did not reach the expected state")
    }
}

