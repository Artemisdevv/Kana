package com.artemis.ebookreader.feature.library

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.artemis.ebookreader.data.library.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal sealed interface FolderResult {
    data object Cancelled : FolderResult
    data class Completed(val summary: ImportSummary, val skipped: Int, val cancelled: Boolean) : FolderResult
}

internal val ImportSummary.processed get() = imported + duplicate + failed

internal class FolderSelection(val books: List<FolderBook>) {
    val formats = books.groupingBy { it.format }.eachCount()
    private val excluded = java.util.BitSet(books.size)
    val count get() = books.size - excluded.cardinality()
    fun selected(index: Int) = !excluded[index]
    fun set(index: Int, value: Boolean) = excluded.set(index, !value)
    fun visible(format: String?) = books.indices.filter { format == null || books[it].format == format }
    fun chosen(): Sequence<FolderBook> {
        val skipped = excluded.clone() as java.util.BitSet
        return books.asSequence().filterIndexed { index, _ -> !skipped[index] }
    }
}

internal sealed interface FolderStep {
    data object Choose : FolderStep
    data object Cancelled : FolderStep
    data object Unavailable : FolderStep
    data class Scanning(val counts: ScanCounts) : FolderStep
    class Review(val counts: ScanCounts, val selection: FolderSelection) : FolderStep
    data class Importing(
        val total: Int, val summary: ImportSummary, val filename: String? = null, val converting: Boolean = false,
    ) : FolderStep
    data class Finished(val result: FolderResult.Completed) : FolderStep
}

// Owned by LibraryViewModel. Neither provider cursors nor a large list go into saved instance state.
internal class FolderSession(private val scope: CoroutineScope, private val repository: LibraryRepository) {
    val step = MutableStateFlow<FolderStep>(FolderStep.Choose)
    val stopping = MutableStateFlow(false)
    private var job: Job? = null
    var tree: Uri = Uri.EMPTY
        private set

    fun scan(context: Context, uri: Uri) {
        if (job?.isCompleted == false) return
        if (!DocumentsContract.isTreeUri(uri) || uri.authority.isNullOrBlank()) {
            tree = Uri.EMPTY
            step.value = FolderStep.Unavailable
            return
        }
        tree = uri
        step.value = FolderStep.Scanning(ScanCounts())
        job = scope.launch {
            try {
                step.value = withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    try {
                        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        val prefs = context.getSharedPreferences("folder_scan", Context.MODE_PRIVATE)
                        val recent = prefs.getStringSet("trees", emptySet()).orEmpty()
                        val granted = resolver.persistedUriPermissions.filter { it.isReadPermission }
                            .sortedByDescending { it.persistedTime }.map { it.uri.toString() }
                            .filter { it in recent && it != uri.toString() }.take(4)
                        prefs.edit().putStringSet("trees", granted.toSet() + uri.toString()).apply()
                    } catch (_: RuntimeException) {
                        // Session-only providers can still be scanned.
                    }
                    val known = repository.sourceHints()
                    val result = discover(DocumentsContract.getTreeDocumentId(uri), TreeChildren(resolver, uri), known) {
                        step.value = FolderStep.Scanning(it)
                    }
                    FolderStep.Review(result.counts, FolderSelection(result.books))
                }
            } catch (_: CancellationException) {
                step.value = FolderStep.Cancelled
            } catch (_: Exception) {
                step.value = if (isActive) FolderStep.Unavailable else FolderStep.Cancelled
            } finally {
                stopping.value = false
            }
        }
    }

    fun startImport(review: FolderStep.Review) {
        if (step.value !== review || review.selection.count == 0) return
        val total = review.selection.count
        var summary = ImportSummary(0, 0, 0, 0)
        step.value = FolderStep.Importing(total, summary)
        val chosen = review.selection.chosen()
        job = scope.launch {
            try {
                repository.importFolder(tree, chosen, onOperation = { filename, converting ->
                    step.value = FolderStep.Importing(total, summary, filename, converting)
                }) { summary = it }
            } finally {
                val result = FolderResult.Completed(summary, review.counts.found - summary.processed, !isActive)
                step.value = FolderStep.Finished(result)
                stopping.value = false
            }
        }
    }

    fun stop() {
        stopping.value = true
        job?.cancel()
    }
}
