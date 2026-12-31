package com.artemis.ebookreader.data.update

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal data class InstalledRelease(
    val code: Long,
    val name: String,
    val pending: Boolean = false,
    val previous: String? = null,
) {
    fun acknowledge() = copy(pending = false, previous = null)
}

// Version code 11 was the last published build without an installation ledger.
// A replacement timestamp by itself can also mean a same-build reinstall.
internal fun reconcileRelease(
    saved: InstalledRelease?, code: Long, name: String, replaced: Boolean, settingUp: Boolean,
): InstalledRelease {
    val current = InstalledRelease(code, name)
    return when {
        settingUp -> current
        saved == null -> current.copy(pending = replaced && code > 11)
        saved.code == code -> saved.copy(name = name)
        saved.code < code -> current.copy(pending = true, previous = saved.name)
        else -> current
    }
}

// Never part of Kana backups, Android auto-backup or reader preferences.
internal class InstalledReleases(private val context: Context) {
    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, "installed-release")) }
    private val mutablePending = MutableStateFlow<InstalledRelease?>(null)
    val pending = mutablePending.asStateFlow()

    suspend fun startup(settingUp: Boolean) = withContext(Dispatchers.IO) {
        try {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val saved = try {
                DataInputStream(file.openRead()).use {
                    InstalledRelease(it.readLong(), it.readUTF(), it.readBoolean(), it.readUTF().ifEmpty { null })
                }
            } catch (_: IOException) { null }
            val current = reconcileRelease(saved, PackageInfoCompat.getLongVersionCode(info),
                checkNotNull(info.versionName), info.firstInstallTime > 0 && info.lastUpdateTime > info.firstInstallTime,
                settingUp)
            mutablePending.value = current.takeIf { it.pending }
            if (current != saved) save(current)
        } catch (error: Exception) {
            Log.w("KanaUpdater", "Could not record installed release", error)
        }
    }

    suspend fun acknowledge(release: InstalledRelease): Boolean = withContext(Dispatchers.IO) {
        if (mutablePending.value != release) return@withContext true
        try {
            save(release.acknowledge())
            mutablePending.value = null
            true
        } catch (_: IOException) { false }
    }

    private fun save(release: InstalledRelease) {
        val stream = file.startWrite()
        try {
            DataOutputStream(stream).apply {
                writeLong(release.code)
                writeUTF(release.name)
                writeBoolean(release.pending)
                writeUTF(release.previous.orEmpty())
                flush()
            }
            file.finishWrite(stream)
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
    }
}
