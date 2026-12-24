package com.artemis.ebookreader.feature.settings

import com.artemis.ebookreader.BuildConfig
import com.artemis.ebookreader.data.preferences.UpdatePreferences
import com.artemis.ebookreader.data.preferences.shouldPromptForRelease
import com.artemis.ebookreader.data.update.GithubReleases
import com.artemis.ebookreader.data.update.KanaRelease
import com.artemis.ebookreader.data.update.UpdateException
import com.artemis.ebookreader.data.update.UpdateFiles
import com.artemis.ebookreader.data.update.UpdatePackageInfo
import com.artemis.ebookreader.data.update.UpdateProblem
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal sealed interface UpdateStatus {
    data object Idle : UpdateStatus
    data object Checking : UpdateStatus
    data object Current : UpdateStatus
    data class Available(val release: KanaRelease) : UpdateStatus
    data class Downloading(val release: KanaRelease, val bytes: Long = 0, val cancelling: Boolean = false) : UpdateStatus
    data class Ready(val release: KanaRelease, val notice: InstallNotice? = null, val checkProblem: UpdateProblem? = null) : UpdateStatus
    data class PreparingInstall(val release: KanaRelease) : UpdateStatus
    data class Installing(val release: KanaRelease) : UpdateStatus
    data class Failed(val problem: UpdateProblem, val release: KanaRelease? = null) : UpdateStatus
}

internal enum class InstallNotice { PermissionRequired, PermissionDenied, Cancelled, Failed }
internal enum class InstallOutcome { Succeeded, Cancelled, Failed }

