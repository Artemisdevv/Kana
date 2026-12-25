package com.artemis.ebookreader

import android.content.Intent
import android.os.SystemClock
import android.graphics.Rect
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.artemis.ebookreader.app.*
import androidx.room.Room
import com.artemis.ebookreader.data.backup.BackupDestination
import com.artemis.ebookreader.data.backup.BackupInput
import com.artemis.ebookreader.data.backup.BackupResult
import com.artemis.ebookreader.data.backup.Category
import com.artemis.ebookreader.data.backup.fingerprint
import com.artemis.ebookreader.data.library.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

// Run on a clean test profile. Uses the existing instrumentation runner and real accessibility tree.
class ArchiveSettingsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as EBookReaderApplication
    private val automation by lazy { instrumentation.uiAutomation }

    private fun AccessibilityNodeInfo.tree(): Sequence<AccessibilityNodeInfo> = sequence {
        yield(this@tree)
        for (i in 0 until childCount) getChild(i)?.let { yieldAll(it.tree()) }
    }

    private fun find(label: String, clickable: Boolean = false): AccessibilityNodeInfo {
        repeat(60) { attempt ->
            // Expanding a section can change the scroll range without refreshing cached actions.
            if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
            val nodes = automation.rootInActiveWindow?.tree()?.toList().orEmpty()
            for (node in nodes) {
                if (!node.isVisibleToUser || (node.text?.toString()?.lines()?.contains(label) != true &&
                        node.contentDescription?.toString() != label)) continue
                if (!clickable) return node
                // The page title can still match while the row is transitioning back in.
                generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isVisibleToUser }
                    ?.let { return it }
            }
            if (attempt % 6 == 5) {
                val scrolls = nodes.filter { it.isVisibleToUser && it.isScrollable &&
                    it.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD) }
                val pane = scrolls.firstOrNull { node -> node.tree().any {
                    it.text?.toString() in setOf("Preferences", "Data & storage", "General")
                } } ?: scrolls.firstOrNull()
                pane?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            SystemClock.sleep(125)
        }
        error("No accessible node for $label")
    }

    private fun control(label: String) = find(label, clickable = true)

    private fun tap(label: String) {
        val bounds = Rect().also(control(label)::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(automation.injectInputEvent(event, true))
            } finally { event.recycle() }
        }
        automation.waitForIdle(350, 5000)
    }

    private fun assertSelected(label: String) {
        repeat(40) {
            if (generateSequence(find(label)) { it.parent }.any {
                    it.refresh() && (it.isSelected || it.isChecked)
                }) return
            SystemClock.sleep(100)
        }
        fail("Selection not exposed for $label")
    }

    private fun click(label: String) {
        val target = control(label)
        assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        automation.waitForIdle(250, 4000)
    }

    private fun launch(action: String? = null) {
        app.startActivity(Intent(app, MainActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    @Test fun settingsAndRecreation() {
        launch()
        instrumentation.waitForIdleSync()
        find("Settings")
        automation.waitForIdle(500, 5000)
        tap("Settings")
        assertSelected("Settings")
        click(instrumentation.targetContext.getString(com.artemis.ebookreader.R.string.settings_backup))
        click("Create backup")
        assertSelected("Full backup")
        tap("Reading data only")
        assertSelected("Reading data only")
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().single().recreate()
        }
        automation.waitForIdle(500, 5000)
        assertSelected("Reading data only")
        click("Show compression options")
        click("Maximum")
        // The summary also reads Maximum after selection. Check the radio row.
        assertSelected("Slower. Already compressed EPUBs and PDFs may shrink very little.")
        assertTrue(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        click("Create backup")
        assertSelected("Full backup")
        assertTrue(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        find("Restore backup")
        assertTrue(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        find("Data & storage")
        find("Backup & restore")
    }

    @Test fun pickerCancellationAndInvalidResults() {
        runBlocking { withTimeout(15000) { app.awaitLibrary() } }
        instrumentation.runOnMainSync {
            val controller = app.archives
            check(controller.panel.value == Panel.Home)
            controller.picked(true, null)
            assertEquals(Panel.Home, controller.panel.value)
            controller.picked(false, null, ExportChoice(true))
            assertTrue(controller.panel.value is Panel.Result)
            controller.dismiss()
            controller.picked(false, android.net.Uri.parse("file:///invalid"))
            assertTrue(controller.panel.value is Panel.Result)
            controller.dismiss()
        }
    }

    @Test fun completeReplacementListDistinguishesDuplicateTitles() = runBlocking {
        withTimeout(15000) { app.awaitLibrary() }
        val name = "review-${UUID.randomUUID()}.db"
        val root = File(app.cacheDir, name).apply { check(mkdirs()) }
        val db = Room.databaseBuilder(app, LibraryDatabase::class.java, name).build()
        val controller = app.archives
        val selection = Selection(setOf(Category.HISTORY), replace = true)
        val preview = try {
            val dao = db.libraryDao()
            val library = LibraryRepository(app, dao, root, db)
            repeat(37) { index ->
                val id = "book-$index"
                val digest = id.fingerprint()
                dao.addToLibrary(ImportedFile(digest, "epub", 1024, "MISSING"),
                    Book(id, digest, "Shared title", """["Author $index"]""", null, null, null, "$id.epub", 123))
                dao.insertReadingState(ReadingState(id, 100))
            }
            val file = File(root, "history.kanabk")
            val destination = object : BackupDestination {
                override fun open() = file.outputStream()
                override fun remove() = file.delete()
            }
            check(library.backupOperation().run(destination, selection.categories) is BackupResult.Success)
            library.restoreOperation().inspect(BackupInput { file.inputStream() }, selection.categories, replace = true)
        } finally {
            db.close()
            app.deleteDatabase(name)
            root.deleteRecursively()
        }
        assertEquals(37, preview.targets.map { it.bookId }.distinct().size)
        val reviewed = Panel.Preview(preview, selection, selection.options(preview))
        check(controller.panel.compareAndSet(Panel.Home, reviewed))
        try {
            launch(ArchiveService.OPEN)
            find("Confirm restoration")
            click("Affected existing books")
            find("1. Shared title")
            val seen = mutableSetOf<String>()
            for (attempt in 0..45) {
                if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
                val nodes = automation.rootInActiveWindow?.tree()?.filter { it.isVisibleToUser }?.toList().orEmpty()
                val labels = nodes.mapNotNull { it.text?.toString() }
                for (book in preview.targets) {
                    if (labels.any { it.contains(book.authorLine + " ") && it.contains(book.sourceName!!) &&
                            it.contains(book.assetSha256.take(12)) }) seen.add(book.bookId)
                }
                if (seen.size == 37) break
                // Overlap pages so even a partially visible detail can be checked in full.
                val top = Rect().also(find("Affected existing books (37)")::getBoundsInScreen).bottom
                val bottom = Rect().also(find("Close list")::getBoundsInScreen).top
                val x = Rect().also(find("Affected existing books (37)")::getBoundsInScreen).exactCenterX()
                val down = SystemClock.uptimeMillis()
                for (step in 0..24) {
                    val action = when (step) {
                        0 -> MotionEvent.ACTION_DOWN
                        24 -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val y = top + (bottom - top) * (.75f - step.coerceAtMost(18) / 36f)
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    try {
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        assertTrue(automation.injectInputEvent(event, true))
                    } finally { event.recycle() }
                    SystemClock.sleep(16)
                }
                automation.waitForIdle(300, 4000)
            }
            assertEquals(preview.targets.map { it.bookId }.toSet(), seen)
            find("37. Shared title")
            click("Close list")
            find("Detached PDF history is replaced. Linked local PDFs are kept.")
            assertSame(reviewed, controller.panel.value)
            assertNotNull(reviewed.reviewed?.reviewedRevision)
            assertEquals(preview.manifestHash, reviewed.reviewed?.confirmedManifest)
        } finally {
            controller.panel.compareAndSet(reviewed, Panel.Home)
        }
        Unit
    }

    @Test fun notificationReturnAndBusyGuard() {
        runBlocking { withTimeout(15000) { app.awaitLibrary() } }
        val running = Panel.Running(Task.Restore, cancellable = false)
        val archives = app.archives
        check(archives.panel.compareAndSet(Panel.Home, running))
        try {
            launch(ArchiveService.OPEN)
            find("Restoring backup")
            instrumentation.runOnMainSync {
                archives.start(Request(Task.Inspect, android.net.Uri.EMPTY))
                archives.cancel()
                archives.dismiss()
            }
            assertEquals(running, archives.panel.value)
            click("Run in background")
            assertEquals(running, archives.panel.value)
        } finally {
            archives.panel.value = Panel.Home
        }
    }
}
