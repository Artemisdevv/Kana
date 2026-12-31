package com.artemis.ebookreader.feature.library

import com.artemis.ebookreader.pdf.PdfCapability
import android.content.Context
import androidx.core.content.ContextCompat
import com.artemis.ebookreader.app.EBookReaderApplication
import java.util.UUID
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.artemis.ebookreader.data.library.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal sealed interface FolderResult {
    data object Background : FolderResult
    data object Cancelled : FolderResult
    data class Completed(val summary: ImportSummary, val skipped: Int, val cancelled: Boolean) : FolderResult
}

internal val ImportSummary.processed get() = imported + duplicate + failed

// Bound the recovery record even when a provider uses very long IDs.
internal fun String.selectionKey() = java.security.MessageDigest.getInstance("SHA-256").digest(toByteArray()).toHexString()

internal class FolderSelection(val books: List<FolderBook>) {
    val formats = books.groupingBy { it.format }.eachCount()
    private val excluded = java.util.BitSet(books.size)
    val count get() = books.size - excluded.cardinality()
    fun restoreSelection(ids: Set<String>) {
        books.forEachIndexed { index, book -> set(index, book.id.selectionKey() in ids) }
    }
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
    data object Interrupted : FolderStep
    data object Unavailable : FolderStep
    data class Scanning(val counts: ScanCounts) : FolderStep
    class Review(
        val counts: ScanCounts, val selection: FolderSelection, val retryCount: Int? = null,
        val refresh: Boolean = false,
    ) : FolderStep {
        val emptyRefresh get() = refresh && selection.books.isEmpty()
    }
    data class Importing(
        val total: Int, val summary: ImportSummary, val filename: String? = null, val converting: Boolean = false,
    ) : FolderStep
    data class Finished(val result: FolderResult.Completed, val entries: List<ImportEntry> = emptyList()) : FolderStep
}

internal fun FolderStep.allowsRescan(hasRetry: Boolean) = when (this) {
    FolderStep.Choose, is FolderStep.Finished -> true
    FolderStep.Interrupted, FolderStep.Unavailable -> !hasRetry
    is FolderStep.Review, is FolderStep.Scanning, is FolderStep.Importing -> false
}

// Before last_tree existed, the recent set and grant times were all we recorded.
internal fun rescanTarget(last: String?, recent: Set<String>, grantsNewestFirst: List<String>): String? {
    if (last != null) return last.takeIf { it in grantsNewestFirst }
    if (!grantsNewestFirst.containsAll(recent)) return null
    return grantsNewestFirst.firstOrNull { it in recent }
}

internal val FolderStep.busy get() = this is FolderStep.Scanning || this is FolderStep.Importing

// A single application-owned session. A provider cursor, URI list or selection never
// enters an Intent or saved instance state. A killed session is never auto-replayed.
internal class FolderSession(private val app: EBookReaderApplication) {
    private val repository get() = app.library
    private val state by lazy { app.getSharedPreferences("book_transfer", Context.MODE_PRIVATE) }
    private val details by lazy { ImportDetails(app.noBackupFilesDir) }
    private var rows = mutableListOf<ImportEntry>()
    var previous: FolderStep.Finished? = null
        private set
    private val alerts = FolderNotifications(app)
    val step = MutableStateFlow<FolderStep>(FolderStep.Choose)
    // Progress updates keep the same card hidden until the operation changes phase.
    private val hiddenCard = MutableStateFlow<kotlin.reflect.KClass<out FolderStep>?>(null)
    fun showsCard(current: FolderStep = step.value) =
        current != FolderStep.Choose && current !== previous && current::class != hiddenCard.value
    val refreshAllowed = step.map { it.allowsRescan(canRetry) }.distinctUntilChanged()
    val cardVisible = step.combine(hiddenCard) { current, _ -> showsCard(current) }.distinctUntilChanged()
    val addBlocked = step.map {
        when {
            it.busy -> "Wait for the current operation to finish before adding more books."
            it is FolderStep.Review -> "Review or discard the discovered books before adding more."
            else -> null
        }
    }.distinctUntilChanged()
    val entry = step.map { it.entryLabel }.distinctUntilChanged()
    val open = MutableStateFlow<String?>(null)
    val stopping = MutableStateFlow(false)
    val emptyRefresh = MutableStateFlow<String?>(null)
    private var job: Job? = null
    private var pending: (suspend () -> FolderStep)? = null
    private var interrupted = false
    private var retry: Set<String>? = null
    val canRetry get() = retry != null && tree != Uri.EMPTY
    private var confirmed: Sequence<FolderBook>? = null
    var token = ""
        private set
    var tree: Uri = Uri.EMPTY
        private set

