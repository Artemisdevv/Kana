package com.artemis.ebookreader.data.update

import com.artemis.ebookreader.app.AlertKind
import com.artemis.ebookreader.app.alert
import com.artemis.ebookreader.app.keepOffer
import com.artemis.ebookreader.feature.settings.InstallNotice
import com.artemis.ebookreader.feature.settings.UpdateStatus
import com.artemis.ebookreader.feature.settings.releaseNotes
import com.artemis.ebookreader.feature.settings.installedNotesContent
import org.junit.Assert.*
import org.junit.Test

class UpdateLifecycleTest {
    @Test fun firstLaunchAndSameBuildNeverImplyUpgrade() {
        assertFalse(reconcileRelease(null, 12, "2.1.0", false, false).pending)
        assertFalse(reconcileRelease(null, 11, "2.0.0", true, false).pending)
        val saved = InstalledRelease(12, "2.1.0")
        assertFalse(reconcileRelease(saved, 12, "2.1.0", true, false).pending)
        assertFalse(reconcileRelease(saved, 11, "2.0.0", true, false).pending)
        assertFalse(reconcileRelease(saved, 13, "2.2.0", true, true).pending)
    }

    @Test fun legacyReplacementHasNoInventedPreviousVersion() {
        val release = reconcileRelease(null, 12, "2.1.0", true, false)
        assertTrue(release.pending)
        assertNull(release.previous)
    }

    @Test fun pendingSurvivesRestartUntilAcknowledgedAndTracksNextUpgrade() {
        val old = InstalledRelease(9, "1.3.0")
        val now = reconcileRelease(old, 12, "2.1.0", true, false)
        assertEquals("1.3.0", now.previous)
        assertTrue(now.pending)
        assertEquals(now, reconcileRelease(now, 12, "2.1.0", true, false))
        val acknowledged = now.acknowledge()
        assertFalse(reconcileRelease(acknowledged, 12, "2.1.0", true, false).pending)
        assertEquals("2.1.0", reconcileRelease(acknowledged, 13, "2.2.0", true, false).previous)
    }

    @Test fun notesAreScopedToInstalledRelease() {
        assertTrue(releaseNotes("2.0.0").isNotEmpty())
        assertNotEquals(releaseNotes("2.0.0"), releaseNotes("2.1.0"))
        assertTrue(releaseNotes("unknown").isEmpty())
        assertEquals(releaseNotes("2.0.0"), installedNotesContent("2.0.0", null))
        assertEquals(listOf("" to "GitHub body"), installedNotesContent("2.0.0", "GitHub body"))
    }

    @Test fun offersAreDeduplicatedAndSuppressedAfterCancel() {
        val offer = UpdateStatus.Available(testRelease)
        assertEquals(AlertKind.Offer, offer.alert(true, 0)?.kind)
        assertNull(offer.alert(true, testRelease.code))
        assertNull(offer.alert(false, 0))
    }

    @Test fun repeatedDiscoveryCannotLeaveAnOlderInstallerPosted() {
        val current = UpdateStatus.Available(testRelease)
        assertTrue(current.keepOffer(testRelease.code))
        assertFalse(current.keepOffer(testRelease.code - 1))
        assertFalse(current.keepOffer(0)) // ready/failure notifications have no offer code
        assertFalse(UpdateStatus.Idle.keepOffer(0))
        assertFalse(UpdateStatus.Ready(testRelease).keepOffer(testRelease.code))
    }

    @Test fun progressHandlesUnknownLengthAndCancellation() {
        val state = UpdateStatus.Downloading(testRelease.copy(size = 100), 39)
        assertEquals(39, state.alert(false, 0)?.percent)
        assertNull(state.copy(release = testRelease.copy(size = 0)).alert(false, 0)?.percent)
        assertNull(state.copy(cancelling = true).alert(false, 0))
    }

    @Test fun onlyVerifiedReadyStateOffersInstallation() {
        assertNull(UpdateStatus.Idle.alert(false, 0))
        assertNull(UpdateStatus.PreparingInstall(testRelease).alert(false, 0))
        assertNull(UpdateStatus.Installing(testRelease).alert(false, 0))
        assertEquals(AlertKind.Failure, UpdateStatus.Failed(UpdateProblem.Digest, testRelease).alert(false, 0)?.kind)
        for (notice in InstallNotice.entries) {
            assertEquals(AlertKind.Ready, UpdateStatus.Ready(testRelease, notice).alert(false, 0)?.kind)
        }
    }
}
