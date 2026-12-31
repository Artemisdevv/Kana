package com.artemis.ebookreader.data.update

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.flow
import com.artemis.ebookreader.data.preferences.UpdatePreferences
import com.artemis.ebookreader.data.preferences.UpdateSettings
import com.artemis.ebookreader.data.preferences.shouldPromptForRelease
import com.artemis.ebookreader.feature.settings.InstallNotice
import com.artemis.ebookreader.feature.settings.InstallOutcome
import com.artemis.ebookreader.feature.settings.UpdateController
import com.artemis.ebookreader.feature.settings.UpdateStatus
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateControllerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun automaticChecksDefaultToEnabledAndOptOutSurvivesReopeningDataStore() = runBlocking {
        val file = File(folder.newFolder(), "updates.preferences_pb")
        val first = Job()
        fun settings(file: File, job: Job) =
            UpdateSettings(PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file })
        try {
            val firstStore = settings(file, first)
            assertTrue(firstStore.automatic.first())
            firstStore.setAutomatic(false)
        } finally {
            first.cancel()
            first.join()
        }
        val second = Job()
        try {
            assertFalse(settings(file, second).automatic.first())
        } finally {
            second.cancel()
            second.join()
        }
    }

    @Test fun unreadablePreferencesBlockAutomaticNetworkUntilNextProcessButAllowManual() = runBlocking {
        var reads = 0
        var failed = true
        val settings = UpdateSettings(object : DataStore<Preferences> {
            override val data = flow {
                reads++
                if (failed) throw IOException("unavailable")
                emit(emptyPreferences())
            }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                error("A failed read must not write defaults")
        })
        var requests = 0
        val http = FixtureHttp({ _, _ -> requests++; "[]".toByteArray() })
        val first = controller(settings, http, this)
        repeat(3) {
            first.startAutomaticCheck()
            withTimeout(3000) { first.awaitAutomaticCheckSettled() }
        }
        assertEquals(1, reads)
        assertEquals(0, requests)
        first.manualCheck()
        withTimeout(3000) { first.status.first { it == UpdateStatus.Current } }
        assertEquals(1, requests)
        failed = false
        val next = controller(settings, http, this)
        next.startAutomaticCheck()
        withTimeout(3000) { next.awaitAutomaticCheckSettled() }
        assertEquals(2, requests)
    }

    @Test fun dismissalPersistsAcrossStoreReopenAndAllowsANewerRelease() = runBlocking {
        val file = File(folder.newFolder(), "updates.preferences_pb")
        val firstScopeJob = Job()
        val firstStore = UpdateSettings(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(firstScopeJob + Dispatchers.IO), produceFile = { file },
        ))
        firstStore.dismissRelease(testRelease.code)
        firstScopeJob.cancel()
        firstScopeJob.join()

        val reopenedJob = Job()
        val reopenedStore = UpdateSettings(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(reopenedJob + Dispatchers.IO), produceFile = { file },
        ))
        try {
            val dismissed = reopenedStore.dismissedReleaseCode.first()
            assertEquals(testRelease.code, dismissed)
            assertFalse(shouldPromptForRelease(testRelease.code, dismissed))
            assertTrue(shouldPromptForRelease(testRelease.code + 1, dismissed))
        } finally {
            reopenedJob.cancel()
            reopenedJob.join()
        }
    }

    @Test fun joinsAnInFlightAutomaticCheckAndRunsFreshManualChecksAfterward() = runBlocking {
        val prefs = FixturePreferences()
        val responded = CompletableDeferred<Unit>()
        val networkStarted = CompletableDeferred<Unit>()
        var requests = 0
        val http = FixtureHttp({ _, _ ->
            requests++
            networkStarted.complete(Unit)
            responded.await()
            "[]".toByteArray()
        })
        val controller = controller(prefs, http, this)
        controller.startAutomaticCheck()
        withTimeout(3_000) { networkStarted.await() }
        assertEquals(UpdateStatus.Idle, controller.status.value)
        assertFalse(controller.visible.value)
        controller.manualCheck()
        controller.manualCheck()
        controller.startAutomaticCheck()
        assertEquals(UpdateStatus.Checking, controller.status.value)
        responded.complete(Unit)
        withTimeout(3_000) { controller.status.first { it == UpdateStatus.Current } }
        assertEquals(1, requests)
        assertTrue(controller.visible.value)
        assertTrue(controller.dismiss())
        controller.startAutomaticCheck()
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it == UpdateStatus.Current } }
        assertEquals(2, requests)
    }

    @Test fun automaticFailureIsSilentAndManualRetryCanRecover() = runBlocking {
        var requests = 0
        val http = FixtureHttp({ _, _ ->
            when (++requests) {
                1 -> throw IOException("offline")
                2 -> error("unexpected transport failure")
                else -> "[]".toByteArray()
            }
        })
        val controller = controller(FixturePreferences(), http, this)
        controller.startAutomaticCheck()
        withTimeout(3_000) { controller.awaitAutomaticCheckSettled() }
        assertEquals(UpdateStatus.Idle, controller.status.value)
        assertFalse(controller.visible.value)
        controller.startAutomaticCheck()
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it == UpdateStatus.Failed(UpdateProblem.Network) } }
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it == UpdateStatus.Current } }
        assertEquals(3, requests)
    }

    @Test fun eachProcessChecksOnceAndAutomaticCurrentStaysSilent() = runBlocking {
        var requests = 0
        val prefs = FixturePreferences()
        val http = FixtureHttp({ _, _ -> requests++; "[]".toByteArray() })
        val firstProcess = controller(prefs, http, this)
        repeat(2) {
            firstProcess.startAutomaticCheck()
            withTimeout(3_000) { firstProcess.awaitAutomaticCheckSettled() }
        }
        assertEquals(1, requests)
        assertEquals(UpdateStatus.Idle, firstProcess.status.value)
        assertFalse(firstProcess.visible.value)
        val secondProcess = controller(prefs, http, this)
        secondProcess.startAutomaticCheck()
        withTimeout(3_000) { secondProcess.awaitAutomaticCheckSettled() }
        assertEquals(2, requests)
        prefs.setAutomatic(false)
        val disabledProcess = controller(prefs, http, this)
        disabledProcess.startAutomaticCheck()
        withTimeout(3_000) { disabledProcess.awaitAutomaticCheckSettled() }
        assertEquals(2, requests)
        disabledProcess.manualCheck()
        withTimeout(3_000) { disabledProcess.status.first { it == UpdateStatus.Current } }
        assertEquals(3, requests)
    }

    @Test fun dismissalSuppressesAutomaticPromptAndInstallCancellationKeepsVerifiedDownload() = runBlocking {
        val prefs = FixturePreferences()
        val http = FixtureHttp({ _, api -> if (api) "[${testReleaseJson()}]".toByteArray() else testApkBytes })
        val firstProcess = controller(prefs, http, this)
        firstProcess.startAutomaticCheck()
        withTimeout(3_000) { firstProcess.visible.first { it } }
        assertEquals(UpdateStatus.Available(testRelease), firstProcess.status.value)
        assertTrue(firstProcess.dismiss())
        withTimeout(3_000) { prefs.dismissedReleaseCode.first { it == testRelease.code } }
        val controller = controller(prefs, http, this)
        controller.startAutomaticCheck()
        withTimeout(3_000) { controller.awaitAutomaticCheckSettled() }
        assertFalse(controller.visible.value)
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it == UpdateStatus.Available(testRelease) } }
        controller.download(testRelease)
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Ready } }

        controller.permissionResult(false)
        assertEquals(InstallNotice.PermissionRequired, (controller.status.value as UpdateStatus.Ready).notice)
        controller.permissionResult(false, returnedFromSettings = true)
        assertEquals(InstallNotice.PermissionDenied, (controller.status.value as UpdateStatus.Ready).notice)
        controller.permissionResult(true, returnedFromSettings = true)
        assertNull((controller.status.value as UpdateStatus.Ready).notice)
        assertTrue(checkNotNull(controller.prepareInstall()).isFile)
        controller.installResult(InstallOutcome.Cancelled)
        assertEquals(InstallNotice.Cancelled, (controller.status.value as UpdateStatus.Ready).notice)
        assertTrue(checkNotNull(controller.prepareInstall()).isFile)
        controller.installResult(InstallOutcome.Failed)
        assertEquals(InstallNotice.Failed, (controller.status.value as UpdateStatus.Ready).notice)
    }

    @Test fun cancelsAUniqueDownloadAndReturnsToTheRelease() = runBlocking {
        val requested = CompletableDeferred<Unit>()
        var downloads = 0
        val http = FixtureHttp({ _, api ->
            if (api) "[${testReleaseJson()}]".toByteArray()
            else {
                downloads++
                requested.complete(Unit)
                awaitCancellation()
            }
        })
        val controller = controller(FixturePreferences(), http, this)
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Available } }
        controller.download(testRelease)
        withTimeout(3_000) { requested.await() }
        controller.download(testRelease)
        controller.cancelDownload()
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Available } }
        assertEquals(1, downloads)
    }

    @Test fun downloadCanBeHiddenAndReopenedWithoutRestartingOrCancelling() = runBlocking {
        val requested = CompletableDeferred<Unit>()
        var downloads = 0
        val http = FixtureHttp({ _, api ->
            if (api) "[${testReleaseJson()}]".toByteArray()
            else { downloads++; requested.complete(Unit); awaitCancellation() }
        })
        val controller = controller(FixturePreferences(), http, this)
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Available } }
        controller.download(testRelease)
        withTimeout(3_000) { requested.await() }
        assertTrue(controller.visible.value)
        assertTrue(controller.status.value is UpdateStatus.Downloading)
        controller.continueDownloadInBackground()
        assertFalse(controller.visible.value)
        assertTrue(controller.status.value is UpdateStatus.Downloading)
        controller.manualCheck()
        assertTrue(controller.visible.value)
        controller.cancelDownload()
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Available } }
        assertEquals(1, downloads)
    }

    @Test fun notificationColdInstallRequiresSuccessfulOfflineRecovery() = runBlocking {
        val packages = FixturePackages()
        val http = FixtureHttp({ _, api -> check(!api); testApkBytes })
        val directory = folder.newFolder()
        val files = UpdateFiles(directory, packages, http)
        files.download(testRelease) {}
        val prefs = FixturePreferences().apply { automatic.value = false }
        suspend fun coldTap(): Boolean {
            val controller = UpdateController(prefs, packages, GithubReleases(http), files, this@runBlocking)
            controller.startAutomaticCheck()
            return withTimeout(3_000) { controller.openNotification(testRelease.code, install = true) }
        }
        assertTrue(coldTap())
        File(directory, "ready/kana-update.apk").writeBytes(byteArrayOf(0))
        assertFalse(coldTap())
    }

    @Test fun notificationDismissedDuringCheckDoesNotLaunchInstaller() = runBlocking {
        val packages = FixturePackages()
        val gate = CompletableDeferred<Unit>()
        val http = FixtureHttp({ _, api ->
            if (api) { gate.await(); "[]".toByteArray() } else testApkBytes
        })
        val files = UpdateFiles(folder.newFolder(), packages, http)
        files.download(testRelease) {}
        val controller = UpdateController(FixturePreferences(), packages, GithubReleases(http), files, this)
        controller.startAutomaticCheck()
        val request = async { controller.openNotification(testRelease.code, install = true) }
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Ready } }
        controller.dismiss()
        gate.complete(Unit)
        assertFalse(request.await())
    }

    @Test fun notificationRequiresMatchingVerifiedReleaseAndReopensHiddenDownload() = runBlocking {
        val http = FixtureHttp({ _, api -> if (api) "[${testReleaseJson()}]".toByteArray() else testApkBytes })
        val controller = controller(FixturePreferences(), http, this)
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Available } }
        assertFalse(controller.openNotification(testRelease.code, install = true))
        controller.download(testRelease)
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Ready } }
        controller.dismiss()
        assertFalse(controller.openNotification(testRelease.code, install = false))
        assertTrue(controller.visible.value)
        assertFalse(controller.openNotification(testRelease.code + 1, install = true))
        assertTrue(controller.openNotification(testRelease.code, install = true))
    }

    @Test fun backgroundDownloadCompletionDoesNotReopenUpdater() = runBlocking {
        val http = FixtureHttp({ _, api -> if (api) "[${testReleaseJson()}]".toByteArray() else testApkBytes })
        val controller = controller(FixturePreferences(), http, this)
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Available } }
        controller.download(testRelease)
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Downloading } }
        assertTrue(controller.visible.value)
        controller.continueDownloadInBackground()
        assertFalse(controller.visible.value)
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Ready } }
        assertFalse(controller.visible.value)
    }

    @Test fun dismissalPersistenceFailureIsReportedWithoutEscapingAndStillHidesImmediately() = runBlocking {
        val prefs = FixturePreferences().apply { failDismissal = true }
        val http = FixtureHttp({ _, api -> if (api) "[${testReleaseJson()}]".toByteArray() else testApkBytes })
        val controller = controller(prefs, http, this)
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Available } }
        assertTrue(controller.visible.value)
        assertFalse(controller.dismiss())
        assertFalse(controller.visible.value)
        assertNull(prefs.dismissedReleaseCode.value)
        prefs.failDismissal = false
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it == UpdateStatus.Available(testRelease) } }
        assertTrue(controller.dismiss())
        assertEquals(testRelease.code, prefs.dismissedReleaseCode.value)
    }

    @Test fun installerSuccessIsAcceptedOnlyAfterInstalledVersionChanges() = runBlocking {
        val packages = FixturePackages()
        val http = FixtureHttp({ _, api -> if (api) "[${testReleaseJson()}]".toByteArray() else testApkBytes })
        val directory = folder.newFolder()
        val files = UpdateFiles(directory, packages, http)
        val controller = UpdateController(FixturePreferences(), packages, GithubReleases(http), files, this)
        controller.manualCheck()
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Available } }
        controller.download(testRelease)
        withTimeout(3_000) { controller.status.first { it is UpdateStatus.Ready } }
        assertNotNull(controller.prepareInstall())
        controller.installResult(InstallOutcome.Succeeded)
        assertEquals(InstallNotice.Failed, (controller.status.value as UpdateStatus.Ready).notice)
        packages.currentVersionCode = testRelease.code
        controller.installResult(InstallOutcome.Succeeded)
        withTimeout(3_000) { controller.status.first { it == UpdateStatus.Idle } }
        withTimeout(3_000) { while (File(directory, "ready/kana-update.apk").exists()) delay(1) }
    }

    private fun controller(
        prefs: UpdatePreferences,
        http: UpdateHttp,
        scope: CoroutineScope,
    ): UpdateController {
        val packages = FixturePackages()
        return UpdateController(prefs, packages, GithubReleases(http), UpdateFiles(folder.newFolder(), packages, http), scope)
    }

    private class FixturePreferences : UpdatePreferences {
        override val automatic = MutableStateFlow(true)
        override val dismissedReleaseCode = MutableStateFlow<Long?>(null)
        var failDismissal = false
        override suspend fun setAutomatic(enabled: Boolean) { automatic.value = enabled }
        override suspend fun dismissRelease(code: Long) {
            if (failDismissal) throw IOException("simulated DataStore write failure")
            dismissedReleaseCode.value = code
        }
    }
}