// Owned by the application. Entry points are called on main; the HTTP and file layers do their own IO dispatch.
internal class UpdateController(
    private val preferences: UpdatePreferences,
    private val packages: UpdatePackageInfo,
    private val releases: GithubReleases,
    private val files: UpdateFiles,
    private val scope: CoroutineScope,
    private val reportCheckFailure: (Exception) -> Unit = {},
) {
    val installedVersion = BuildConfig.VERSION_NAME
    val automatic = preferences.automatic
    private val mutableStatus = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    val status = mutableStatus.asStateFlow()
    private val mutableVisible = MutableStateFlow(false)
    val visible = mutableVisible.asStateFlow()
    private var recovered = false
    private var ready: KanaRelease? = null
    private var operation: Job? = null
    private var automaticStarted = false
    @Volatile private var lastAutomaticCheck: Job? = null
    private var checking = false
    private var manualRequested = false
    private var allowAutomaticPrompt = true
    private var settingsWrite: Job? = null
    private val dismissalWrites = mutableMapOf<Long, Deferred<Boolean>>()
    private var deferredInstall: InstallOutcome? = null
    private var deferredPermission: Boolean? = null

    fun startAutomaticCheck() {
        if (automaticStarted) return
        automaticStarted = true
        check(manual = false)
    }

    fun manualCheck() = check(manual = true)

    var announceOffer = false
        private set

    // A cold notification tap can arrive before local APK recovery. Installation
    // must also wait for any check using the controller's single operation slot.
    suspend fun openNotification(code: Long, install: Boolean): Boolean {
        if (checking) {
            if (!install) manualCheck() else mutableVisible.value = true
            operation?.join()
            // The user may have closed the updater during startup verification.
            if (!mutableVisible.value) return false
            if (install && status.value == UpdateStatus.Idle) mutableVisible.value = false
        }
        val current = status.value
        if (current == UpdateStatus.Idle && !install) {
            manualCheck()
            return false
        }
        if (current != UpdateStatus.Idle) mutableVisible.value = true
        return install && current is UpdateStatus.Ready && current.release.code == code
    }

    fun setAutomatic(enabled: Boolean) {
        if (!enabled) allowAutomaticPrompt = false
        settingsWrite?.cancel()
        settingsWrite = scope.launch {
            try {
                preferences.setAutomatic(enabled)
            } catch (_: IOException) {
                if (operation?.isCompleted != false && status.value !is UpdateStatus.PreparingInstall &&
                    status.value !is UpdateStatus.Installing
                ) {
                    mutableStatus.value = ready?.let { UpdateStatus.Ready(it, checkProblem = UpdateProblem.Storage) }
                        ?: UpdateStatus.Failed(UpdateProblem.Storage)
                    mutableVisible.value = true
                }
            }
        }
    }

    suspend fun dismiss(): Boolean {
        val release = when (val current = status.value) {
            is UpdateStatus.Available -> current.release
            is UpdateStatus.Ready -> current.release
            is UpdateStatus.Failed -> current.release
            else -> null
        }
        allowAutomaticPrompt = false
        mutableVisible.value = false
        if (release == null) return true
        var pending = dismissalWrites[release.code]
        if (pending?.isCompleted == true) {
            if (pending.await()) return true
            dismissalWrites.remove(release.code)
            pending = null
        }
        if (pending == null) {
            val write = scope.async(start = CoroutineStart.LAZY) {
                try {
                    if (preferences.dismissedReleaseCode.first() != release.code) {
                        preferences.dismissRelease(release.code)
                    }
                    true
                } catch (_: IOException) {
                    false
                }
            }
            pending = write
            dismissalWrites[release.code] = write
            write.invokeOnCompletion {
                if (dismissalWrites[release.code] === write) dismissalWrites.remove(release.code)
            }
            pending.start()
        }
        val result = pending.await()
        if (!result && dismissalWrites[release.code] === pending) dismissalWrites.remove(release.code)
        return result
    }

    suspend fun awaitAutomaticCheckSettled() {
        lastAutomaticCheck?.join()
    }

    fun continueDownloadInBackground() {
        if (status.value is UpdateStatus.Downloading) mutableVisible.value = false
    }

    private fun check(manual: Boolean) {
        if (manual) {
            if (checking) {
                manualRequested = true
                allowAutomaticPrompt = false
                mutableStatus.value = UpdateStatus.Checking
                mutableVisible.value = true
                return
            }
            mutableVisible.value = true
        }
        if (status.value is UpdateStatus.Installing || status.value is UpdateStatus.PreparingInstall) return
        if (operation?.isCompleted == false) return
        val previousReady = status.value as? UpdateStatus.Ready
        checking = true
        manualRequested = manual
        allowAutomaticPrompt = !manual
        if (manual) mutableStatus.value = UpdateStatus.Checking
        val checkJob = launchOperation {
            var failureProblem = UpdateProblem.Storage
            try {
                if (!recovered) {
                    ready = files.recover()
                    recovered = true
                    val downloaded = ready
                    if (downloaded != null && (deferredInstall != null || deferredPermission != null)) {
                        mutableStatus.value = UpdateStatus.Ready(downloaded)
                        deferredInstall?.let(::installResult)
                        deferredPermission?.let { permissionResult(it, returnedFromSettings = true) }
                        mutableVisible.value = true
                    }
                    deferredInstall = null
                    deferredPermission = null
                }
                if (status.value == UpdateStatus.Idle) ready?.let { mutableStatus.value = UpdateStatus.Ready(it) }
                val automaticEnabled = if (manualRequested) false else preferences.automatic.first()
                if (!manualRequested && !automaticEnabled) return@launchOperation
                failureProblem = UpdateProblem.ReleaseMetadata
                val installedCode = withContext(Dispatchers.IO) { packages.installed.versionCode }
                failureProblem = UpdateProblem.Network
                val newer = releases.latest(installedCode, packages.sdk)
                val downloaded = ready
                val savedReady = (status.value as? UpdateStatus.Ready) ?: previousReady
                if (downloaded != null && (newer == null || downloaded.code >= newer.code)) {
                    mutableStatus.value = if (savedReady?.release == downloaded) savedReady.copy(checkProblem = null)
                    else UpdateStatus.Ready(downloaded)
                } else if (newer != null) {
                    failureProblem = UpdateProblem.Storage
                    val shouldPrompt = allowAutomaticPrompt &&
                        shouldPromptForRelease(newer.code, preferences.dismissedReleaseCode.first())
                    announceOffer = manualRequested || (shouldPrompt && allowAutomaticPrompt)
                    mutableStatus.value = UpdateStatus.Available(newer)
                    if (shouldPrompt && allowAutomaticPrompt) mutableVisible.value = true
                } else if (manualRequested) {
                    mutableStatus.value = UpdateStatus.Current
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportCheckFailure(error)
                if (manualRequested) {
                    val problem = (error as? UpdateException)?.problem ?: failureProblem
                    mutableStatus.value = ready?.let { downloaded ->
                        val savedReady = (status.value as? UpdateStatus.Ready) ?: previousReady
                        if (savedReady?.release == downloaded) savedReady.copy(checkProblem = problem)
                        else UpdateStatus.Ready(downloaded, checkProblem = problem)
                    } ?: UpdateStatus.Failed(problem)
                }
            } finally {
                checking = false
            }
        }
        if (!manual) checkJob?.let { lastAutomaticCheck = it }
    }

    fun download(release: KanaRelease) {
        val current = status.value
        if (current != UpdateStatus.Available(release) && (current as? UpdateStatus.Failed)?.release != release) return
        launchOperation {
            announceOffer = false
            mutableStatus.value = UpdateStatus.Downloading(release)
            try {
                files.download(release) { bytes ->
                    mutableStatus.update { status ->
                        if (status is UpdateStatus.Downloading && !status.cancelling) status.copy(bytes = bytes) else status
                    }
                }
                ready = release
                mutableStatus.value = UpdateStatus.Ready(release)
            } catch (cancelled: CancellationException) {
                mutableStatus.value = UpdateStatus.Available(release)
                throw cancelled
            } catch (error: IOException) {
                mutableStatus.value = UpdateStatus.Failed((error as? UpdateException)?.problem ?: UpdateProblem.Network, release)
            }
        }
    }

    fun cancelDownload() {
        val pending = status.value as? UpdateStatus.Downloading ?: return
        mutableStatus.value = pending.copy(cancelling = true)
        operation?.cancel()
    }

    fun permissionResult(allowed: Boolean, returnedFromSettings: Boolean = false) {
        if (!recovered && returnedFromSettings) deferredPermission = allowed
        val current = status.value as? UpdateStatus.Ready ?: return
        val notice = when {
            allowed -> null
            returnedFromSettings -> InstallNotice.PermissionDenied
            else -> InstallNotice.PermissionRequired
        }
        mutableStatus.value = current.copy(notice = notice)
    }

    suspend fun prepareInstall(): File? {
        if (operation?.isCompleted == false) return null
        val current = status.value as? UpdateStatus.Ready ?: return null
        mutableStatus.value = UpdateStatus.PreparingInstall(current.release)
        try {
            val file = files.installable(current.release)
            mutableStatus.value = UpdateStatus.Installing(current.release)
            return file
        } catch (error: IOException) {
            ready = null
            mutableStatus.value = UpdateStatus.Failed((error as? UpdateException)?.problem ?: UpdateProblem.InvalidApk, current.release)
            return null
        } finally {
            if (status.value is UpdateStatus.PreparingInstall) mutableStatus.value = current
        }
    }

    fun installResult(result: InstallOutcome) {
        if (!recovered) deferredInstall = result
        val current = status.value
        val release = when (current) {
            is UpdateStatus.Installing -> current.release
            is UpdateStatus.Ready -> current.release
            else -> return
        }
        when (result) {
            InstallOutcome.Succeeded -> {
                if (packages.currentInstalledVersionCode() >= release.code) {
                    ready = null
                    scope.launch { files.removeReady() }
                    mutableVisible.value = false
                    mutableStatus.value = UpdateStatus.Idle
                } else {
                    mutableStatus.value = UpdateStatus.Ready(release, InstallNotice.Failed)
                }
            }
            InstallOutcome.Cancelled -> mutableStatus.value = UpdateStatus.Ready(release, InstallNotice.Cancelled)
            InstallOutcome.Failed -> mutableStatus.value = UpdateStatus.Ready(release, InstallNotice.Failed)
        }
    }

    private fun launchOperation(block: suspend () -> Unit): Job? {
        if (operation?.isCompleted == false) return null
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        operation = job
        job.start()
        return job
    }
}
