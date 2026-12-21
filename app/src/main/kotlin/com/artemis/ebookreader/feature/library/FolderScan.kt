package com.artemis.ebookreader.feature.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.library.ScanCounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val Uri.folderLabel get() = DocumentsContract.getTreeDocumentId(this)

@Composable
internal fun FolderScan(session: FolderSession, onResult: (FolderResult) -> Unit) {
    val step by session.step.collectAsStateWithLifecycle()
    val stopping by session.stopping.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    fun close() {
        when (val current = session.step.value) {
            is FolderStep.Importing, is FolderStep.Scanning -> session.stop()
            else -> {
                session.step.value = FolderStep.Choose
                onResult((current as? FolderStep.Finished)?.result ?: FolderResult.Cancelled)
            }
        }
    }
    if (step == FolderStep.Cancelled) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val picker = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) session.scan(context, uri)
    }
    Dialog(::close, DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(::close, enabled = !stopping) {
                        Text(stringResource(when {
                            stopping -> R.string.folder_stopping
                            step is FolderStep.Finished -> R.string.folder_done
                            else -> R.string.library_cancel
                        }))
                    }
                }
                Text(stringResource(R.string.folder_title), style = MaterialTheme.typography.headlineSmall)
                if (step != FolderStep.Choose && session.tree != Uri.EMPTY) {
                    Text(session.tree.folderLabel, maxLines = 2, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                when (val current = step) {
                    FolderStep.Cancelled -> Unit
                    FolderStep.Choose, FolderStep.Unavailable -> {
                        val recent by produceState<List<Uri>>(emptyList(), current) {
                            value = withContext(Dispatchers.IO) {
                                val saved = context.getSharedPreferences("folder_scan", Context.MODE_PRIVATE)
                                    .getStringSet("trees", emptySet()).orEmpty()
                                val grants = try {
                                    context.contentResolver.persistedUriPermissions
                                } catch (_: RuntimeException) {
                                    emptyList()
                                }
                                grants
                                    .filter { it.isReadPermission && it.uri.toString() in saved }
                                    .sortedByDescending { it.persistedTime }.take(5).map { it.uri }
                            }
                        }
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (current == FolderStep.Unavailable) item {
                                Text(stringResource(R.string.folder_error), color = MaterialTheme.colorScheme.error)
                            }
                            item { Text(stringResource(R.string.folder_summary)) }
                            item { Button({ picker.launch(null) }) { Text(stringResource(R.string.folder_choose)) } }
                            if (recent.isNotEmpty()) item {
                                Text(stringResource(R.string.folder_recent), style = MaterialTheme.typography.titleMedium)
                            }
                            items(recent) { uri ->
                                OutlinedButton({ session.scan(context, uri) }) { Text(uri.folderLabel) }
                            }
                        }
                    }
                    is FolderStep.Scanning -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Counts(current.counts)
                    }
                    is FolderStep.Review -> Review(current) { session.startImport(current) }
                    is FolderStep.Importing -> {
                        LinearProgressIndicator({ current.summary.processed.toFloat() / current.total }, Modifier.fillMaxWidth())
                        Text(stringResource(R.string.folder_importing, current.summary.processed, current.total))
                    }
                    is FolderStep.Finished -> LazyColumn {
                        item {
                            val result = current.result
                            Text(stringResource(if (result.cancelled) R.string.folder_stopped else R.string.folder_complete),
                                style = MaterialTheme.typography.titleMedium)
                            with(result.summary) {
                                Text(stringResource(R.string.folder_report, added, duplicate, relinked, failed, result.skipped))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Counts(counts: ScanCounts) {
    Text(stringResource(R.string.folder_counts, counts.found, counts.directories, counts.skipped, counts.inaccessible))
    if (counts.limited) Text(stringResource(R.string.folder_limit), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun ColumnScope.Review(review: FolderStep.Review, start: () -> Unit) {
    val selection = review.selection
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    val visible = remember(selection, filter) { selection.visible(filter) }
    var selected by remember(selection) { mutableIntStateOf(selection.count) }
    fun change(indices: List<Int>, value: Boolean) {
        indices.forEach { selection.set(it, value) }
        selected = selection.count
    }
    LazyColumn(Modifier.weight(1f)) {
        item { Counts(review.counts) }
        if (selection.books.isNotEmpty()) item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(filter == null, { filter = null }, { Text(stringResource(R.string.folder_all)) })
                selection.formats.forEach { (format, count) ->
                    FilterChip(filter == format, { filter = format }, { Text("${format.uppercase()} ($count)") })
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton({ change(visible, true) }) { Text(stringResource(R.string.folder_select)) }
                TextButton({ change(visible, false) }) { Text(stringResource(R.string.folder_clear)) }
            }
        }
        items(visible, key = { it }) { index ->
            val book = selection.books[index]
            val checked = selected > 0 && selection.selected(index)
            ListItem(
                modifier = Modifier.toggleable(checked, role = Role.Checkbox) { change(listOf(index), it) },
                headlineContent = { Text(book.name) },
                supportingContent = {
                    Text(buildString {
                        append(book.format.uppercase())
                        if (book.path.isNotEmpty()) append(" · ").append(book.path)
                        if (book.possibleMatch) append('\n').append(stringResource(R.string.folder_hint))
                    })
                },
                trailingContent = { Checkbox(checked, onCheckedChange = null) },
            )
        }
    }
    Button(start, enabled = selected > 0, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.folder_import, selected))
    }
}
