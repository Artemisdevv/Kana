package com.artemis.ebookreader.feature.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.library.FolderBook
import com.artemis.ebookreader.data.library.ScanCounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FolderScan(session: FolderSession, pickImmediately: Boolean = false, onResult: (FolderResult) -> Unit) {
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
    var picking by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        picking = false
        if (uri != null) session.scan(context, uri)
        else if (pickImmediately && step == FolderStep.Choose) close()
    }
    fun choose() {
        if (!picking) {
            picking = true
            try {
                picker.launch(session.tree.takeUnless { it == Uri.EMPTY })
            } catch (_: android.content.ActivityNotFoundException) {
                picking = false
                session.step.value = FolderStep.Unavailable
            }
        }
    }
    var launched by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (pickImmediately && !launched && step == FolderStep.Choose) {
            launched = true
            choose()
        }
    }
    val busy = step is FolderStep.Importing || step is FolderStep.Scanning
    val title = when (step) {
        is FolderStep.Review -> R.string.folder_select_title
        is FolderStep.Importing, is FolderStep.Finished -> R.string.add_books_title
        else -> R.string.folder_title
    }
    Dialog(::close, DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false,
        decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                TopAppBar(
                    title = { Text(stringResource(title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    navigationIcon = {
                        if (!busy) IconButton(::close) {
                            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.navigate_back))
                        }
                    },
                    actions = {
                        if (busy) TextButton(::close, enabled = !stopping) {
                            Text(stringResource(if (stopping) R.string.folder_stopping else R.string.library_cancel))
                        }
                    },
                )
                Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().weight(1f)) {
                    when (val current = step) {
                        FolderStep.Cancelled -> Unit
                        FolderStep.Choose, FolderStep.Unavailable ->
                            ChooseFolder(session, current == FolderStep.Unavailable, ::choose)
                        is FolderStep.Review -> Review(current, session.tree, ::choose) { session.startImport(current) }
                        is FolderStep.Scanning -> Operation(session.tree, R.string.folder_scanning) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Counts(current.counts)
                        }
                        is FolderStep.Importing -> Operation(session.tree,
                            if (current.converting) R.string.folder_converting else R.string.folder_importing) {
                            val done = current.summary.processed
                            current.filename?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                            LinearProgressIndicator({ done.toFloat() / current.total }, Modifier.fillMaxWidth())
                            Text(stringResource(R.string.folder_progress, done, current.total),
                                style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.folder_cancel_info), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        is FolderStep.Finished -> Completion(current.result, ::close)
                    }
                }
            }
        }
    }
}

@Composable
private fun ChooseFolder(session: FolderSession, unavailable: Boolean, choose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val recent by produceState<List<Uri>>(emptyList(), unavailable) {
        value = withContext(Dispatchers.IO) {
            val saved = context.getSharedPreferences("folder_scan", Context.MODE_PRIVATE)
                .getStringSet("trees", emptySet()).orEmpty()
            val grants = try {
                context.contentResolver.persistedUriPermissions
            } catch (_: RuntimeException) {
                emptyList()
            }
            grants.filter { it.isReadPermission && it.uri.toString() in saved }
                .sortedByDescending { it.persistedTime }.take(5).map { it.uri }
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (unavailable) {
            if (session.tree != Uri.EMPTY) FolderInfo(session.tree)
            Text(stringResource(R.string.folder_error), color = MaterialTheme.colorScheme.error)
        } else {
            Text(stringResource(R.string.folder_intro), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.folder_formats), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Button(choose, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Icon(painterResource(R.drawable.ic_scan_folder), null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.folder_choose))
        }
        if (recent.isNotEmpty()) {
            Text(stringResource(R.string.folder_recent), Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.titleMedium)
            recent.forEach { uri ->
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    FolderInfo(uri, Modifier.clickable { session.scan(context, uri) })
                }
            }
        }
    }
}

@Composable
private fun FolderInfo(tree: Uri, modifier: Modifier = Modifier, change: (() -> Unit)? = null) {
    val id = DocumentsContract.getTreeDocumentId(tree).trimEnd('/')
    val name = id.substringAfterLast('/').substringAfterLast(':').ifEmpty { id }
    val parent = id.removeSuffix(name).trimEnd('/').removePrefix("primary:").trimStart('/')
    val location = if (id.startsWith("primary:")) {
        listOf(stringResource(R.string.folder_internal), parent).filter { it.isNotBlank() }.joinToString(" / ")
    } else parent.trimEnd(':').ifEmpty { tree.authority.orEmpty() }
    ListItem(
        modifier = modifier,
        leadingContent = { Icon(painterResource(R.drawable.ic_scan_folder), null, tint = MaterialTheme.colorScheme.primary) },
        headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(location, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = change?.let { { TextButton(it) { Text(stringResource(R.string.folder_change)) } } },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun Operation(tree: Uri, title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        FolderInfo(tree)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.headlineSmall)
            content()
        }
    }
}

