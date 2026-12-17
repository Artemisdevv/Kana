package com.artemis.ebookreader.feature.history

import android.net.Uri

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.ui.repairMessage
import com.artemis.ebookreader.data.library.displayName
import com.artemis.ebookreader.data.library.matchesSearch
import com.artemis.ebookreader.data.library.ShelfBook
import com.artemis.ebookreader.data.library.ExternalPdfReading
import com.artemis.ebookreader.data.library.sourceLabel
import com.artemis.ebookreader.data.library.isPdf
import com.artemis.ebookreader.data.library.pdfPageProgress
import com.artemis.ebookreader.feature.library.LibraryViewModel
import com.artemis.ebookreader.ui.BookCover
import com.artemis.ebookreader.ui.EmptyScreen
import com.artemis.ebookreader.ui.Motion
import com.artemis.ebookreader.ui.readingPercentage
import com.artemis.ebookreader.ui.label
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date

@Composable
internal fun HistoryScreen(
    library: LibraryViewModel,
    search: String?,
    bottomPadding: Dp,
    wide: Boolean,
    onSearchChange: (String) -> Unit,
    onOpen: (String) -> Unit,
    onRemove: (String) -> Unit,
    onOpenExternal: (Uri) -> Unit,
    onRemoveExternal: (Uri) -> Unit,
) {
    val loadedHistory by library.history.collectAsStateWithLifecycle()
    val externalHistory by library.externalPdfHistory.collectAsStateWithLifecycle()
    val organization by library.organization.collectAsStateWithLifecycle()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val listState = rememberLazyListState()

    Column(Modifier.widthIn(max = if (wide) 760.dp else Dp.Unspecified).fillMaxSize()) {
        if (search != null) HistorySearchField(search, onSearchChange)
        val history = loadedHistory ?: return@Column
        val nameMode = organization?.displayName ?: return@Column
        val groups = remember(history, externalHistory, search, zone) {
            val term = search.orEmpty().trim()
            val imported = history.mapNotNull { book ->
                book.lastReadAt?.takeIf { book.matchesSearch(term) }?.let { HistoryItem.Imported(book, it) }
            }
            val external = externalHistory.filter {
                it.title.contains(term, ignoreCase = true) || term.equals("pdf", ignoreCase = true)
            }.map { HistoryItem.External(it) }
            (imported + external).sortedByDescending(HistoryItem::lastReadAt)
                .groupBy { historyDay(it.lastReadAt, zone) }
        }
        Box(Modifier.weight(1f)) {
            LazyColumn(state = listState, contentPadding = PaddingValues(bottom = bottomPadding)) {
                for ((day, books) in groups) {
                    item("date-$day") {
                        Text(
                            dateHeading(day, today, zone),
                            Modifier.animateItem(Motion.standard(Motion.Panel), Motion.placement(), Motion.standard(Motion.Panel))
                                .fillMaxWidth().padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 4.dp)
                                .semantics { heading() },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(books, key = HistoryItem::key) { item ->
                        val motion = Modifier.animateItem(
                            Motion.standard(Motion.Panel), Motion.placement(), Motion.standard(Motion.Panel),
                        )
                        when (item) {
                            is HistoryItem.Imported -> {
                                val book = item.shelf
                                HistoryRow(
                                    name = book.book.displayName(nameMode) ?: stringResource(R.string.untitled_book),
                                    cover = library.cover(book.book.assetSha256),
                                    available = book.available,
                                    section = book.repairMessage()?.let { stringResource(it) } ?: when {
                                        book.isPdf -> book.pdfPageProgress()?.label()
                                        book.sourceLabel != null -> listOfNotNull(
                                            book.sourceLabel, book.section,
                                        ).joinToString(" · ")
                                        else -> book.section
                                    },
                                    progression = book.progression.takeUnless { book.isPdf },
                                    lastReadAt = item.lastReadAt,
                                    onOpen = { onOpen(book.book.bookId) },
                                    onRemove = { onRemove(book.book.bookId) },
                                    modifier = motion,
                                )
                            }
                            is HistoryItem.External -> {
                                val record = item.record
                                val uri = remember(record.uri) { Uri.parse(record.uri) }
                                val progress = remember(record.checkpoint, record.pageCount) {
                                    pdfPageProgress(record.checkpoint, record.pageCount)
                                }
                                HistoryRow(
                                    name = record.title,
                                    cover = null,
                                    available = true,
                                    section = stringResource(R.string.history_external_pdf),
                                    progression = null,
                                    progressLabel = progress?.label(),
                                    lastReadAt = item.lastReadAt,
                                    onOpen = { onOpenExternal(uri) },
                                    onRemove = { onRemoveExternal(uri) },
                                    modifier = motion,
                                )
                            }
                        }
                    }
                }
            }
            HistoryEmpty(visible = groups.isEmpty(), hasHistory = history.isNotEmpty() || externalHistory.isNotEmpty())
        }
    }
}

private sealed interface HistoryItem {
    val key: String
    val lastReadAt: Long

    data class Imported(val shelf: ShelfBook, override val lastReadAt: Long) : HistoryItem {
        override val key get() = shelf.book.bookId
    }

    data class External(val record: ExternalPdfReading) : HistoryItem {
        override val key get() = "external-${record.uri}"
        override val lastReadAt get() = record.lastReadAt
    }
}

@Composable
private fun HistoryEmpty(visible: Boolean, hasHistory: Boolean) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(Motion.standard(Motion.Panel)),
        exit = fadeOut(Motion.standard(Motion.Feedback)),
    ) {
        if (hasHistory) {
            EmptyScreen(R.drawable.ic_search, R.string.history_no_matches, R.string.history_search_hint)
        } else {
            EmptyScreen(R.drawable.ic_history, R.string.history_empty_title, R.string.history_empty_body)
        }
    }
}