    suspend fun recover() {
        val saved = withContext(Dispatchers.IO) { state.all }
        token = saved["token"] as? String ?: return
        val summary = (saved["result"] as? String)?.decodeResult()
        if (summary != null) {
            val finished = withContext(Dispatchers.IO) {
                summary.copy(entries = details.read(token, summary.result.summary.processed))
            }
            if (saved["dismissed"] == true) {
                previous = finished
                token = ""
            } else step.value = finished
            return
        }
        if (saved["tree"] != null) {
            val source = saved["tree"] as? String
            if (source != null) {
                tree = Uri.parse(source)
                retry = state.getStringSet("selection", null)
            }
        }
        step.value = FolderStep.Interrupted
        alerts.complete(token, FolderStep.Interrupted)
    }

    fun reopenResults() {
        if (step.value == FolderStep.Choose) previous?.let { step.value = it }
    }

    fun dismiss(cardOnly: Boolean = false) {
        val current = step.value
        if (cardOnly && (current.busy || current is FolderStep.Review)) {
            hiddenCard.value = current::class
            return
        }
        if (current.busy) return
        if (current is FolderStep.Finished) {
            previous = current
            state.edit().putBoolean("dismissed", true).apply()
        } else if (token.isNotEmpty()) state.edit().clear().apply()
        token = ""
        retry = null
        step.value = FolderStep.Choose
        alerts.clear()
    }

    private fun begin(initial: FolderStep, work: suspend () -> FolderStep): Boolean {
        if (step.value.busy || app.ready.value != true) return false
        emptyRefresh.value = null
        token = UUID.randomUUID().toString()
        alerts.clear()
        stopping.value = false
        interrupted = false
        pending = work
        hiddenCard.value = null
        step.value = initial
        try {
            ContextCompat.startForegroundService(app, Intent(app, FolderService::class.java).setAction(token))
        } catch (_: RuntimeException) {
            failedStart()
            return false
        }
        return true
    }

    fun failedStart() {
        pending = null
        confirmed = null
        step.value = FolderStep.Interrupted
        state.edit().clear().putString("token", token).apply()
        alerts.complete(token, step.value)
    }

