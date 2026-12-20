package com.artemis.ebookreader.feature.library

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.ui.repairMessage
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.library.ShelfBook
import com.artemis.ebookreader.data.library.displayName
import com.artemis.ebookreader.data.storage.currentFilename
import com.artemis.ebookreader.feature.settings.SettingsColumn
import com.artemis.ebookreader.feature.settings.SettingsGroup
import com.artemis.ebookreader.ui.BookCover
import com.artemis.ebookreader.ui.BookCoverMotion
import com.artemis.ebookreader.ui.EmptyScreen
import com.artemis.ebookreader.ui.readingPercentage
import com.artemis.ebookreader.ui.label
import com.artemis.ebookreader.data.library.isPdf
import com.artemis.ebookreader.data.library.pdfPageProgress
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.map

@Composable
internal fun BookDetailsScreen(
    bookId: String,
    library: LibraryViewModel,
    bottomPadding: Dp,
    onOpen: (String) -> Unit,
    preview: ShelfBook?,
    coverMotion: BookCoverMotion?,
) {
    val details by remember(bookId, library) { library.details(bookId).map { Result.success(it) } }
        .collectAsStateWithLifecycle(initialValue = null)
    val organization by library.organization.collectAsStateWithLifecycle()
    val entry = details?.getOrNull()
    if (details != null && entry == null) {
        EmptyScreen(R.drawable.ic_book, R.string.library_details_unavailable, R.string.library_details_unavailable_body)
        return
    }
    val nameMode = organization?.displayName ?: return
    val shelf = entry?.shelf ?: preview ?: return
    val book = shelf.book
    val name = book.displayName(nameMode) ?: stringResource(R.string.untitled_book)
    val filename = currentFilename(book.sourceName, shelf.format)
    val format = shelf.format.substringBefore('.').uppercase(Locale.ROOT)
    val locale = LocalConfiguration.current.locales[0]
    val language = remember(book.language, locale) {
        book.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }?.let { tag ->
            Locale.forLanguageTag(tag).getDisplayName(locale).ifBlank { tag }
        }
    }
    val pdf = shelf.pdfPageProgress()
    val fraction = if (shelf.isPdf) pdf?.fraction else shelf.progression?.takeIf { it.isFinite() && it in 0.0..1.0 }
    val progress = fraction ?: if (shelf.lastReadAt == null) 0.0 else null
    val unavailable = stringResource(R.string.library_metadata_unavailable)
    val pageLabel = pdf?.label()
    val progressLabel = when {
        shelf.isPdf -> pageLabel ?: if (shelf.lastReadAt == null) stringResource(R.string.library_unread) else unavailable
        progress == null -> unavailable
        else -> readingPercentage(progress)
    }
    val context = LocalContext.current

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        SettingsColumn(bottomPadding, Modifier.widthIn(max = 720.dp)) {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                        BookCover(
                            library.cover(book.assetSha256),
                            shelf.available,
                            motion = coverMotion,
                            fitWithin = DpSize(minOf(maxWidth * 0.55f, 260.dp), 380.dp),
                        )
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            name,
                            modifier = Modifier.fillMaxWidth().semantics { heading() },
                            style = MaterialTheme.typography.headlineSmall,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            book.authorLine.ifBlank { stringResource(R.string.unknown_author) },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        if (filename != null) {
                            Text(
                                filename,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    Text(
                        listOfNotNull(format, language).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (progress != null) {
                            LinearProgressIndicator(progress = { progress.toFloat() }, modifier = Modifier.fillMaxWidth())
                        }
                        Text(progressLabel, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                    }
                    shelf.repairMessage()?.let { message ->
                        Text(
                            stringResource(message),
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                    }
                    if (!shelf.available) LocateBook(book)
                    else Button(onClick = { onOpen(bookId) }) {
                        Text(
                            stringResource(if (shelf.lastReadAt == null) R.string.library_start_reading else R.string.continue_book),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
            SettingsGroup(R.string.library_book_information) {
                DetailValue(R.string.library_embedded_title, book.title.trim().ifBlank { unavailable })
                DetailValue(R.string.library_sort_author, book.authorLine.ifBlank { stringResource(R.string.unknown_author) })
                language?.let { DetailValue(R.string.library_language, it) }
                book.publisher?.takeUnless(String::isBlank)?.let { DetailValue(R.string.library_publisher, it) }
                book.identifier?.takeUnless(String::isBlank)?.let { DetailValue(R.string.library_identifier, it) }
            }
            SettingsGroup(R.string.library_file_information) {
                DetailValue(R.string.library_filename, filename ?: unavailable)
                book.originalFilename?.takeIf { it != filename }?.let {
                    DetailValue(R.string.library_original_filename, it)
                }
                DetailValue(R.string.library_file_format, format)
                book.pdfPageCount?.let { DetailValue(R.string.library_pdf_page_count, it.toString()) }
                shelf.fileSize?.takeIf { it > 0 }?.let {
                    DetailValue(R.string.library_sort_file_size, Formatter.formatFileSize(context, it))
                }
                book.importedAt.takeIf { it > 0 }?.let {
                    DetailValue(R.string.library_sort_date_imported, DateFormat.getMediumDateFormat(context).format(Date(it)))
                }
            }
            SettingsGroup(R.string.library_reading_information) {
                if (shelf.isPdf) {
                    pageLabel?.let { DetailValue(R.string.library_pdf_current_page, it) }
                } else {
                    entry?.chapter?.let { DetailValue(R.string.library_current_chapter, it) }
                }
                DetailValue(R.string.library_reading_progress, progressLabel)
                val lastRead = shelf.lastReadAt?.let {
                    val date = Date(it)
                    stringResource(
                        R.string.library_date_time,
                        DateFormat.getMediumDateFormat(context).format(date),
                        DateFormat.getTimeFormat(context).format(date),
                    )
                } ?: stringResource(R.string.library_never_read)
                DetailValue(R.string.library_sort_last_read, lastRead)
                if (entry != null) {
                    DetailValue(R.string.library_details_bookmarks, java.text.NumberFormat.getIntegerInstance(locale).format(entry.bookmarkCount))
                }
            }
        }
    }
}

@Composable
private fun DetailValue(@StringRes label: Int, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
