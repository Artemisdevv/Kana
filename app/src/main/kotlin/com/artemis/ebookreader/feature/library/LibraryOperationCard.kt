package com.artemis.ebookreader.feature.library

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R

internal data class LibraryOperation(
    val title: String, val summary: String, val action: String, val icon: Int,
    val active: Boolean = false, val fraction: Float? = null,
)

private fun found(count: Int) = if (count == 1) "1 book found" else "$count books found"

internal fun FolderStep.libraryOperation(): LibraryOperation? = when (this) {
    FolderStep.Choose -> null
    is FolderStep.Scanning -> LibraryOperation("Discovering books", found(counts.found), "View progress",
        R.drawable.ic_scan_folder, active = true)
    is FolderStep.Review -> LibraryOperation("Discovery complete", found(counts.found),
        "Review books", R.drawable.ic_scan_folder)
    is FolderStep.Importing -> LibraryOperation("Importing books", "${summary.processed} of $total processed",
        "View progress", R.drawable.ic_book, active = true, fraction = summary.processed.toFloat() / total)
    is FolderStep.Finished -> with(result.summary) {
        val icon = when {
            result.cancelled -> R.drawable.ic_archive_minus
            failed > 0 -> R.drawable.ic_settings_issue
            imported == 0 -> R.drawable.ic_settings_info
            else -> R.drawable.ic_archive_check
        }
        val counts = "$imported imported, $duplicate ${if (duplicate == 1) "duplicate" else "duplicates"}, $failed failed"
        LibraryOperation(result.heading, if (result.cancelled) "$imported imported, ${result.skipped} unprocessed" else counts,
            "View results", icon)
    }
    FolderStep.Unavailable, FolderStep.Interrupted -> LibraryOperation(
        requireNotNull(entryLabel), description(), "View details", R.drawable.ic_settings_issue)
}

@Composable
internal fun LibraryOperationCard(session: FolderSession, onOpen: () -> Unit, modifier: Modifier) {
    // Only this lazy item observes progress. The shelf observes presence changes.
    val step by session.step.collectAsStateWithLifecycle()
    val current = step
    val token = session.token
    val card = current.libraryOperation() ?: return
    val colors = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surfaceContainer) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(shape = MaterialTheme.shapes.medium, color = colors.secondaryContainer) {
                    Icon(painterResource(card.icon), null, Modifier.padding(10.dp).size(22.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(card.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    Text(card.summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                IconButton(onClick = {
                    if (session.token == token && session.step.value::class == current::class) {
                        session.dismiss(cardOnly = true)
                    }
                }) {
                    Icon(painterResource(R.drawable.ic_close_search), "Dismiss ${card.title}", Modifier.size(18.dp))
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End) {
                if (card.active) {
                    val bar = Modifier.weight(1f).padding(end = 12.dp).height(4.dp)
                    if (card.fraction == null) LinearProgressIndicator(bar)
                    else LinearProgressIndicator(progress = { card.fraction }, modifier = bar)
                }
                TextButton(onClick = { if (session.step.value != FolderStep.Choose) onOpen() }) { Text(card.action) }
            }
        }
    }
}
