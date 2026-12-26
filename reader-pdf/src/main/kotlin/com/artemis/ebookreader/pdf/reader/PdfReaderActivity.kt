package com.artemis.ebookreader.pdf.reader

import com.artemis.ebookreader.pdf.PdfCapability
import com.artemis.ebookreader.pdf.isolation.layoutHeight
import android.graphics.Color
import androidx.compose.foundation.clickable
import android.app.ActivityManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.animation.ValueAnimator
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.OneShotPreDrawListener
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.os.BundleCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.artemis.ebookreader.pdf.PdfPageSize
import com.artemis.ebookreader.pdf.R
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import android.graphics.RectF
import android.content.ClipData
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.artemis.ebookreader.pdf.PasswordRequiredPdf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private typealias ReadingMode = PdfReadingMode

/** Reusable PDF reader screen. File picking and app/library routing belong to the host app. */
class PdfReaderActivity : ComponentActivity() {
    private lateinit var coordinator: PdfRenderCoordinator
    private lateinit var pages: ZoomablePdfRecyclerView
    private lateinit var adapter: PageAdapter
    private val layoutManager: LinearLayoutManager
        get() = pages.layoutManager as LinearLayoutManager
    private val main = Handler(Looper.getMainLooper())
    private var pageSizes: List<PdfPageSize> = emptyList()
    private var renderWidth = 0
    private var lastRange = IntRange.EMPTY
    private var restoreListener: OneShotPreDrawListener? = null
    private var pendingAnchor: ReadingAnchor? = null
    private var continuousPageDestination: Int? = null
    private var viewportWidth = 0
    private var viewportHeight = 0
    private var clampedAnchor: ReadingAnchor? = null
    private var sharpRequested = false
    private var readingMode by mutableStateOf(ReadingMode.CONTINUOUS)
    private var searchQuery by mutableStateOf("")
    private var matchCounter by mutableStateOf("")
    private var canNavigateMatches by mutableStateOf(false)
    private var searchFocusRequested by mutableStateOf(false)
    private var subtitlePage by mutableStateOf(RecyclerView.NO_POSITION)
    private var awayFromDocumentStart by mutableStateOf(false)
    private var hasPages by mutableStateOf(false)
    private var documentTitle by mutableStateOf("Document.pdf")
    private var readerStatus by mutableStateOf("")
    private var searchToolbarVisible by mutableStateOf(false)
    private var fullscreen by mutableStateOf(false)
    private var fullscreenControlsVisible by mutableStateOf(true)
    private var keepAwake by mutableStateOf(false)
    private var snapToFitWidth by mutableStateOf(true)
    private val pdfPreferences by lazy { PdfReaderPreferences(this) }
    private val host get() = application as? PdfReaderHost
    private var bookId by mutableStateOf<String?>(null)
    private var sessionObserver: kotlinx.coroutines.Job? = null
    private var readingSession: PdfReadingSession? = null
        set(value) {
            field = value
            sessionObserver?.cancel()
            val await = (value as? GuardedPdfSession)?.awaitInvalidation ?: return
            sessionObserver = lifecycleScope.launch {
                await()
                if (readingSession === value && !isFinishing) {
                    showMessage("Reading progress changed. Reopen the PDF to resume.")
                    finish()
                }
            }
        }
    private var addingToLibrary by mutableStateOf(false)
    private var checkpointScheduled = false
    private val saveCheckpoint = Runnable {
        checkpointScheduled = false
        persistCheckpoint()
    }
    private var menuExpanded by mutableStateOf(false)
    private var modeDialogVisible by mutableStateOf(false)
    private var goToPageVisible by mutableStateOf(false)
    private var goToPageValue by mutableStateOf(TextFieldValue(""))
    private var goToPageError by mutableStateOf(false)
    private var currentUri: android.net.Uri? = null
    private var externalDocument = false
    private var needsReopen = false
    private var retryParser by mutableStateOf(false)
    private var parserFailures = 0
    private var stoppedAnchor: ReadingAnchor? = null
    private var resolvedTitle: String? = null
    private var lastBoundsPage = RecyclerView.NO_POSITION
    private var pageTurnAnimator: ValueAnimator? = null
    private var diagnosticPageTurnRequests = emptyList<Int>()
    private val pagerSnapHelper = PagerSnapHelper()
    private data class SearchMatch(val index: Int, val page: Int, val rects: List<RectF>)
    private val searchMatches = mutableListOf<SearchMatch>()
    private val matchesByPage = mutableMapOf<Int, MutableList<SearchMatch>>()
    private var selectedMatch = -1
    private var searchComplete = false
    private var searchError = false
    private var searchTotal = 0
    private var storedSearchRects = 0
    private var searchCounterUpdateAt = 0L
    private val searchCounterRefresh = Runnable { updateSearchCounter() }
    private val searchDebounce = Runnable { startSearch(searchQuery) }
    private val sharpPlans = mutableMapOf<Int, SharpPlan>()
    internal val zoomScaleForDiagnostics get() = pages.zoomScale
    internal val snapToFitWidthForDiagnostics get() = pages.snapToFitWidth
    internal fun setZoomForDiagnostics(scale: Float, translateY: Float = 0f) =
        pages.restoreTransform(scale, 0f, translateY)
    internal val translateXForDiagnostics get() = pages.translateX
    internal val zoomSurfaceWidthForDiagnostics get() = pages.width
    internal val lastPageTurnCandidateForDiagnostics get() = pages.lastPageTurnCandidateForDiagnostics
    internal val lastPageTurnAxisForDiagnostics get() = pages.lastPageTurnAxisForDiagnostics
    internal val lastPageTurnTriggeredForDiagnostics get() = pages.lastPageTurnTriggeredForDiagnostics
    internal val translateYForDiagnostics get() = pages.translateY
    internal val gestureFocusXForDiagnostics get() = pages.gestureFocusX
    internal val gestureFocusYForDiagnostics get() = pages.gestureFocusY
    internal val anchoredDocumentFocusXForDiagnostics get() = pages.anchoredDocumentFocusX
    internal val anchoredDocumentFocusYForDiagnostics get() = pages.anchoredDocumentFocusY
    internal val doubleTapDocumentXForDiagnostics get() = pages.doubleTapDocumentX
    internal val doubleTapDocumentYForDiagnostics get() = pages.doubleTapDocumentY
    internal val doubleTapFocusXForDiagnostics get() = pages.doubleTapFocusX
    internal val doubleTapFocusYForDiagnostics get() = pages.doubleTapFocusY
    internal val horizontalMinForDiagnostics get() = pages.width * (1f - pages.zoomScale)
    internal val readingModeForDiagnostics get() = readingMode.name
    internal val diagnosticPageTurns get() = diagnosticPageTurnRequests.toList()
    internal val viewportContentTopForDiagnostics get() = pages.paddingTop.toFloat()
    internal fun pageTopForDiagnostics(page: Int): Float? {
        val child = layoutManager.findViewByPosition(page) as? PdfPageView ?: return null
        val frame = child.pageFrame()
        return (child.top + frame.top) * pages.zoomScale + pages.translateY
    }
    internal fun pageBottomForDiagnostics(page: Int): Float? {
        val child = layoutManager.findViewByPosition(page) as? PdfPageView ?: return null
        val frame = child.pageFrame()
        return (child.top + frame.bottom) * pages.zoomScale + pages.translateY
    }
    internal fun setReadingModeForDiagnostics(paginated: Boolean) =
        changeReadingMode(if (paginated) ReadingMode.PAGINATED else ReadingMode.CONTINUOUS, persist = false)
    internal fun openForDiagnostics(uri: android.net.Uri) = openDocument(uri)
    internal fun readingPointForDiagnostics() = captureReadingAnchor().let { Triple(it.page, it.fractionX, it.fractionY) }
    internal val readyForDiagnostics get() = !lastRange.isEmpty()
    internal val pageCountForDiagnostics get() = pageSizes.size
    internal val viewportHeightForDiagnostics get() = viewportHeight.toFloat()
    internal val modeReadyForDiagnostics get() = pendingAnchor == null && restoreListener == null
    internal val searchToolbarForDiagnostics get() = searchToolbarVisible
    internal val fullscreenForDiagnostics get() = fullscreen
    internal val fullscreenControlsForDiagnostics get() = fullscreenControlsVisible
    internal val keepAwakeForDiagnostics get() = window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    internal val searchCompleteForDiagnostics get() = searchComplete
    internal val searchRunningForDiagnostics get() = searchQuery.isNotBlank() && !searchComplete
    internal val searchCountForDiagnostics get() = matchCounter
    internal val searchMatchCountForDiagnostics get() = searchMatches.size
    internal val selectedSearchPageForDiagnostics get() = searchMatches.getOrNull(selectedMatch)?.page
    internal fun searchForDiagnostics(query: String) {
        main.removeCallbacks(searchDebounce)
        coordinator.cancelSearch()
        searchQuery = query
        main.removeCallbacks(searchDebounce)
        clearSearchState()
        if (query.isNotBlank()) startSearch(query)
    }
    internal fun placeAtRightEdgeForDiagnostics() = pages.placeAtRightEdgeForDiagnostics()
    internal fun preparePanToRightEdgeForDiagnostics(gapPx: Float = 60f) =
        pages.preparePanToRightEdgeForDiagnostics(gapPx)

