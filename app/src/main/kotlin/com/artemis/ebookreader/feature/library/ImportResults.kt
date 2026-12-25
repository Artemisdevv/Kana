package com.artemis.ebookreader.feature.library

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.ZeroCornerSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ColumnScope.ImportResults(finished: FolderStep.Finished, close: () -> Unit) {
    val result = finished.result
    val counts = result.summary
    val groups = remember(finished) { finished.entries.groupBy { it.group } }
    var expanded by rememberSaveable { mutableIntStateOf(1 shl ImportGroup.Failed.ordinal) }
    val list = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(16.dp)) {
        item {
            val icon = when {
                result.cancelled -> R.drawable.ic_archive_minus
                counts.failed != 0 -> R.drawable.ic_settings_issue
                counts.imported == 0 -> R.drawable.ic_settings_info
                else -> R.drawable.ic_archive_check
            }
            Surface(shape = MaterialTheme.shapes.large, color = colors.secondaryContainer) {
                Icon(painterResource(icon), null, Modifier.padding(16.dp).size(32.dp))
            }
            Text(result.heading, Modifier.padding(top = 16.dp).semantics { heading() },
                style = MaterialTheme.typography.headlineMedium)
            val processed = counts.processed
            Text(if (processed == 1) "1 book processed" else "$processed books processed",
                Modifier.padding(top = 4.dp), color = colors.onSurfaceVariant)
            Row(Modifier.fillMaxWidth().padding(vertical = 20.dp).height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Count("Imported", counts.imported, colors.primary)
                Count("Duplicates", counts.duplicate, colors.secondary)
                Count("Failed", counts.failed, if (counts.failed > 0) colors.error else colors.onSurfaceVariant)
            }
            if (result.skipped > 0) Text("${result.skipped} unprocessed", Modifier.padding(bottom = 12.dp))
            if (counts.relinked > 0) Text("Imported includes ${counts.relinked} reconnected.",
                Modifier.padding(bottom = 12.dp), color = colors.onSurfaceVariant)
            if (finished.entries.size != processed) Text("Individual file details are unavailable for this import.")
        }
        for (group in ImportGroup.entries) {
            val entries = groups[group] ?: continue
            val mask = 1 shl group.ordinal
            val open = expanded and mask != 0
            item(key = group.name) {
                val shape = MaterialTheme.shapes.large
                Surface(Modifier.fillMaxWidth().padding(top = 12.dp),
                    shape = if (open) shape.copy(bottomStart = ZeroCornerSize, bottomEnd = ZeroCornerSize) else shape,
                    color = colors.surfaceContainerLow) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }
                        .clickable(role = Role.Button) { expanded = expanded xor mask }.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(painterResource(when (group) {
                            ImportGroup.Imported -> R.drawable.ic_book_checked
                            ImportGroup.Duplicate -> R.drawable.ic_passage_copy
                            ImportGroup.Failed -> R.drawable.ic_settings_issue
                        }), null, tint = colors.onSurfaceVariant)
                        Text("${group.label} (${entries.size})", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Icon(painterResource(R.drawable.ic_settings_chevron), null, Modifier.rotate(if (open) -90f else 90f))
                    }
                }
            }
            if (open) itemsIndexed(entries, key = { index, _ -> "${group.name}-$index" },
                contentType = { _, _ -> group }) { index, row ->
                Surface(Modifier.fillMaxWidth(), color = colors.surfaceContainerLow,
                    shape = if (index == entries.lastIndex) MaterialTheme.shapes.large.copy(
                        topStart = ZeroCornerSize, topEnd = ZeroCornerSize) else androidx.compose.ui.graphics.RectangleShape) {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        HorizontalDivider(color = colors.outlineVariant)
                        Text(row.name, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyLarge)
                        row.issue?.let { issue ->
                            Text(issue.reason, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelLarge,
                                color = colors.error)
                            Text(issue.detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
            if (group == ImportGroup.Failed) item { CopyReport(entries) }
        }
    }
    if (list.canScrollForward) HorizontalDivider(color = colors.outlineVariant)
    Button(close, Modifier.padding(16.dp, 12.dp).fillMaxWidth().heightIn(min = 52.dp)) { Text("Done") }
}

@Composable
private fun RowScope.Count(label: String, count: Int, tint: androidx.compose.ui.graphics.Color) {
    Surface(Modifier.weight(1f).fillMaxHeight(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(4.dp, 14.dp).semantics(mergeDescendants = true) {},
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(count.toString(), style = MaterialTheme.typography.headlineMedium, color = tint)
            Text(label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun CopyReport(rows: List<ImportEntry>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    TextButton(onClick = {
        scope.launch {
            val report = withContext(Dispatchers.Default) { failureReport(rows) }
            val copied = runCatching {
                val clip = ClipData.newPlainText("Kana import failures", report)
                if (Build.VERSION.SDK_INT >= 33) clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            }.isSuccess
            if (!copied || Build.VERSION.SDK_INT < 33) Toast.makeText(context,
                if (copied) "Failure report copied" else "Could not copy the report", Toast.LENGTH_SHORT).show()
        }
    }) {
        Icon(painterResource(R.drawable.ic_passage_copy), null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("Copy failure report")
    }
}
