package com.artemis.ebookreader

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.toArgb
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.preferences.AppAppearance
import com.artemis.ebookreader.data.preferences.AppAppearanceMode
import com.artemis.ebookreader.data.preferences.AppColorTheme
import com.artemis.ebookreader.data.preferences.readerAppearanceStore
import com.artemis.ebookreader.pdf.reader.PdfReaderActivity
import com.artemis.ebookreader.pdf.reader.PdfReaderPreferences
import com.artemis.ebookreader.ui.theme.fixedAppColors
import com.artemis.ebookreader.ui.theme.withAmoledSurfaces
import com.artemis.ebookreader.pdf.R as PdfR
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfAppearanceTest {
    private val pdfClient = PdfClientMappings()
    @Test
    fun pdfChromeFollowsKanaAppearanceWithoutRecoloringThePage() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val settings = (context.applicationContext as EBookReaderApplication).appAppearance
        val pdfPreferences = PdfReaderPreferences(context)
        val fullscreen = pdfPreferences.fullscreen
        runBlocking { context.readerAppearanceStore.data.first() }
        instrumentation.waitForIdleSync()
        val original = settings.appearance.value
        val file = File.createTempFile("pdf-appearance", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            val page = document.startPage(PdfDocument.PageInfo.Builder(600, 700, 1).create())
            page.canvas.drawColor(Color.MAGENTA)
            document.finishPage(page)
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }

        fun setAppearance(appearance: AppAppearance) = runBlocking {
            settings.setMode(appearance.mode)
            settings.setColorTheme(appearance.colorTheme)
            settings.setAmoledBlack(appearance.amoledBlack)
            withTimeout(5_000) { settings.appearance.first { it == appearance } }
        }

        fun assertColors(toolbarColor: Int, landscape: Boolean = false, searchFieldColor: Int? = null): Rect {
            val end = SystemClock.uptimeMillis() + 5_000
            var observed = "viewport unavailable"
            do {
                val root = instrumentation.uiAutomation.rootInActiveWindow
                val viewport = root?.findDescription("PDF document pages")
                if (viewport != null) {
                    val bounds = Rect().also(viewport::getBoundsInScreen)
                    if (landscape && bounds.width() <= bounds.height()) {
                        SystemClock.sleep(50)
                        continue
                    }
                    val screenshot = instrumentation.uiAutomation.takeScreenshot()
                    if (screenshot != null) {
                        try {
                            val toolbar = screenshot.getPixel(bounds.left + 4, bounds.top - 12)
                            val page = screenshot.getPixel(bounds.centerX(), bounds.top + bounds.height() / 4)
                            val field = if (searchFieldColor == null) null else root
                                .findDescription(context.getString(PdfR.string.pdf_search_field))
                                ?.let { Rect().also(it::getBoundsInScreen) }
                            val fieldColor = field?.let { screenshot.getPixel(it.centerX(), it.top + 8) }
                            if (toolbar == toolbarColor && page == Color.MAGENTA && fieldColor == searchFieldColor) {
                                if (field != null) assertTrue(field.bottom < bounds.top)
                                return bounds
                            }
                            observed = "viewport $bounds, toolbar ${Integer.toHexString(toolbar)}, " +
                                "page ${Integer.toHexString(page)}, search field $field, color $fieldColor"
                        } finally {
                            screenshot.recycle()
                        }
                    }
                }
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < end)
            val orientation = if (landscape) " in landscape" else ""
            error("Expected toolbar color ${Integer.toHexString(toolbarColor)} and original magenta PDF pixels$orientation. Observed $observed")
        }

        pdfPreferences.fullscreen = false
        val activity = instrumentation.startActivitySync(
            Intent(context, PdfReaderActivity::class.java)
                .setData(Uri.fromFile(file))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as PdfReaderActivity
        try {
            for (theme in AppColorTheme.entries.filterNot { it == AppColorTheme.MaterialYou }) {
                for (mode in listOf(AppAppearanceMode.Light, AppAppearanceMode.Dark)) {
                    setAppearance(AppAppearance(mode, theme))
                    assertColors(fixedAppColors(theme, dark = mode == AppAppearanceMode.Dark).surface.toArgb())
                }
            }
            val theme = AppColorTheme.Lavender
            setAppearance(AppAppearance(AppAppearanceMode.Dark, theme, amoledBlack = true))
            assertColors(fixedAppColors(theme, dark = true).withAmoledSurfaces().surface.toArgb())

            setAppearance(AppAppearance())
            val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            val systemColors = when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> fixedAppColors(AppColorTheme.MaterialYou, dark)
                dark -> dynamicDarkColorScheme(context)
                else -> dynamicLightColorScheme(context)
            }
            assertColors(systemColors.surface.toArgb())
            instrumentation.runOnMainSync {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            val viewport = assertColors(systemColors.surface.toArgb(), landscape = true)
            pdfClient.verify()
            val automation = instrumentation.uiAutomation
            // A landscape frame can be visible while the rotation animation
            // still intercepts touches. Wait for the accessibility events to settle.
            automation.waitForIdle(500, 5_000)
            instrumentation.waitForIdleSync()
            val x = viewport.centerX()
            val quarter = viewport.height() / 4
            val swipe = automation.executeShellCommand(
                "input swipe $x ${viewport.bottom - quarter} $x ${viewport.top + quarter} 250",
            )
            android.os.ParcelFileDescriptor.AutoCloseInputStream(swipe).use { check(it.read() == -1) }
            val description = context.getString(PdfR.string.pdf_go_to_top)
            val end = SystemClock.uptimeMillis() + 5_000
            var button = automation.rootInActiveWindow?.findDescription(description)
            while (button == null && SystemClock.uptimeMillis() < end) {
                SystemClock.sleep(50)
                button = automation.rootInActiveWindow?.findDescription(description)
            }
            val target = Rect().also(requireNotNull(button) { "Go to top did not appear in landscape" }::getBoundsInScreen)
            assertTrue(abs(target.centerX() - x) <= 1)
            assertTrue(target.bottom < viewport.bottom)

            val search = requireNotNull(
                automation.rootInActiveWindow?.findDescription(context.getString(PdfR.string.pdf_search_document)),
            )
            val searchAction = generateSequence(search) { it.parent }.first { it.isClickable }
            assertTrue(searchAction.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            assertColors(
                systemColors.surface.toArgb(), landscape = true,
                searchFieldColor = systemColors.surfaceContainerHigh.toArgb(),
            )
            val amoled = fixedAppColors(theme, dark = true).withAmoledSurfaces()
            setAppearance(AppAppearance(AppAppearanceMode.Dark, theme, amoledBlack = true))
            assertColors(
                amoled.surface.toArgb(), landscape = true,
                searchFieldColor = amoled.surfaceContainerHigh.toArgb(),
            )
            val light = fixedAppColors(AppColorTheme.Ocean, dark = false)
            setAppearance(AppAppearance(AppAppearanceMode.Light, AppColorTheme.Ocean))
            assertColors(
                light.surface.toArgb(), landscape = true,
                searchFieldColor = light.surfaceContainerHigh.toArgb(),
            )
        } finally {
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<PdfReaderActivity>().forEach { it.finish() }
                if (!activity.isFinishing && !activity.isDestroyed) activity.finish()
            }
            setAppearance(original)
            pdfPreferences.fullscreen = fullscreen
            file.delete()
        }
    }

    private fun AccessibilityNodeInfo.findDescription(description: String): AccessibilityNodeInfo? {
        if (contentDescription == description) return this
        for (index in 0 until childCount) {
            getChild(index)?.findDescription(description)?.let { return it }
        }
        return null
    }
}
