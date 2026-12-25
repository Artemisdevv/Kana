package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.app.*
import com.artemis.ebookreader.feature.settings.SettingsPage
import org.junit.Assert.*
import org.junit.Test

class ArchiveStateTest {
    private val preview = RestorePreview(1, "test", Category.readingOnly, "digest", 80, 160, 320,
        2, 1, 1, 3, 4, 5, 0, 0, 1, emptyList(), emptyList(), choices = optIns, awaiting = 1)

    @Test fun settingsHierarchy() {
        assertNull(SettingsPage.Backup.parent)
        assertEquals(SettingsPage.Backup, SettingsPage.RestoreBackup.parent)
        assertEquals(SettingsPage.Backup, SettingsPage.CreateBackup.parent)
    }

    @Test fun presetsIncludePreferences() {
        assertEquals(Category.full, ExportChoice(true).categories)
        val data = ExportChoice(false)
        assertEquals(Category.full - Category.FILES, data.categories)
        assertEquals(Compression.BALANCED, data.compression)
        for (level in Compression.entries) {
            val choice = data.copy(compression = level)
            assertEquals(Category.readingOnly, choice.categories)
            assertEquals(level, choice.compression)
        }
    }

    @Test fun onlyReplacementRequiresAdditionalConfirmation() {
        val all = Panel.Preview(preview, Selection(preview.categories))
        assertFalse(all.needsConfirmation)
        assertEquals("Restore backup", all.actionLabel)
        val subset = all.copy(selection = Selection(setOf(Category.READER)))
        assertFalse(subset.needsConfirmation)
        assertEquals("Restore selected data", subset.actionLabel)
        assertTrue(subset.copy(selection = subset.selection.copy(replace = true)).needsConfirmation)
    }

    @Test fun rejectUnavailableEmptyAndUnverified() {
        assertTrue(runCatching { Selection(Category.full).options(preview) }.isFailure)
        assertTrue(runCatching { Selection(emptySet()).options(preview) }.isFailure)
        assertTrue(runCatching { Selection(preview.categories).options(preview.copy(verified = false)) }.isFailure)
    }

    @Test fun optInsAreIndividualAndCategoryScoped() {
        val base = Selection(preview.categories)
        assertTrue(base.options(preview).preferenceKeys!!.intersect(optIns).isEmpty())
        for (key in optIns) {
            val options = base.copy(opt = setOf(key)).options(preview)
            assertEquals(setOf(key), options.preferenceKeys!!.intersect(optIns))
        }
        assertTrue(Selection(setOf(Category.HISTORY), opt = optIns).options(preview).preferenceKeys!!.isEmpty())
        assertFalse(base.copy(opt = optIns).options(preview.copy(choices = emptySet())).preferenceKeys!!.any { it in optIns })
    }

    @Test fun confirmationChangesWithArchiveSelectionAndRevision() {
        val merge = Selection(preview.categories)
        val replace = merge.copy(replace = true)
        val options = replace.options(preview)
        assertNotEquals(options, merge.options(preview))
        assertNotEquals(options, replace.copy(categories = setOf(Category.PROGRESS)).options(preview))
        assertNotEquals(options, replace.options(preview.copy(manifestHash = "another")))
        assertNotEquals(options, replace.options(preview.copy(revision = "changed")))
        assertNotEquals(options, replace.copy(opt = optIns).options(preview))
    }

    @Test fun progressAndCommit() {
        val running = Panel.Running(Task.Restore, bytes = 50)
        assertNull(running.fraction)
        assertNull(running.copy(total = 0).fraction)
        assertNull(running.copy(total = 20).fraction)
        assertEquals(.5f, running.copy(total = 100).fraction)
        assertTrue(running.stop().stopping)
        val committed = running.copy(cancellable = false)
        assertEquals(committed, committed.stop())
        assertTrue("Safely finishing" in committed.description)
    }

    @Test fun partialDestinationIsNeverReportedAsSuccess() {
        for (cancelled in listOf(true, false)) {
            assertTrue("partial" in exportIssue(cancelled, false).detail)
            assertTrue("removed" in exportIssue(cancelled, true).detail)
        }
        assertNotEquals(exportIssue(true, true).title, exportIssue(false, true).title)
    }

    @Test fun startupDoesNotPromiseResumption() {
        assertNull(startupOutcome(Recovery.NONE, null))
        assertTrue("partial" in startupOutcome(Recovery.NONE, Task.Export.name)!!.detail)
        assertTrue("interrupted" in startupOutcome(Recovery.DISCARDED, Task.Restore.name)!!.title)
        assertTrue("recovered" in startupOutcome(Recovery.COMPLETED, Task.Restore.name)!!.title)
    }

    @Test fun missingAndCleanupWarnings() {
        val result = RestoreResult.Success(RestoreCounts(1, 1, 0, 0), preview, Recovery.NONE)
        assertTrue("reimport" in restored(result).detail)
        val clean = result.copy(preview = preview.copy(awaiting = 0, externalReferences = 0))
        assertEquals("Restore complete", restored(clean).title)
        assertTrue("warnings" in restored(clean.copy(cleanupPending = true)).title)
    }
}