internal fun groupHistory(history: List<ShelfBook>, search: String, zone: ZoneId): Map<LocalDate, List<ShelfBook>> {
    val term = search.trim()
    return history.asSequence()
        .filter { it.matchesSearch(term) }
        .mapNotNull { book ->
            book.lastReadAt?.let { historyDay(it, zone) to book }
        }
        .groupBy(keySelector = { it.first }, valueTransform = { it.second })
}

private fun historyDay(time: Long, zone: ZoneId): LocalDate =
    Instant.ofEpochMilli(time).atZone(zone).toLocalDate()

@Composable
private fun dateHeading(day: LocalDate, today: LocalDate, zone: ZoneId): String {
    val daysAgo = ChronoUnit.DAYS.between(day, today)
    return when (daysAgo) {
        0L -> stringResource(R.string.history_today)
        1L -> stringResource(R.string.history_yesterday)
        in 2L..6L -> pluralStringResource(R.plurals.history_days_ago, daysAgo.toInt(), daysAgo.toInt())
        else -> DateFormat.getMediumDateFormat(LocalContext.current)
            .format(Date(day.atStartOfDay(zone).toInstant().toEpochMilli()))
    }
}

@Composable
private fun HistorySearchField(search: String, onSearchChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    OutlinedTextField(
        value = search,
        onValueChange = onSearchChange,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).focusRequester(focus),
        label = { Text(stringResource(R.string.search_history)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
private fun HistoryRow(
    name: String,
    cover: File?,
    available: Boolean,
    section: String?,
    progression: Double?,
    lastReadAt: Long,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier,
    progressLabel: String? = null,
) {
    val context = LocalContext.current
    Row(modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clickable(onClick = onOpen).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BookCover(cover, available, Modifier.size(width = 48.dp, height = 68.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val progress = progressLabel ?: progression?.takeIf { it in 0.0..1.0 }?.let { readingPercentage(it) }
                val time = DateFormat.getTimeFormat(context).format(Date(lastReadAt))
                val sectionLabel = section?.takeIf { label ->
                    label.isNotBlank() && (label.any(Char::isWhitespace) ||
                        label.substringAfterLast('.').lowercase() !in setOf("xhtml", "html", "htm"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (sectionLabel != null) {
                        HistoryDetail(sectionLabel, Modifier.weight(1f, fill = false))
                    }
                    val readingDetails = listOfNotNull(progress, time).joinToString(" · ")
                    if (readingDetails.isNotEmpty()) {
                        HistoryDetail(if (sectionLabel == null) readingDetails else "· $readingDetails")
                    }
                }
                if (!available) HistoryDetail(stringResource(R.string.file_missing_label))
            }
        }
        IconButton(onClick = onRemove) {
            Icon(
                painterResource(R.drawable.ic_remove_history),
                contentDescription = stringResource(R.string.remove_from_history, name),
            )
        }
    }
}

@Composable
private fun HistoryDetail(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
