package com.artemis.ebookreader.feature.library

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.library.ShelfBook
import com.artemis.ebookreader.data.library.BookFormat
import com.artemis.ebookreader.data.library.pdfPageProgress
import com.artemis.ebookreader.data.preferences.LibraryLayout
import com.artemis.ebookreader.data.preferences.LibraryViewMode
import com.artemis.ebookreader.ui.BookCover
import com.artemis.ebookreader.ui.BookCoverMotion
import com.artemis.ebookreader.ui.BookRow
import com.artemis.ebookreader.ui.repairMessage
import com.artemis.ebookreader.ui.BookRowCoverHeight
import com.artemis.ebookreader.ui.BookSelectionMark
import com.artemis.ebookreader.ui.libraryBookGesture
import com.artemis.ebookreader.ui.label
import com.artemis.ebookreader.ui.EmptyScreen
import com.artemis.ebookreader.ui.Motion
import com.artemis.ebookreader.ui.transitionInput

internal const val OperationKey = "library-operation"
private const val GridCoverRatio = 2f / 3f

@Composable
internal fun LibraryScreen(
    library: LibraryViewModel,
    layout: LibraryLayout,
    bottomPadding: Dp,
    wide: Boolean = false,
    searchQuery: String? = null,
    header: @Composable (String?, LibrarySelection?, Set<String>) -> Unit = { _, _, _ -> },
    onBookAction: (ShelfBook, LibraryBookAction) -> Unit = { _, _ -> },
    active: Boolean = true,
    reveals: LibraryScrollReveal = remember { LibraryScrollReveal() },
    coverMotion: ((String, LibraryViewMode, () -> Boolean) -> BookCoverMotion)? = null,
    folders: FolderSession? = null,
    operationCard: (@Composable (Modifier) -> Unit)? = null,
    onOpen: (String) -> Unit,
) {
    val books by library.sortedBooks.collectAsStateWithLifecycle()
    val organization by library.organization.collectAsStateWithLifecycle()
    val selection by library.selection.collectAsStateWithLifecycle()
    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    // Reserve space at the end without changing the visible viewport used by cover transitions.
    val contentBottom = bottomPadding + if (selection == null && searchQuery == null) 80.dp else 0.dp
    val excludedBottom = with(LocalDensity.current) { bottomPadding.roundToPx() }
    val rowCoverHeight = with(LocalDensity.current) { BookRowCoverHeight.roundToPx() }
    // Lazy layouts normally anchor the first visible book by key when a new
    // item precedes it. Only pin the start if the user was already at the top.
    val hasCard = operationCard != null
    var hadCard by rememberSaveable { mutableStateOf(hasCard) }
    if (hadCard != hasCard) SideEffect {
        if (hasCard) {
            if (!gridState.canScrollBackward && !gridState.isScrollInProgress) gridState.requestScrollToItem(0)
            if (!listState.canScrollBackward && !listState.isScrollInProgress) listState.requestScrollToItem(0)
        }
        hadCard = hasCard
    }
    var lastMode by rememberSaveable { mutableStateOf(layout.mode) }
    LaunchedEffect(layout.mode) {
        if (layout.mode != lastMode) {
            if (layout.mode == LibraryViewMode.Grid) {
                gridState.requestScrollToItem(listState.firstVisibleItemIndex)
            } else {
                listState.requestScrollToItem(gridState.firstVisibleItemIndex)
            }
            lastMode = layout.mode
        }
    }
    val term = searchQuery.orEmpty().trim()
    val fileTypes = organization?.fileTypes
    val filtersByFileType = organization?.filtersByFileType == true
    val filteredBooks = remember(books, term, fileTypes) {
        if (fileTypes == null) null else books?.filter { it.shelf.matchesLibraryFilters(term, fileTypes) }
    }
    val selectableIds = remember(filteredBooks) {
        filteredBooks.orEmpty().filter { it.shelf.originalAvailable }.mapTo(mutableSetOf()) { it.shelf.book.bookId }
    }
    val visibleSelection = remember(selection, selectableIds) { selection?.visible(selectableIds) }
    LaunchedEffect(selectableIds, filteredBooks != null, selection?.session) {
        if (filteredBooks != null) library.restrictSelection(selectableIds)
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            val total = books?.size
            val count = when {
                total == null || filteredBooks == null -> null
                searchQuery == null && !filtersByFileType -> stringResource(R.string.library_total_count, total)
                else -> stringResource(R.string.library_filtered_count, filteredBooks.size, total)
            }
            header(count, visibleSelection, selectableIds)
            if (total == null || filteredBooks == null) return@Column

            LibraryRefresh(Modifier.weight(1f).fillMaxWidth(), folders, library, active && selection == null,
                atTop = {
                    if (layout.mode == LibraryViewMode.Grid) !gridState.canScrollBackward
                    else !listState.canScrollBackward
                }) {
                Box(Modifier.fillMaxSize()) {
                    AnimatedContent(
                        targetState = layout.mode,
                        modifier = Modifier.fillMaxSize(),
                        transitionSpec = { Motion.fadeThrough().using(null) },
                        label = "Library layout",
                    ) { mode ->
                        val grid = mode == LibraryViewMode.Grid
                        val hideUntilVisible = trackLibraryViewport(
                            reveals, filteredBooks, active && mode == layout.mode,
                            gridState.takeIf { grid }, listState.takeUnless { grid }, layout.columns, wide,
                            bottomPadding,
                        )
                        Box(
                            Modifier.fillMaxSize().transitionInput(mode == layout.mode),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            if (grid) {
                                val spacing = if (layout.columns < 5) 10.dp else 6.dp
                                LazyVerticalGrid(
                                    columns = if (wide) GridCells.Adaptive(124.dp) else GridCells.Fixed(layout.columns),
                                    modifier = Modifier.widthIn(max = if (wide) 1280.dp else Dp.Unspecified),
                                    state = gridState,
                                    contentPadding = PaddingValues(start = 12.dp, top = 8.dp, end = 12.dp, bottom = contentBottom + 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(if (wide) 12.dp else spacing),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    if (operationCard != null) item(key = OperationKey, span = { GridItemSpan(maxLineSpan) }) {
                                        operationCard(Modifier.animateItem(Motion.standard(Motion.Panel),
                                            Motion.placement(), Motion.standard(Motion.Feedback)))
                                    }
                                    items(filteredBooks, key = { it.shelf.book.bookId }) { item ->
                                        val entry = item.shelf
                                        val book = entry.book
                                        val id = book.bookId
                                        val selected = visibleSelection?.ids?.contains(book.bookId)
                                        val open = {
                                            if (selected == null && !entry.available) onBookAction(entry, LibraryBookAction.Details)
                                            else if (selected == null) onOpen(book.bookId)
                                            else library.toggleSelection(book.bookId, selectableIds)
                                        }
                                        BookActionAnchor(
                                            entry, onBookAction,
                                            Modifier.animateItem(Motion.standard(Motion.Panel), Motion.placement(), Motion.standard(Motion.Panel))
                                                .then(reveals.modifier(id, hideUntilVisible)),
                                            selectionMode = selected != null,
                                        ) { onLongClick ->
                                            val outline = if (selected == true) {
                                                Modifier.border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.small)
                                            } else Modifier
                                            Column(
                                                modifier = Modifier.fillMaxWidth().then(outline)
                                                    .libraryBookGesture(selected, entry.originalAvailable, open, onLongClick, Role.Button),
                                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                BookCover(
                                                    library.cover(book.assetSha256),
                                                    entry.available,
                                                    Modifier.fillMaxWidth().aspectRatio(GridCoverRatio),
                                                    coverMotion?.invoke(id, mode) {
                                                        val viewport = gridState.layoutInfo
                                                        viewport.visibleItemsInfo.any {
                                                            it.key == id &&
                                                                it.offset.y < viewport.viewportEndOffset - excludedBottom &&
                                                                it.offset.y + it.size.width / GridCoverRatio > viewport.viewportStartOffset
                                                        }
                                                    },
                                                    format = BookFormat.fromStorage(entry.format),
                                                )
                                                Box(Modifier.fillMaxWidth()) {
                                                    Text(
                                                        item.displayName ?: stringResource(R.string.untitled_book),
                                                        modifier = Modifier.fillMaxWidth().padding(
                                                            end = if (selected != null && entry.originalAvailable) 22.dp else 0.dp,
                                                            bottom = 2.dp,
                                                        ),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        minLines = 2,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    if (selected != null && entry.originalAvailable) {
                                                        BookSelectionMark(selected, Modifier.align(Alignment.TopEnd))
                                                    }
                                                }
                                                entry.repairMessage()?.let { Text(stringResource(it), style = MaterialTheme.typography.labelSmall) }
                                                entry.pdfPageProgress()?.let {
                                                    Text(it.label(), style = MaterialTheme.typography.labelSmall)
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier.widthIn(max = if (wide) 760.dp else Dp.Unspecified),
                                    state = listState,
                                    contentPadding = PaddingValues(bottom = contentBottom),
                                ) {
                                    if (operationCard != null) item(key = OperationKey) {
                                        operationCard(Modifier.animateItem(Motion.standard(Motion.Panel),
                                            Motion.placement(), Motion.standard(Motion.Feedback)).padding(12.dp, 8.dp))
                                    }
                                    items(filteredBooks, key = { it.shelf.book.bookId }) { item ->
                                        val book = item.shelf
                                        val id = book.book.bookId
                                        val selected = visibleSelection?.ids?.contains(book.book.bookId)
                                        BookActionAnchor(
                                            book, onBookAction,
                                            modifier = Modifier.animateItem(
                                                Motion.standard(Motion.Panel), Motion.placement(), Motion.standard(Motion.Panel),
                                            ).then(reveals.modifier(id, hideUntilVisible)),
                                            selectionMode = selected != null,
                                        ) { onLongClick ->
                                            BookRow(
                                                book = book,
                                                name = item.displayName ?: stringResource(R.string.untitled_book),
                                                author = item.author,
                                                cover = library.cover(book.book.assetSha256),
                                                onOpen = {
                                                    if (selected == null && !book.available) onBookAction(book, LibraryBookAction.Details)
                                                    else if (selected == null) onOpen(book.book.bookId)
                                                    else library.toggleSelection(book.book.bookId, selectableIds)
                                                },
                                                onLongClick = onLongClick,
                                                selected = selected,
                                                coverMotion = coverMotion?.invoke(id, mode) {
                                                    val viewport = listState.layoutInfo
                                                    viewport.visibleItemsInfo.any {
                                                        val coverTop = it.offset + (it.size - rowCoverHeight) / 2
                                                        it.key == id && coverTop < viewport.viewportEndOffset - excludedBottom &&
                                                            coverTop + rowCoverHeight > viewport.viewportStartOffset
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = filteredBooks.isEmpty() && operationCard == null,
                        enter = fadeIn(Motion.standard(Motion.Panel)),
                        exit = fadeOut(Motion.standard(Motion.Feedback)),
                    ) {
                        if (total == 0) {
                            EmptyScreen(R.drawable.ic_book, R.string.library_empty_title, R.string.library_empty_body)
                        } else if (filtersByFileType) {
                            EmptyScreen(R.drawable.ic_search, R.string.library_no_search_results, R.string.library_file_type_empty_hint)
                        } else {
                            EmptyScreen(R.drawable.ic_search, R.string.library_no_search_results, R.string.library_no_search_results_hint)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryRefresh(
    modifier: Modifier, folders: FolderSession?, library: LibraryViewModel,
    active: Boolean, atTop: () -> Boolean, content: @Composable () -> Unit,
) {
    if (folders == null) {
        Box(modifier) { content() }
        return
    }
    val state = rememberPullToRefreshState()
    val scope = rememberCoroutineScope()
    val allowed by folders.refreshAllowed.collectAsStateWithLifecycle(
        initialValue = folders.step.value.allowsRescan(folders.canRetry))
    val importing by library.importing.collectAsStateWithLifecycle()
    val isAtTop by rememberUpdatedState(atTop)
    var startedAtTop by remember { mutableStateOf(true) }
    val enabled by rememberUpdatedState(active && allowed && !importing && startedAtTop)
    var checking by remember { mutableStateOf(false) }
    val choose = rememberFolderPicker(folders) { uri ->
        if (uri != null && !library.importing.value) folders.rescan(uri)
    }
    // Observe only the initial position. A scroll back to the first book can
    // overshoot, but Material should only handle a pull begun at the top.
    val refresh = modifier.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            startedAtTop = isAtTop()
        }
    }
    Box(refresh.pullToRefresh(isRefreshing = checking, state = state, enabled = enabled, onRefresh = {
        if (enabled && startedAtTop && !checking) {
            checking = true
            scope.launch {
                try {
                    val last = folders.lastReadableTree()
                    if (enabled && !library.importing.value && folders.step.value.allowsRescan(folders.canRetry)) {
                        if (last == null) choose(null) else folders.rescan(last)
                    }
                } finally {
                    checking = false
                }
            }
        }
    })) {
        content()
        PullToRefreshDefaults.Indicator(state, checking, Modifier.align(Alignment.TopCenter))
    }
}

@Composable
internal fun LibrarySearchBar(
    query: String?,
    requestFocus: Boolean,
    onFocusHandled: () -> Unit,
    onQueryChange: (String) -> Unit,
) {
    val open = query != null
    AnimatedVisibility(
        visible = open,
        enter = expandVertically(Motion.standard(Motion.Panel), expandFrom = Alignment.Top) +
            fadeIn(Motion.standard(Motion.Panel)),
        exit = shrinkVertically(Motion.standard(Motion.Panel), shrinkTowards = Alignment.Top) +
            fadeOut(Motion.standard(Motion.Feedback)),
    ) {
        val focusRequester = remember { FocusRequester() }
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val colors = MaterialTheme.colorScheme
        val label = stringResource(R.string.library_search)
        LaunchedEffect(requestFocus, open) {
            if (requestFocus && open) {
                focusRequester.requestFocus()
                keyboard?.show()
                onFocusHandled()
            }
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            TextField(
                value = query.orEmpty(),
                onValueChange = onQueryChange,
                modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                    .transitionInput(open).focusRequester(focusRequester).semantics { contentDescription = label },
                placeholder = { Text(label) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                trailingIcon = {
                    if (!query.isNullOrEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(painterResource(R.drawable.ic_close_search), stringResource(R.string.library_clear_search))
                        }
                    }
                },
                shape = CircleShape,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = colors.surfaceContainerHigh,
                    unfocusedContainerColor = colors.surfaceContainerHigh,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    focusManager.clearFocus()
                    keyboard?.hide()
                }),
            )
        }
    }
}

