package com.artemis.ebookreader.data.backup

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.artemis.ebookreader.data.library.BackupRows
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class Category {
    FILES, PROGRESS, HISTORY, BOOKMARKS, HIGHLIGHTS, READER, SETTINGS;

    companion object {
        val full get() = entries.toSet()
        val readingOnly get() = full - FILES
    }
}

internal enum class Compression(val level: Int) { FAST(1), BALANCED(6), MAXIMUM(9) }
internal enum class Stage { PREPARING, EXTERNAL_PDFS, FILES, METADATA, FINALIZING }
internal data class BackupProgress(
    val stage: Stage = Stage.PREPARING,
    val bytes: Long = 0,
    val totalBytes: Long? = null,
    val books: Int = 0,
    val entries: Int = 0,
    val externalIndex: Int = 0,
    val externalTotal: Int = 0,
)

internal sealed interface BackupResult {
    data class Success(val missingFiles: Int, val externalReferences: Int, val unavailableExternal: Int = 0) : BackupResult
    data class Failure(val cause: Exception, val destinationRemoved: Boolean) : BackupResult
    data class Cancelled(val destinationRemoved: Boolean) : BackupResult
}

internal interface BackupDestination {
    fun open(): OutputStream
    fun remove(): Boolean
}

// Only pass the fresh document returned by ACTION_CREATE_DOCUMENT.
internal class NewBackupDocument(private val resolver: ContentResolver, private val uri: Uri) : BackupDestination {
    init { require(uri.scheme == ContentResolver.SCHEME_CONTENT) }
    override fun open() = resolver.openOutputStream(uri, "w") ?: throw IOException("Provider unavailable")
    override fun remove() = DocumentsContract.deleteDocument(resolver, uri)
}

internal fun backupFilename(now: Date = Date()) =
    "Kana_Backup_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(now) + ".kanabk"

internal data class Snapshot(
    val rows: BackupRows,
    val pins: Map<String, File>,
    val preferences: Map<String, *> = emptyMap<String, Any>(),
    val pdf: Map<String, *> = emptyMap<String, Any>(),
    val createdAt: Long = System.currentTimeMillis(),
    val sizeOf: (File) -> Long = { it.length() },
    val openPublication: (File) -> java.io.FileInputStream = { it.inputStream() },
    val openExternal: ((String) -> java.io.InputStream)? = null,
    val covers: Map<String, Part> = emptyMap(),
)

internal fun interface SnapshotSource {
    suspend fun useSnapshot(categories: Set<Category>, checkActive: () -> Unit, write: (Snapshot) -> Unit)
}

internal class BackupLimitExceeded : IllegalArgumentException("Backup exceeds supported restoration limits")
internal fun withinLimit(ok: Boolean) { if (!ok) throw BackupLimitExceeded() }

// One operation per fresh destination. cancel() is cooperative even on blocking providers.
internal class BackupOperation(private val source: SnapshotSource, private val version: String,
    private val limits: ReadLimits = ReadLimits()) {
    private val started = AtomicBoolean()
    private val cancelled = AtomicBoolean()
    fun cancel() = cancelled.set(true)

    suspend fun run(
        destination: BackupDestination,
        categories: Set<Category> = Category.full,
        compression: Compression = Compression.BALANCED,
        report: (BackupProgress) -> Unit = {},
    ): BackupResult = withContext(Dispatchers.IO) {
        check(started.compareAndSet(false, true))
        val checkActive = {
            coroutineContext.ensureActive()
            if (cancelled.get()) throw BackupCancelled()
        }
        fun cleanup() = runCatching { destination.remove() }.getOrDefault(false)
        try {
            val selection = categories.toSet()
            require(selection.isNotEmpty())
            report(BackupProgress())
            checkActive()
            var result: BackupResult.Success? = null
            source.useSnapshot(selection, checkActive) { snapshot ->
                checkActive()
                destination.open().buffered(65536).use { output ->
                    result = ArchiveWriter(output, selection, compression, checkActive, report, limits).write(snapshot, version)
                }
            }
            checkNotNull(result)
        } catch (_: BackupCancelled) {
            BackupResult.Cancelled(cleanup())
        } catch (cancel: CancellationException) {
            if (!cleanup()) cancel.addSuppressed(IOException("Backup document cleanup unconfirmed"))
            throw cancel
        } catch (failure: Exception) {
            BackupResult.Failure(failure, cleanup())
        }
    }

    private class BackupCancelled : Exception()
}
