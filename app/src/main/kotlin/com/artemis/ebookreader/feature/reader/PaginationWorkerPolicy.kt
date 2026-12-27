package com.artemis.ebookreader.feature.reader

import android.app.ActivityManager
import android.content.Context
import com.artemis.ebookreader.data.preferences.PaginationWorkerPreference

internal data class DeviceRamInfo(
    val totalMemBytes: Long?,
    val lowRamDevice: Boolean,
    val lowMemory: Boolean,
)

internal enum class NominalRamTier { Below8Gb, AtLeast8Gb, Unknown }

/** Selects the deterministic worker tier from kernel-visible physical RAM, excluding swap. */
internal object PaginationWorkerPolicy {
    // Android's totalMem omits some hardware-reserved RAM. 6.5 GiB leaves headroom for
    // that reservation on marketed 8 GB devices while staying above normal 6 GB totals.
    internal const val EightGbNominalThresholdBytes = 6_979_321_856L

    fun nominalTier(totalMemBytes: Long?): NominalRamTier = when {
        totalMemBytes == null || totalMemBytes <= 0L -> NominalRamTier.Unknown
        totalMemBytes >= EightGbNominalThresholdBytes -> NominalRamTier.AtLeast8Gb
        else -> NominalRamTier.Below8Gb
    }

    fun workerCount(
        preference: PaginationWorkerPreference,
        ram: DeviceRamInfo?,
    ): Int {
        if (ram?.lowMemory == true) return 1
        return when (preference) {
            PaginationWorkerPreference.Single -> 1
            PaginationWorkerPreference.Dual -> 2
            PaginationWorkerPreference.Automatic -> if (
                ram != null && !ram.lowRamDevice && nominalTier(ram.totalMemBytes) == NominalRamTier.AtLeast8Gb
            ) 2 else 1
        }
    }

    fun deviceRamInfo(context: Context): DeviceRamInfo? = try {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return null
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        DeviceRamInfo(memory.totalMem.takeIf { it > 0L }, manager.isLowRamDevice, memory.lowMemory)
    } catch (_: Exception) {
        null
    }

    fun workerCount(context: Context, preference: PaginationWorkerPreference = PaginationWorkerPreference.Automatic): Int =
        workerCount(preference, deviceRamInfo(context))

    fun fallbackWorkerCountAfterFailure(requested: Int): Int = if (requested == 2) 1 else requested
}
