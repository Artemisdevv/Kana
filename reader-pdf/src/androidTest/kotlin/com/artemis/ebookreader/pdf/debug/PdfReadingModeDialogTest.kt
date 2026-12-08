package com.artemis.ebookreader.pdf.debug

import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.SystemClock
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

class PdfReadingModeDialogTest {
    @Before
    fun useContinuousMode() {
        PdfReaderPreferences(InstrumentationRegistry.getInstrumentation().targetContext).apply {
            paginated = false
            fullscreen = false
        }
    }

    @Test
    fun modeChangesOnlyOnDoneAndConfirmedChoicePersists() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val preferences = PdfReaderPreferences(context)
        val file = File.createTempFile("pdf-reading-mode-dialog", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            repeat(3) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(400, 950, index + 1).create())
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawText("Mode dialog page ${index + 1}", 24f, 80f, Paint().apply {
                    color = Color.BLACK
                    textSize = 32f
                })
                document.finishPage(page)
            }
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }

        var activity = launch(instrumentation, context, file)
        val device = UiDevice.getInstance(instrumentation)
        try {
            assertTrue(device.findObject(UiSelector().description("More PDF options")).waitForExists(5_000))

            openDialog(device)
            assertTrue(device.findObject(UiSelector().text("Scroll vertically through pages.")).waitForExists(3_000))
            assertTrue(device.findObject(UiSelector().text("Swipe horizontally between pages.")).exists())

            device.findObject(UiSelector().text("Paginated")).click()
            assertMode(instrumentation, activity, "CONTINUOUS")
            assertFalse(preferences.paginated)
            device.pressBack()
            assertTrue(device.findObject(UiSelector().text("Scroll vertically through pages.")).waitUntilGone(3_000))
            assertMode(instrumentation, activity, "CONTINUOUS")
            assertFalse(preferences.paginated)

            openDialog(device)
            device.findObject(UiSelector().text("Paginated")).click()
            assertMode(instrumentation, activity, "CONTINUOUS")
            device.findObject(UiSelector().text("Done")).click()
            awaitMode(instrumentation, activity, "PAGINATED")
            assertTrue(preferences.paginated)

            instrumentation.runOnMainSync { activity.finish() }
            activity = launch(instrumentation, context, file)
            awaitMode(instrumentation, activity, "PAGINATED")

            openDialog(device)
            device.findObject(UiSelector().text("Continuous")).click()
            device.findObject(UiSelector().text("Done")).click()
            awaitMode(instrumentation, activity, "CONTINUOUS")
            assertFalse(preferences.paginated)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    private fun launch(
        instrumentation: android.app.Instrumentation,
        context: android.content.Context,
        file: File,
    ): PdfReaderActivity = instrumentation.startActivitySync(
        Intent(context, PdfReaderActivity::class.java).setData(Uri.fromFile(file))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
    ) as PdfReaderActivity

    private fun openDialog(device: UiDevice) {
        device.findObject(UiSelector().description("More PDF options")).click()
        device.findObject(UiSelector().text("Reading mode")).click()
        assertTrue(device.findObject(UiSelector().text("Scroll vertically through pages.")).waitForExists(5_000))
    }

    private fun assertMode(
        instrumentation: android.app.Instrumentation,
        activity: PdfReaderActivity,
        expected: String,
    ) {
        instrumentation.runOnMainSync { assertEquals(expected, activity.readingModeForDiagnostics) }
    }

    private fun awaitMode(
        instrumentation: android.app.Instrumentation,
        activity: PdfReaderActivity,
        expected: String,
    ) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            instrumentation.runOnMainSync {
                ready = activity.readingModeForDiagnostics == expected && activity.modeReadyForDiagnostics
            }
            if (ready) return
            SystemClock.sleep(50)
        }
        assertMode(instrumentation, activity, expected)
    }
}
