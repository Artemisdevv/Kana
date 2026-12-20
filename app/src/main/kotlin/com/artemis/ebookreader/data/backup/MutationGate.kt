package com.artemis.ebookreader.data.backup

import androidx.datastore.core.DataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One per production journal. Restore takes file, reading, then independent-writer locks.
 * A writer never calls back into a higher lock. Only the closed flag survives a failed
 * decision in memory. After process death the private decision file is authoritative.
 */
internal class MutationGate(private val committed: () -> Boolean) {
    private val writers = Mutex()
    private val preferences = Any()
    @Volatile private var closed: Boolean? = null

    // Startup and explicit recovery run under the archive mutex on IO.
    fun refresh() = synchronized(preferences) { closed = committed() }

    // Caller holds a lock also acquired by the restore commit. Never check just at enqueue.
    suspend fun checkWritable() {
        if (closed == null) withContext(Dispatchers.IO) {
            synchronized(preferences) { if (closed == null) closed = committed() }
        }
        if (closed != false) throw CancellationException("Restore recovery required")
    }

    suspend fun <T> mutate(action: suspend () -> T): T = writers.withLock {
        checkWritable()
        action()
    }

    suspend fun decision(action: suspend () -> Unit) = writers.withLock {
        synchronized(preferences) { closed = true }
        try {
            action()
        } finally {
            // Even a directory sync failure after rename leaves a durable obligation.
            refresh()
        }
    }

    // PDF setters use SharedPreferences.apply synchronously. Never wait on a coroutine
    // lock from the main thread or hold this monitor across a Room transaction.
    fun pdfEdit(action: () -> Unit) = synchronized(preferences) {
        if (closed == false) action()
    }

    fun <T> protect(store: DataStore<T>): DataStore<T> = object : DataStore<T> by store {
        override suspend fun updateData(transform: suspend (T) -> T): T =
            mutate {
                currentCoroutineContext().ensureActive()
                // Do not release admission while DataStore's actor still owns a queued edit.
                withContext(NonCancellable) { store.updateData(transform) }
            }
    }

    val blocked get() = closed == true
}
