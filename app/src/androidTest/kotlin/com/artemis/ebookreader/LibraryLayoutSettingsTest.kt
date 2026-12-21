package com.artemis.ebookreader

import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.artemis.ebookreader.feature.library.FileTypeGroup
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.app.MainActivity
import com.artemis.ebookreader.data.library.Book
import com.artemis.ebookreader.data.library.BookFormat
import com.artemis.ebookreader.data.library.ImportedFile
import com.artemis.ebookreader.data.library.LibraryDatabase
import com.artemis.ebookreader.data.library.LibraryRepository
import com.artemis.ebookreader.data.preferences.BookDisplayName
import com.artemis.ebookreader.data.preferences.LibraryLayout
import com.artemis.ebookreader.data.preferences.LibraryLayoutSettings
import com.artemis.ebookreader.data.preferences.LibrarySortOrder
import com.artemis.ebookreader.data.preferences.LibraryViewMode
import com.artemis.ebookreader.feature.library.LibraryScreen
import com.artemis.ebookreader.feature.library.LibraryViewModel
import com.artemis.ebookreader.ui.theme.EBookReaderTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryLayoutSettingsTest {
    @Test
    fun fileTypesDefaultToAllAndPersistWithoutAllowingAnEmptySelection() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val epub = BookFormat.Epub
        val pdf = BookFormat.Pdf
        try {
            withSettings(file) { settings ->
                assertEquals(BookFormat.entries.toSet(), settings.organization.first { it != null }?.fileTypes)
                settings.setFileTypeIncluded(BookFormat.Mobi, false)
                settings.setFileTypeIncluded(BookFormat.Azw3, false)
                settings.setFileTypeIncluded(BookFormat.Fb2, false)
                settings.setSortOrder(LibrarySortOrder.Descending)
                settings.setFileTypeIncluded(epub, false)
                settings.setFileTypeIncluded(pdf, false)
                val preferences = settings.organization.first { it?.fileTypes == setOf(pdf) }
                assertEquals(LibrarySortOrder.Descending, preferences?.sortOrder)
            }
            withSettings(file) { settings ->
                assertEquals(setOf(pdf), settings.organization.first { it != null }?.fileTypes)
                settings.setFileTypeIncluded(epub, true)
                assertEquals(setOf(epub, pdf), settings.organization.first { it?.fileTypes?.size == 2 }?.fileTypes)
                val removeEpub = async { settings.setFileTypeIncluded(epub, false) }
                val removePdf = async { settings.setFileTypeIncluded(pdf, false) }
                removeEpub.await()
                removePdf.await()
            }
            withSettings(file) { settings ->
                assertEquals(1, settings.organization.first { it != null }?.fileTypes?.size)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun fileTypeRowsAdaptWithoutMovingWhenToggled() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        ) as MainActivity
        val scale = mutableStateOf(1f)
        val included = mutableStateOf(BookFormat.entries.toSet())
        val labels = listOf("EPUB", "PDF", "FB2", "MOBI", "AZW3")
        suspend fun bounds() = labels.map { awaitTitle(automation::getRootInActiveWindow, it) }
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.value)) {
                        EBookReaderTheme {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                FileTypeGroup(included.value) { format, checked ->
                                    included.value = if (checked) included.value + format else included.value - format
                                }
                            }
                        }
                    }
                }
            }
            val normal = bounds()
            assertEquals(listOf(3, 2), normal.groupingBy { it.top }.eachCount().values.toList())
            instrumentation.runOnMainSync { included.value = setOf(BookFormat.Pdf) }
            automation.waitForIdle(350, 5000)
            assertEquals(normal, bounds())
            instrumentation.runOnMainSync { scale.value = 1.8f }
            automation.waitForIdle(350, 5000)
            val large = withTimeout(5000) {
                var current = bounds()
                while (current.first().height() <= normal.first().height()) {
                    delay(80)
                    current = bounds()
                }
                current
            }
            assertTrue("Large label bounds: $large", large.map { it.top }.distinct().size >= 3)
            assertTrue(large.all { it.height() == large.first().height() && it.width() > 0 })
            assertTrue(large.zipWithNext().none { (a, b) -> Rect.intersects(a, b) })
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun defaultGridAndAllColumnCountsPersistAcrossListAndReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        try {
            withSettings(file) { settings ->
                assertEquals(LibraryLayout(LibraryViewMode.Grid, 3), settings.layout.value)
                for (columns in LibraryLayout.ColumnCounts) {
                    settings.setColumns(columns)
                    assertEquals(LibraryLayout(LibraryViewMode.Grid, columns), settings.layout.first { it.columns == columns })
                }
                settings.setMode(LibraryViewMode.List)
                assertEquals(6, settings.layout.first { it.mode == LibraryViewMode.List }.columns)
            }
            withSettings(file) { settings ->
                assertEquals(6, settings.layout.first { it.mode == LibraryViewMode.List }.columns)
                settings.setMode(LibraryViewMode.Grid)
                assertEquals(6, settings.layout.first { it.mode == LibraryViewMode.Grid }.columns)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun compactGridFitsFilenameFallbackAndKeepsCoverTappable() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.uiAutomation
        val database = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val files = File(context.cacheDir, UUID.randomUUID().toString())
        val filename = "A very long filename used when this EPUB does not provide a title.epub"
        val shortTitle = "Sea"
        try {
            val dao = database.libraryDao()
            for ((index, title) in listOf("", shortTitle).withIndex()) {
                val digest = index.toString().repeat(64)
                dao.addToLibrary(
                    ImportedFile(digest, "epub", 10, "PRESENT"),
                    Book("grid-$index", digest, title, "[]", null, null, null, filename, 0),
                )
            }
            withSettings(file) { settings ->
                settings.setDisplayName(BookDisplayName.BookTitle)
                val library = LibraryViewModel(LibraryRepository(context, dao, files), settings)
                val opened = AtomicReference<String>()
                val activity = instrumentation.startActivitySync(
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                ) as MainActivity
                try {
                    instrumentation.runOnMainSync {
                        activity.setContent {
                            EBookReaderTheme { LibraryScreen(library, LibraryLayout(columns = 6), 80.dp) { opened.set(it) } }
                        }
                    }
                    val longBounds = awaitTitle(automation::getRootInActiveWindow, filename.removeSuffix(".epub"))
                    val shortBounds = awaitTitle(automation::getRootInActiveWindow, shortTitle)
                    assertEquals(shortBounds.top, longBounds.top)
                    assertEquals(shortBounds.height(), longBounds.height())
                    assertTrue(longBounds.right <= shortBounds.left || shortBounds.right <= longBounds.left)

                    val density = activity.resources.displayMetrics.density
                    assertTrue(longBounds.height() in (25 * density).toInt()..(40 * density).toInt())
                    val coverX = longBounds.centerX()
                    val coverY = longBounds.top - (longBounds.width() * 0.75f + 5 * density).toInt()
                    // Accessibility exposes the labels before the animated grid has finished drawing.
                    withTimeout(5_000) {
                        var coverDrawn: Boolean
                        do {
                            val screenshot = checkNotNull(automation.takeScreenshot())
                            coverDrawn = try {
                                val background = screenshot.getPixel(coverX - longBounds.width() / 3, coverY)
                                (-8..8).any { dx ->
                                    (-8..8).any { dy -> screenshot.getPixel(coverX + dx, coverY + dy) != background }
                                }
                            } finally {
                                screenshot.recycle()
                            }
                            if (!coverDrawn) delay(80)
                        } while (!coverDrawn)
                    }
                    automation.executeShellCommand("input tap $coverX $coverY").close()
                    withTimeout(5_000) { while (opened.get() == null) delay(80) }
                    assertEquals("grid-0", opened.get())
                } finally {
                    instrumentation.runOnMainSync { activity.finish() }
                }
            }
        } finally {
            database.close()
            file.delete()
        }
    }

    private suspend fun awaitTitle(root: () -> AccessibilityNodeInfo?, title: String): Rect = withTimeout(5_000) {
        var node = root()?.findTitle(title)
        while (node == null) {
            delay(80)
            node = root()?.findTitle(title)
        }
        Rect().also(node::getBoundsInScreen)
    }

    private fun AccessibilityNodeInfo.findTitle(title: String): AccessibilityNodeInfo? {
        if (text?.toString() == title) return this
        for (index in 0 until childCount) {
            getChild(index)?.findTitle(title)?.let { return it }
        }
        return null
    }

    private suspend fun withSettings(file: File, block: suspend (LibraryLayoutSettings) -> Unit) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            withTimeout(30_000) { block(LibraryLayoutSettings(store, scope)) }
        } finally {
            job.cancelAndJoin()
        }
    }
}
