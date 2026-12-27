package com.artemis.ebookreader.feature.library

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import com.artemis.ebookreader.ui.Motion
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.library.BookFormat
import com.artemis.ebookreader.data.preferences.BookDisplayName
import com.artemis.ebookreader.data.preferences.LibrarySortBy
import com.artemis.ebookreader.data.preferences.LibrarySortOrder

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibrarySortButton(library: LibraryViewModel) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    IconButton(onClick = { expanded = true }) {
        Icon(painterResource(R.drawable.ic_sort), stringResource(R.string.library_sort))
    }
    if (expanded) {
        ModalBottomSheet(
            onDismissRequest = { expanded = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                Text(
                    stringResource(R.string.library_sort),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                )
                LibrarySortOptions(library)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibrarySortOptions(library: LibraryViewModel) {
    val loaded by library.organization.collectAsStateWithLifecycle()
    val preferences = loaded ?: return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        SortHeading(R.string.library_display_name)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            BookDisplayName.entries.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = preferences.displayName == mode,
                    onClick = { library.setDisplayName(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index, BookDisplayName.entries.size),
                ) {
                    Text(stringResource(if (mode == BookDisplayName.Filename) R.string.library_name_filename else R.string.library_name_title))
                }
            }
        }
        SortCaption(if (preferences.displayName == BookDisplayName.Filename) R.string.library_name_filename_hint else R.string.library_name_title_hint)
        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        SortHeading(R.string.library_sort_by)
        Column(Modifier.selectableGroup()) {
            for (sort in LibrarySortBy.entries) {
                val selected = preferences.sortBy == sort
                Row(
                    Modifier.fillMaxWidth()
                        .selectable(selected, role = Role.RadioButton) { library.setSortBy(sort) }
                        .heightIn(min = 48.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = null)
                    Text(stringResource(sort.label), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        SortHeading(R.string.settings_library_sort)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            LibrarySortOrder.entries.forEachIndexed { index, order ->
                SegmentedButton(
                    selected = preferences.sortOrder == order,
                    onClick = { library.setSortOrder(order) },
                    shape = SegmentedButtonDefaults.itemShape(index, LibrarySortOrder.entries.size),
                ) {
                    Text(stringResource(if (order == LibrarySortOrder.Ascending) R.string.library_sort_ascending else R.string.library_sort_descending))
                }
            }
        }
        val ascending = preferences.sortOrder == LibrarySortOrder.Ascending
        SortCaption(
            when (preferences.sortBy) {
                LibrarySortBy.Name, LibrarySortBy.Author -> if (ascending) R.string.library_sort_az else R.string.library_sort_za
                LibrarySortBy.DateImported, LibrarySortBy.LastRead -> if (ascending) R.string.library_sort_oldest else R.string.library_sort_newest
                LibrarySortBy.FileSize -> if (ascending) R.string.library_sort_smallest else R.string.library_sort_largest
            },
        )
        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        SortHeading(R.string.library_file_type)
        FileTypeGroup(preferences.fileTypes, library::setFileTypeIncluded)
    }
}

@Composable
internal fun FileTypeGroup(included: Set<BookFormat>, onChange: (BookFormat, Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val labels = LibraryFileTypeOptions.map { stringResource(it.second) }
    val sizes = labels.map { measurer.measure(it, style, softWrap = false).size }
    val density = LocalDensity.current
    val minWidth = with(density) { sizes.maxOf { it.width }.toDp() + 24.dp }
    val height = with(density) { maxOf(48.dp, sizes.maxOf { it.height }.toDp() + 12.dp) }
    val gap = 3.dp
    BoxWithConstraints(
        Modifier.fillMaxWidth().background(colors.surfaceContainerHighest, RoundedCornerShape(height / 2 + gap))
            .padding(gap),
    ) {
        val available = maxWidth
        val columns = ((available + gap) / (minWidth + gap)).toInt().coerceIn(1, 3)
        val rows = (labels.size + columns - 1) / columns
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            repeat(rows) { row ->
                val count = labels.size / rows + if (row < labels.size % rows) 1 else 0
                val start = row * (labels.size / rows) + minOf(row, labels.size % rows)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    repeat(count) { column ->
                        val index = start + column
                        val format = LibraryFileTypeOptions[index].first
                        val checked = format in included
                        val radius by animateDpAsState(if (checked) height / 2 else 6.dp,
                            Motion.standard(Motion.Panel), label = "Format corners")
                        val fill by animateColorAsState(if (checked) colors.primaryContainer else colors.surfaceContainerLow,
                            Motion.standard(Motion.Panel), label = "Format fill")
                        val ink by animateColorAsState(if (checked) colors.onPrimaryContainer else colors.onSurface,
                            Motion.standard(Motion.Panel), label = "Format label")
                        fun corner(outer: Boolean) = if (outer) height / 2 else radius
                        val shape = RoundedCornerShape(
                            topStart = corner(row == 0 && column == 0),
                            topEnd = corner(row == 0 && column == count - 1),
                            bottomStart = corner(row == rows - 1 && column == 0),
                            bottomEnd = corner(row == rows - 1 && column == count - 1),
                        )
                        Box(Modifier.weight(1f).height(height).clip(shape).background(fill)
                            .toggleable(checked, enabled = !checked || included.size > 1, role = Role.Checkbox) {
                                onChange(format, it)
                            }, contentAlignment = Alignment.Center) {
                            Text(labels[index], color = ink, style = style, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

private val LibraryFileTypeOptions = listOf(
    BookFormat.Epub to R.string.library_file_type_epub,
    BookFormat.Pdf to R.string.library_file_type_pdf,
    BookFormat.Fb2 to R.string.library_file_type_fb2,
    BookFormat.Mobi to R.string.library_file_type_mobi,
    BookFormat.Azw3 to R.string.library_file_type_azw3,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryDisplayNameOptions(library: LibraryViewModel) {
    val loaded by library.organization.collectAsStateWithLifecycle()
    val preferences = loaded ?: return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            BookDisplayName.entries.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = preferences.displayName == mode,
                    onClick = { library.setDisplayName(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index, BookDisplayName.entries.size),
                ) {
                    Text(stringResource(if (mode == BookDisplayName.Filename) R.string.library_name_filename else R.string.library_name_title))
                }
            }
        }
        SortCaption(if (preferences.displayName == BookDisplayName.Filename) R.string.library_name_filename_hint else R.string.library_name_title_hint)
    }
}

@Composable
internal fun LibrarySortingOptions(library: LibraryViewModel) {
    val loaded by library.organization.collectAsStateWithLifecycle()
    val preferences = loaded ?: return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        SortHeading(R.string.library_sort_by)
        Column(Modifier.selectableGroup()) {
            for (sort in LibrarySortBy.entries) {
                val selected = preferences.sortBy == sort
                Row(
                    Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) { library.setSortBy(sort) }
                        .heightIn(min = 48.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = null)
                    Text(stringResource(sort.label), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SortHeading(R.string.settings_library_sort)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            LibrarySortOrder.entries.forEachIndexed { index, order ->
                SegmentedButton(
                    selected = preferences.sortOrder == order,
                    onClick = { library.setSortOrder(order) },
                    shape = SegmentedButtonDefaults.itemShape(index, LibrarySortOrder.entries.size),
                ) { Text(stringResource(if (order == LibrarySortOrder.Ascending) R.string.library_sort_ascending else R.string.library_sort_descending)) }
            }
        }
        SortCaption(when (preferences.sortBy) {
            LibrarySortBy.Name, LibrarySortBy.Author -> if (preferences.sortOrder == LibrarySortOrder.Ascending) R.string.library_sort_az else R.string.library_sort_za
            LibrarySortBy.DateImported, LibrarySortBy.LastRead -> if (preferences.sortOrder == LibrarySortOrder.Ascending) R.string.library_sort_oldest else R.string.library_sort_newest
            LibrarySortBy.FileSize -> if (preferences.sortOrder == LibrarySortOrder.Ascending) R.string.library_sort_smallest else R.string.library_sort_largest
        })
    }
}

private val LibrarySortBy.label: Int
    get() = when (this) {
        LibrarySortBy.Name -> R.string.library_sort_name
        LibrarySortBy.Author -> R.string.library_sort_author
        LibrarySortBy.DateImported -> R.string.library_sort_date_imported
        LibrarySortBy.LastRead -> R.string.library_sort_last_read
        LibrarySortBy.FileSize -> R.string.library_sort_file_size
    }

@Composable
private fun SortHeading(@StringRes title: Int) {
    Text(
        stringResource(title),
        Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
    )
}

@Composable
private fun SortCaption(@StringRes caption: Int) {
    Text(
        stringResource(caption),
        Modifier.padding(top = 4.dp, bottom = 4.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