    private data class SharpPlan(
        val scale: Float,
        val full: PdfRenderCoordinator.RenderRequest? = null,
        val tiles: List<PdfRenderCoordinator.RenderRequest> = emptyList(),
    )

    private data class ReadingAnchor(
        val page: Int,
        val fractionX: Float,
        val fractionY: Float,
        val scale: Float,
        val fromSearch: Boolean = false,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!PdfCapability.available) {
            super.onCreate(null)
            Toast.makeText(this, com.artemis.ebookreader.pdf.R.string.pdf_unavailable, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        parserFailures = savedInstanceState?.getInt(STATE_FAILURES)?.coerceIn(0, 3) ?: 0
        externalDocument = intent.action == Intent.ACTION_VIEW
        bookId = savedInstanceState?.getString(EXTRA_BOOK_ID) ?: intent.getStringExtra(EXTRA_BOOK_ID)
        val paginated = savedInstanceState?.getBoolean(STATE_PAGINATED) ?: pdfPreferences.paginated
        readingMode = if (paginated) ReadingMode.PAGINATED else ReadingMode.CONTINUOUS
        val savedAnchor = savedInstanceState?.let { state ->
            if (state.containsKey(STATE_PAGE)) ReadingAnchor(
                state.getInt(STATE_PAGE), state.getFloat(STATE_FRACTION_X), state.getFloat(STATE_FRACTION_Y),
                state.getFloat(STATE_SCALE, 1f),
            ) else null
        }
        coordinator = PdfRenderCoordinator(this, ::parserLost)
        pages = ZoomablePdfRecyclerView(this).apply {
            contentDescription = "PDF document pages"
            layoutManager = createPageLayoutManager()
            isPaginatedMode = readingMode == ReadingMode.PAGINATED
            itemAnimator = null
            setHasFixedSize(false)
            setBackgroundColor(Color.rgb(232, 231, 228))
            clipToPadding = false
            if (!isPaginatedMode) setPadding(0, dp(4), 0, dp(4))
            adapter = PageAdapter()
            onFreshPageTurn = ::requestFreshPageTurn
            onZoomSettled = {
                updateSharpViewport()
                scheduleCheckpoint()
            }
            onInteraction = {
                clampedAnchor = null
                cancelAnchorRestore()
                pageTurnAnimator?.cancel()
                cancelSharpRequests()
            }
            onZoomChanged = { scale ->
                cancelSharpRequests()
                if (scale == 1f) {
                    // Returning to fit width: the zoomed range is stale, force a reschedule so
                    // pages entering the view are rendered instead of staying blank.
                    lastRange = IntRange.EMPTY
                    updateViewport(true)
                } else if (!pages.isPaginatedMode && pendingAnchor == null && restoreListener == null) {
                    updatePageSubtitle(this@PdfReaderActivity.layoutManager.findFirstVisibleItemPosition())
                }
                updateDocumentStart()
            }
            onSingleTap = { if (fullscreen) toggleFullscreenControls() }
            onZoomedViewportChanged = { docTop, docBottom ->
                updateZoomedViewport(docTop, docBottom)
            }
        }
        adapter = pages.adapter as PageAdapter
        if (pages.isPaginatedMode) pagerSnapHelper.attachToRecyclerView(pages)
        pages.background = android.graphics.drawable.ColorDrawable(Color.rgb(232, 231, 228))
        searchQuery = savedInstanceState?.getString(STATE_QUERY).orEmpty()
        searchToolbarVisible = savedInstanceState?.getBoolean(STATE_SEARCH_VISIBLE) ?: false
        updateSearchCounter()
        setContent {
            val themeHost = application as? PdfReaderThemeHost
            if (themeHost != null) {
                themeHost.PdfReaderTheme { dark -> PdfReaderContent(dark) }
            } else {
                val dark = isSystemInDarkTheme()
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    PdfReaderContent(dark)
                }
            }
        }
        fullscreen = savedInstanceState?.getBoolean(STATE_FULLSCREEN) ?: pdfPreferences.fullscreen
        fullscreenControlsVisible = !fullscreen || savedInstanceState?.getBoolean(STATE_CONTROLS_VISIBLE) == true
        keepAwake = savedInstanceState?.getBoolean(STATE_KEEP_AWAKE) ?: pdfPreferences.keepAwake
        updateKeepAwakeFlag()
        applySystemBarVisibility()
        val savedUri = savedInstanceState?.let { BundleCompat.getParcelable(it, STATE_URI, android.net.Uri::class.java) }
        val uri = savedUri ?: sourceUri(intent)
        if (uri != null) {
            readerStatus = "Opening PDF..."
            lifecycleScope.launch {
                if (externalDocument || bookId != null) {
                    try {
                        readingSession = host?.pdfReadingSession(bookId, uri)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("PdfReader", "Could not load PDF checkpoint", error)
                    }
                }
                val guard = readingSession as? GuardedPdfSession
                val sameSession = savedInstanceState?.getString(STATE_SESSION) == sessionKey(guard)
                val anchor = savedAnchor.takeIf { savedUri == uri && sameSession } ?: readingSession?.position?.let {
                    ReadingAnchor(it.page, it.x, it.y, it.zoom)
                }
                lifecycle.withStarted {
                    if (parserFailures >= 3) {
                        currentUri = uri
                        stoppedAnchor = anchor
                        resolvedTitle = savedInstanceState?.getString(STATE_TITLE)
                        retryParser = true
                        readerStatus = "PDF reader stopped repeatedly. Tap to retry."
                        return@withStarted
                    }
                    openDocument(
                        uri, anchor, searchQuery,
                        savedInstanceState?.getString(STATE_TITLE) ?: intent.getStringExtra(EXTRA_TITLE),
                    )
                }
            }
        }
        pages.beforeViewportLayout = { width, height ->
            if (width != viewportWidth || height != viewportHeight) {
                val destination = continuousPageDestination
                val anchor = if (destination == null) pendingAnchor ?: clampedAnchor ?: captureReadingAnchor() else null
                val geometryChanged = width != renderWidth || (pages.isPaginatedMode && height != viewportHeight)
                viewportWidth = width
                viewportHeight = height
                renderWidth = width
                if (geometryChanged) {
                    cancelSharpRequests()
                    sharpPlans.clear()
                    adapter.notifyDataSetChanged()
                    updateDocumentContentHeight()
                }
                if (pageSizes.isNotEmpty()) {
                    if (destination != null) navigateToContinuousPage(destination, pages.zoomScale)
                    else if (anchor != null) restoreReadingAnchor(anchor)
                }
            }
        }
        pages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                // While zoomed the canvas transform owns the viewport; rendering is driven by
                // onZoomedViewportChanged instead of RecyclerView scroll positions.
                if (pages.zoomScale > 1f || pages.isProgrammaticScroll) return
                updateViewport(false)
                if (dx != 0 || dy != 0) scheduleCheckpoint()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && readingMode == ReadingMode.PAGINATED) {
                    updatePaginatedPageBounds(force = true)
                    updateViewport(true)
                }
            }
        })
    }

    private fun sourceUri(request: Intent): Uri? = request.data?.let { uri ->
        if (uri.scheme == ExternalPdfActivity.LOCAL_DOCUMENT_SCHEME) {
            uri.schemeSpecificPart?.let { Uri.fromFile(java.io.File(it)) }
        } else uri
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!::coordinator.isInitialized) return
        // Android can bring the task for this same data URI back with a fresh grant.
        val uri = sourceUri(intent) ?: return
        if (!externalDocument || uri != sourceUri(this.intent)) return
        setIntent(intent)
        if (!needsReopen && !hasPages && !retryParser && readerStatus != "Opening PDF...") {
            openDocument(currentUri ?: uri, stoppedAnchor, searchQuery, resolvedTitle)
        }
    }

    private fun closeReader() {
        if (externalDocument && isTaskRoot) finishAndRemoveTask() else finish()
    }

    @Suppress("DEPRECATION")
    private fun updateRecentsTitle(title: String) {
        if (!externalDocument) return
        val description = if (Build.VERSION.SDK_INT >= 33) {
            ActivityManager.TaskDescription.Builder()
                .setLabel(title)
                .setIcon(applicationInfo.icon)
                .build()
        } else ActivityManager.TaskDescription(title)
        setTaskDescription(description)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun PdfReaderContent(dark: Boolean) {
        val controlsVisible = !fullscreen || fullscreenControlsVisible
        val searchTransition = updateTransition(searchToolbarVisible, label = "PDF search")
        val searchOverlayActive = searchTransition.currentState || searchTransition.targetState
        LaunchedEffect(dark) {
            WindowInsetsControllerCompat(window, window.decorView).apply {
                if (isAppearanceLightStatusBars == dark) isAppearanceLightStatusBars = !dark
                if (isAppearanceLightNavigationBars == dark) isAppearanceLightNavigationBars = !dark
            }
        }
        BackHandler(enabled = searchToolbarVisible || fullscreen || externalDocument) {
            when {
                searchToolbarVisible -> closeSearch()
                fullscreen -> changeFullscreen(false)
                else -> closeReader()
            }
        }
        if (searchOverlayActive) {
            DisposableEffect(window) {
                val previousMode = window.attributes.softInputMode
                window.setSoftInputMode((previousMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
                onDispose { window.setSoftInputMode(previousMode) }
            }
        }
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            // Keep the reader geometry independent of the IME and its navigation bar.
            val readerInsets = when {
                !searchOverlayActive -> WindowInsets.systemBars.union(WindowInsets.displayCutout)
                controlsVisible -> WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
                else -> WindowInsets.displayCutout
            }
            PdfToolbarTransition(
                transition = searchTransition,
                modifier = Modifier.fillMaxSize().windowInsetsPadding(readerInsets),
                search = {
                    if (controlsVisible) {
                        PdfSearchToolbar(
                            query = searchQuery,
                            counter = matchCounter,
                            canNavigate = canNavigateMatches,
                            requestFocus = searchToolbarVisible && searchFocusRequested,
                            onFocusHandled = { searchFocusRequested = false },
                            onBack = ::closeSearch,
                            onQueryChange = ::changeSearchQuery,
                            onPrevious = { navigateMatch(-1) },
                            onNext = { navigateMatch(1) },
                        )
                    }
                },
                reader = {
                    if (controlsVisible) {
                        ReaderToolbar(
                            title = documentTitle,
                            pageSubtitle = if (hasPages) {
                                stringResource(R.string.pdf_page_counter, subtitlePage + 1, pageSizes.size)
                            } else stringResource(R.string.pdf_no_pages),
                            readingMode = readingMode,
                            fullscreen = fullscreen,
                            keepAwake = keepAwake,
                            snapToFitWidth = snapToFitWidth,
                            menuExpanded = menuExpanded,
                            onBack = { if (fullscreen) changeFullscreen(false) else closeReader() },
                            onSearch = ::openSearch,
                            onPageCounter = {
                                val currentPage = (subtitlePage + 1).coerceAtLeast(1).toString()
                                goToPageValue = TextFieldValue(
                                    text = currentPage,
                                    selection = TextRange(0, currentPage.length),
                                )
                                goToPageError = false
                                goToPageVisible = true
                            },
                            onMenuExpanded = { menuExpanded = it },
                            onReadingModeDialog = { modeDialogVisible = true },
                            onFullscreen = { changeFullscreen(!fullscreen) },
                            onKeepAwake = {
                                keepAwake = it
                                pdfPreferences.keepAwake = it
                                updateKeepAwakeFlag()
                            },
                            onSnapToFitWidth = ::updateSnapPreference,
                        )
                    }
                },
            ) {
                Box(Modifier.fillMaxSize()) {
                    AndroidView(
                        factory = { pages },
                        modifier = Modifier.fillMaxSize().clipToBounds(),
                        update = { it.setBackgroundColor(if (dark) Color.rgb(24, 24, 24) else Color.rgb(232, 231, 228)) },
                    )
                    if (!hasPages && readerStatus.isNotBlank()) {
                        Text(
                            text = readerStatus,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.align(Alignment.Center).clickable(enabled = retryParser) {
                                currentUri?.let { openDocument(it, stoppedAnchor, searchQuery, resolvedTitle) }
                            }.padding(24.dp),
                        )
                    }
                    if (controlsVisible && !searchToolbarVisible) {
                        PdfGoToTopButton(
                            visible = hasPages && awayFromDocumentStart,
                            onClick = ::navigateToDocumentStart,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
                        )
                    }
                }
            }
            if (goToPageVisible) {
                val pageCount = pageSizes.size
                val entered = goToPageValue.text.toIntOrNull()
                val valid = entered != null && entered in 1..pageCount
                val focusRequester = remember { FocusRequester() }
                val keyboard = LocalSoftwareKeyboardController.current
                AlertDialog(
                    onDismissRequest = {
                        goToPageVisible = false
                        keyboard?.hide()
                    },
                    modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
                    properties = DialogProperties(decorFitsSystemWindows = false),
                    shape = MaterialTheme.shapes.extraLarge,
                    title = { Text(stringResource(R.string.pdf_go_to_page)) },
                    text = {
                        val view = LocalView.current
                        val dialogKeyboard = LocalSoftwareKeyboardController.current
                        LaunchedEffect(view) {
                            val dialogWindow = (view.parent as? DialogWindowProvider)?.window
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                dialogWindow?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
                            }
                            focusRequester.requestFocus()
                            dialogKeyboard?.show()
                        }
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Text(stringResource(R.string.pdf_go_to_page_supporting, pageCount))
                            Spacer(Modifier.height(16.dp))
                            OutlinedTextField(
                                value = goToPageValue,
                                onValueChange = { value ->
                                    val text = value.text.filter(Char::isDigit).take(7)
                                    goToPageValue = value.copy(
                                        text = text,
                                        selection = TextRange(
                                            value.selection.start.coerceIn(0, text.length),
                                            value.selection.end.coerceIn(0, text.length),
                                        ),
                                    )
                                    goToPageError = false
                                },
                                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                                label = { Text(stringResource(R.string.pdf_page_number)) },
                                singleLine = true,
                                isError = goToPageError,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = {
                                    if (valid) {
                                        navigateToPage(entered - 1)
                                        goToPageVisible = false
                                        keyboard?.hide()
                                    }
                                    else goToPageError = true
                                }),
                            )
                            if (goToPageError) Text(
                                stringResource(R.string.pdf_go_to_page_invalid, pageCount),
                                modifier = Modifier.padding(top = 8.dp),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (valid) {
                                navigateToPage(entered - 1)
                                goToPageVisible = false
                                keyboard?.hide()
                            }
                            else goToPageError = true
                        }, enabled = valid) { Text(stringResource(R.string.pdf_go)) }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            goToPageVisible = false
                            keyboard?.hide()
                        }) { Text(stringResource(R.string.pdf_cancel)) }
                    },
                )
            }
        }
        if (modeDialogVisible) {
            PdfReadingModeDialog(
                currentMode = readingMode,
                onDismiss = { modeDialogVisible = false },
                onConfirm = { mode ->
                    modeDialogVisible = false
                    changeReadingMode(mode)
                },
            )
        }
    }

    @Composable
    private fun ReaderToolbar(
        title: String,
        pageSubtitle: String,
        readingMode: ReadingMode,
        fullscreen: Boolean,
        keepAwake: Boolean,
        snapToFitWidth: Boolean,
        menuExpanded: Boolean,
        onBack: () -> Unit,
        onSearch: () -> Unit,
        onPageCounter: () -> Unit,
        onMenuExpanded: (Boolean) -> Unit,
        onReadingModeDialog: () -> Unit,
        onFullscreen: () -> Unit,
        onKeepAwake: (Boolean) -> Unit,
        onSnapToFitWidth: (Boolean) -> Unit,
    ) {
        Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                PdfToolbarIcon(R.drawable.ic_kana_back, R.string.pdf_navigate_back, onBack)
                PdfToolbarTitle(
                    title = title,
                    pageCounter = pageSubtitle,
                    canNavigate = hasPages,
                    onPageCounter = onPageCounter,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
                PdfToolbarIcon(R.drawable.ic_kana_search, R.string.pdf_search_document, onSearch)
                Box {
                    PdfToolbarIcon(R.drawable.ic_kana_more, R.string.pdf_more_options, { onMenuExpanded(true) })
                    val externalUri = currentUri.takeIf { externalDocument && bookId == null && hasPages }
                    var canAddToLibrary by remember(menuExpanded, externalUri) { mutableStateOf(false) }
                    LaunchedEffect(menuExpanded, externalUri) {
                        if (menuExpanded && externalUri != null) {
                            try {
                                canAddToLibrary = host?.isPdfInLibrary(externalUri) == false
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                android.util.Log.w("PdfReader", "Could not check PDF library membership", error)
                            }
                        }
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { onMenuExpanded(false) },
                        shape = RoundedCornerShape(28.dp),
                    ) {
                        PdfOverflowItem(R.string.pdf_go_to_page, R.drawable.ic_pdf_menu_page, enabled = hasPages) {
                            onMenuExpanded(false)
                            onPageCounter()
                        }
                        PdfOverflowItem(
                            R.string.pdf_reading_mode,
                            R.drawable.ic_pdf_menu_mode,
                            supportingText = stringResource(
                                if (readingMode == ReadingMode.CONTINUOUS) R.string.pdf_mode_continuous
                                else R.string.pdf_mode_paginated,
                            ),
                            onClick = {
                                onMenuExpanded(false)
                                onReadingModeDialog()
                            },
                        )
                        PdfOverflowItem(R.string.pdf_fullscreen, R.drawable.ic_pdf_menu_fullscreen, checked = fullscreen) {
                            onMenuExpanded(false)
                            onFullscreen()
                        }
                        PdfOverflowItem(R.string.pdf_snap_to_fit_width, R.drawable.ic_pdf_menu_fit_width, checked = snapToFitWidth) {
                            onSnapToFitWidth(!snapToFitWidth)
                        }
                        PdfOverflowItem(R.string.pdf_keep_screen_awake, R.drawable.ic_pdf_menu_awake, checked = keepAwake) {
                            onKeepAwake(!keepAwake)
                        }
                        if (host != null) {
                            HorizontalDivider(
                                Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )
                            PdfOverflowItem(R.string.pdf_share, R.drawable.ic_pdf_menu_share, enabled = hasPages) {
                                onMenuExpanded(false)
                                sharePdf()
                            }
                            if (canAddToLibrary) {
                                PdfOverflowItem(
                                    if (addingToLibrary) R.string.pdf_adding_to_library else R.string.pdf_add_to_library,
                                    R.drawable.ic_pdf_menu_add,
                                    enabled = !addingToLibrary,
                                ) {
                                    onMenuExpanded(false)
                                    addToLibrary()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun openSearch() {
        searchFocusRequested = true
        searchToolbarVisible = true
    }

    private fun changeSearchQuery(query: String) {
        if (searchQuery == query) return
        if (pendingAnchor?.fromSearch == true) cancelAnchorRestore()
        searchQuery = query
        main.removeCallbacks(searchDebounce)
        coordinator.cancelSearch()
        clearSearchState()
        if (query.isNotBlank()) main.postDelayed(searchDebounce, 250L)
    }

    private fun closeSearch() {
        searchFocusRequested = false
        searchToolbarVisible = false
        changeSearchQuery("")
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(pages.windowToken, 0)
        pages.requestFocus()
    }

    private fun navigateToPage(page: Int) {
        if (page in pageSizes.indices) {
            val scale = pages.zoomScale
            if (pages.isPaginatedMode) {
                restoreReadingAnchor(ReadingAnchor(page, .5f, .5f, scale))
            } else {
                navigateToContinuousPage(page, scale)
            }
        }
    }

    private fun navigateToContinuousPage(page: Int, scale: Float) {
        cancelAnchorRestore()
        // Keep page navigation as an edge alignment when dismissing the keyboard resizes the reader.
        continuousPageDestination = page
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        clampedAnchor = null
        val manager = layoutManager
        pages.cancelZoomWork()
        pages.stopScroll()
        pages.restoreTransform(scale, pages.translateX, 0f)
        // Seek nearby rows first so a distant jump does not bind every intervening page.
        manager.scrollToPositionWithOffset(page, 0)

        fun awaitLayout() {
            restoreListener = OneShotPreDrawListener.add(pages) {
                if (continuousPageDestination != page || layoutManager !== manager) return@add
                if (pages.isLayoutRequested) {
                    awaitLayout()
                    pages.postInvalidateOnAnimation()
                } else {
                    val child = manager.findViewByPosition(page)
                    if (child != null) {
                        if (scale == 1f) {
                            pages.scrollBy(0, child.top - pages.paddingTop)
                        } else {
                            val pageTop = pages.paddingTop + pageSizes.take(page).sumOf { pageHeight(it).toLong() + dp(10) }
                            val destination = continuousPageScrollStart(
                                pageTop = pageTop.toFloat(),
                                topPadding = pages.paddingTop.toFloat(),
                                viewportHeight = viewportHeight.toFloat(),
                                scale = scale,
                                contentHeight = pages.documentContentHeight,
                            )
                            val desiredTop = pageTop - destination
                            pages.scrollBy(0, kotlin.math.floor(child.top - desiredTop).toInt())
                            manager.findViewByPosition(page)?.let { laidOutPage ->
                                // The list stops at its unscaled boundary. Pan the remaining visible distance.
                                pages.restoreTransform(scale, pages.translateX, (desiredTop - laidOutPage.top) * scale)
                            }
                        }
                    }
                    restoreListener = null
                    updateViewport(true)
                    updateSharpViewport()
                }
            }
        }
        awaitLayout()
    }

    private fun navigateToDocumentStart() {
        val firstPage = pageSizes.firstOrNull() ?: return
        val scale = pages.zoomScale
        pages.cancelZoomWork()
        // Anchors describe the viewport center. Put that center half a viewport below page one's top.
        val fractionY = viewportHeight / (2f * scale * pageHeight(firstPage))
        restoreReadingAnchor(ReadingAnchor(0, .5f, fractionY, scale))
        scheduleCheckpoint()
    }

    private fun changeFullscreen(enabled: Boolean) {
        if (fullscreen == enabled) return
        fullscreen = enabled
        pdfPreferences.fullscreen = enabled
        fullscreenControlsVisible = !enabled
        applySystemBarVisibility()
    }

    private fun toggleFullscreenControls() {
        fullscreenControlsVisible = !fullscreenControlsVisible
        applySystemBarVisibility()
    }

    private fun applySystemBarVisibility() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (fullscreen && !fullscreenControlsVisible) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun updateKeepAwakeFlag() {
        if (keepAwake && !isFinishing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun cancelAnchorRestore() {
        restoreListener?.removeListener()
        restoreListener = null
        pendingAnchor = null
        continuousPageDestination = null
    }

    private fun restoreReadingAnchor(anchor: ReadingAnchor) {
        cancelAnchorRestore()
        pendingAnchor = anchor
        if (viewportWidth <= 0 || viewportHeight <= 0 || pageSizes.isEmpty()) return
        val manager = layoutManager
        val page = anchor.page.coerceIn(pageSizes.indices)
        val pageTop = if (pages.isPaginatedMode) 0f else
            pages.paddingTop.toFloat() + pageSizes.take(page).sumOf { pageHeight(it).toLong() + dp(10) }.toFloat()
        // Top-aligned, boundary-clamped scroll position keeps nearby pages attached for rendering.
        val scrollDestination = if (pages.isPaginatedMode) 0f else continuousPageScrollStart(
            pageTop = pageTop,
            topPadding = pages.paddingTop.toFloat(),
            viewportHeight = viewportHeight.toFloat(),
            scale = anchor.scale,
            contentHeight = pages.documentContentHeight,
        )
        val offset = if (pages.isPaginatedMode) 0 else
            kotlin.math.floor(pageTop - scrollDestination - pages.paddingTop.toFloat()).toInt()
        pageTurnAnimator?.cancel()
        pages.stopScroll()
        manager.scrollToPositionWithOffset(page, offset)
        fun awaitLayout() {
            restoreListener = OneShotPreDrawListener.add(pages) {
                if (pendingAnchor !== anchor || layoutManager !== manager) return@add
                if (pages.isLayoutRequested) {
                    // A chrome recomposition can leave a layout pending after this pre-draw.
                    // Request a frame so the anchor can settle even while the reader is idle.
                    awaitLayout()
                    pages.postInvalidateOnAnimation()
                } else {
                    cancelAnchorRestore()
                    val child = manager.findViewByPosition(page) as? PdfPageView
                    if (child != null) {
                        if (pages.isPaginatedMode) updatePaginatedPageBounds(page, force = true)
                        val frame = child.pageFrame()
                        val x = viewportWidth / 2f -
                            (child.left + frame.left + anchor.fractionX * frame.width()) * anchor.scale
                        val y = if (pages.isPaginatedMode) {
                            viewportHeight / 2f -
                                (child.top + frame.top + anchor.fractionY * frame.height()) * anchor.scale
                        } else {
                            // Measure the actual scroll position and clamp the document top so the
                            // restored viewport never exceeds natural boundaries (no blank space
                            // below the final page), while preserving fractionY where it fits.
                            val sy = pageTop - child.top.toFloat()
                            val ph = pageHeight(pageSizes[page])
                            val docTopClamped = continuousAnchorScroll(
                                pageTop, ph, anchor.fractionY, viewportHeight.toFloat(),
                                anchor.scale, pages.documentContentHeight,
                            )
                            (sy - docTopClamped) * anchor.scale
                        }
                        pages.restoreTransform(anchor.scale, x, y)
                        clampedAnchor = anchor.takeIf {
                            kotlin.math.abs(pages.translateX - x) > 1f || kotlin.math.abs(pages.translateY - y) > 1f
                        }
                    }
                    updateViewport(true)
                    updateSharpViewport()
                }
            }
        }
        awaitLayout()
    }

    private fun parserLost() {
        main.removeCallbacks(saveCheckpoint)
        checkpointScheduled = false
        stoppedAnchor = currentReadingAnchor().takeIf { (readingSession as? GuardedPdfSession)?.verified != false }
        cancelAnchorRestore()
        main.removeCallbacks(searchDebounce)
        pageTurnAnimator?.cancel()
        pages.cancelZoomWork()
        pageSizes = emptyList()
        hasPages = false
        pages.stopScroll()
        clearSearchState()
        adapter.clearAttached()
        adapter.submit(emptyList())
        sharpPlans.clear()
        showParserFailure()
    }

    private fun showParserFailure() {
        retryParser = true
        parserFailures = (parserFailures + 1).coerceAtMost(3)
        readerStatus = if (parserFailures >= 3) "PDF reader stopped repeatedly. Tap to retry."
            else "PDF reader stopped. Tap to reopen."
    }

    private fun openDocument(
        uri: android.net.Uri,
        savedAnchor: ReadingAnchor? = null,
        savedQuery: String = "",
        title: String? = null,
    ) {
        retryParser = false
        currentUri = uri
        resolvedTitle = title?.takeIf(String::isNotBlank)
        documentTitle = resolvedTitle ?: if (externalDocument) "PDF document" else
            uri.lastPathSegment?.substringAfterLast('/') ?: "Document.pdf"
        updateRecentsTitle(documentTitle)
        main.removeCallbacks(searchDebounce)
        coordinator.cancelSearch()
        searchQuery = savedQuery
        clearSearchState()
        cancelAnchorRestore()
        pendingAnchor = savedAnchor
        clampedAnchor = null
        pageTurnAnimator?.cancel()
        readerStatus = "Opening PDF..."
        subtitlePage = RecyclerView.NO_POSITION
        awayFromDocumentStart = false
        pageSizes = emptyList()
        hasPages = false
        updateDocumentContentHeight()
        sharpPlans.clear()
        coordinator.updateSharpRequests(emptyList(), ::onRendered)
        sharpRequested = false
        adapter.clearAttached()
        adapter.submit(emptyList())
        lastRange = IntRange.EMPTY
        pages.resetZoom()
        pages.scrollToPosition(0)
        val guard = readingSession as? GuardedPdfSession
        guard?.beginOpen()
        coordinator.open(uri, resolvedTitle, externalDocument, guard?.fingerprint == true) { result ->
            result.onSuccess { opened ->
                if (guard?.fingerprint == true) {
                    if (!guard.opened(opened.digest)) {
                        pendingAnchor = null
                        stoppedAnchor = null
                        showMessage("PDF identity could not be verified. Saved progress was kept separate.")
                    } else if (pendingAnchor == null) {
                        pendingAnchor = guard.position?.let { ReadingAnchor(it.page, it.x, it.y, it.zoom) }
                    }
                }
                android.util.Log.i("PdfReader", "opened pages=${opened.sizes.size} elapsedMs=${opened.elapsedMs}")
                documentTitle = opened.title
                resolvedTitle = opened.title
                updateRecentsTitle(opened.title)
                pageSizes = opened.sizes
                hasPages = pageSizes.isNotEmpty()
                subtitlePage = if (pageSizes.isEmpty()) RecyclerView.NO_POSITION else 0
                updateDocumentContentHeight()
                adapter.submit(pageSizes)
                if (pageSizes.isNotEmpty()) {
                    val anchor = pendingAnchor ?: ReadingAnchor(0, .5f, 0f, 1f)
                    restoreReadingAnchor(anchor.copy(page = anchor.page.coerceIn(pageSizes.indices)))
                }
                scheduleCheckpoint()
                main.removeCallbacks(searchDebounce)
                if (searchQuery.isNotBlank()) startSearch(searchQuery, jumpToFirst = savedAnchor == null)
                readerStatus = if (pageSizes.isEmpty()) "PDF has no pages" else ""
            }.onFailure { error ->
                cancelAnchorRestore()
                if (error is PasswordRequiredPdf) {
                    readerStatus = "This PDF requires a password. Open an unlocked copy."
                } else if (error is com.artemis.ebookreader.pdf.isolation.ParserLost) {
                    stoppedAnchor = savedAnchor
                    showParserFailure()
                } else if (externalDocument) {
                    stoppedAnchor = savedAnchor
                    readerStatus = "Kana couldn't open this PDF. It may be unreadable, unsupported, or no longer available. Try opening it again from its source."
                } else {
                    readerStatus = "Could not open PDF: ${error.message ?: error.javaClass.simpleName}"
                }
            }
        }
    }

    private fun clearSearchState() {
        searchMatches.clear()
        matchesByPage.clear()
        storedSearchRects = 0
        selectedMatch = -1
        searchTotal = 0
        searchComplete = false
        searchError = false
        main.removeCallbacks(searchCounterRefresh)
        searchCounterUpdateAt = 0L
        updateSearchCounter()
        adapter.refreshSearchOverlays()
    }

    private fun startSearch(query: String, jumpToFirst: Boolean = true) {
        if (query.isBlank() || pageSizes.isEmpty()) {
            updateSearchCounter()
            return
        }
        searchComplete = false
        searchError = false
        updateSearchCounter()
        coordinator.search(query) { update ->
            if (update.error != null) {
                searchError = true
                searchComplete = true
            } else if (update.completed) {
                searchComplete = true
                android.util.Log.i("PdfSearch", "completed pages=${pageSizes.size} matches=$searchTotal elapsedMs=${update.elapsedMs}")
            } else {
                searchTotal = (searchTotal.toLong() + update.matchCount).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                update.matches.forEach { rects ->
                    if (rects.isNotEmpty() && searchMatches.size < MAX_STORED_MATCHES && storedSearchRects + rects.size <= MAX_STORED_SEARCH_RECTS) {
                        val match = SearchMatch(searchMatches.size, update.page, rects)
                        searchMatches += match
                        matchesByPage.getOrPut(update.page) { mutableListOf() } += match
                        storedSearchRects += rects.size
                    }
                }
                if (selectedMatch < 0 && searchMatches.isNotEmpty()) {
                    selectedMatch = 0
                    if (jumpToFirst && !pages.isTouchInProgress && pages.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                        navigateMatch(0)
                    }
                }
                adapter.searchResultsChanged(update.page)
            }
            if (searchComplete || searchError) {
                main.removeCallbacks(searchCounterRefresh)
                updateSearchCounter()
            } else if (SystemClock.uptimeMillis() - searchCounterUpdateAt >= SEARCH_COUNTER_INTERVAL_MS) {
                main.removeCallbacks(searchCounterRefresh)
                searchCounterRefresh.run()
            } else {
                main.removeCallbacks(searchCounterRefresh)
                main.postDelayed(searchCounterRefresh, SEARCH_COUNTER_INTERVAL_MS)
            }
        }
    }

    private fun updateSearchCounter() {
        searchCounterUpdateAt = SystemClock.uptimeMillis()
        val count = searchMatches.size
        canNavigateMatches = count > 0
        matchCounter = when {
            searchQuery.isBlank() -> ""
            searchError -> getString(R.string.pdf_search_error)
            !searchComplete && searchTotal == 0 -> getString(R.string.pdf_search_pending)
            !searchComplete -> getString(R.string.pdf_search_partial, searchTotal)
            searchTotal == 0 -> getString(R.string.pdf_search_empty)
            selectedMatch < 0 -> resources.getQuantityString(R.plurals.pdf_search_result_count, searchTotal, searchTotal)
            count < searchTotal -> getString(R.string.pdf_search_limited_count, selectedMatch + 1, count, searchTotal)
            else -> resources.getQuantityString(
                R.plurals.pdf_search_selected_count, searchTotal, selectedMatch + 1, searchTotal,
            )
        }
    }

    private fun navigateMatch(direction: Int) {
        if (searchMatches.isEmpty()) return
        selectedMatch = if (selectedMatch < 0) 0 else (selectedMatch + direction + searchMatches.size) % searchMatches.size
        val target = searchMatches[selectedMatch]
        val size = pageSizes[target.page]
        val rects = target.rects
        val x = (rects.minOf { it.left } + rects.maxOf { it.right }) / 2f / size.widthPoints
        val y = (rects.minOf { it.top } + rects.maxOf { it.bottom }) / 2f / size.heightPoints
        adapter.refreshSearchOverlays()
        restoreReadingAnchor(ReadingAnchor(target.page, x, y, pages.zoomScale, fromSearch = true))
        updateSearchCounter()
    }

    private fun changeReadingMode(mode: ReadingMode, persist: Boolean = true) {
        if (mode == readingMode) return
        val anchor = pendingAnchor ?: clampedAnchor ?: captureReadingAnchor()
        cancelAnchorRestore()
        pages.cancelZoomWork()
        cancelSharpRequests()
        pageTurnAnimator?.cancel()
        pages.stopScroll()
        pagerSnapHelper.attachToRecyclerView(null)
        readingMode = mode
        if (persist) pdfPreferences.paginated = mode == ReadingMode.PAGINATED
        pages.isPaginatedMode = mode == ReadingMode.PAGINATED
        pages.layoutManager = createPageLayoutManager()
        val padding = if (pages.isPaginatedMode) 0 else dp(4)
        pages.setPadding(0, padding, 0, padding)
        adapter.notifyDataSetChanged()
        lastRange = IntRange.EMPTY
        lastBoundsPage = RecyclerView.NO_POSITION
        updateDocumentContentHeight()
        if (pages.isPaginatedMode) pagerSnapHelper.attachToRecyclerView(pages)
        if (pageSizes.isNotEmpty()) restoreReadingAnchor(anchor)
        else pendingAnchor = anchor
    }

    private fun createPageLayoutManager(): LinearLayoutManager {
        if (readingMode == ReadingMode.PAGINATED) return LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        return object : LinearLayoutManager(this, RecyclerView.VERTICAL, false) {
            override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
                super.calculateExtraLayoutSpace(state, extraLayoutSpace)
                // A zoomed-out canvas shows rows beyond the unscaled RecyclerView viewport.
                val extraBottom = ceil(height / ZoomablePdfRecyclerView.MIN_ZOOM - height).toInt()
                extraLayoutSpace[1] = maxOf(extraLayoutSpace[1], extraBottom)
            }
        }
    }

    private fun captureReadingAnchor(): ReadingAnchor {
        if (adapter.itemCount == 0 || viewportWidth == 0 || viewportHeight == 0) {
            return ReadingAnchor(0, 0.5f, 0f, pages.zoomScale)
        }
        val centerX = viewportWidth / 2f
        val centerY = viewportHeight / 2f
        val logicalX = (centerX - pages.translateX) / pages.zoomScale
        val logicalY = (centerY - pages.translateY) / pages.zoomScale
        val child = if (readingMode == ReadingMode.PAGINATED) {
            pagerSnapHelper.findSnapView(layoutManager)
        } else {
            (0 until pages.childCount).map(pages::getChildAt).minByOrNull { candidate ->
                maxOf(candidate.top - logicalY, logicalY - candidate.bottom, 0f)
            }
        } ?: return ReadingAnchor(0, 0.5f, 0f, pages.zoomScale)
        val page = pages.getChildAdapterPosition(child).coerceIn(0, adapter.itemCount - 1)
        val frame = (child as? PdfPageView)?.pageFrame() ?: android.graphics.RectF(0f, 0f, child.width.toFloat(), child.height.toFloat())
        val fractionX = ((logicalX - child.left - frame.left) / frame.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
        val fractionY = ((logicalY - child.top - frame.top) / frame.height().coerceAtLeast(1f)).coerceIn(0f, 1f)
        return ReadingAnchor(page, fractionX, fractionY, pages.zoomScale)
    }

    private fun updatePaginatedPageBounds(preferredPage: Int? = null, force: Boolean = false) {
        if (readingMode != ReadingMode.PAGINATED || pageSizes.isEmpty()) return
        val snapped = pagerSnapHelper.findSnapView(layoutManager)
        val page = preferredPage ?: snapped?.let(pages::getChildAdapterPosition)
            ?: layoutManager.findFirstVisibleItemPosition()
        if (page !in pageSizes.indices || (!force && page == lastBoundsPage)) return
        lastBoundsPage = page
        val naturalHeight = pageHeight(pageSizes[page]).toFloat()
        val top = (viewportHeight - naturalHeight) / 2f
        pages.setPaginatedPageBounds(top, naturalHeight)
    }

    private fun requestFreshPageTurn(direction: Int) {
        diagnosticPageTurnRequests = listOf(direction)
        clampedAnchor = null
        if (readingMode != ReadingMode.PAGINATED || adapter.itemCount == 0) return
        val currentView = pagerSnapHelper.findSnapView(layoutManager)
        val current = currentView?.let(pages::getChildAdapterPosition)
            ?: layoutManager.findFirstVisibleItemPosition()
        val target = (current + direction).coerceIn(0, adapter.itemCount - 1)
        if (current == RecyclerView.NO_POSITION || target == current) return

        pageTurnAnimator?.cancel()
        pages.stopScroll()
        cancelSharpRequests()
        var previousDistance = 0
        pageTurnAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { animator ->
                val progress = animator.animatedValue as Float
                val totalDistance = (progress * pages.width).roundToInt() * direction
                val distance = totalDistance - previousDistance
                if (distance != 0) pages.scrollBy(distance, 0)
                pages.setPageTurnProgress(progress, direction)
                previousDistance = totalDistance
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    layoutManager.scrollToPositionWithOffset(target, 0)
                    pages.setPageTurnProgress(1f, direction)
                    lastRange = IntRange.EMPTY
                    updatePaginatedPageBounds(target, force = true)
                    pages.post { updateViewport(true); updateSharpViewport() }
                }
            })
            start()
        }
    }

    private fun updateViewport(force: Boolean) {
        if (pendingAnchor != null || restoreListener != null || pageSizes.isEmpty() || renderWidth <= 0) return
        val first = layoutManager.findFirstVisibleItemPosition()
        var last = layoutManager.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return
        if (!pages.isPaginatedMode && pages.zoomScale < 1f) {
            val logicalBottom = (pages.height - pages.translateY) / pages.zoomScale
            for (index in 0 until pages.childCount) {
                val child = pages.getChildAt(index)
                if (child.top < logicalBottom) last = maxOf(last, pages.getChildAdapterPosition(child))
            }
        }
        val range = first..last
        if (force || range != lastRange) {
            lastRange = range
            coordinator.updateViewport(range, pageSizes.size, renderWidth, ::onRendered)
        }
        updatePageSubtitle(first)
        updateDocumentStart()
    }

    /**
     * Rendering entry point driven by the zoomed canvas transform. Maps the visible document
     * region to page indices and schedules renders without relying on RecyclerView scroll
     * positions, which are meaningless while the canvas transform owns the viewport.
     */
    private fun updateZoomedViewport(docTop: Float, docBottom: Float) {
        if (pendingAnchor != null || restoreListener != null || pageSizes.isEmpty() || renderWidth <= 0) return
        val range = computeZoomedPageRange(docTop, docBottom)
        if (range.isEmpty()) return
        if (range != lastRange) {
            lastRange = range
            coordinator.updateViewport(range, pageSizes.size, renderWidth, ::onRendered)
        }
    }

    /** Maps a document range [docTop, docBottom] to the page indices that intersect it. */
    private fun computeZoomedPageRange(docTop: Float, docBottom: Float): IntRange {
        if (pageSizes.isEmpty()) return IntRange.EMPTY
        var y = pages.paddingTop.toFloat()
        var first = -1
        var last = -1
        for (i in pageSizes.indices) {
            val h = pageHeight(pageSizes[i])
            val pageBottom = y + h
            if (pageBottom > docTop && y < docBottom) {
                if (first == -1) first = i
                last = i
            }
            y = pageBottom + dp(10)
        }
        return if (first == -1) IntRange.EMPTY else first..last
    }

    private fun updateDocumentStart() {
        if (pendingAnchor != null || restoreListener != null || pageSizes.isEmpty()) return
        val firstPage = layoutManager.findViewByPosition(0) as? PdfPageView
        if (firstPage == null) {
            awayFromDocumentStart = true
            return
        }
        val paginated = pages.isPaginatedMode
        val pageTop = firstPage.top + if (paginated) firstPage.pageFrame().top else 0f
        val visibleTop = pageTop * pages.zoomScale + pages.translateY
        awayFromDocumentStart = visibleTop < -1f || (paginated && abs(firstPage.left) > 1)
    }

    private fun updateSharpViewport() {
        if (pendingAnchor != null || restoreListener != null || pageSizes.isEmpty() || renderWidth <= 0) return
        val scale = pages.zoomScale
        if (scale <= 1.03f) {
            sharpRequested = false
            sharpPlans.clear()
            coordinator.updateSharpRequests(emptyList(), ::onRendered)
            adapter.refreshVisible()
            updateViewport(true)
            return
        }

        val renderScale = (ceil(scale * 4f) / 4f).coerceIn(1.25f, ZoomablePdfRecyclerView.MAX_ZOOM)
        val visibleLeft = (-pages.translateX / scale).coerceAtLeast(0f)
        val visibleRight = ((pages.width - pages.translateX) / scale).coerceAtMost(renderWidth.toFloat())
        val visibleTop = -pages.translateY / scale
        val visibleBottom = (pages.height - pages.translateY) / scale
        val requests = ArrayList<PdfRenderCoordinator.RenderRequest>()
        val nextPlans = mutableMapOf<Int, SharpPlan>()

        for (index in 0 until pages.childCount) {
            val child = pages.getChildAt(index)
            val page = pages.getChildAdapterPosition(child)
            if (page !in pageSizes.indices) continue
            val size = pageSizes[page]
            val pageView = child as? PdfPageView ?: continue
            val frame = pageView.pageFrame()
            val localLeft = (visibleLeft - child.left - frame.left).coerceAtLeast(0f)
            val localRight = (visibleRight - child.left - frame.left).coerceAtMost(frame.width())
            val localTop = (visibleTop - child.top - frame.top).coerceAtLeast(0f)
            val localBottom = (visibleBottom - child.top - frame.top).coerceAtMost(frame.height())
            if (localRight <= localLeft || localBottom <= localTop) continue

            val targetWidth = (renderWidth * renderScale).roundToInt().coerceAtLeast(renderWidth)
            val targetHeight = size.layoutHeight(targetWidth)
            val fullBytes = targetWidth.toLong() * targetHeight * 4
            if (fullBytes <= FULL_PAGE_UPGRADE_LIMIT_BYTES && targetWidth <= MAX_FULL_PAGE_WIDTH) {
                val request = PdfRenderCoordinator.RenderRequest(page, targetWidth)
                requests += request
                nextPlans[page] = SharpPlan(renderScale, full = request)
            } else {
                val leftPx = (localLeft * renderScale).toInt().coerceAtLeast(0)
                val topPx = (localTop * renderScale).toInt().coerceAtLeast(0)
                val rightPx = (localRight * renderScale).toInt().coerceAtMost(targetWidth)
                val bottomPx = (localBottom * renderScale).toInt().coerceAtMost(targetHeight)
                val firstTileX = (floor(leftPx.toFloat() / TILE_SIZE) * TILE_SIZE).toInt()
                val firstTileY = (floor(topPx.toFloat() / TILE_SIZE) * TILE_SIZE).toInt()
                val tileRequests = ArrayList<PdfRenderCoordinator.RenderRequest>()
                var y = firstTileY
                while (y < bottomPx) {
                    var x = firstTileX
                    while (x < rightPx) {
                        val tileWidth = minOf(TILE_SIZE, targetWidth - x)
                        val tileHeight = minOf(TILE_SIZE, targetHeight - y)
                        if (tileWidth > 0 && tileHeight > 0) {
                            tileRequests += PdfRenderCoordinator.RenderRequest(page, targetWidth, x, y, tileWidth, tileHeight)
                        }
                        x += TILE_SIZE
                    }
                    y += TILE_SIZE
                }
                requests += tileRequests
                nextPlans[page] = SharpPlan(renderScale, tiles = tileRequests)
            }
        }

        sharpPlans.clear()
        sharpPlans.putAll(nextPlans)
        sharpRequested = requests.isNotEmpty()
        coordinator.updateSharpRequests(requests, ::onRendered)
        adapter.refreshVisible()
        updatePageSubtitle(layoutManager.findFirstVisibleItemPosition())
    }

    private fun cancelSharpRequests() {
        if (!sharpRequested) return
        sharpRequested = false
        coordinator.updateSharpRequests(emptyList(), ::onRendered)
    }

    private fun onRendered(request: PdfRenderCoordinator.RenderRequest) {
        if (request.page in 0 until adapter.itemCount) adapter.rendered(request.page)
    }

    private fun updatePageSubtitle(first: Int) {
        val page = currentPageIndex(first)
        if (page !in pageSizes.indices || page == subtitlePage) return
        subtitlePage = page
    }

    private fun currentPageIndex(first: Int): Int {
        if (readingMode == ReadingMode.PAGINATED) {
            return pagerSnapHelper.findSnapView(layoutManager)
                ?.let(pages::getChildAdapterPosition)?.takeIf { it in pageSizes.indices } ?: first
        }
        if (pageSizes.isEmpty() || pages.width == 0 || pages.height == 0) return first

        // Map the viewport back into layout coordinates so both scroll and zoom/pan count.
        val scale = pages.zoomScale
        val left = -pages.translateX / scale
        val right = (pages.width - pages.translateX) / scale
        val top = -pages.translateY / scale
        val bottom = (pages.height - pages.translateY) / scale
        val tolerance = 1f / scale

        val firstPage = layoutManager.findViewByPosition(0)
        if (firstPage != null && firstPage.top - top >= pages.paddingTop - tolerance) {
            // The start takes priority when both ends fit in the viewport.
            return 0
        }
        val lastPageIndex = pageSizes.lastIndex
        val lastPage = layoutManager.findViewByPosition(lastPageIndex)
        if (lastPage != null) {
            val margins = lastPage.layoutParams as RecyclerView.LayoutParams
            val documentBottom = layoutManager.getDecoratedBottom(lastPage) + margins.bottomMargin + pages.paddingBottom
            // At the end, both the list and the zoomed viewport must reach the document edge.
            if (documentBottom <= minOf(pages.height.toFloat(), bottom) + tolerance) return lastPageIndex
        }

        var currentPage = first
        var largestArea = 0f
        for (index in 0 until pages.childCount) {
            val child = pages.getChildAt(index)
            val page = pages.getChildAdapterPosition(child)
            if (page !in pageSizes.indices) continue
            val visibleWidth = (minOf(right, child.right.toFloat()) - maxOf(left, child.left.toFloat())).coerceAtLeast(0f)
            val visibleHeight = (minOf(bottom, child.bottom.toFloat()) - maxOf(top, child.top.toFloat())).coerceAtLeast(0f)
            val area = visibleWidth * visibleHeight
            if (area > largestArea || (area > 0f && area == largestArea && page < currentPage)) {
                largestArea = area
                currentPage = page
            }
        }
        return currentPage
    }

    private fun updateDocumentContentHeight() {
        if (readingMode == ReadingMode.PAGINATED) {
            pages.documentContentHeight = viewportHeight.toFloat()
            updatePaginatedPageBounds(force = true)
            return
        }
        val rowsHeight = pageSizes.fold(0f) { total, size ->
            val pageHeight = if (renderWidth > 0) pageHeight(size) else 0
            total + pageHeight + dp(10)
        }
        pages.documentContentHeight = rowsHeight + pages.paddingTop + pages.paddingBottom
    }

    override fun onDestroy() {
        if (!::coordinator.isInitialized) return super.onDestroy()
        main.removeCallbacks(searchDebounce)
        coordinator.cancelSearch()
        cancelAnchorRestore()
        main.removeCallbacksAndMessages(null)
        adapter.clearAttached()
        pageTurnAnimator?.cancel()
        pages.cancelZoomWork()
        pages.adapter = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        coordinator.shutdown()
        super.onDestroy()
    }

    override fun onStop() {
        if (!::coordinator.isInitialized) return super.onStop()
        main.removeCallbacks(saveCheckpoint)
        checkpointScheduled = false
        persistCheckpoint()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (externalDocument && currentUri != null && !isFinishing && !retryParser) {
            stoppedAnchor = currentReadingAnchor().takeIf { (readingSession as? GuardedPdfSession)?.verified != false }
            needsReopen = true
            main.removeCallbacks(searchDebounce)
            cancelAnchorRestore()
            pageTurnAnimator?.cancel()
            pages.cancelZoomWork()
            pageSizes = emptyList()
            hasPages = false
            pages.stopScroll()
            clearSearchState()
            adapter.clearAttached()
            adapter.submit(emptyList())
            sharpPlans.clear()
            coordinator.closeDocument()
        }
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (!::coordinator.isInitialized) return
        updateKeepAwakeFlag()
        snapToFitWidth = pdfPreferences.snapToFitWidth
        pages.snapToFitWidth = snapToFitWidth
        if (needsReopen) {
            needsReopen = false
            if (parserFailures >= 3) {
                retryParser = true
                readerStatus = "PDF reader stopped repeatedly. Tap to retry."
            } else currentUri?.let { openDocument(it, stoppedAnchor, searchQuery, resolvedTitle) }
        }
    }

    internal fun updateSnapPreference(enabled: Boolean) {
        snapToFitWidth = enabled
        pages.snapToFitWidth = enabled
        pdfPreferences.snapToFitWidth = enabled
    }

    private fun scheduleCheckpoint() {
        if (readingSession == null || (bookId == null && !pdfPreferences.externalHistory)) return
        if (!checkpointScheduled) {
            checkpointScheduled = true
            main.postDelayed(saveCheckpoint, CHECKPOINT_INTERVAL_MS)
        }
    }

    private fun persistCheckpoint() {
        if (pageSizes.isEmpty() || (bookId == null && !pdfPreferences.externalHistory)) return
        currentReadingAnchor()?.let {
            readingSession?.save(it.position(), pageSizes.size, documentTitle)
        }
    }

    private fun ReadingAnchor.position(): PdfReadingPosition {
        // A continuous go-to can ask to align a short page with the viewport top.
        // Its centre may then sit on the next page, outside the requested anchor.
        val visible = if (pageSizes.isNotEmpty() && fractionY !in 0f..1f) captureReadingAnchor() else this
        val currentPage = currentPageIndex(layoutManager.findFirstVisibleItemPosition())
            .takeIf { it in pageSizes.indices }
            ?: subtitlePage.takeIf { it in pageSizes.indices }
            ?: visible.page
        return PdfReadingPosition(
            visible.page, visible.fractionX.coerceIn(0f, 1f), visible.fractionY.coerceIn(0f, 1f), visible.scale,
            currentPage,
        )
    }

    private fun addToLibrary() {
        val host = host ?: return
        val uri = currentUri ?: return
        val anchor = currentReadingAnchor() ?: return
        val count = pageSizes.size
        addingToLibrary = true
        lifecycleScope.launch {
            try {
                val guard = readingSession as? GuardedPdfSession
                val digest = if (guard?.fingerprint == true) requireNotNull(guard.openedDigest) else null
                val added = host.addPdfToLibrary(uri, anchor.position(), count, digest)
                bookId = added.bookId
                readingSession = added.session
                currentUri = added.uri
                if (needsReopen) {
                    stoppedAnchor?.let { added.session.save(it.position(), count, documentTitle) }
                } else persistCheckpoint()
                showMessage(if (added.alreadyInLibrary) "Already in library. Reading position saved." else "Added to library.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("PdfReader", "Could not add external PDF to the library", error)
                showMessage("Could not add this PDF. Check that it is still available.")
            } finally {
                addingToLibrary = false
            }
        }
    }

    private fun sharePdf() {
        val host = host ?: return
        val uri = currentUri ?: return
        lifecycleScope.launch {
            try {
                val shared = host.pdfShareUri(uri, documentTitle)
                require(shared.scheme == "content")
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = ExternalPdfActivity.PDF_MIME_TYPE
                    putExtra(Intent.EXTRA_STREAM, shared)
                    clipData = ClipData.newRawUri(documentTitle, shared)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, null))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("PdfReader", "Could not share PDF", error)
                showMessage("Could not share this PDF. Check that it is still available.")
            }
        }
    }

    private fun showMessage(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun sessionKey(guard: GuardedPdfSession?) =
        "$readerProcess:${guard?.generation}:${guard?.expectedDigest}"

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::coordinator.isInitialized) return
        outState.putString(EXTRA_BOOK_ID, bookId)
        outState.putString(STATE_SESSION, sessionKey(readingSession as? GuardedPdfSession))
        outState.putInt(STATE_FAILURES, parserFailures)
        outState.putParcelable(STATE_URI, currentUri)
        outState.putString(STATE_TITLE, resolvedTitle)
        outState.putString(STATE_QUERY, searchQuery)
        outState.putBoolean(STATE_SEARCH_VISIBLE, searchToolbarVisible)
        outState.putBoolean(STATE_FULLSCREEN, fullscreen)
        outState.putBoolean(STATE_CONTROLS_VISIBLE, fullscreenControlsVisible)
        outState.putBoolean(STATE_KEEP_AWAKE, keepAwake)
        outState.putBoolean(STATE_PAGINATED, readingMode == ReadingMode.PAGINATED)
        val anchor = currentReadingAnchor()
        if (anchor != null && (readingSession as? GuardedPdfSession)?.verified != false) {
            outState.putInt(STATE_PAGE, anchor.page)
            outState.putFloat(STATE_FRACTION_X, anchor.fractionX)
            outState.putFloat(STATE_FRACTION_Y, anchor.fractionY)
            outState.putFloat(STATE_SCALE, anchor.scale)
        }
    }

    private fun currentReadingAnchor(): ReadingAnchor? =
        pendingAnchor ?: clampedAnchor ?: captureReadingAnchor().takeIf { pageSizes.isNotEmpty() } ?: stoppedAnchor

    private inner class PageAdapter : RecyclerView.Adapter<PageHolder>() {
        private var sizes: List<PdfPageSize> = emptyList()
        init { setHasStableIds(true) }
        override fun getItemCount() = sizes.size
        override fun getItemId(position: Int) = position.toLong()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder = PageHolder(PdfPageView(parent.context))
        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val size = sizes[position]
            val pageHeight = pageHeight(size)
            val paginated = pages.isPaginatedMode
            val slotHeight = if (paginated) viewportHeight.coerceAtLeast(1) else pageHeight
            holder.itemView.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, slotHeight,
            ).apply { if (!paginated) bottomMargin = dp(10) }
            if (holder.page != position) holder.clear(coordinator)
            holder.page = position
            val frameTop = if (paginated) (slotHeight - pageHeight) / 2f else 0f
            holder.pageView.setPageFrame(0f, frameTop, renderWidth.toFloat(), pageHeight.toFloat())
            showBitmaps(holder)
            showSearchOverlay(holder)
        }
        override fun onViewRecycled(holder: PageHolder) {
            holder.clear(coordinator)
            super.onViewRecycled(holder)
        }
        override fun onViewDetachedFromWindow(holder: PageHolder) {
            holder.clear(coordinator)
            super.onViewDetachedFromWindow(holder)
        }
        override fun onViewAttachedToWindow(holder: PageHolder) {
            super.onViewAttachedToWindow(holder)
            showBitmaps(holder)
            showSearchOverlay(holder)
        }
        private fun showBitmaps(holder: PageHolder) {
            val page = holder.page
            val base = coordinator.bitmap(page, renderWidth) ?: holder.base?.takeIf { it.width == renderWidth }
            val plan = sharpPlans[page]
            val sharp = plan?.full?.let(coordinator::bitmap)
            val tiles = plan?.tiles.orEmpty().mapNotNull { request ->
                coordinator.bitmap(request)?.let { bitmap ->
                    PdfPageView.Tile(request.tileLeft, request.tileTop, request.tileWidth, request.tileHeight, plan!!.scale, bitmap)
                }
            }
            val next = listOfNotNull(base, sharp) + tiles.map { it.bitmap }
            holder.pageView.display(base, sharp, tiles)
            if (next == holder.displayed) return
            next.forEach(coordinator::pin)
            holder.displayed.forEach(coordinator::unpin)
            holder.base = base
            holder.displayed = next
        }
        fun clearAttached() {
            for (index in 0 until pages.childCount) {
                (pages.getChildViewHolder(pages.getChildAt(index)) as PageHolder).clear(coordinator)
            }
        }
        fun submit(value: List<PdfPageSize>) { sizes = value; notifyDataSetChanged() }
        fun rendered(page: Int) {
            if (page !in 0 until itemCount) return
            (pages.findViewHolderForAdapterPosition(page) as? PageHolder)?.let(::showBitmaps)
        }
        fun refreshVisible() {
            val first = layoutManager.findFirstVisibleItemPosition()
            val last = layoutManager.findLastVisibleItemPosition()
            if (first == RecyclerView.NO_POSITION || last < first) return
            for (position in first..last) {
                (pages.findViewHolderForAdapterPosition(position) as? PageHolder)?.let(::showBitmaps)
            }
        }
        fun refreshSearchOverlays() {
            for (index in 0 until pages.childCount) {
                showSearchOverlay(pages.getChildViewHolder(pages.getChildAt(index)) as PageHolder)
            }
        }
        fun searchResultsChanged(page: Int) {
            val first = layoutManager.findFirstVisibleItemPosition()
            val last = layoutManager.findLastVisibleItemPosition()
            if (page in first..last) {
                (pages.findViewHolderForAdapterPosition(page) as? PageHolder)?.let(::showSearchOverlay)
            }
        }
        private fun showSearchOverlay(holder: PageHolder) {
            val page = holder.page
            val matches = matchesByPage[page].orEmpty()
            val selected = matches.firstOrNull { it.index == selectedMatch }?.rects.orEmpty()
            val size = pageSizes.getOrNull(page)
            if (size != null) holder.pageView.setSearchHighlights(
                matches.flatMap { it.rects }, selected, size.widthPoints, size.heightPoints,
            ) else holder.pageView.setSearchHighlights(emptyList(), emptyList(), 1f, 1f)
        }
    }

    private class PageHolder(val pageView: PdfPageView) : RecyclerView.ViewHolder(pageView) {
        var page = -1
        var base: android.graphics.Bitmap? = null
        var displayed: List<android.graphics.Bitmap> = emptyList()
        fun clear(coordinator: PdfRenderCoordinator) {
            displayed.forEach(coordinator::unpin)
            displayed = emptyList()
            base = null
            pageView.display(null, null, emptyList())
            pageView.setSearchHighlights(emptyList(), emptyList(), 1f, 1f)
        }
    }

    private fun pageHeight(size: PdfPageSize) =
        size.layoutHeight(renderWidth)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_TITLE = "com.artemis.ebookreader.pdf.extra.TITLE"
        private const val EXTRA_BOOK_ID = "com.artemis.ebookreader.pdf.extra.BOOK_ID"
        private const val CHECKPOINT_INTERVAL_MS = 1_500L

        fun libraryIntent(context: Context, bookId: String, uri: Uri, title: String) =
            Intent(context, PdfReaderActivity::class.java).apply {
                data = uri
                putExtra(EXTRA_BOOK_ID, bookId)
                putExtra(EXTRA_TITLE, title)
            }
        private const val MAX_STORED_MATCHES = 20_000
        private const val MAX_STORED_SEARCH_RECTS = 80_000
        private const val SEARCH_COUNTER_INTERVAL_MS = 80L
        private const val TILE_SIZE = 512
        private const val FULL_PAGE_UPGRADE_LIMIT_BYTES = 12L * 1024 * 1024
        private const val MAX_FULL_PAGE_WIDTH = 3072
        private const val STATE_URI = "pdf_uri"
        private const val STATE_TITLE = "pdf_title"
        private const val STATE_QUERY = "pdf_search_query"
        private const val STATE_SEARCH_VISIBLE = "pdf_search_visible"
        private const val STATE_FULLSCREEN = "pdf_fullscreen"
        private const val STATE_CONTROLS_VISIBLE = "pdf_controls_visible"
        private const val STATE_KEEP_AWAKE = "pdf_keep_awake"
        private const val STATE_PAGINATED = "pdf_paginated"
        private val readerProcess = java.util.UUID.randomUUID().toString()
        private const val STATE_SESSION = "pdf_session"
        private const val STATE_FAILURES = "pdf_failures"
        private const val STATE_PAGE = "pdf_page"
        private const val STATE_FRACTION_X = "pdf_fraction_x"
        private const val STATE_FRACTION_Y = "pdf_fraction_y"
        private const val STATE_SCALE = "pdf_scale"
    }
}

