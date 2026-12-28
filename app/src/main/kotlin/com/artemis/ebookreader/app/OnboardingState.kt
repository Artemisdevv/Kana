package com.artemis.ebookreader.app

import android.content.Context
import android.content.SharedPreferences
import com.artemis.ebookreader.data.backup.Recovery
import com.artemis.ebookreader.data.library.LibraryDatabaseName
import com.artemis.ebookreader.feature.library.FolderResult
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class SetupStep {
    Welcome, Restore, Books, Personalize, Ready, Done;

    val previous get() = entries.getOrNull(ordinal - 1)
    val next get() = entries.getOrNull(ordinal + 1) ?: Done

    fun afterFolder(result: FolderResult) = when {
        this == Books && result == FolderResult.Background -> Personalize
        this != Books || result !is FolderResult.Completed -> this
        result.cancelled || result.summary.imported == 0 -> Books
        else -> Personalize
    }
}

internal fun SetupStep.afterRestoreInBackground() = if (this == SetupStep.Restore) SetupStep.Done else this

internal fun initialSetup(saved: String?, installed: Long, updated: Long, existingData: Boolean): SetupStep =
    when {
        saved != null -> SetupStep.entries.find { it.name == saved } ?: SetupStep.Done
        existingData || installed <= 0 || installed != updated -> SetupStep.Done
        else -> SetupStep.Welcome
    }

internal fun restoredSetup(step: SetupStep, recovery: Recovery, applied: Boolean) =
    step != SetupStep.Done && (recovery == Recovery.COMPLETED || applied)

// Device-local operation metadata is outside the portable backup and replace-restore sets.
internal class OnboardingState(private val prefs: SharedPreferences) {
    private val key = "onboarding"
    private val applied = "onboarding_restore_applied"
    private var finishing = false
    private val current = MutableStateFlow(SetupStep.Done)
    val step = current.asStateFlow()

    // Called on IO before archive recovery or the library audit creates local state.
    fun initialize(context: Context) {
        val saved = prefs.getString(key, null)
        current.value = if (saved != null) initialSetup(saved, 0, 0, false) else {
            val initial = runCatching {
                @Suppress("DEPRECATION")
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                val existing = prefs.all.isNotEmpty() || context.getDatabasePath(LibraryDatabaseName).exists() ||
                    File(context.filesDir, "datastore/reader_appearance.preferences_pb").exists() ||
                    File(context.filesDir, "books").exists() ||
                    File(context.noBackupFilesDir, "restore-v1").exists() ||
                    context.getSharedPreferences("pdf_reader", 0).all.isNotEmpty()
                initialSetup(null, info.firstInstallTime, info.lastUpdateTime, existing)
            }.getOrDefault(SetupStep.Done)
            if (prefs.edit().putString(key, initial.name).commit()) initial else SetupStep.Done
        }
    }

    @Synchronized
    fun move(next: SetupStep) {
        if (finishing || current.value == SetupStep.Done || next == SetupStep.Done) return
        prefs.edit().putString(key, next.name).apply()
        current.value = next
    }

    // Bridge process death between durable restore writes and journal retirement.
    fun recordApplied() {
        if (current.value != SetupStep.Done) check(prefs.edit().putBoolean(applied, true).commit())
    }

    fun recover(result: Recovery): Boolean {
        if (!restoredSetup(current.value, result, prefs.getBoolean(applied, false))) return false
        finish()
        return true
    }

    fun finish() {
        // Exclude late back/navigation events without holding the UI lock during disk IO.
        synchronized(this) {
            if (finishing || current.value == SetupStep.Done) return
            finishing = true
        }
        val editor = prefs.edit().putString(key, SetupStep.Done.name).remove(applied).remove("active")
        if (!editor.commit()) editor.apply()
        current.value = SetupStep.Done
    }
}
