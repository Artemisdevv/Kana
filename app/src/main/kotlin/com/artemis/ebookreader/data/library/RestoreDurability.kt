package com.artemis.ebookreader.data.library

import androidx.sqlite.db.SupportSQLiteDatabase
import com.artemis.ebookreader.BuildConfig

internal data class RestoreSqlMode(val journal: String, val synchronous: Int) {
    fun requireSupported() {
        check(when (journal) {
            "wal" -> synchronous in 1..3
            "truncate", "persist" -> synchronous in 2..3
            "delete" -> synchronous == 3
            else -> false
        }) { "Unsupported SQLite durability for restore: $this" }
    }
}

// Call inside the Room writer transaction. A query on a pooled reader alone
// would not establish the writer's connection-specific synchronous setting.
internal fun SupportSQLiteDatabase.restoreSqlMode(): RestoreSqlMode {
    check(inTransaction())
    val journal = query("PRAGMA main.journal_mode").use { check(it.moveToFirst()); it.getString(0).lowercase() }
    val sync = query("PRAGMA main.synchronous").use { check(it.moveToFirst()); it.getInt(0) }
    return RestoreSqlMode(journal, sync).also {
        if (BuildConfig.DEBUG) android.util.Log.i("KanaRestore", it.toString())
    }
}

internal fun requireCompleteCheckpoint(busy: Int, frames: Int, written: Int) {
    check(busy == 0 && frames >= 0 && written == frames) { "Incomplete restore WAL checkpoint" }
}

// NORMAL WAL commits can be visible before they are durable. Checkpoint only
// at the restore boundary, outside Room transactions, before marking applied.
// A busy/error result leaves the decision intact for another recovery attempt.
internal fun LibraryDatabase.finishRestoreWrites() {
    val db = openHelper.writableDatabase
    check(!db.inTransaction())
    val mode = runInTransaction(java.util.concurrent.Callable { db.restoreSqlMode() })
    mode.requireSupported()
    if (mode.journal == "wal" && mode.synchronous == 1) {
        db.query("PRAGMA main.wal_checkpoint(FULL)").use {
            check(it.moveToFirst())
            requireCompleteCheckpoint(it.getInt(0), it.getInt(1), it.getInt(2))
        }
    }
}
