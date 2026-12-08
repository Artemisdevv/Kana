package com.artemis.ebookreader

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.data.preferences.AppAppearance
import com.artemis.ebookreader.data.preferences.AppAppearanceMode
import com.artemis.ebookreader.data.preferences.AppColorTheme
import com.artemis.ebookreader.data.preferences.readerAppearanceStore
import com.artemis.ebookreader.data.storage.copyAndHash
import com.artemis.ebookreader.pdf.reader.PdfReaderActivity
import com.artemis.ebookreader.pdf.reader.PdfReaderPreferences
import com.artemis.ebookreader.ui.theme.fixedAppColors
import com.artemis.ebookreader.ui.theme.withAmoledSurfaces
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfOverflowMenuTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as EBookReaderApplication
    private val automation by lazy { instrumentation.uiAutomation }
    private val preferences = PdfReaderPreferences(app)
    private val openReaders = mutableListOf<PdfReaderActivity>()

    @Test
    fun menuUsesKanaSurfaceColors() {
        val settings = app.appAppearance
        runBlocking { app.readerAppearanceStore.data.first() }
        instrumentation.waitForIdleSync()
        val originalAppearance = settings.appearance.value
        val originalFullscreen = preferences.fullscreen
        val fixture = File.createTempFile("pdf-menu-theme-", ".pdf", app.cacheDir)
        writeFixture(fixture)

        fun applyAppearance(appearance: AppAppearance) = runBlocking {
            settings.setMode(appearance.mode)
            settings.setColorTheme(appearance.colorTheme)
            settings.setAmoledBlack(appearance.amoledBlack)
            withTimeout(5_000) { settings.appearance.first { it == appearance } }
        }

        try {
            preferences.fullscreen = false
            val reader = open(Intent(app, PdfReaderActivity::class.java).setData(Uri.fromFile(fixture)))
            openMenu()
            val appearances = AppColorTheme.entries.flatMap { theme ->
                listOf(AppAppearance(AppAppearanceMode.Light, theme), AppAppearance(AppAppearanceMode.Dark, theme))
            } + AppAppearance(AppAppearanceMode.Dark, AppColorTheme.Graphite, amoledBlack = true)
            for (appearance in appearances) {
                applyAppearance(appearance)
                val dark = appearance.mode == AppAppearanceMode.Dark
                val colors = if (appearance.colorTheme == AppColorTheme.MaterialYou && Build.VERSION.SDK_INT >= 31) {
                    if (dark) dynamicDarkColorScheme(app) else dynamicLightColorScheme(app)
                } else {
                    fixedAppColors(appearance.colorTheme, dark)
                }
                val scheme = if (appearance.amoledBlack) colors.withAmoledSurfaces() else colors
                await("$appearance rounded menu surfaces") {
                    val row = find("Go to page")?.let { bounds(clickable(it)) } ?: return@await false
                    val next = find("Reading mode")?.let { bounds(clickable(it)) } ?: return@await false
                    if (row.bottom >= next.top) return@await false
                    val screenshot = automation.takeScreenshot() ?: return@await false
                    try {
                        val rowColor = scheme.surfaceContainerHigh.toArgb()
                        val containerColor = scheme.surfaceContainer.toArgb()
                        screenshot.getPixel(row.right - 8, row.centerY()) == rowColor &&
                            screenshot.getPixel(row.left + 1, row.top + 1) == containerColor &&
                            screenshot.getPixel(row.centerX(), (row.bottom + next.top) / 2) == containerColor
                    } finally {
                        screenshot.recycle()
                    }
                }
            }
            back()
            description("More PDF options")
            instrumentation.runOnMainSync { reader.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await("landscape reader") {
                find("PDF document pages", description = true)?.let { bounds(it).width() > bounds(it).height() } == true
            }
            openMenu()
            assertOrder("Go to page", "Reading mode", "Fullscreen", "Snap to fit width", "Keep screen awake", "Share")
            back()
            description("More PDF options")
        } finally {
            instrumentation.runOnMainSync {
                readerActivities().forEach { it.finish() }
                openReaders.forEach { it.finish() }
            }
            preferences.fullscreen = originalFullscreen
            applyAppearance(originalAppearance)
            fixture.delete()
        }
    }

    private fun readerActivities() =
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<PdfReaderActivity>()

    @Test
    fun menuTracksPreferencesAndLibraryMembership() {
        val original = listOf(preferences.paginated, preferences.fullscreen, preferences.snapToFitWidth, preferences.keepAwake)
        val fixture = File.createTempFile("pdf-menu-", ".pdf", File(app.cacheDir, "pdf-shares").apply { mkdirs() })
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.pdf-share", fixture)
        writeFixture(fixture)
        val digest = fixture.inputStream().use { copyAndHash(it).sha256 }
        try {
            preferences.paginated = false
            preferences.fullscreen = false
            preferences.snapToFitWidth = true
            preferences.keepAwake = false
            val external = open(Intent(app, PdfReaderActivity::class.java).setAction(Intent.ACTION_VIEW).setData(uri))
            val anchor = bounds(description("More PDF options"))
            openMenu()
            assertOrder("Go to page", "Reading mode", "Fullscreen", "Snap to fit width", "Keep screen awake", "Share", "Add to library")
            text("Continuous")
            assertChecked("Fullscreen", false)
            assertChecked("Snap to fit width", true)
            assertChecked("Keep screen awake", false)
            val menu = bounds(clickable(text("Go to page")))
            assertTrue(menu.right >= anchor.centerX())

            click(text("Snap to fit width"))
            assertChecked("Snap to fit width", false)
            assertFalse(preferences.snapToFitWidth)
            click(text("Keep screen awake"))
            assertChecked("Keep screen awake", true)
            assertTrue(preferences.keepAwake)
            instrumentation.runOnMainSync {
                assertTrue(external.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
            }
            click(text("Go to page"))
            text("Page number")
            click(text("Cancel"))
            openMenu()
            click(text("Reading mode"))
            click(text("Paginated"))
            assertFalse(preferences.paginated)
            click(text("Done"))
            openMenu()
            text("Paginated")
            assertTrue(preferences.paginated)
            click(text("Reading mode"))
            click(text("Continuous"))
            back()
            description("More PDF options")
            assertTrue(preferences.paginated)
            await("overflow to close") { find("Snap to fit width") == null }

            val viewport = bounds(description("PDF document pages"))
            openMenu()
            click(text("Fullscreen"))
            await("fullscreen") { preferences.fullscreen && find("More PDF options") == null }
            tap(viewport.centerX(), viewport.centerY())
            openMenu()
            assertChecked("Fullscreen", true)
            click(text("Fullscreen"))
            description("More PDF options")
            assertFalse(preferences.fullscreen)

            openMenu()
            click(text("Share"))
            await("Android sharesheet") { automation.rootInActiveWindow?.packageName?.toString() in setOf("android", "com.android.intentresolver") }
            back()
            openMenu()
            click(text("Add to library"))
            await("PDF to be added") { runBlocking { app.isPdfInLibrary(uri) } }
            instrumentation.runOnMainSync { external.finish() }

            val imported = runBlocking { app.library.importDocument(uri, requirePdf = true) }
            assertEquals(ImportResult.Duplicate, imported.result)
            val (libraryUri, title) = runBlocking { app.library.importedPdf(imported.book.bookId) }
            val library = open(PdfReaderActivity.libraryIntent(app, imported.book.bookId, libraryUri, title))
            openMenu()
            assertOrder("Go to page", "Reading mode", "Fullscreen", "Snap to fit width", "Keep screen awake", "Share")
            assertTrue(find("Add to library") == null)
            text("Paginated")
            assertChecked("Snap to fit width", false)
            assertChecked("Keep screen awake", true)
            instrumentation.runOnMainSync { library.finish() }

            open(Intent(app, PdfReaderActivity::class.java).setAction(Intent.ACTION_VIEW).setData(uri))
            openMenu()
            text("Share")
            SystemClock.sleep(500)
            assertTrue(find("Add to library") == null)
        } finally {
            instrumentation.runOnMainSync { openReaders.forEach { it.finish() } }
            preferences.paginated = original[0]
            preferences.fullscreen = original[1]
            preferences.snapToFitWidth = original[2]
            preferences.keepAwake = original[3]
            runBlocking {
                app.library.library.first().firstOrNull { it.book.assetSha256 == digest }
                    ?.let { app.library.deleteBook(it.book.bookId) }
            }
            fixture.delete()
        }
    }

    private fun open(intent: Intent): PdfReaderActivity {
        val activity = instrumentation.startActivitySync(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PdfReaderActivity
        openReaders += activity
        description("PDF document pages")
        return activity
    }

    private fun writeFixture(file: File) {
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(300, 400, 1).create())
            page.canvas.drawColor(file.name.hashCode() or 0xff000000.toInt())
            pdf.finishPage(page)
            file.outputStream().use(pdf::writeTo)
        } finally {
            pdf.close()
        }
    }

    private fun openMenu() = click(description("More PDF options"))

    private fun assertOrder(vararg labels: String) {
        var rows = emptyList<Rect>()
        await("menu rows to be ordered and aligned", details = { labels.zip(rows).toString() }) {
            rows = labels.mapNotNull { label -> find(label)?.let { bounds(clickable(it)) } }
            rows.size == labels.size &&
                rows.zipWithNext().all { (first, second) -> first.bottom <= second.top } &&
                rows.all { it.left == rows.first().left && it.right == rows.first().right }
        }
    }

    private fun assertChecked(label: String, checked: Boolean) {
        val row = clickable(text(label))
        assertTrue(label, row.isCheckable)
        await("$label to be ${if (checked) "checked" else "unchecked"}") {
            find(label)?.let { clickable(it).isChecked == checked } == true
        }
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
    private fun clickable(node: AccessibilityNodeInfo) = generateSequence(node) { it.parent }.first { it.isClickable }
    private fun click(node: AccessibilityNodeInfo) {
        assertTrue(clickable(node).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun back() {
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input keyevent KEYCODE_BACK"))
            .use { it.readBytes() }
    }

    private fun tap(x: Int, y: Int) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun text(label: String) = node(label)
    private fun description(label: String) = node(label, description = true)
    private fun node(label: String, description: Boolean = false): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = null
        await(label) { find(label, description).also { node = it } != null }
        return requireNotNull(node)
    }

    private fun find(label: String, description: Boolean = false): AccessibilityNodeInfo? =
        automation.rootInActiveWindow?.find(label, description)

    private fun AccessibilityNodeInfo.find(label: String, description: Boolean): AccessibilityNodeInfo? {
        val value = if (description) contentDescription else text
        if (value?.toString()?.removePrefix("✓  ")?.split(", ", "\n")?.contains(label) == true) return this
        return (0 until childCount).firstNotNullOfOrNull { getChild(it)?.find(label, description) }
    }

    private fun await(label: String, details: () -> String = { "" }, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            if (condition()) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        val observed = details()
        error(if (observed.isEmpty()) "Timed out waiting for $label" else "Timed out waiting for $label. Observed $observed")
    }
}