    fun execute(service: FolderService) {
        val work = pending ?: return
        pending = null
        val id = token
        val selection = confirmed
        confirmed = null
        job = app.scope.launch {
            val notifier = launch {
                while (true) {
                    delay(1000)
                    alerts.progress(id, step.value, stopping.value)
                }
            }
            val result = try {
                withContext(Dispatchers.IO) {
                    // Use the bounded discovery IDs, never provider paths as files.
                    // A retry must traverse the same SAF tree again and be confirmed.
                    if (selection != null) retry = selection.mapTo(hashSetOf()) { it.id.selectionKey() }
                    check(checkpoint(id).commit())
                }
                if (stopping.value) throw CancellationException()
                work()
            } catch (_: CancellationException) {
                val current = step.value
                if (current is FolderStep.Importing) current.finish(true) else FolderStep.Choose
            } catch (_: Exception) {
                if (step.value is FolderStep.Scanning) FolderStep.Unavailable else FolderStep.Interrupted
            }
            notifier.cancel()
            val final = when {
                interrupted -> FolderStep.Interrupted
                result is FolderStep.Review && result.emptyRefresh -> FolderStep.Choose
                result is FolderStep.Finished -> result.copy(entries = rows)
                else -> result
            }
            rows = mutableListOf()
            // Cancellation must not skip foreground teardown on the return from IO.
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.IO) {
                        if (final != FolderStep.Interrupted && final != FolderStep.Unavailable &&
                            final !is FolderStep.Review) retry = null
                        val editor = checkpoint(id)
                        if (final == FolderStep.Choose) editor.clear()
                        if (final is FolderStep.Finished) {
                            runCatching { details.save(id, final.entries) }
                            editor.putString("result", final.encodeResult())
                        }
                        editor.commit()
                    }
                } finally {
                    service.finishWork()
                    stopping.value = false
                    step.value = final
                    alerts.complete(id, final)
                    if (final == FolderStep.Choose && result is FolderStep.Review && result.emptyRefresh) {
                        emptyRefresh.value = id
                    }
                }
            }
        }
    }

    private fun checkpoint(id: String) = state.edit().clear().putString("token", id).also { editor ->
        retry?.let { editor.putString("tree", tree.toString()).putStringSet("selection", it) }
    }

    suspend fun lastReadableTree(): Uri? = withContext(Dispatchers.IO) {
        val prefs = app.getSharedPreferences("folder_scan", Context.MODE_PRIVATE)
        val resolver = app.contentResolver
        try {
            val recent = prefs.getStringSet("trees", emptySet()).orEmpty()
            val granted = resolver.persistedUriPermissions.filter { it.isReadPermission }
                .sortedByDescending { it.persistedTime }.map { it.uri.toString() }
            val saved = rescanTarget(prefs.getString("last_tree", null), recent, granted)
                ?: return@withContext null
            val uri = Uri.parse(saved)
            if (uri.scheme != "content" || !DocumentsContract.isTreeUri(uri)) return@withContext null
            val id = DocumentsContract.getTreeDocumentId(uri)
            if (id.isBlank() || id.endsWith(':')) return@withContext null
            // A persisted grant can outlive the directory or its provider.
            val root = DocumentsContract.buildDocumentUriUsingTree(uri, id)
            resolver.query(root, arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use {
                if (it.moveToFirst() && it.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR) uri else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    fun rescan(uri: Uri) {
        val current = step.value
        if (!current.allowsRescan(canRetry)) return
        if (current is FolderStep.Finished) dismiss()
        scan(uri, refresh = true)
    }

    fun scan(uri: Uri, refresh: Boolean = false) {
        if (step.value.busy) return
        if (!DocumentsContract.isTreeUri(uri) || uri.authority.isNullOrBlank()) {
            tree = Uri.EMPTY
            step.value = FolderStep.Unavailable
            return
        }
        if (tree != uri) retry = null
        tree = uri
        begin(FolderStep.Scanning(ScanCounts())) {
            withContext(Dispatchers.IO) {
                val resolver = app.contentResolver
                val prefs = app.getSharedPreferences("folder_scan", Context.MODE_PRIVATE)
                // Remember the choice even if the provider only grants temporary access.
                // A later pull must ask again rather than silently scanning an older tree.
                prefs.edit().putString("last_tree", uri.toString()).apply()
                try {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val recent = prefs.getStringSet("trees", emptySet()).orEmpty()
                    val granted = resolver.persistedUriPermissions.filter { it.isReadPermission }
                        .sortedByDescending { it.persistedTime }.map { it.uri.toString() }
                        .filter { it in recent && it != uri.toString() }.take(4)
                    prefs.edit().putStringSet("trees", granted.toSet() + uri.toString()).apply()
                } catch (_: RuntimeException) {
                    // Session-only providers can still be scanned.
                }
                val known = if (refresh) emptySet() else repository.sourceHints()
                val result = discover(DocumentsContract.getTreeDocumentId(uri), TreeChildren(resolver, uri), known, PdfCapability.available) {
                    step.value = FolderStep.Scanning(if (refresh) it.copy(found = 0) else it)
                }
                val review = if (refresh) repository.newFolderBooks(uri, result) {
                    step.value = FolderStep.Scanning(it)
                } else result
                val selection = FolderSelection(review.books)
                retry?.let(selection::restoreSelection)
                FolderStep.Review(review.counts, selection, retry?.size, refresh)
            }
        }
    }

    fun startImport(review: FolderStep.Review): Boolean {
        if (step.value !== review || review.selection.count == 0) return false
        val chosen = review.selection.chosen()
        confirmed = chosen
        return beginImport(review.selection.count) { operation, progress, item ->
            repository.importFolder(tree, chosen, operation, progress, item)
        }
    }

    fun importFiles(uris: List<Uri>) {
        if (uris.isEmpty() || step.value != FolderStep.Choose) return
        tree = Uri.EMPTY
        retry = null
        beginImport(uris.size) { operation, progress, item -> repository.importBooks(uris, progress, operation, item) }
    }

    private fun beginImport(total: Int, batch: suspend (
        (String, Boolean) -> Unit, (ImportSummary) -> Unit, (ImportResult?, Exception?) -> Unit,
    ) -> Unit): Boolean {
        val initial = FolderStep.Importing(total, ImportSummary(0, 0, 0, 0))
        return begin(initial) {
            var current = initial
            batch({ filename, converting ->
                current = current.copy(filename = filename, converting = converting)
                step.value = current
            }, { summary ->
                current = initial.copy(summary = summary)
                step.value = current
            }, { outcome, error ->
                rows.add(entry(current.filename, current.converting, outcome, error))
            })
            current.finish(false)
        }
    }

    fun stop(system: Boolean = false) {
        if (!step.value.busy) return
        if (system) interrupted = true
        stopping.value = true
        if (pending == null) job?.cancel()
    }
}

internal fun FolderStep.Importing.finish(cancelled: Boolean) =
    FolderStep.Finished(FolderResult.Completed(summary, total - summary.processed, cancelled && summary.processed < total))

internal fun FolderStep.Finished.encodeResult() = with(result.summary) {
    listOf(added, duplicate, relinked, failed, result.skipped, if (result.cancelled) 1 else 0).joinToString(",")
}

internal fun String.decodeResult(): FolderStep.Finished? {
    val fields = split(',').map { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: return null }
    if (fields.size != 6 || fields[5] > 1) return null
    return FolderStep.Finished(FolderResult.Completed(ImportSummary(fields[0], fields[1], fields[2], fields[3]),
        fields[4], fields[5] == 1))
}
