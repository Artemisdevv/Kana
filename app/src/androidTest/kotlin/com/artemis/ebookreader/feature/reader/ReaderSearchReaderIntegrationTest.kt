package com.artemis.ebookreader.feature.reader

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.MutableState
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.R
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.library.ImportResult
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.ExperimentalReadiumApi

@OptIn(ExperimentalReadiumApi::class)
class ReaderSearchReaderIntegrationTest {
    @Test fun readerGeometryAndLocatorRemainStableDuringSheetTransitions() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as EBookReaderApplication
        val fixture = File(app.filesDir, "pagination-validation/rtl.epub")
        assumeTrue("Optional staged EPUB fixture is unavailable", fixture.isFile)
        val source = "browser-sheet-${UUID.randomUUID()}.epub"
        val result = app.library.importBook(source) { fixture.inputStream() }
        assumeTrue("Fixture is already imported; existing library entries are not modified", result == ImportResult.Added)
        val book = withTimeout(10_000) { app.library.library.first { list -> list.any { it.book.sourceName == source } }.single { it.book.sourceName == source }.book }
        var activity: ReaderActivity? = null
        fun <T> onMain(block: () -> T): T {
            val value = AtomicReference<T>()
            instrumentation.runOnMainSync { value.set(block()) }
            return value.get()
        }
        suspend fun tap(label: String) {
            var node: AccessibilityNodeInfo? = null
            withTimeout(10_000) {
                while (node == null) { node = instrumentation.uiAutomation.rootInActiveWindow.findControl(label); if (node == null) delay(50) }
            }
            val rect = Rect().also { checkNotNull(node).getBoundsInScreen(it) }
            instrumentation.uiAutomation.executeShellCommand("input tap ${rect.centerX()} ${rect.centerY()}").close()
        }
        try {
            activity = instrumentation.startActivitySync(ReaderActivity.intent(app, book.bookId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ReaderActivity
            val reader = activity
            var navigator: EpubNavigatorFragment? = null
            withTimeout(30_000) {
                while (navigator == null) {
                    navigator = onMain { (reader.supportFragmentManager.findFragmentByTag("epub") as? EpubNavigatorFragment)?.takeIf { (it.view?.width ?: 0) > 0 } }
                    if (navigator == null) delay(100)
                }
            }
            delay(1500)
            val nav = checkNotNull(navigator)
            val before = onMain { nav.currentLocator.value }
            val geometry = onMain { reader.findViewById<android.view.View>(R.id.publication_container).let { it.width to it.height } }
            val snapshot = onMain { reader.paginationEngine.snapshot() }
            onMain {
                val field = ReaderActivity::class.java.getDeclaredField("searchSelection\$delegate").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                (field.get(reader) as MutableState<String?>).value = "reader test"
            }
            tap("Expand browser")
            delay(400)
            tap("Collapse browser")
            delay(400)
            tap("Close search")
            delay(500)
            assertEquals(geometry, onMain { reader.findViewById<android.view.View>(R.id.publication_container).let { it.width to it.height } })
            assertEquals(before, onMain { nav.currentLocator.value })
            val after = onMain { reader.paginationEngine.snapshot() }
            instrumentation.sendStatus(0, Bundle().apply { putString("reader_stability", "viewport=$geometry before=$snapshot after=$after") })
            if (snapshot?.total != null) assertEquals(snapshot.total, after?.total)
            if (snapshot?.running == true && after != null) assertTrue(after.running || after.total != null)
            if (after != null) {
                var completed: PaginationEngine.Snapshot? = after
                withTimeout(30_000) {
                    while (completed?.total == null) { delay(100); completed = onMain { reader.paginationEngine.snapshot() } }
                }
                val pageTotal = checkNotNull(completed?.total)
                onMain {
                    val field = ReaderActivity::class.java.getDeclaredField("searchSelection\$delegate").apply { isAccessible = true }
                    @Suppress("UNCHECKED_CAST")
                    (field.get(reader) as MutableState<String?>).value = "reader test"
                }
                tap("Expand browser")
                delay(400)
                tap("Collapse browser")
                delay(400)
                tap("Close search")
                delay(300)
                assertEquals(pageTotal, onMain { reader.paginationEngine.snapshot()?.total })
                assertEquals(geometry, onMain { reader.findViewById<android.view.View>(R.id.publication_container).let { it.width to it.height } })
                assertEquals(before, onMain { nav.currentLocator.value })
                instrumentation.sendStatus(0, Bundle().apply { putString("reader_completed_pages", pageTotal.toString()) })
            }
        } finally {
            activity?.let { instrumentation.runOnMainSync { it.finish() } }
            app.library.deleteBook(book.bookId)
        }
    }
}

private fun AccessibilityNodeInfo?.findControl(label: String): AccessibilityNodeInfo? {
    if (this == null) return null
    if (contentDescription?.toString() == label) return this
    for (i in 0 until childCount) getChild(i).findControl(label)?.let { return it }
    return null
}