@Composable
private fun Counts(counts: ScanCounts) {
    val details = buildList {
        add(pluralStringResource(R.plurals.folder_directories, counts.directories, counts.directories))
        if (counts.skipped > 0) add(stringResource(R.string.folder_skipped, counts.skipped))
        if (counts.inaccessible > 0) add(stringResource(R.string.folder_inaccessible, counts.inaccessible))
    }
    Text(pluralStringResource(R.plurals.folder_found, counts.found, counts.found),
        style = MaterialTheme.typography.titleMedium)
    Text(details.joinToString(" · "), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (counts.limited) Text(stringResource(R.string.folder_limit), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun ColumnScope.Review(review: FolderStep.Review, tree: Uri, changeFolder: () -> Unit, start: () -> Unit) {
    val selection = review.selection
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    val visible = remember(selection, filter) { selection.visible(filter) }
    var selected by remember(selection) { mutableIntStateOf(selection.count) }
    var selectedHere by remember(selection, filter) { mutableIntStateOf(visible.count(selection::selected)) }
    fun change(indices: List<Int>, value: Boolean) {
        indices.forEach { selection.set(it, value) }
        val total = selection.count
        selectedHere += total - selected
        selected = total
    }
    LazyColumn(Modifier.weight(1f)) {
        item { FolderInfo(tree, change = changeFolder) }
        item { Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { Counts(review.counts) } }
        if (selection.books.isEmpty()) item {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.folder_empty), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.folder_formats), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else item {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(filter == null, { filter = null }, { Text(stringResource(R.string.folder_all)) })
                selection.formats.forEach { (format, count) ->
                    FilterChip(filter == format, { filter = format }, { Text("${format.uppercase()} ($count)") })
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.folder_selected, selected), Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge)
                val all = selectedHere == visible.size
                TextButton({ change(visible, !all) }) {
                    val type = filter?.uppercase()
                    Text(if (type == null) stringResource(if (all) R.string.folder_clear else R.string.folder_select)
                        else stringResource(if (all) R.string.folder_clear_type else R.string.folder_select_type, type))
                }
            }
            HorizontalDivider()
        }
        items(visible, key = { it }) { index ->
            BookRow(selection.books[index], selected > 0 && selection.selected(index)) { change(listOf(index), it) }
        }
    }
    Button(start, enabled = selected > 0, modifier = Modifier.padding(16.dp).fillMaxWidth().heightIn(min = 48.dp)) {
        Text(pluralStringResource(R.plurals.folder_import, selected, selected))
    }
}

@Composable
private fun BookRow(book: FolderBook, checked: Boolean, toggle: (Boolean) -> Unit) {
    val context = LocalContext.current
    val info = remember(book, context) {
        listOfNotNull(book.format.uppercase(), book.size?.let { Formatter.formatShortFileSize(context, it) },
            book.path.trimEnd('/').takeIf { it.isNotEmpty() }).joinToString(" · ")
    }
    ListItem(
        modifier = Modifier.toggleable(checked, role = Role.Checkbox, onValueChange = toggle),
        leadingContent = { Icon(painterResource(R.drawable.ic_settings_document), null) },
        headlineContent = { Text(book.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text(info, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (book.possibleMatch) Text(stringResource(R.string.folder_hint),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
        },
        trailingContent = { Checkbox(checked, onCheckedChange = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun ColumnScope.Completion(result: FolderResult.Completed, close: () -> Unit) {
    val summary = result.summary
    val title = when {
        result.cancelled -> R.string.folder_stopped
        summary.failed > 0 && summary.imported + summary.duplicate == 0 -> R.string.folder_failed
        summary.failed > 0 -> R.string.folder_partial
        else -> R.string.folder_complete
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.headlineMedium)
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(vertical = 8.dp)) {
                ResultRow(R.string.folder_added, summary.added)
                ResultRow(R.string.folder_existing, summary.duplicate)
                ResultRow(R.string.folder_repaired, summary.relinked)
                ResultRow(R.string.folder_failures, summary.failed)
                ResultRow(R.string.folder_unprocessed, result.skipped)
            }
        }
    }
    Button(close, Modifier.padding(16.dp).fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(R.string.folder_done))
    }
}

@Composable
private fun ResultRow(label: Int, count: Int) {
    if (count == 0) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f))
        Text(count.toString(), style = MaterialTheme.typography.titleMedium)
    }
}
