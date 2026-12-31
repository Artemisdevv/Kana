package com.artemis.ebookreader.pdf.debug

import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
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
        fun awaitToolbar(description: String, condition: (List<AccessibilityNodeInfo>) -> Boolean) {
            fun nodes(node: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
                if (node == null) return@sequence
                yield(node)
                for (index in 0 until node.childCount) yieldAll(nodes(node.getChild(index)))
            }
            val automation = instrumentation.uiAutomation
            var observed: List<AccessibilityNodeInfo>
            val deadline = SystemClock.uptimeMillis() + 5_000
            do {
                // Some Compose nodes from the previous toolbar survive in the automation cache.
                if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
                val root = automation.rootInActiveWindow
                root?.refresh()
                observed = nodes(root).toList()
                if (condition(observed)) return
                SystemClock.sleep(80)
            } while (SystemClock.uptimeMillis() < deadline)
            var counter = ""
            instrumentation.runOnMainSync { counter = activity.searchCountForDiagnostics }
            error("Expected $description, reader counter '$counter', " +
                "accessibility labels ${observed.mapNotNull { it.text ?: it.contentDescription }}")
        }

        fun awaitText(text: String) = awaitToolbar("'$text'") { nodes -> nodes.any { it.text?.toString() == text } }

        fun enterQuery(query: String) {
            val editor = checkNotNull(instrumentation.uiAutomation.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
            }
            assertTrue("Search field should accept $query",
                editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
        }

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
                enterQuery("text")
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

                checkNotNull(device.findObject(By.desc("Clear search"))).click()
                awaitMain { activity.searchMatchCountForDiagnostics == 0 && activity.searchCountForDiagnostics.isEmpty() }
                awaitToolbar("an empty search field without the clear action") { nodes ->
                    nodes.any { it.isEditable } && nodes.none { it.contentDescription?.toString() == "Clear search" }
                }
                field.click()
                awaitIme(activity, visible = true)
                enterQuery("missingword")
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
    fun goToPageThenScrollsBackToDocumentStart() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-page-navigation-scroll", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            repeat(8) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(400, 950, index + 1).create())
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawText(
                    "Text on PDF page ${index + 1}",
                    24f,
                    80f,
                    Paint().apply { color = Color.BLACK; textSize = 32f },
                )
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
        fun page(page: Int) = device.findObject(UiSelector().text("Page $page of 8"))
        try {
            assertTrue(page(1).waitForExists(5_000))
            device.waitForIdle()
            assertTrue(page(1).click())
            device.waitForIdle()
            val field = device.findObject(UiSelector().className("android.widget.EditText"))
            assertTrue("Go to page dialog should expose its numeric input", field.waitForExists(7_000))
            assertTrue(field.setText("7"))
            assertTrue(device.findObject(UiSelector().text("7")).waitForExists(2_000))
            val go = device.findObject(UiSelector().text("Go"))
            repeat(40) {
                if (go.isEnabled) return@repeat
                SystemClock.sleep(50)
            }
            assertTrue(go.isEnabled)
            go.click()
            var requestedPageTop: Float? = null
            val layoutDeadline = SystemClock.uptimeMillis() + 5_000
            while (requestedPageTop == null && SystemClock.uptimeMillis() < layoutDeadline) {
                instrumentation.runOnMainSync { requestedPageTop = activity.pageTopForDiagnostics(6) }
                if (requestedPageTop == null) SystemClock.sleep(50)
            }
            assertTrue("Requested page should be laid out after Go", requestedPageTop != null)
            instrumentation.runOnMainSync {
                assertEquals(
                    activity.viewportContentTopForDiagnostics,
                    requestedPageTop!!,
                    2f,
                )
            }
            val viewport = device.findObject(UiSelector().description("PDF document pages")).bounds
            repeat(20) {
                if (page(1).exists()) return@repeat
                assertTrue(device.swipe(
                    viewport.centerX(), viewport.top + viewport.height() / 4,
                    viewport.centerX(), viewport.top + viewport.height() * 3 / 4,
                    8,
                ))
                SystemClock.sleep(100)
            }
            assertTrue("Continuous scrolling should return to page 1 after a page jump", page(1).waitForExists(3_000))
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    @Test
    fun goToLastPageAtZoomClampsToTheNaturalDocumentBottom() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-last-page-boundary", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            listOf(516, 450).forEachIndexed { index, height ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(400, height, index + 1).create())
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawText("Boundary test page ${index + 1}", 24f, 80f, Paint().apply {
                    color = Color.BLACK
                    textSize = 32f
                })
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
        try {
            awaitMain { activity.readyForDiagnostics && activity.pageCountForDiagnostics == 2 }
            instrumentation.runOnMainSync { activity.setZoomForDiagnostics(1.18f) }
            val counter = device.findObject(UiSelector().text("Page 1 of 2"))
            assertTrue("Page counter should be visible", counter.waitForExists(5_000))
            assertTrue(counter.click())
            val field = device.findObject(UiSelector().className("android.widget.EditText"))
            assertTrue("Go to page dialog should expose its numeric input", field.waitForExists(5_000))
            assertTrue(field.setText("2"))
            val go = device.findObject(UiSelector().text("Go"))
            val enableDeadline = SystemClock.uptimeMillis() + 3_000
            while (!go.isEnabled && SystemClock.uptimeMillis() < enableDeadline) SystemClock.sleep(50)
            assertTrue("Go should be enabled for the last page", go.isEnabled)
            go.click()

            assertTrue(field.waitUntilGone(5_000))
            awaitMain { activity.modeReadyForDiagnostics }
            instrumentation.runOnMainSync {
                val lastPageBottom = checkNotNull(activity.pageBottomForDiagnostics(1))
                assertTrue(
                    "Last page should stop at the natural document bottom; bottom=${lastPageBottom}, " +
                        "viewport=${activity.viewportHeightForDiagnostics}",
                    activity.viewportHeightForDiagnostics - lastPageBottom in 0f..48f,
                )
            }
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
            val pageField = device.findObject(UiSelector().className("android.widget.EditText"))
            assertTrue(pageField.isFocused)
            awaitIme(activity, visible = true)
            assertEquals("1", pageField.text)
            assertTrue(pageField.setText("84"))
            assertTrue(device.findObject(UiSelector().textContains("1 to 3")).waitForExists(3_000))
            assertTrue(pageField.setText("2"))
            device.pressEnter()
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
                awaitMain { activity.fullscreenForDiagnostics && !activity.fullscreenControlsForDiagnostics }
                // With no toolbar, the accessibility tree can omit the AndroidView.
                // Use the actual attached document view for the fullscreen tap.
                val fullscreenBounds = Rect()
                awaitMain {
                    val views = arrayListOf<android.view.View>()
                    activity.window.decorView.findViewsWithText(views, "PDF document pages",
                        android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                    views.singleOrNull()?.getGlobalVisibleRect(fullscreenBounds) == true
                }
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
                device.findObject(UiSelector().text("Fullscreen")).click()
                assertTrue(search.waitForExists(3_000))
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            PdfReaderPreferences(context).fullscreen = false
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

    @Test
    fun lostParserReopensAtLastPageAndPreservesPinnedPixels() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("parser-resume", ".pdf", context.cacheDir)
        instrumentation.context.assets.open("text.pdf").use { input -> file.outputStream().use(input::copyTo) }
        PdfReaderPreferences(context).paginated = true
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java).setData(Uri.fromFile(file))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        try {
            awaitMain { activity.pageCountForDiagnostics == 2 }
            instrumentation.runOnMainSync {
                activity.javaClass.getDeclaredMethod("navigateToPage", Integer.TYPE).apply {
                    isAccessible = true
                }.invoke(activity, 1)
            }
            awaitMain { activity.modeReadyForDiagnostics && activity.readingPointForDiagnostics().first == 1 }
            instrumentation.runOnMainSync {
                val coordinator = activity.field("coordinator") as com.artemis.ebookreader.pdf.reader.PdfRenderCoordinator
                val image = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
                coordinator.pin(image)
                coordinator.pin(image)
                coordinator.javaClass.getDeclaredMethod("recycleIfUnpinned", android.graphics.Bitmap::class.java)
                    .apply { isAccessible = true }.invoke(coordinator, image)
                coordinator.unpin(image)
                assertFalse(image.isRecycled)
                coordinator.unpin(image)
                assertTrue(image.isRecycled)
                val connection = requireNotNull(coordinator.field("session")).field("connection")
                (connection as android.os.IBinder.DeathRecipient).binderDied()
            }
            val retry = UiDevice.getInstance(instrumentation).findObject(UiSelector().textContains("Tap to reopen"))
            assertTrue(retry.waitForExists(10000))
            retry.click()
            awaitMain { activity.pageCountForDiagnostics == 2 && activity.modeReadyForDiagnostics && activity.readingPointForDiagnostics().first == 1 }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            PdfReaderPreferences(context).paginated = false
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

