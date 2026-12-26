package com.artemis.ebookreader.app

import com.artemis.ebookreader.pdf.PdfCapability
import com.artemis.ebookreader.data.backup.*
import java.text.DateFormat
import java.util.Date
import java.util.Locale

internal val Category.label get() = when (this) {
    Category.FILES -> "Book files"
    Category.PROGRESS -> "Reading progress"
    Category.HISTORY -> "Reading history"
    Category.READER -> "Reader preferences"
    Category.SETTINGS -> "App settings"
    else -> name.lowercase().replaceFirstChar { it.uppercase() }
}
internal fun Set<Category>.labels() = joinToString { it.label }
internal fun stamp(time: Long) = DateFormat.getDateTimeInstance().format(Date(time))
internal fun sizeText(bytes: Long): String {
    val index = listOf(1L, 1024L, 1048576L, 1073741824L).indexOfLast { bytes >= it }.coerceAtLeast(0)
    return String.format(Locale.getDefault(), "%.1f %s", bytes.toDouble() / (1L shl (10 * index)),
        listOf("B", "KiB", "MiB", "GiB")[index])
}
internal data class ExportChoice(val full: Boolean, val compression: Compression = Compression.BALANCED) {
    val categories = if (full) Category.full else Category.readingOnly
}

internal data class Selection(val categories: Set<Category>, val replace: Boolean = false,
    val opt: Set<String> = emptySet()) {
    fun options(preview: RestorePreview): RestoreOptions {
        require(preview.verified && categories.isNotEmpty() && preview.categories.containsAll(categories))
        val keys = buildSet {
            if (Category.READER in categories) addAll(readerKeys + pdfKeys)
            if (Category.SETTINGS in categories) addAll(appKeys)
        }
        return RestoreOptions(categories.toSet(), replace, preview.manifestHash,
            keys - optIns + opt.intersect(preview.choices).intersect(keys), if (replace) preview.revision else null)
    }
}

internal enum class Task(val title: String) {
    Export("Creating backup"), Inspect("Checking backup"), Review("Checking selection"), Restore("Restoring backup")
}
internal sealed interface Panel {
    data object Home : Panel
    data class Running(val task: Task, val stage: String = "Preparing", val bytes: Long = 0,
        val total: Long? = null, val books: Int? = null, val records: Int? = null,
        val cancellable: Boolean = true, val stopping: Boolean = false) : Panel {
        fun stop() = if (cancellable) copy(stopping = true) else this
        val fraction get() = total?.takeIf { it > 0 && bytes in 0..it }?.let { bytes.toDouble().div(it).toFloat() }
        val description get() = buildList {
            add(if (!cancellable) "Safely finishing restoration" else if (stopping) "Cancelling" else stage)
            if (bytes > 0 || total != null) add(sizeText(bytes) + (total?.let { " of " + sizeText(it) } ?: ""))
            books?.let { add("$it books") }
            records?.let { add("$it records") }
        }.joinToString(" · ")
    }
    data class Preview(val info: RestorePreview, val selection: Selection, val reviewed: RestoreOptions? = null,
        val filename: String? = null) : Panel {
        val needsConfirmation get() = selection.replace && reviewed == null
        val actionLabel get() = when {
            reviewed != null && selection.replace -> "Replace selected data"
            selection.categories == info.categories -> "Restore backup"
            else -> "Restore selected data"
        }
    }
    data class Result(val title: String, val detail: String) : Panel
}
internal fun BackupResult.completionTime(clock: () -> Long = System::currentTimeMillis): Long? =
    if (this is BackupResult.Success) clock() else null

internal fun exportIssue(cancelled: Boolean, removed: Boolean, limit: Boolean = false,
    invalidCheckpoint: Boolean = false) = Panel.Result(
    if (cancelled) "Backup cancelled" else "Backup failed",
    (if (invalidCheckpoint) "An external PDF has an invalid saved position. Deselect Reading history and try again, or reopen the original PDF to save a new position. "
    else if (limit) "This backup exceeds Kana's restore limits. Select fewer categories and try again. "
    else if (cancelled) "" else "Check storage and write access, then create a new backup. ") +
        if (removed) "The unfinished file was removed." else "Check the destination for a partial file and delete it.")

internal fun restored(result: RestoreResult.Success): Panel.Result {
    val p = result.preview
    val c = result.counts
    val warnings = buildList {
        if (result.cleanupPending) add("Restart Kana to finish cleanup.")
        if (result.recovery == Recovery.COMPLETED) add("An earlier restore was recovered.")
        if (p.awaiting > 0) add("${p.awaiting} books need reimport.")
        if (PdfCapability.available && p.externalReferences > 0) add("Review external PDF positions in Backup & restore. Only matching fingerprints can be linked.")
        if (c.unresolved > 0 || c.skipped > 0 || p.conflicts.isNotEmpty()) add("Some data was skipped, preserved separately or merged with local changes.")
        addAll(p.warnings.filter { it.startsWith("Unsupported") || it.startsWith("Some files") })
    }
    return Panel.Result(if (warnings.isEmpty()) "Restore complete" else "Restored with warnings",
        "${p.newBooks} new books · ${p.changedExisting} existing books updated\n" +
            "${p.savedBookmarks} bookmarks · ${p.savedHighlights} highlights\n" +
            "${c.skipped} skipped · ${c.unresolved} unresolved\n" + warnings.joinToString("\n"))
}

internal fun startupOutcome(recovered: Recovery, pending: String?): Panel.Result? = when {
    recovered == Recovery.COMPLETED -> Panel.Result("Restoration recovered", "Kana finished applying the interrupted restoration. Check your library.")
    pending == Task.Export.name -> Panel.Result("Backup interrupted", "Check the provider for a partial file. Create a fresh backup.")
    pending != null || recovered == Recovery.DISCARDED -> Panel.Result("Operation interrupted", "Check your library before inspecting the backup again.")
    else -> null
}
