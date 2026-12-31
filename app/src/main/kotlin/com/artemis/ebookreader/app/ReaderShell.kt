package com.artemis.ebookreader.app

import android.app.Activity
import android.net.Uri
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.unit.sp
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.core.layout.WindowSizeClass
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.library.ShelfBook
import com.artemis.ebookreader.data.preferences.LibraryViewMode
import com.artemis.ebookreader.data.preferences.ReaderAppearanceSettings
import com.artemis.ebookreader.data.preferences.ApplicationThemeSettings
import com.artemis.ebookreader.feature.history.HistoryScreen
import com.artemis.ebookreader.feature.home.HomeScreen
import com.artemis.ebookreader.feature.library.AddBooksSheet
import com.artemis.ebookreader.feature.library.FolderScan
import com.artemis.ebookreader.feature.library.FolderStep
import com.artemis.ebookreader.feature.library.LibraryOperationCard
import com.artemis.ebookreader.feature.library.libraryOperation
import com.artemis.ebookreader.feature.library.busy
import com.artemis.ebookreader.feature.library.LibraryLayoutSheet
import com.artemis.ebookreader.feature.library.BookDetailsScreen
import com.artemis.ebookreader.feature.library.LibraryBookAction
import com.artemis.ebookreader.feature.library.LibraryBookDialog
import com.artemis.ebookreader.feature.library.LibraryBulkFeedback
import com.artemis.ebookreader.feature.library.LibraryBulkStatus
import com.artemis.ebookreader.feature.library.LibrarySelectionToolbar
import com.artemis.ebookreader.feature.library.createExportDocument
import com.artemis.ebookreader.feature.library.LibraryScreen
import com.artemis.ebookreader.feature.library.LibrarySearchBar
import com.artemis.ebookreader.feature.library.LibrarySearchPill
import com.artemis.ebookreader.feature.library.librarySearchMotion
import com.artemis.ebookreader.feature.library.LibraryScrollReveal
import com.artemis.ebookreader.feature.library.LibrarySortButton
import com.artemis.ebookreader.feature.library.LibraryViewModel
import com.artemis.ebookreader.feature.settings.SettingsScreen
import com.artemis.ebookreader.feature.settings.UpdateController
import com.artemis.ebookreader.feature.settings.SettingsPage
import com.artemis.ebookreader.feature.settings.SettingsSplitPane
import com.artemis.ebookreader.ui.AnimatedNavigationIcon
import com.artemis.ebookreader.ui.BookCoverMotion
import com.artemis.ebookreader.ui.EmptyScreen
import com.artemis.ebookreader.ui.Motion
import com.artemis.ebookreader.ui.transitionInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val RailWidth = 80.dp
private val RailMargin = 12.dp
private data class LibraryCoverKey(val bookId: String, val mode: LibraryViewMode)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun ReaderShell(
    library: LibraryViewModel,
    readerAppearance: ReaderAppearanceSettings,
    appAppearance: ApplicationThemeSettings,
    updates: UpdateController,
    onShowUpdate: () -> Unit,
    onOpenExternalPdf: (Uri) -> Unit,
    onRemoveExternalPdf: suspend (Uri) -> Unit,
    onOpen: (String) -> Unit,
) {
    var selectedDestination by rememberSaveable { mutableStateOf(PrimaryDestination.Home) }
    var settingsReturnDestination by rememberSaveable { mutableStateOf(PrimaryDestination.Home) }
    var settingsPage by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    val pageMotion = remember { SeekableTransitionState(settingsPage) }
    val pageTransition = rememberTransition(pageMotion, label = "Settings navigation")
    LaunchedEffect(settingsPage) { pageMotion.animateTo(settingsPage) }
    var historySearch by rememberSaveable { mutableStateOf<String?>(null) }
    val screenState = rememberSaveableStateHolder()
    var librarySearch by rememberSaveable { mutableStateOf<String?>(null) }
    var requestLibrarySearchFocus by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun dismissLibrarySearchInput() {
        requestLibrarySearchFocus = false
        focusManager.clearFocus()
        keyboard?.hide()
    }
    fun closeLibrarySearch() {
        dismissLibrarySearchInput()
        screenState.removeState("library-search")
        librarySearch = null
    }
    var showLibraryLayout by rememberSaveable { mutableStateOf(false) }
    var detailsBookId by rememberSaveable { mutableStateOf<String?>(null) }
    var detailsSourceMode by rememberSaveable { mutableStateOf<LibraryViewMode?>(null) }
    var detailsPreview by remember { mutableStateOf<ShelfBook?>(null) }
    val detailsMotion = remember { SeekableTransitionState(detailsBookId) }
    val detailsTransition = rememberTransition(detailsMotion, label = "Book details navigation")
    LaunchedEffect(detailsBookId) { detailsMotion.animateTo(detailsBookId) }
    var bookDialogId by rememberSaveable { mutableStateOf<String?>(null) }
    var bookDialogAction by rememberSaveable { mutableStateOf<LibraryBookAction?>(null) }
    var pendingExport by rememberSaveable { mutableStateOf<String?>(null) }
    val libraryLayout by library.layout.collectAsStateWithLifecycle()
    val libraryReveals = remember { LibraryScrollReveal() }
    val importing by library.importing.collectAsStateWithLifecycle()
    val message by library.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val adaptiveInfo = currentWindowAdaptiveInfo()
    val wide = adaptiveInfo.windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
    val short = !adaptiveInfo.windowSizeClass.isHeightAtLeastBreakpoint(WindowSizeClass.HEIGHT_DP_MEDIUM_LOWER_BOUND)
    val paneDirective = remember(adaptiveInfo) { calculatePaneScaffoldDirective(adaptiveInfo) }
    val selectDestination: (PrimaryDestination) -> Unit = { destination ->
        if (selectedDestination == PrimaryDestination.Library && destination != PrimaryDestination.Library && librarySearch != null) {
            dismissLibrarySearchInput()
        }
        if (selectedDestination == PrimaryDestination.Library && destination != PrimaryDestination.Library) {
            libraryReveals.settle()
            detailsBookId = null
            library.clearSelection()
        }
        if (destination == PrimaryDestination.Settings && selectedDestination != PrimaryDestination.Settings) {
            settingsReturnDestination = selectedDestination
            settingsPage = null
        }
        selectedDestination = destination
    }
    val archives = (androidx.compose.ui.platform.LocalContext.current.applicationContext as EBookReaderApplication).archives
    val archivePage = selectedDestination == PrimaryDestination.Settings &&
        (settingsPage == SettingsPage.CreateBackup || settingsPage == SettingsPage.RestoreBackup)
    fun leaveSettingsPage() {
        if (archivePage) {
            archives.discardPreview()
            screenState.removeState("settings-${settingsPage?.name}")
        }
        settingsPage = settingsPage?.parent
    }
    val openArchive by archives.open.collectAsStateWithLifecycle()
    LaunchedEffect(openArchive) {
        if (openArchive) {
            selectDestination(PrimaryDestination.Settings)
            settingsPage = if (archives.panel.value is Panel.Preview) SettingsPage.RestoreBackup else SettingsPage.Backup
            archives.open.value = false
        }
    }
    val historyRemovedMessage = stringResource(R.string.history_removed)
    val historyUpdateFailedMessage = stringResource(R.string.history_update_failed)
    val externalPdfUnavailableMessage = stringResource(R.string.history_external_pdf_unavailable)
    val undoLabel = stringResource(R.string.undo)
    var addingBooks by rememberSaveable { mutableStateOf(false) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    val folders = (androidx.compose.ui.platform.LocalContext.current.applicationContext as EBookReaderApplication).folders
    val showOperation by folders.cardVisible.collectAsStateWithLifecycle(initialValue = folders.showsCard())
    val folderRequest by folders.open.collectAsStateWithLifecycle()
    LaunchedEffect(folderRequest) {
        folderRequest?.let {
            if (folders.open.compareAndSet(it, null) && it == folders.token) {
                addingBooks = false
                scanning = true
            }
        }
    }
    val emptyRefresh by folders.emptyRefresh.collectAsStateWithLifecycle()
    emptyRefresh?.let { id ->
        val text = stringResource(R.string.folder_no_new_books)
        LaunchedEffect(id) {
            if (id == folders.token) {
                scanning = false
                snackbar.showSnackbar(text, withDismissAction = true)
            }
            folders.emptyRefresh.compareAndSet(id, null)
        }
    }
    if (scanning) FolderScan(folders) { scanning = false }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && !folders.step.value.busy && folders.step.value !is FolderStep.Review) {
            if (folders.step.value != FolderStep.Choose) folders.dismiss()
            if (uris.size == 1) library.importBook(uris.single()) else folders.importFiles(uris)
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val bookId = pendingExport
        pendingExport = null
        if (bookId != null && result.resultCode == Activity.RESULT_OK) {
            val destination = result.data?.data
            if (destination != null) library.exportBook(bookId, destination)
            else library.reportMessage(R.string.library_export_failed)
        }
    }
    val defaultExportName = stringResource(R.string.untitled_book)
    val exportDirectoryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { directory ->
        library.exportDirectoryPicked(directory, librarySearch, defaultExportName)
    }
    val messageId = message
    if (messageId != null) {
        val text = stringResource(messageId)
        LaunchedEffect(messageId, text) {
            snackbar.showSnackbar(text)
            library.messageShown(messageId)
        }
    }
    LibraryBulkFeedback(library, snackbar)

    PredictiveBackHandler(enabled = selectedDestination != PrimaryDestination.Home) { events ->
        val previewPage = settingsPage.takeIf {
            selectedDestination == PrimaryDestination.Settings && pageTransition.currentState == it
        }
        val previewBook = detailsBookId != null && selectedDestination == PrimaryDestination.Library &&
            detailsTransition.currentState == detailsBookId
        try {
            events.collect {
                if (previewPage != null) pageMotion.seekTo(it.progress, targetState = previewPage.parent)
                if (previewBook) detailsMotion.seekTo(it.progress, targetState = null)
            }
            when {
                selectedDestination == PrimaryDestination.Settings && settingsPage != null -> leaveSettingsPage()
                selectedDestination == PrimaryDestination.History && historySearch != null -> historySearch = null
                selectedDestination == PrimaryDestination.Library && detailsBookId != null -> detailsBookId = null
                selectedDestination == PrimaryDestination.Library && library.selection.value != null -> library.clearSelection()
                selectedDestination == PrimaryDestination.Library && librarySearch != null -> closeLibrarySearch()
                selectedDestination == PrimaryDestination.Settings -> selectedDestination = settingsReturnDestination
                else -> selectedDestination = PrimaryDestination.Home
            }
        } catch (_: CancellationException) {
            if (previewPage != null) withContext(NonCancellable) { pageMotion.animateTo(settingsPage) }
            if (previewBook) withContext(NonCancellable) { detailsMotion.animateTo(detailsBookId) }
        }
    }

    val screenHeader: @Composable (PrimaryDestination, SettingsPage?, String?) -> Unit = { destination, page, count ->
        TopAppBar(
            expandedHeight = if (destination == PrimaryDestination.Library) 68.dp else TopAppBarDefaults.TopAppBarExpandedHeight,
            windowInsets = WindowInsets(0, 0, 0, 0),
            title = {
                val title = stringResource(page?.title ?: destination.title)
                if (count == null) {
                    if (destination == PrimaryDestination.Home || destination == PrimaryDestination.Library) {
                        Text(title, style = LocalTextStyle.current.copy(fontSize = 24.sp, lineHeight = 30.sp))
                    } else {
                        Text(title)
                    }
                } else {
                    Row(
                        Modifier.semantics(mergeDescendants = true) {},
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            title,
                            Modifier.alignByBaseline().weight(1f, fill = false),
                            style = LocalTextStyle.current.copy(fontSize = 24.sp, lineHeight = 30.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            count,
                            Modifier.alignByBaseline(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            },
            navigationIcon = {
                if (page != null) {
                    IconButton(onClick = { leaveSettingsPage() }) {
                        Icon(painterResource(R.drawable.ic_back), stringResource(R.string.navigate_back))
                    }
                }
            },
            actions = {
                if (destination == PrimaryDestination.Library) {
                    LibrarySortButton(library)
                    IconButton(onClick = { showLibraryLayout = true }) {
                        Icon(painterResource(R.drawable.ic_grid), stringResource(R.string.library_layout))
                    }
                    if (importing) {
                        CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
                    }
                }
                if (destination == PrimaryDestination.History) {
                    val searching = historySearch != null
                    IconButton(onClick = { historySearch = if (searching) null else "" }) {
                        Icon(
                            painterResource(if (searching) R.drawable.ic_close_search else R.drawable.ic_search),
                            stringResource(if (searching) R.string.close_history_search else R.string.search_history),
                        )
                    }
                }
            },
        )
    }

    val searchingLibrary = selectedDestination == PrimaryDestination.Library && librarySearch != null
    val libraryControlOffset = Modifier.offset { IntOffset(0, 2) }
    val railSpace = RailWidth + RailMargin * 2
    val safeInsets = WindowInsets.safeDrawing
    val layoutDirection = LocalLayoutDirection.current
    val leftToRight = layoutDirection == LayoutDirection.Ltr
    val density = LocalDensity.current
    val maxSharedAxisOffset = with(density) { 96.dp.roundToPx() }
    val safeHorizontal = with(density) {
        (safeInsets.getLeft(this, layoutDirection) + safeInsets.getRight(this, layoutDirection)).toDp()
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // Even an Expanded window may be too narrow after reserving the rail and display insets.
        val splitSettings = !archivePage && wide && paneDirective.maxHorizontalPartitions >= 2 &&
            maxWidth - railSpace - safeHorizontal >= 800.dp
        Scaffold(
            modifier = if (wide && !archivePage && !searchingLibrary) {
                Modifier.windowInsetsPadding(safeInsets.only(WindowInsetsSides.Start)).padding(start = railSpace)
            } else {
                Modifier
            },
            snackbarHost = { SnackbarHost(snackbar) },
            floatingActionButton = {
                if (selectedDestination == PrimaryDestination.Library && detailsBookId == null &&
                    librarySearch == null && library.selection.collectAsStateWithLifecycle().value == null &&
                    library.bulkProgress.collectAsStateWithLifecycle().value == null
                ) {
                    FloatingActionButton(onClick = { addingBooks = true }, modifier = libraryControlOffset) {
                        Icon(painterResource(R.drawable.ic_add), stringResource(R.string.add_books_title))
                    }
                }
            },
            bottomBar = {
                if (!wide && !archivePage && !searchingLibrary) PrimaryNavigationBar(selectedDestination, selectDestination)
            },
        ) { contentPadding ->
            val framePadding = PaddingValues(
                start = contentPadding.calculateStartPadding(layoutDirection),
                top = contentPadding.calculateTopPadding(),
                end = contentPadding.calculateEndPadding(layoutDirection),
            )
            val bottomPadding = contentPadding.calculateBottomPadding()
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(framePadding)
                    .consumeWindowInsets(framePadding),
                contentAlignment = Alignment.TopCenter,
            ) {
                AnimatedContent(
                    targetState = selectedDestination,
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                    transitionSpec = {
                        Motion.depthSlide((targetState.ordinal > initialState.ordinal) == leftToRight).using(null)
                    },
                    label = "Main navigation",
                ) { destination ->
                    Column(
                        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                            .transitionInput(destination == selectedDestination),
                    ) {
                        if (destination == PrimaryDestination.Settings) {
                            val showPage: @Composable (SettingsPage?, SettingsPage?) -> Unit = { page, selection ->
                                screenState.SaveableStateProvider("settings-${page?.name}") {
                                    SettingsScreen(
                                        page = page,
                                        readerAppearance = readerAppearance,
                                        appAppearance = appAppearance,
                                        updates = updates,
                                        library = library,
                                        libraryLayout = libraryLayout,
                                        scope = scope,
                                        bottomPadding = bottomPadding,
                                        onOpenPage = {
                                            if (it == SettingsPage.CreateBackup || it == SettingsPage.RestoreBackup)
                                                screenState.removeState("settings-${it.name}")
                                            settingsPage = it
                                        },
                                        onBackground = { settingsPage = null },
                                        onShowUpdate = onShowUpdate,
                                        importing = importing,
                                        onScan = { scanning = true },
                                        onImportBook = { if (showOperation) scanning = true else picker.launch(arrayOf("*/*")) },
                                        selectedPage = selection,
                                        wide = wide,
                                    )
                                }
                            }
                            val details: @Composable (Boolean) -> Unit = { split ->
                                pageTransition.AnimatedContent(
                                    modifier = Modifier.fillMaxSize().clipToBounds(),
                                    transitionSpec = {
                                        val forward = targetState != null && targetState != initialState?.parent
                                        Motion.sharedAxis(forward == leftToRight, maxSharedAxisOffset).using(null)
                                    },
                                ) { page ->
                                    val active = destination == selectedDestination && page == settingsPage
                                    Column(
                                        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                                            .transitionInput(active),
                                    ) {
                                        if (page != null || split) screenHeader(destination, page, null)
                                        if (page == null && split) {
                                            EmptyScreen(
                                                R.drawable.ic_settings,
                                                R.string.settings_choose_category,
                                                R.string.settings_choose_category_message,
                                            )
                                        } else {
                                            Box(
                                                Modifier.fillMaxWidth(),
                                                contentAlignment = Alignment.TopCenter,
                                            ) {
                                                Box(Modifier.widthIn(max = if (wide && !split) 620.dp else Dp.Unspecified)) {
                                                    showPage(page, null)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (splitSettings) {
                                SettingsSplitPane(
                                    page = settingsPage,
                                    directive = paneDirective,
                                    list = { showPage(null, generateSequence(settingsPage) { it.parent }.lastOrNull()) },
                                    detail = { details(true) },
                                )
                            } else {
                                details(false)
                            }
                        } else {
                            if (destination != PrimaryDestination.Library) screenHeader(destination, null, null)
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                screenState.SaveableStateProvider(destination.name) {
                                    when (destination) {
                                        PrimaryDestination.Home -> HomeScreen(library, bottomPadding, wide, onOpen)
                                        PrimaryDestination.Library -> SharedTransitionLayout(Modifier.fillMaxSize()) {
                                            val sharedScope = this
                                            detailsTransition.AnimatedContent(
                                                modifier = Modifier.fillMaxSize().clipToBounds(),
                                                transitionSpec = {
                                                    Motion.sharedAxis(
                                                        (targetState != null) == leftToRight, maxSharedAxisOffset, Motion.BookDetails,
                                                    ).using(null)
                                                },
                                            ) { bookId ->
                                                val visibility = this
                                                val active = destination == selectedDestination && bookId == detailsBookId
                                                Column(
                                                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                                                        .transitionInput(active),
                                                ) {
                                                    if (bookId == null) {
                                                        val query = librarySearch
                                                        val searchMotion = librarySearchMotion(query != null)
                                                        // Keep the unfiltered grid/list anchor while results scroll independently.
                                                        val stateKey = if (query == null) "library-books" else "library-search"
                                                        screenState.SaveableStateProvider(stateKey) {
                                                            LibraryScreen(
                                                                library = library,
                                                                layout = libraryLayout,
                                                                bottomPadding = bottomPadding,
                                                                wide = wide,
                                                                searchQuery = query,
                                                                active = active,
                                                                reveals = libraryReveals,
                                                                folders = folders,
                                                                operationCard = if (!showOperation) null else { modifier ->
                                                                    LibraryOperationCard(folders, { scanning = true }, modifier)
                                                                },
                                                                coverMotion = { id, mode, inViewport ->
                                                                    BookCoverMotion(sharedScope, visibility, LibraryCoverKey(id, mode), inViewport)
                                                                },
                                                                header = { count, selection, selectableIds ->
                                                                    if (selection == null) {
                                                                        screenHeader(destination, null, count)
                                                                        if (query != null) {
                                                                            LibrarySearchBar(
                                                                                motion = searchMotion,
                                                                                query = query,
                                                                                requestFocus = requestLibrarySearchFocus && active,
                                                                                onFocusHandled = { requestLibrarySearchFocus = false },
                                                                                onQueryChange = { if (librarySearch != null) librarySearch = it },
                                                                                onBack = { closeLibrarySearch() },
                                                                            )
                                                                        }
                                                                    } else {
                                                                        LibrarySelectionToolbar(library, selection, selectableIds, librarySearch) {
                                                                            if (library.requestBulkExport(selection, librarySearch)) {
                                                                                dismissLibrarySearchInput()
                                                                                if (runCatching { exportDirectoryPicker.launch(null) }.isFailure) {
                                                                                    library.exportDirectoryPicked(null, librarySearch, defaultExportName)
                                                                                    library.reportMessage(R.string.library_export_failed)
                                                                                }
                                                                            }
                                                                        }
                                                                    }
                                                                    LibraryBulkStatus(library)
                                                                },
                                                                searchPill = { modifier ->
                                                                    LibrarySearchPill(modifier.then(libraryControlOffset).then(searchMotion)) {
                                                                        librarySearch = ""
                                                                        requestLibrarySearchFocus = true
                                                                    }
                                                                },
                                                                onBookAction = { entry, action ->
                                                                    val id = entry.book.bookId
                                                                    when (action) {
                                                                        LibraryBookAction.Select -> library.startSelection(id)
                                                                        LibraryBookAction.Details -> {
                                                                            if (librarySearch != null) dismissLibrarySearchInput()
                                                                            libraryReveals.settle()
                                                                            detailsPreview = entry
                                                                            detailsSourceMode = libraryLayout.mode
                                                                            detailsBookId = id
                                                                        }
                                                                        LibraryBookAction.Export -> if (pendingExport == null) {
                                                                            val request = entry.createExportDocument(defaultExportName)
                                                                            if (request == null) {
                                                                                library.reportMessage(R.string.book_unsupported)
                                                                            } else {
                                                                                pendingExport = id
                                                                                if (runCatching { exporter.launch(request) }.isFailure) {
                                                                                    pendingExport = null
                                                                                    library.reportMessage(R.string.library_export_failed)
                                                                                }
                                                                            }
                                                                        }
                                                                        else -> {
                                                                            bookDialogId = id
                                                                            bookDialogAction = action
                                                                        }
                                                                    }
                                                                },
                                                                onOpen = { id ->
                                                                    if (librarySearch != null) dismissLibrarySearchInput()
                                                                    onOpen(id)
                                                                },
                                                            )
                                                        }
                                                    } else {
                                                        TopAppBar(
                                                            windowInsets = WindowInsets(0, 0, 0, 0),
                                                            title = { Text(stringResource(R.string.library_book_details)) },
                                                            navigationIcon = {
                                                                IconButton(onClick = { detailsBookId = null }) {
                                                                    Icon(painterResource(R.drawable.ic_back), stringResource(R.string.navigate_back))
                                                                }
                                                            },
                                                        )
                                                        screenState.SaveableStateProvider("book-details-$bookId") {
                                                            BookDetailsScreen(
                                                                bookId, library, bottomPadding, onOpen,
                                                                preview = detailsPreview?.takeIf { it.book.bookId == bookId },
                                                                coverMotion = detailsSourceMode?.let { mode ->
                                                                    BookCoverMotion(sharedScope, visibility, LibraryCoverKey(bookId, mode))
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        PrimaryDestination.History -> HistoryScreen(
                                            library = library,
                                            search = historySearch,
                                            bottomPadding = bottomPadding,
                                            wide = wide,
                                            onSearchChange = { historySearch = it },
                                            onOpen = onOpen,
                                            onOpenExternal = { uri ->
                                                try {
                                                    onOpenExternalPdf(uri)
                                                } catch (_: SecurityException) {
                                                    scope.launch { snackbar.showSnackbar(externalPdfUnavailableMessage) }
                                                }
                                            },
                                            onRemoveExternal = { uri ->
                                                scope.launch {
                                                    try {
                                                        onRemoveExternalPdf(uri)
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (_: Exception) {
                                                        snackbar.showSnackbar(historyUpdateFailedMessage)
                                                    }
                                                }
                                            },
                                            onRemove = { bookId ->
                                                scope.launch {
                                                    try {
                                                        val reset = library.resetReading(bookId) ?: return@launch
                                                        val result = snackbar.showSnackbar(
                                                            message = historyRemovedMessage,
                                                            actionLabel = undoLabel,
                                                            withDismissAction = true,
                                                            duration = SnackbarDuration.Long,
                                                        )
                                                        if (result == SnackbarResult.ActionPerformed) library.undoReset(reset)
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (_: Exception) {
                                                        snackbar.showSnackbar(historyUpdateFailedMessage)
                                                    }
                                                }
                                            },
                                        )
                                        PrimaryDestination.Settings -> Unit
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (wide && !archivePage && !searchingLibrary) {
            FloatingNavigationRail(
                selected = selectedDestination,
                onSelect = selectDestination,
                short = short,
                modifier = Modifier.align(Alignment.CenterStart)
                    .windowInsetsPadding(safeInsets.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
                    .padding(horizontal = RailMargin, vertical = 8.dp),
            )
        }
    }
    if (addingBooks) {
        val blocked by folders.addBlocked.collectAsStateWithLifecycle(initialValue = null)
        val current by folders.step.collectAsStateWithLifecycle()
        val resume = !showOperation && blocked != null
        AddBooksSheet(
            resumeLabel = if (resume) current.libraryOperation()?.action else null,
            onDismiss = { addingBooks = false },
            blocked = if (importing) "A book is being imported." else blocked,
            onFiles = { picker.launch(arrayOf("*/*")) },
            onResults = if (!showOperation && !resume && folders.previous != null) ({
                folders.reopenResults()
                scanning = true
            }) else null,
            onScan = {
                if (!resume && !folders.step.value.busy && folders.step.value !is FolderStep.Review) folders.dismiss()
                scanning = true
            },
        )
    }
    if (selectedDestination == PrimaryDestination.Library && detailsBookId == null && showLibraryLayout) {
        LibraryLayoutSheet(
            layout = libraryLayout,
            onModeChange = library::setViewMode,
            onColumnsChange = library::setGridColumns,
            onDismiss = { showLibraryLayout = false },
            wide = wide,
        )
    }
    val dialogId = bookDialogId
    val dialogAction = bookDialogAction
    if (dialogId != null && dialogAction != null && selectedDestination == PrimaryDestination.Library) {
        val books by library.books.collectAsStateWithLifecycle()
        val book = books?.firstOrNull { it.book.bookId == dialogId }
        if (book != null) {
            LibraryBookDialog(book, dialogAction, library) {
                bookDialogId = null
                bookDialogAction = null
            }
        } else if (books != null) {
            LaunchedEffect(dialogId) {
                bookDialogId = null
                bookDialogAction = null
            }
        }
    }
}

@Composable
private fun FloatingNavigationRail(
    selected: PrimaryDestination,
    onSelect: (PrimaryDestination) -> Unit,
    short: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.width(RailWidth)
            .shadow(3.dp, CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f))
            .verticalScroll(rememberScrollState())
            .padding(vertical = if (short) 12.dp else 16.dp)
            .selectableGroup(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (short) 0.dp else 4.dp),
    ) {
        PrimaryDestination.entries.forEach { destination ->
            val interactionSource = remember { MutableInteractionSource() }
            NavigationRailItem(
                selected = selected == destination,
                onClick = { onSelect(destination) },
                interactionSource = interactionSource,
                icon = {
                    AnimatedNavigationIcon(destination.icon, selected == destination, interactionSource)
                },
                label = { Text(stringResource(destination.title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

