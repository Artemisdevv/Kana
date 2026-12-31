package com.artemis.ebookreader.feature.reader

import com.artemis.ebookreader.data.preferences.PaginationWorkerPreference
import org.junit.Assert.assertEquals
import org.junit.Test

class PaginationWorkerPolicyTest {
    @Test fun automaticUsesOneWorkerBelowNominalEightGb() {
        val ram = DeviceRamInfo(PaginationWorkerPolicy.EightGbNominalThresholdBytes - 1, false, false)
        assertEquals(1, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Automatic, ram))
    }

    @Test fun automaticUsesTwoWorkersAtEightGbBoundaryAndAbove() {
        val boundary = DeviceRamInfo(PaginationWorkerPolicy.EightGbNominalThresholdBytes, false, false)
        val above = boundary.copy(totalMemBytes = Long.MAX_VALUE)
        assertEquals(2, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Automatic, boundary))
        assertEquals(2, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Automatic, above))
    }

    @Test fun hardwareReservationAllowanceKeepsTypicalEightGbDeviceInHigherTier() {
        val reserved = DeviceRamInfo(7_000_000_000L, false, false)
        assertEquals(NominalRamTier.AtLeast8Gb, PaginationWorkerPolicy.nominalTier(reserved.totalMemBytes))
        assertEquals(2, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Automatic, reserved))
    }

    @Test fun lowRamClassificationSelectsOneInAutomaticMode() {
        val ram = DeviceRamInfo(Long.MAX_VALUE, true, false)
        assertEquals(1, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Automatic, ram))
    }

    @Test fun explicitPreferencesOverrideTheAutomaticRamRecommendation() {
        val belowEightGb = DeviceRamInfo(5_000_000_000L, false, false)
        assertEquals(1, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Automatic, belowEightGb))
        assertEquals(1, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Single, belowEightGb))
        assertEquals(2, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Dual, belowEightGb))
        val aboveEightGb = belowEightGb.copy(totalMemBytes = Long.MAX_VALUE)
        assertEquals(1, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Single, aboveEightGb))
    }

    @Test fun classificationFailureDefaultsAutomaticToOneAndBoundsSelection() {
        assertEquals(NominalRamTier.Unknown, PaginationWorkerPolicy.nominalTier(null))
        assertEquals(1, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Automatic, null))
        assertEquals(1, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Single, null))
        assertEquals(2, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Dual, null))
    }

    @Test fun memoryPressureForcesOneWorkerEvenWhenDualIsSelected() {
        val ram = DeviceRamInfo(Long.MAX_VALUE, false, true)
        assertEquals(1, PaginationWorkerPolicy.workerCount(PaginationWorkerPreference.Dual, ram))
    }

    @Test fun failedDualWorkerRunFallsBackToOne() {
        assertEquals(1, PaginationWorkerPolicy.fallbackWorkerCountAfterFailure(2))
        assertEquals(1, PaginationWorkerPolicy.fallbackWorkerCountAfterFailure(1))
    }
}
