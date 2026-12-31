package com.artemis.ebookreader.app

import com.artemis.ebookreader.data.backup.Recovery
import com.artemis.ebookreader.data.library.ImportSummary
import com.artemis.ebookreader.feature.library.FolderResult
import org.junit.Assert.*
import org.junit.Test

class OnboardingStateTest {
    @Test fun onlyNewInstallWithoutPriorDataStartsSetup() {
        assertEquals(SetupStep.Welcome, initialSetup(null, 100, 100, false))
        assertEquals(SetupStep.Done, initialSetup(null, 100, 101, false))
        assertEquals(SetupStep.Done, initialSetup(null, 100, 100, true))
        assertEquals(SetupStep.Done, initialSetup(null, 0, 0, false))
    }

    @Test fun persistedStepSurvivesImportedBooksAndCompletionIsTerminal() {
        assertEquals(SetupStep.Personalize, initialSetup("Personalize", 100, 100, true))
        assertEquals(SetupStep.Done, initialSetup("Done", 100, 100, false))
        assertEquals(SetupStep.Done, initialSetup("unknown", 100, 100, false))
        assertEquals(SetupStep.Done, SetupStep.Done.next)
    }

    @Test fun skipPathNeedsNeitherBackupNorFolder() {
        assertNull(SetupStep.Welcome.previous)
        assertEquals(SetupStep.Restore, SetupStep.Welcome.next)
        assertEquals(SetupStep.Books, SetupStep.Restore.next)
        assertEquals(SetupStep.Personalize, SetupStep.Books.next)
        assertEquals(SetupStep.Ready, SetupStep.Personalize.next)
        assertEquals(SetupStep.Done, SetupStep.Ready.next)
        assertEquals(SetupStep.Restore, SetupStep.Books.previous)
    }

    @Test fun interruptedVerificationDoesNotCompleteSetup() {
        for (outcome in Recovery.entries) {
            assertEquals(outcome == Recovery.COMPLETED, restoredSetup(SetupStep.Restore, outcome, false))
        }
        assertTrue(restoredSetup(SetupStep.Restore, Recovery.NONE, true))
        assertTrue(restoredSetup(SetupStep.Restore, Recovery.DISCARDED, true))
        assertFalse(restoredSetup(SetupStep.Done, Recovery.COMPLETED, true))
    }

    @Test fun backgroundRestoreLeavesOnboardingForHome() {
        assertEquals(SetupStep.Done, SetupStep.Restore.afterRestoreInBackground())
        assertEquals(SetupStep.Books, SetupStep.Books.afterRestoreInBackground())
    }

    @Test fun onlyDismissedNonCancelledImportWithBooksAdvances() {
        val success = FolderResult.Completed(ImportSummary(1, 0, 0, 0), 0, false)
        val page = SetupStep.Books
        assertEquals(SetupStep.Personalize, page.afterFolder(success))
        assertEquals(SetupStep.Personalize, page.afterFolder(FolderResult.Background))
        assertEquals(SetupStep.Ready, SetupStep.Ready.afterFolder(FolderResult.Background))
        assertEquals(SetupStep.Done, SetupStep.Done.afterFolder(success))
        assertEquals(page, page.afterFolder(FolderResult.Cancelled))
        assertEquals(page, page.afterFolder(success.copy(cancelled = true)))
        assertEquals(page, page.afterFolder(success.copy(summary = ImportSummary(0, 1, 0, 1))))
    }
}
