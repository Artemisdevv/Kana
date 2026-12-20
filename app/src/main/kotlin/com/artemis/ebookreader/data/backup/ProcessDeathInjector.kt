package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.BuildConfig
import java.util.concurrent.atomic.AtomicReference

// An instrumentation callback only. No runtime configuration or termination code.
internal object ProcessDeathInjector {
    enum class Point {
        BEFORE_DECISION,
        AFTER_DECISION,
        FIRST_RENAME,
        FINAL_RENAME,
        DIRECTORY_SYNC,
        SQLITE_COMMIT,
        DURABILITY_BARRIER,
        APPLIED_MARKER,
        BETWEEN_PREFERENCES,
        DECISION_DELETED,
        RECLAIMING,
    }

    private class Arm(val point: Point, val reached: () -> Unit)
    private val armed = AtomicReference<Arm?>()

    fun arm(point: Point, reached: () -> Unit) {
        check(BuildConfig.DEBUG && armed.compareAndSet(null, Arm(point, reached)))
    }

    fun reset() = armed.set(null)

    fun hit(point: Point) {
        if (!BuildConfig.DEBUG) return
        val pending = armed.get() ?: return
        if (pending.point == point && armed.compareAndSet(pending, null)) pending.reached()
    }
}
