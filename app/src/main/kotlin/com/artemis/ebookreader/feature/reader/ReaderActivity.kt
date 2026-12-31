package com.artemis.ebookreader.feature.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.IntentFilter
import android.content.BroadcastReceiver
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.BatteryManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.RoundedCorner
import android.view.animation.AnimationUtils
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat
import androidx.core.graphics.Insets
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.children
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.commitNow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import com.artemis.ebookreader.R
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.library.displayName
import com.artemis.ebookreader.data.library.Bookmark
import com.artemis.ebookreader.data.library.OpenBook
import com.artemis.ebookreader.data.library.Highlight
import com.artemis.ebookreader.data.library.HighlightColor
import com.artemis.ebookreader.data.library.MaxHighlightLength
import com.artemis.ebookreader.data.library.MaxNoteLength
import com.artemis.ebookreader.data.library.SavedHighlight
import com.artemis.ebookreader.data.library.ResolvedBookmark
import com.artemis.ebookreader.data.preferences.ReaderAppearance
import com.artemis.ebookreader.data.preferences.ReaderFont
import com.artemis.ebookreader.data.preferences.ReaderLayout
import com.artemis.ebookreader.data.preferences.ReaderTheme
import com.artemis.ebookreader.feature.settings.ReadingPreferenceTab
import com.artemis.ebookreader.feature.settings.ReadingPreferencesSheet
import com.artemis.ebookreader.publication.BookFailure
import com.artemis.ebookreader.publication.SavedLocation
import com.artemis.ebookreader.publication.contentsWithDepth
import com.artemis.ebookreader.publication.matchesBookmarkFallback
import com.artemis.ebookreader.publication.resumeLocator
import com.artemis.ebookreader.ui.bookProblemMessage
import com.artemis.ebookreader.ui.Motion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.readium.r2.navigator.HyperlinkNavigator
import org.readium.r2.navigator.DecorableNavigator
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.html.HtmlDecorationTemplate
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.css.FontStyle
import org.readium.r2.navigator.epub.css.FontWeight
import org.readium.r2.navigator.input.DragEvent
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.KeyEvent
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.ReadingProgression
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Layout
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.util.AbsoluteUrl
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.data.ReadError
import kotlin.math.roundToInt
import kotlin.math.abs

private data class SelectionMenu(val session: ReaderSelectionSession, val anchor: ReaderPopupAnchor)
private data class HighlightMenu(val id: String, val anchor: ReaderPopupAnchor)
private data class NoteDraft(
    val locator: Locator,
    val chapter: String?,
    val spineIndex: Int,
    val highlightId: String? = null,
    val originalNote: String? = null,
)

@OptIn(ExperimentalReadiumApi::class)
internal class ReaderActivity : FragmentActivity() {
    private val app get() = application as EBookReaderApplication
    private var appearance = ReaderAppearance()
    private var fullscreen by mutableStateOf(appearance.fullscreen)
    private var fullscreenViewport = fullscreen
    private var presentation = ReaderLayout()
    private var palette by mutableStateOf(ReaderTheme.ClassicLight.resolve(false))
    private val highlightPalette = MutableStateFlow(palette)
    private var opened: OpenBook? = null
    private var navigator: EpubNavigatorFragment? = null
    private var bookTitle by mutableStateOf("")
    private var chapters by mutableStateOf(emptyList<Link>())
    private val topControlsVisibility = MutableTransitionState(false)
    private val bottomControlsVisibility = MutableTransitionState(false)
    private val controlsVisible get() = topControlsVisibility.targetState
    private val controlsHidden get() = !controlsVisible &&
        topControlsVisibility.isIdle && bottomControlsVisibility.isIdle
    private var dictionarySelection by mutableStateOf<String?>(null)
    private var searchSelection by mutableStateOf<String?>(null)
    private var selectionCaptureJob: Job? = null
    private var selectionMenu by mutableStateOf<SelectionMenu?>(null)
    private var highlightMenu by mutableStateOf<HighlightMenu?>(null)
    private var savedHighlights by mutableStateOf<List<SavedHighlight>?>(null)
    private var noteDraft by mutableStateOf<NoteDraft?>(null)
    private var noteInput by mutableStateOf("")
    private var noteWriteFailed by mutableStateOf(false)
    private var highlightWritePending by mutableStateOf(false)
    private var highlightLoadFailed by mutableStateOf(false)
    private var unavailableHighlights by mutableStateOf(0)
    private val highlightReload = MutableStateFlow(0)
    private var highlightRemoval by mutableStateOf<SavedHighlight?>(null)
    private val passageBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            selectionMenu?.session?.finish()
            selectionMenu = null
            closeHighlightMenu()
        }
    }
    private val pendingReaderSheetBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            preferenceTab = null
            dictionarySelection = null
            isEnabled = false
        }
    }
    private var displayedLocation by mutableStateOf<Locator?>(null)
    private var chapterTitle by mutableStateOf<String?>(null)
    private var activeChapter by mutableStateOf<Link?>(null)
    private var chapterTitleJob: Job? = null
    private var chaptersByResource = emptyMap<Url, List<Link>>()
    private var showChapters by mutableStateOf(false)
    private var showBookmarks by mutableStateOf(false)
    private var bookmarks by mutableStateOf<List<ResolvedBookmark>?>(null)
    private var bookmarksAtLocation by mutableStateOf(emptyList<ResolvedBookmark>())
    private var matchingBookmarkIds by mutableStateOf<Set<String>?>(null)
    private var bookmarkLoadFailed by mutableStateOf(false)
    private var unavailableBookmarks by mutableStateOf(0)
    private val bookmarkReload = MutableStateFlow(0)
    private var passageJump by mutableStateOf<Job?>(null)
    private var bookmarkMatchReady by mutableStateOf(false)
    private var bookmarkMatchJob: Job? = null
    private var bookmarkWritePending by mutableStateOf(false)
    private var bookmarkIconOverride by mutableStateOf<Boolean?>(null)
    private val bookmarkFeedback = SnackbarHostState()
    private var preferenceTab by mutableStateOf<ReadingPreferenceTab?>(null)
    private var customizationCheckpoint: SavedLocation? = null
    private var repositioning = false
    internal val paginationEngine by lazy { PaginationEngine(this) }
    private var paginationProgress by mutableStateOf<Double?>(null)
    private val pageEvents = MutableStateFlow(0)
    private var reflowable by mutableStateOf(true)
    private var verticalText by mutableStateOf(false)
    private var didDisplay = false
    private var restoringReader = false
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var holdingPageDrag = false
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledPagingTouchSlop }
    private var expectedHref: Url? = null
    private var lastObserved: Locator? = null
    private var newest: SavedLocation? = null
    private var newestTime = 0L
    private var queued: SavedLocation? = null
    private var saveJob: Job? = null
    private var anchorJob: Job? = null
    private var lastSaveTime = 0L
    private var footerMarginResource: Url? = null
    private var footerMarginJob: Job? = null

    private val pageFooter get() = findViewById<TextView>(R.id.reader_page_number)
    private val batteryIndicator get() = findViewById<TextView>(R.id.reader_battery_indicator)
    private val footerContainer get() = findViewById<LinearLayout>(R.id.reader_footer)
    private lateinit var readerRoot: ReaderSelectionLayout
    private lateinit var topControls: ComposeView
    private lateinit var bottomControls: ComposeView
    private val footerHeight get() = resources.getDimensionPixelSize(R.dimen.reader_footer_height)
    private var windowedNavigationBarColor = 0

    private var batteryLevel: Int? = null
    private var batteryCharging = false
    private var batteryReceiver: BroadcastReceiver? = null
    private lateinit var batteryDrawable: BatteryDrawable

    private val layoutKey: String
        get() = resources.configuration.run {
            val mode = if (fullscreenViewport) ":immersive" else ""
            "${screenWidthDp}x${screenHeightDp}:$densityDpi:$fontScale$mode:overlay:padded-footer:$presentation"
        }

    private var paginationConfiguration: Configuration? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        supportFragmentManager.fragmentFactory = EpubNavigatorFragment.createDummyFactory()
        super.onCreate(savedInstanceState)
        paginationConfiguration = capturePaginationConfiguration(resources.configuration)
        restoringReader = savedInstanceState != null
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.reader_fade_in, R.anim.reader_hold)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.reader_hold, R.anim.reader_fade_out)
        }
        // The real factory needs an asynchronously opened publication. Remove the restored dummy
        // before it reaches onResume, then build the real navigator from our durable checkpoint.
        supportFragmentManager.findFragmentByTag(NavigatorTag)?.let { restored ->
            supportFragmentManager.commitNow { remove(restored) }
        }
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT in 26..28) windowedNavigationBarColor = window.navigationBarColor
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        appearance = app.readerAppearance.appearance.value ?: ReaderAppearance()
        fullscreen = appearance.fullscreen
        fullscreenViewport = fullscreen
        setContentView(R.layout.activity_reader)
        batteryDrawable = BatteryDrawable.create(ColorUtils.setAlphaComponent(palette.text, 184), resources.displayMetrics.density)
        batteryDrawable.setBackgroundColor(palette.background)
        batteryIndicator.setCompoundDrawablesRelativeWithIntrinsicBounds(batteryDrawable, null, null, null)
        batteryIndicator.setCompoundDrawablePadding((4f * resources.displayMetrics.density).toInt())
        val footerPadding = (16f * resources.displayMetrics.density).roundToInt()
        footerContainer.setPadding(footerPadding, 0, footerPadding, 0)
        updateBatteryVisibility()
        val root = findViewById<ReaderSelectionLayout>(R.id.reader_root)
        readerRoot = root
        root.canShowSelection = {
            didDisplay && reflowable && navigator != null && dictionarySelection == null && searchSelection == null && noteDraft == null &&
                !showBookmarks && !showChapters && preferenceTab == null && highlightRemoval == null
        }
        root.hasSelection = { selectionMenu != null }
        root.onInitialSelection = { webView ->
            if (!webView.isHapticFeedbackEnabled) performReaderHaptic()
        }
        root.onSelectionAnchor = { session, anchor ->
            if (selectionMenu?.session != session) {
                closeHighlightMenu()
                hideControlsForPassage()
            }
            selectionMenu = SelectionMenu(session, anchor)
            passageBack.isEnabled = true
        }
        root.onSelectionEnd = { session ->
            if (selectionMenu?.session == session) {
                selectionMenu = null
                passageBack.isEnabled = highlightMenu != null
            }
        }
        supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                    keepPublicationOffline(v)
                }
            },
            true,
        )
        topControls = findViewById(R.id.reader_top_controls)
        bottomControls = findViewById(R.id.reader_bottom_controls)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            applyReaderInsets(insets)
            WindowInsetsCompat.CONSUMED
        }
        applyPalette()
        applyBarVisibility()

        topControls.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                ReaderColors(palette) {
                    ReaderTopControls(
                        visibility = topControlsVisibility,
                        title = bookTitle,
                        chapterTitle = chapterTitle,
                        bookmarked = bookmarkIconOverride ?: bookmarksAtLocation.isNotEmpty(),
                        severalBookmarksVisible = bookmarksAtLocation.size > 1,
                        canToggleBookmark = bookmarkMatchReady && !bookmarkWritePending,
                        onToggleBookmark = ::toggleBookmark,
                        onBack = { onBackPressedDispatcher.onBackPressed() },
                    )
                }
            }
        }
        bottomControls.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                ReaderColors(palette) {
                    val controlsSettledHidden = controlsHidden
                    if (controlsSettledHidden) SideEffect { pendingReaderSheetBack.isEnabled = false }
                    Column {
                        if (!showBookmarks && dictionarySelection == null) {
                            ReaderBookmarkFeedback(bookmarkFeedback, Modifier.padding(horizontal = 16.dp))
                        }
                        ReaderBottomControls(
                            visibility = bottomControlsVisibility,
                            progression = paginationProgress ?: displayedLocation?.locations?.totalProgression,
                            canShowChapters = chapters.isNotEmpty(),
                            canShowBookmarks = bookmarks != null || bookmarkLoadFailed || savedHighlights != null,
                            onShowChapters = { showChapters = true },
                            onShowBookmarks = { matchingBookmarkIds = null; showBookmarks = true },
                            onShowAppearance = { openPreferences(ReadingPreferenceTab.Appearance) },
                            onShowSettings = { openPreferences(ReadingPreferenceTab.Text) },
                        )
                    }
                    if (showBookmarks) {
                        ReaderSavedPassages(
                            bookmarks = bookmarks?.filter { matchingBookmarkIds?.contains(it.record.bookmarkId) != false },
                            highlights = savedHighlights,
                            feedback = bookmarkFeedback,
                            bookmarkBusy = bookmarkWritePending || passageJump != null,
                            highlightBusy = highlightWritePending || passageJump != null,
                            bookmarkLoadFailed = bookmarkLoadFailed,
                            highlightLoadFailed = highlightLoadFailed,
                            unavailableBookmarks = unavailableBookmarks,
                            unavailableHighlights = unavailableHighlights,
                            showingMatches = matchingBookmarkIds != null,
                            pageNumbers = paginationEngine.savedPassagePages,
                            onRequestPages = paginationEngine::requestSavedPassagePages,
                            onShowAll = { matchingBookmarkIds = null },
                            onRetryBookmarks = { bookmarkLoadFailed = false; bookmarkReload.value++ },
                            onRetryHighlights = { highlightLoadFailed = false; highlightReload.value++ },
                            onClose = { passageJump?.cancel(); showBookmarks = false },
                            onOpen = ::openBookmark,
                            onDelete = ::removeBookmark,
                            onOpenHighlight = ::openHighlight,
                            onEditNote = ::editHighlightNote,
                            onRemoveNote = ::removeHighlightNote,
                            onRemoveHighlight = ::requestHighlightRemoval,
                            onColor = ::changeHighlightColor,
                        )
                    }
                    if (showChapters) {
                        ReaderChapters(chapters, activeChapter, onClose = { showChapters = false }) { chapter ->
                            readerNavigated()
                            navigator?.go(chapter, animated = false)
                            showChapters = false
                        }
                    }
                    preferenceTab?.takeIf { controlsSettledHidden }?.let { tab ->
                        ReadingPreferencesSheet(
                            app.readerAppearance, app.scope, tab, fullscreen, palette.dark, reflowable,
                            verticalText = verticalText,
                        ) {
                            preferenceTab = null
                            applyBarVisibility()
                        }
                    }
                    dictionarySelection?.takeIf { controlsSettledHidden }?.let { selection ->
                        ReaderDictionarySheet(selection, app.offlineDictionary, app.dictionarySettings, fullscreen, palette.dark) {
                            dictionarySelection = null
                            applyBarVisibility()
                        }
                    }
                    searchSelection?.let { selection -> ReaderSearch(selection) { searchSelection = null; applyBarVisibility() } }
                    selectionMenu?.let { menu ->
                        ReaderHighlightMenu(
                            menu.anchor,
                            selected = null,
                            actions = listOf(
                                ReaderMenuAction(R.string.highlight_copy, R.drawable.ic_passage_copy) {
                                    useSelection(menu.session) { locator -> copyPassage(locator.text.highlight.orEmpty()) }
                                },
                                ReaderMenuAction(R.string.reader_search, R.drawable.ic_search) {
                                    useSelection(menu.session) { locator -> searchSelection = locator.text.highlight.orEmpty() }
                                },
                                ReaderMenuAction(R.string.reader_define, R.drawable.ic_search) {
                                    useSelection(menu.session, allowEmpty = true) { locator ->
                                        pendingReaderSheetBack.isEnabled = !controlsHidden
                                        dictionarySelection = locator.text.highlight.orEmpty().take(257)
                                    }
                                },
                                ReaderMenuAction(R.string.highlight_note, R.drawable.ic_passage_note) {
                                    useSelection(menu.session, anchorRange = true) { beginNote(passageDraft(it)) }
                                },
                            ),
                            onColor = { color -> useSelection(menu.session, anchorRange = true) { locator ->
                                passageDraft(locator)?.let { savePassage(it, color) }
                            } },
                        )
                    }
                    highlightMenu?.let { menu ->
                        savedHighlights?.firstOrNull { it.record.highlightId == menu.id }?.let { entry ->
                            ReaderHighlightMenu(
                                menu.anchor,
                                selected = entry.color,
                                actions = listOf(
                                    ReaderMenuAction(R.string.highlight_copy, R.drawable.ic_passage_copy) {
                                        closeHighlightMenu()
                                        copyPassage(entry.record.selectedText)
                                    },
                                    ReaderMenuAction(
                                        if (entry.record.note == null) R.string.highlight_add_note else R.string.highlight_edit_note,
                                        R.drawable.ic_passage_note,
                                    ) { editHighlightNote(entry) },
                                    ReaderMenuAction(R.string.highlight_remove, R.drawable.ic_remove_history) { requestHighlightRemoval(entry) },
                                ),
                                onColor = { changeHighlightColor(entry, it) },
                                onDismiss = ::closeHighlightMenu,
                            )
                        }
                    }
                    noteDraft?.takeIf { opened != null }?.let { draft ->
                        ReaderNoteEditor(
                            passage = draft.locator.text.highlight.orEmpty(),
                            chapter = draft.chapter,
                            editing = draft.originalNote != null,
                            value = noteInput,
                            onValueChange = { noteInput = it.take(MaxNoteLength + 1) },
                            saving = highlightWritePending,
                            saveFailed = noteWriteFailed,
                            onDismiss = { beginNote(null) },
                            onSave = { note -> savePassage(draft, HighlightColor.Yellow, note) },
                            onRemoveNote = draft.highlightId?.takeIf { draft.originalNote != null }?.let { id ->
                                { opened?.let { removeHighlightNote(it.book.bookId, id, closeEditor = true) } }
                            },
                        )
                    }
                    highlightRemoval?.let { entry ->
                        AlertDialog(
                            onDismissRequest = { highlightRemoval = null },
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            title = { ReaderPopupTitle(R.string.highlight_remove_full) },
                            text = { Text(stringResource(R.string.highlight_remove_confirm)) },
                            dismissButton = { TextButton({ highlightRemoval = null }) { Text(stringResource(R.string.library_cancel)) } },
                            confirmButton = { TextButton({ highlightRemoval = null; deleteHighlight(entry) }) { Text(stringResource(R.string.highlight_remove)) } },
                        )
                    }
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, pendingReaderSheetBack)
        onBackPressedDispatcher.addCallback(this, passageBack)
        showMessage(R.string.loading_book)

        val bookId = intent.getStringExtra(BookId)
        if (bookId == null) {
            showMessage(R.string.book_missing)
            return
        }
        lifecycleScope.launch {
            try {
                app.awaitLibrary()
                val appearanceUpdates = app.readerAppearance.appearance.filterNotNull()
                appearance = appearanceUpdates.first()
                fullscreen = appearance.fullscreen
                fullscreenViewport = fullscreen
                applyPalette()
                applyBarVisibility()
                ViewCompat.requestApplyInsets(root)
                launch {
                    appearanceUpdates.map { it.fullscreen }.distinctUntilChanged().collect { enabled ->
                        fullscreen = enabled
                        applyLegacyNavigationBarColor()
                        applyBarVisibility()
                    }
                }
                launch {
                    app.readerAppearance.appearance.filterNotNull().map { it.theme }.distinctUntilChanged().collect { theme ->
                        appearance = appearance.copy(theme = theme)
                        applyPalette()
                    }
                }
                launch {
                    app.readerAppearance.appearance.filterNotNull().map { it.showPageNumbers }.distinctUntilChanged().collect { enabled ->
                        appearance = appearance.copy(showPageNumbers = enabled)
                        updatePageFooterVisibility()
                    }
                }
                launch {
                    app.readerAppearance.appearance.filterNotNull().map { it.showBattery }.distinctUntilChanged().collect { enabled ->
                        appearance = appearance.copy(showBattery = enabled)
                        updateBatteryVisibility()
                    }
                }
                lifecycleScope.launch {
                    repeatOnLifecycle(Lifecycle.State.STARTED) {
                        app.readerAppearance.appearance.filterNotNull()
                            .map { it.keepScreenAwake }
                            .distinctUntilChanged()
                            .collect { enabled ->
                                if (enabled) {
                                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                } else {
                                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                }
                            }
                    }
                }
                val book = app.library.openBook(bookId)
                opened = book
                launch {
                    app.library.awaitStaleSession(bookId, book.readingGeneration)
                    if (!isFinishing && opened === book) {
                        android.widget.Toast.makeText(this@ReaderActivity,
                            "Reading progress changed. Reopen the book to resume.", android.widget.Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
                savedInstanceState?.getBundle(NoteEditorState)?.let { state ->
                    val locator = runCatching { Locator.fromJSON(JSONObject(state.getString("locator").orEmpty())) }.getOrNull()
                    if (locator != null) {
                        beginNote(NoteDraft(locator, state.getString("chapter"), state.getInt("spine"),
                            state.getString("highlight"), state.getString("original")))
                        noteInput = state.getString("text").orEmpty()
                        noteWriteFailed = state.getBoolean("failed")
                    }
                }
                launch {
                    bookmarkReload.collectLatest {
                        try {
                            app.library.bookmarkPassages(book.book).collect {
                                bookmarks = it.entries
                                unavailableBookmarks = it.unavailable
                                bookmarkLoadFailed = false
                                refreshBookmarkMatch()
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.e("ReaderActivity", "Could not load bookmarks", error)
                            bookmarkLoadFailed = true
                            refreshBookmarkMatch()
                        }
                    }
                }
                launch {
                    combine(
                        app.library.observeBook(bookId).filterNotNull(),
                        app.libraryLayout.organization.filterNotNull(),
                    ) { current, organization -> current.displayName(organization.displayName) }
                        .distinctUntilChanged().collect { name -> bookTitle = name ?: getString(R.string.untitled_book) }
                }
                reflowable = book.publication.metadata.layout != Layout.FIXED
                val latestLayout = app.readerAppearance.appearance.value?.layout ?: appearance.layout
                presentation = if (reflowable) latestLayout.effectivePresentation() else ReaderLayout(verticalMargins = latestLayout.verticalMargins)
                applyViewportSpacing()
                val stored = book.readingState
                val savedGeneration = savedInstanceState?.takeIf { it.containsKey(ReadingGeneration) }?.getLong(ReadingGeneration)
                val inMemory = savedInstanceState?.getString(Location)
                    ?.takeIf { savedInstanceState.getString("readerProcess") == readerProcess &&
                        savedGeneration == book.readingGeneration }
                    ?.takeIf { savedInstanceState.getLong(LocationTime) >= (stored?.positionUpdatedAt ?: 0) }
                    ?.let { SavedLocation.decode(it, book.book.assetSha256) }
                val checkpoint = inMemory ?: SavedLocation.decode(stored?.locator, book.book.assetSha256)
                val initial = book.publication.resumeLocator(
                    checkpoint,
                    layoutKey,
                    stored?.progression,
                )
                customizationCheckpoint = checkpoint?.takeIf {
                    reflowable && it.reflowAnchor != null && initial?.href?.removeFragment()?.isEquivalent(it.locator.href.removeFragment()) == true
                }
                lifecycle.withResumed { attachNavigator(book, initial, inMemory) }
                // Serialize viewport and typography reflows so they restore the same passage.
                appearanceUpdates.map { it.fullscreen to (if (reflowable) it.layout.effectivePresentation() else presentation) }
                    .distinctUntilChanged().collect { (enabled, updated) ->
                        try {
                            applyFullscreenViewport(enabled)
                            if (reflowable) applyPresentation(updated)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: IllegalStateException) {
                            Log.w("ReaderActivity", "Could not restore the passage after a preference change", error)
                        }
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("ReaderActivity", "Could not open book", error)
                showMessage(
                    if (error is BookFailure) bookProblemMessage(error.problem) else R.string.book_unreadable,
                )
            }
        }
    }

    private fun readerViewportInsets(insets: WindowInsetsCompat, immersive: Boolean): Insets {
        val physical = Insets.max(
            insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout()),
            if (immersive) roundedCornerInsets(insets) else Insets.NONE,
        )
        val bars = if (immersive) WindowInsetsCompat.Type.captionBar() else WindowInsetsCompat.Type.systemBars()
        return Insets.max(physical, insets.getInsetsIgnoringVisibility(bars))
    }

    private fun applyReaderInsets(insets: WindowInsetsCompat) {
        // Revealing bars in immersive mode changes only their visibility, not Readium's frame.
        val padding = readerViewportInsets(insets, fullscreenViewport)
        readerRoot.setPadding(padding.left, padding.top, padding.right, padding.bottom)
        val controls = Insets.max(
            insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()),
            insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.mandatorySystemGestures()),
        )
        val left = (controls.left - padding.left).coerceAtLeast(0)
        val right = (controls.right - padding.right).coerceAtLeast(0)
        topControls.setPadding(left, (controls.top - padding.top).coerceAtLeast(0), right, 0)
        bottomControls.setPadding(left, 0, right, maxOf(footerHeight, controls.bottom - padding.bottom))
    }

    private fun roundedCornerInsets(insets: WindowInsetsCompat): Insets {
        if (Build.VERSION.SDK_INT < 31) return Insets.NONE
        val platformInsets = insets.toWindowInsets() ?: return Insets.NONE
        // The diagonal of the rounded corner gives a small safe margin without reserving
        // the full height of a system bar.
        fun margin(position: Int) = ((platformInsets.getRoundedCorner(position)?.radius ?: 0) * 0.3f).toInt()
        val topLeft = margin(RoundedCorner.POSITION_TOP_LEFT)
        val topRight = margin(RoundedCorner.POSITION_TOP_RIGHT)
        val bottomLeft = margin(RoundedCorner.POSITION_BOTTOM_LEFT)
        val bottomRight = margin(RoundedCorner.POSITION_BOTTOM_RIGHT)
        return Insets.of(
            maxOf(topLeft, bottomLeft), maxOf(topLeft, topRight),
            maxOf(topRight, bottomRight), maxOf(bottomLeft, bottomRight),
        )
    }

    private fun applyPalette() {
        val systemDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val resolved = appearance.theme.resolve(systemDark)
        val changed = palette != resolved
        palette = resolved
        highlightPalette.value = resolved
        window.setBackgroundDrawable(ColorDrawable(palette.background))
        findViewById<View>(R.id.reader_root).setBackgroundColor(palette.background)
        pageFooter.setTextColor(ColorUtils.setAlphaComponent(palette.text, 184))
        batteryIndicator.setTextColor(ColorUtils.setAlphaComponent(palette.text, 184))
        batteryDrawable.setColor(ColorUtils.setAlphaComponent(palette.text, 184))
        batteryDrawable.setBackgroundColor(palette.background)
        applyLegacyNavigationBarColor()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !palette.dark
            isAppearanceLightNavigationBars = !palette.dark
        }
        if (changed) navigator?.submitPreferences(navigatorPreferences())
    }

    @Suppress("DEPRECATION")
    private fun applyLegacyNavigationBarColor() {
        if (Build.VERSION.SDK_INT in 26..28) {
            // These versions use an opaque navigation bar and support both icon appearances.
            window.navigationBarColor = if (fullscreen) palette.background else windowedNavigationBarColor
        }
    }

    private fun applyBarVisibility() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (!fullscreen || controlsVisible) {
                show(WindowInsetsCompat.Type.systemBars())
            } else {
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        topControlsVisibility.targetState = visible
        bottomControlsVisibility.targetState = visible
        applyBarVisibility()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyBarVisibility()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val next = capturePaginationConfiguration(newConfig)
        val layoutChanged = paginationConfiguration?.diff(next) != 0
        paginationConfiguration = next
        if (layoutChanged) paginationEngine.invalidate("Configuration changed")
        super.onConfigurationChanged(newConfig)
        applyPalette()
        if (layoutChanged) paginationEngine.requestStart()
    }

    private fun capturePaginationConfiguration(configuration: Configuration) =
        Configuration(configuration).apply { uiMode = uiMode.paginationUiMode() }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Observe only for checkpointing. Readium remains the sole gesture handler.
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (reflowable) paginationEngine.onForegroundTouch(true)
                touchStartX = event.x
                touchStartY = event.y
                holdingPageDrag = false
            }
            MotionEvent.ACTION_MOVE -> if (!holdingPageDrag) {
                val x = abs(event.x - touchStartX)
                holdingPageDrag = x > touchSlop && x > abs(event.y - touchStartY)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                holdingPageDrag = false
                if (reflowable) paginationEngine.onForegroundTouch(false)
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun isPageBeingDragged() = didDisplay && holdingPageDrag && navigator?.settings?.value?.scroll == false

    private fun navigatorPreferences() = presentation.toNavigatorPreferences(palette, resources.configuration.fontScale.toDouble())

    private fun openPreferences(tab: ReadingPreferenceTab) {
        setControlsVisible(false)
        refreshBookmarkMatch()
        pendingReaderSheetBack.isEnabled = !controlsHidden
        chapterTitleJob?.cancel()
        verticalText = navigator?.settings?.value?.verticalText == true
        preferenceTab = tab
    }

    private fun hideControlsForPassage() {
        setControlsVisible(false)
        refreshBookmarkMatch()
        chapterTitleJob?.cancel()
    }

    private fun useSelection(
        session: ReaderSelectionSession,
        allowEmpty: Boolean = false,
        anchorRange: Boolean = false,
        action: (Locator) -> Unit,
    ) {
        val reader = navigator ?: return
        selectionCaptureJob?.cancel()
        selectionCaptureJob = lifecycleScope.launch {
            val selection = withTimeoutOrNull(1000) {
                reader.currentSelection()?.locator?.let {
                    if (anchorRange) reader.withSelectionRange(it) else it
                }
            }
            if (!session.finish()) return@launch
            reader.clearSelection()
            hideControlsForPassage()
            when {
                allowEmpty -> action(selection ?: reader.currentLocator.value.copy(text = Locator.Text()))
                selection == null || selection.text.highlight.isNullOrBlank() -> {
                    showHighlightFeedback(R.string.highlight_selection_missing)
                }
                else -> action(selection)
            }
        }
    }

    private fun copyPassage(text: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
            ClipData.newPlainText(getString(R.string.highlight_copy), text),
        )
    }

    private fun passageDraft(locator: Locator): NoteDraft? {
        if (locator.text.highlight.orEmpty().length > MaxHighlightLength) {
            showHighlightFeedback(R.string.highlight_selection_too_long)
            return null
        }
        val resource = locator.href.removeFragment().normalize()
        val entries = chaptersByResource[resource].orEmpty()
        val fragments = listOfNotNull(locator.href.fragment) + locator.locations.fragments
        val chapter = entries.firstOrNull { it.url().fragment?.let(fragments::contains) == true }?.title
            ?: locator.title
            ?: entries.firstOrNull { it.url().fragment == null }?.title
        val spineIndex = opened?.publication?.readingOrder?.indexOfFirst { it.url().removeFragment().isEquivalent(resource) }
        return NoteDraft(locator, chapter, spineIndex?.takeIf { it >= 0 } ?: Int.MAX_VALUE)
    }

    private fun savePassage(draft: NoteDraft, color: HighlightColor, note: String? = null) {
        val bookId = opened?.book?.bookId ?: return
        writeHighlight(onFailure = { if (noteDraft === draft) noteWriteFailed = true }) {
            if (draft.highlightId != null) {
                check(app.library.saveHighlightNote(bookId, draft.highlightId, note))
            } else {
                val applied = app.library.saveHighlight(bookId, draft.locator, draft.chapter, draft.spineIndex, color, note)
                confirmReaderAction(applied)
            }
            if (noteDraft === draft) beginNote(null)
            showHighlightFeedback(if (note == null) R.string.highlight_saved else R.string.highlight_note_saved)
        }
    }

    private fun beginNote(draft: NoteDraft?) {
        noteDraft = draft
        noteInput = draft?.originalNote.orEmpty()
        noteWriteFailed = false
    }

    private fun closeHighlightMenu() {
        highlightMenu = null
        passageBack.isEnabled = selectionMenu != null
    }

    private fun editHighlightNote(entry: SavedHighlight) {
        closeHighlightMenu()
        hideControlsForPassage()
        beginNote(NoteDraft(entry.locator, entry.record.chapter, entry.record.spineIndex,
            entry.record.highlightId, entry.record.note))
    }

    private fun removeHighlightNote(entry: SavedHighlight) =
        removeHighlightNote(entry.record.bookId, entry.record.highlightId)

    private fun removeHighlightNote(bookId: String, highlightId: String, closeEditor: Boolean = false) {
        writeHighlight(onFailure = { if (closeEditor) noteWriteFailed = true }) {
            check(app.library.saveHighlightNote(bookId, highlightId, null))
            if (closeEditor) beginNote(null)
            showHighlightFeedback(R.string.highlight_note_removed)
        }
    }

    private fun changeHighlightColor(entry: SavedHighlight, color: HighlightColor) {
        closeHighlightMenu()
        writeHighlight {
            val applied = app.library.setHighlightColor(entry.record.bookId, entry.record.highlightId, color)
            confirmReaderAction(applied)
            if (applied) {
                showHighlightFeedback(R.string.highlight_saved)
            }
        }
    }

    private fun confirmReaderAction(changed: Boolean) {
        if (changed) performReaderHaptic()
    }

    private fun performReaderHaptic() {
        // Readium disables feedback on the WebView. Use the attached reader surface.
        val root = readerRoot
        if (Looper.getMainLooper().isCurrentThread && !isFinishing && !isDestroyed &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && root.isAttachedToWindow && root.isShown
        ) {
            ViewCompat.performHapticFeedback(root, HapticFeedbackConstantsCompat.LONG_PRESS)
        }
    }

    private fun requestHighlightRemoval(entry: SavedHighlight) {
        closeHighlightMenu()
        if (entry.record.note != null) highlightRemoval = entry else deleteHighlight(entry)
    }

    private fun deleteHighlight(entry: SavedHighlight) {
        writeHighlight {
            val removed = app.library.removeHighlight(entry.record.bookId, entry.record.highlightId) ?: return@writeHighlight
            showHighlightFeedback(
                if (removed.note != null) R.string.highlight_removed_with_note else R.string.highlight_removed,
                undo = removed,
            )
        }
    }

    private fun writeHighlight(onFailure: () -> Unit = {}, change: suspend () -> Unit) {
        if (highlightWritePending) return
        highlightWritePending = true
        noteWriteFailed = false
        app.scope.launch {
            try {
                change()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("ReaderActivity", "Could not save passage", error)
                onFailure()
                if (noteDraft == null || !noteWriteFailed) showHighlightFeedback(R.string.highlight_error)
            } finally {
                highlightWritePending = false
            }
        }
    }

    private fun showHighlightFeedback(@StringRes message: Int, undo: Highlight? = null) {
        if (isDestroyed) return
        lifecycleScope.launch {
            dismissPassageStatus()
            val result = bookmarkFeedback.showSnackbar(
                getString(message),
                actionLabel = undo?.let { getString(R.string.undo) },
                withDismissAction = undo != null,
                duration = if (undo == null) SnackbarDuration.Short else SnackbarDuration.Long,
            )
            if (undo != null && result == SnackbarResult.ActionPerformed) {
                snapshotFlow { highlightWritePending }.first { !it }
                writeHighlight {
                    check(app.library.restoreHighlight(undo))
                    showHighlightFeedback(R.string.highlight_restore)
                }
            }
        }
    }

    private fun openHighlight(entry: SavedHighlight) {
        openSavedPassage(entry.locator, entry.locator, R.string.highlight_unavailable)
    }

    private fun bindHighlights(reader: EpubNavigatorFragment, book: OpenBook) {
        if (!reflowable || !reader.supportsDecorationStyle(Decoration.Style.Highlight::class)) {
            savedHighlights = emptyList()
            return
        }
        val root = findViewById<View>(R.id.reader_root)
        val listener = object : DecorableNavigator.Listener {
            override fun onDecorationActivated(event: DecorableNavigator.OnActivatedEvent): Boolean {
                val id = event.decoration.id
                val local = Rect()
                val bounds = event.rect?.takeUnless { it.isEmpty }
                if (bounds != null) {
                    bounds.roundOut(local)
                } else {
                    val point = event.point ?: return false
                    local.set(point.x.roundToInt(), point.y.roundToInt(), point.x.roundToInt() + 1, point.y.roundToInt() + 1)
                }
                // Readium dispatches activation through the WebView bridge.
                root.post {
                    if (isDestroyed || selectionMenu != null || dictionarySelection != null || noteDraft != null ||
                        showBookmarks || showChapters || preferenceTab != null || highlightRemoval != null
                    ) return@post
                    val navigatorView = reader.view ?: return@post
                    if (!reader.currentLocator.value.href.removeFragment().isEquivalent(event.decoration.locator.href.removeFragment())) {
                        return@post
                    }
                    if (savedHighlights?.none { it.record.highlightId == id } != false) return@post
                    hideControlsForPassage()
                    highlightMenu = HighlightMenu(id, root.readerPopupAnchor(navigatorView, local))
                    passageBack.isEnabled = true
                }
                return true
            }
        }
        reader.addDecorationListener(HighlightGroup, listener)
        lifecycleScope.launch {
            try {
                highlightReload.collectLatest {
                    try {
                        combine(app.library.highlightPassages(book.book.bookId), highlightPalette) { passages, colors ->
                            savedHighlights = passages.entries
                            unavailableHighlights = passages.unavailable
                            highlightLoadFailed = false
                            val current = highlightMenu
                            if (current != null && passages.entries.none { it.record.highlightId == current.id }) closeHighlightMenu()
                            passages.entries.map { entry ->
                                val tint = ColorUtils.blendARGB(entry.color.argb, colors.background, if (colors.dark) 0.35f else 0.08f)
                                Decoration(entry.record.highlightId, entry.locator, Decoration.Style.Highlight(tint))
                            }
                        }.distinctUntilChanged().collect { reader.applyDecorations(it, HighlightGroup) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.e("ReaderActivity", "Could not load highlights", failure)
                        highlightLoadFailed = true
                    }
                }
            } finally {
                reader.removeDecorationListener(listener)
            }
        }
    }

    // The dictionary grants the app Internet access. Keep Readium WebViews on their intercepted
    // publication resources and local assets, as when the app had no Internet permission.
    private fun keepPublicationOffline(view: View) {
        when (view) {
            is WebView -> view.settings.blockNetworkLoads = true
            is ViewGroup -> view.children.forEach(::keepPublicationOffline)
        }
    }

    private fun refreshBookmarkMatch() {
        bookmarkMatchJob?.cancel()
        bookmarkMatchReady = false
        if (!controlsVisible || repositioning || bookmarkLoadFailed) return
        val reader = navigator ?: return
        val location = displayedLocation ?: return
        val saved = bookmarks ?: return
        if (saved.isEmpty()) {
            bookmarksAtLocation = emptyList()
            bookmarkMatchReady = true
            return
        }
        bookmarkMatchJob = lifecycleScope.launch {
            try {
                bookmarksAtLocation = reader.visibleBookmarks(location, saved, opened?.publication?.baseUrl)
                bookmarkMatchReady = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ReaderActivity", "Could not check visible bookmark anchors", error)
                bookmarksAtLocation = emptyList()
            }
        }
    }

    private fun toggleBookmark() {
        if (!bookmarkMatchReady || bookmarkWritePending || repositioning || isPageBeingDragged() || passageJump != null) return
        if (bookmarksAtLocation.size > 1) {
            matchingBookmarkIds = bookmarksAtLocation.map { it.record.bookmarkId }.toSet()
            showBookmarks = true
            return
        }
        bookmarksAtLocation.singleOrNull()?.let {
            removeBookmark(it)
            return
        }
        val book = opened ?: return
        val reader = navigator ?: return
        val location = displayedLocation ?: return
        val chapter = chapterTitle?.takeIf(String::isNotBlank) ?: location.title
        val layout = layoutKey
        val now = System.currentTimeMillis()
        dismissPassageStatus()
        bookmarkWritePending = true
        bookmarkIconOverride = true
        lifecycleScope.launch {
            val anchor = try {
                if (reflowable) reader.visiblePassage(location, includeBookmarkPoint = true) else null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ReaderActivity", "Could not capture bookmark text", error)
                null
            }
            if (isPageBeingDragged() || repositioning ||
                displayedLocation?.matchesBookmarkFallback(location) != true ||
                !reader.currentLocator.value.matchesBookmarkFallback(location) || layoutKey != layout
            ) {
                finishBookmarkChange()
                showBookmarkFeedback(R.string.reader_bookmark_error)
                return@launch
            }
            val saved = SavedLocation(location, anchor, layout)
            val spineIndex = book.publication.readingOrder.indexOfFirst {
                it.url().removeFragment().isEquivalent(location.href.removeFragment())
            }.takeIf { it >= 0 } ?: Int.MAX_VALUE
            writeBookmark(R.string.reader_bookmark_saved) {
                val inserted = app.library.saveBookmarkWithResult(book.book, saved, chapter, spineIndex, now).inserted
                confirmReaderAction(inserted)
                inserted
            }
        }
    }

    private fun removeBookmark(bookmark: ResolvedBookmark) {
        if (bookmarkWritePending || passageJump != null) return
        writeBookmark(R.string.reader_bookmark_removed, undo = bookmark.record) {
            val removed = app.library.removeBookmark(bookmark.record)
            confirmReaderAction(removed)
            removed
        }
    }

    private fun writeBookmark(
        @StringRes message: Int,
        undo: Bookmark? = null,
        change: suspend () -> Boolean,
    ) {
        dismissPassageStatus()
        bookmarkWritePending = true
        // Allow an in-flight Room write to finish if the reader Activity is closed.
        app.scope.launch {
            try {
                if (change() && !isDestroyed) {
                    showBookmarkFeedback(message, undo)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("ReaderActivity", "Could not update bookmark", error)
                if (!isDestroyed) showBookmarkFeedback(R.string.reader_bookmark_error)
            } finally {
                finishBookmarkChange()
            }
        }
    }

    private fun finishBookmarkChange() {
        bookmarkWritePending = false
        bookmarkIconOverride = null
    }

    private fun showBookmarkFeedback(@StringRes message: Int, undo: Bookmark? = null) {
        lifecycleScope.launch {
            dismissPassageStatus()
            val result = bookmarkFeedback.showSnackbar(
                message = getString(message),
                actionLabel = undo?.let { getString(R.string.undo) },
                withDismissAction = undo != null,
                duration = if (undo == null) SnackbarDuration.Short else SnackbarDuration.Long,
            )
            if (undo != null && result == SnackbarResult.ActionPerformed) {
                snapshotFlow { bookmarkWritePending }.first { !it }
                writeBookmark(R.string.reader_bookmark_restored) {
                    val restored = app.library.restoreBookmarkWithResult(undo)
                    confirmReaderAction(restored.inserted)
                    true
                }
            }
        }
    }

    private fun dismissPassageStatus() {
        bookmarkFeedback.currentSnackbarData?.takeIf { it.visuals.actionLabel == null }?.dismiss()
    }

    private fun openBookmark(bookmark: ResolvedBookmark) {
        openSavedPassage(
            bookmark.location.locator, bookmark.location.reflowAnchor, R.string.reader_bookmark_open_error,
        )
    }

    private fun openSavedPassage(target: Locator, anchor: Locator?, @StringRes errorMessage: Int) {
        val reader = navigator ?: return
        val publication = opened?.publication ?: return
        if (passageJump != null || !showBookmarks || repositioning) return
        if (publication.readingOrder.none { it.url().removeFragment().isEquivalent(target.href.removeFragment()) }) {
            showBookmarkFeedback(errorMessage)
            return
        }
        val jump = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                readerNavigated()
                when (reader.goToPassage(target, anchor, publication.baseUrl)) {
                    PassageArrival.Verified -> showBookmarks = false
                    PassageArrival.Approximate -> {
                        showBookmarks = false
                        showBookmarkFeedback(R.string.saved_passage_approximate)
                    }
                    PassageArrival.Unavailable -> showBookmarkFeedback(errorMessage)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ReaderActivity", "Could not verify saved passage position", error)
                showBookmarkFeedback(errorMessage)
            } finally {
                passageJump = null
                refreshBookmarkMatch()
            }
        }
        passageJump = jump
        jump.start()
    }

    private fun readerNavigated() {
        paginationEngine.onNavigation()
        if (highlightMenu != null) closeHighlightMenu()
        if (didDisplay && !repositioning && preferenceTab == null) customizationCheckpoint = null
    }

    private fun applyViewportSpacing() {
        val margin = (presentation.verticalMargins * resources.displayMetrics.density).roundToInt()
        val top = resources.getDimensionPixelSize(R.dimen.reader_viewport_top_padding)
        findViewById<View>(R.id.publication_container).setPadding(0, top + margin, 0, footerHeight + margin)
        footerMarginJob?.cancel()
        footerMarginResource = null
        if (presentation.scroll) showPageNumber(0, 0, section = true)
        pageFooter.setPadding(0, pageFooter.paddingTop, 0, 0)
    }

    private fun updatePageFooterVisibility() {
        pageFooter.visibility = if (appearance.showPageNumbers && pageFooter.text.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateBatteryVisibility() {
        val level = batteryLevel?.takeIf { appearance.showBattery }
        val indicator = batteryIndicator ?: return
        indicator.visibility = if (level == null) View.GONE else View.VISIBLE
        if (level == null) return
        val text = getString(R.string.reader_battery_indicator_format, level)
        if (indicator.text.toString() != text) indicator.text = text
        val description = if (batteryCharging) {
            getString(R.string.reader_battery_charging_description, text)
        } else text
        if (indicator.contentDescription != description) indicator.contentDescription = description
        batteryDrawable.setLevel(level * 100)
        batteryDrawable.setCharging(batteryCharging)
    }

    private fun readBatteryState(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) batteryLevel = (100L * level / scale).coerceIn(0, 100).toInt()
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        batteryCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            (status == BatteryManager.BATTERY_STATUS_FULL && intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        updateBatteryVisibility()
    }

    private fun registerBatteryReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) readBatteryState(intent)
            }
        }
        batteryReceiver = receiver
        registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::readBatteryState)
    }

    private fun unregisterBatteryReceiver() {
        batteryReceiver?.let { unregisterReceiver(it) }
        batteryReceiver = null
    }

    private fun showPageNumber(page: Long, count: Long, section: Boolean) {
        val valid = page in 1L..count
        val newText = if (valid) getString(R.string.reader_page_number, page, count) else getString(R.string.reader_page_number_unavailable)
        if (pageFooter.text?.toString() != newText) pageFooter.text = newText
        val description = if (valid) {
            val label = if (section) R.string.reader_page_number_section_description else R.string.reader_page_number_book_description
            getString(label, page, count)
        } else null
        if (pageFooter.contentDescription != description) pageFooter.contentDescription = description
        updatePageFooterVisibility()
    }

    private fun updateFullBookFooter() {
        if (presentation.scroll || navigator?.settings?.value?.scroll == true || !reflowable) return
        val pages = paginationEngine.bookPage()
        if (pages == null && paginationEngine.canRetainBookPage()) return
        showPageNumber(pages?.first ?: 0, pages?.second ?: 0, section = false)
    }

    private fun alignPageFooter(locator: Locator) {
        val footerPadding = (16f * resources.displayMetrics.density).roundToInt()
        footerContainer.setPadding(footerPadding, 0, footerPadding, 0)
    }

    private suspend fun applyFullscreenViewport(enabled: Boolean) {
        if (fullscreenViewport == enabled) return
        val insets = ViewCompat.getRootWindowInsets(readerRoot)
        val resized = insets == null ||
            readerViewportInsets(insets, enabled) != readerViewportInsets(insets, fullscreenViewport)
        val reader = navigator?.takeIf { resized && reflowable && didDisplay }

        fun applyViewport() {
            fullscreenViewport = enabled
            if (insets != null) applyReaderInsets(insets) else ViewCompat.requestApplyInsets(readerRoot)
        }

        if (reader == null) {
            applyViewport()
            return
        }

        repositioning = true
        paginationEngine.onForegroundLayout(true)
        try {
            val checkpoint = try {
                rememberCustomizationCheckpoint(reader)
            } finally {
                applyViewport()
            }
            val generation = pageEvents.value
            // Wait for Readium's resize pagination before navigating within the resized page.
            withTimeoutOrNull(550) { pageEvents.first { it > generation } }
            restoreCustomizationCheckpoint(reader, checkpoint, reader.settings.value.scroll)
        } finally {
            repositioning = false
            paginationEngine.onForegroundLayout(false)
            // The engine's layout listener invalidates the old map only if the viewport changed.
            paginationEngine.requestStart()
            refreshBookmarkMatch()
        }
    }

    private suspend fun rememberCustomizationCheckpoint(reader: EpubNavigatorFragment): SavedLocation {
        customizationCheckpoint?.let { return it }
        val current = reader.currentLocator.value
        val anchor = reader.visiblePassage(current) ?: newest?.takeIf { it.locator.href == current.href }?.reflowAnchor
        val checkpoint = SavedLocation(current, anchor, layoutKey)
        customizationCheckpoint = checkpoint
        anchorJob?.cancel()
        newest = checkpoint
        newestTime = System.currentTimeMillis()
        flush()
        return checkpoint
    }

    private suspend fun restoreCustomizationCheckpoint(
        reader: EpubNavigatorFragment,
        checkpoint: SavedLocation,
        scrolling: Boolean,
    ) {
        val generation = pageEvents.value
        reader.go(checkpoint.reflowAnchor ?: checkpoint.locator, animated = false)
        withTimeoutOrNull(550) { pageEvents.first { it > generation } }
        val restored = reader.currentLocator.value
        lastObserved = restored
        displayedLocation = restored
        if (!scrolling) {
            footerMarginResource = null
            alignPageFooter(restored)
        }
    }

    private suspend fun applyPresentation(updated: ReaderLayout) {
        val reader = navigator ?: return
        if (presentation == updated) return
        paginationEngine.invalidate("Reading preferences changed")
        if (!didDisplay) {
            presentation = updated
            applyViewportSpacing()
            reader.submitPreferences(navigatorPreferences())
            return
        }
        repositioning = true
        paginationEngine.onForegroundLayout(true)
        try {
            val checkpoint = rememberCustomizationCheckpoint(reader)
            val shouldScroll = updated.scroll || reader.settings.value.verticalText
            val switchedMode = reader.settings.value.scroll != shouldScroll
            val changedFont = updated.font.bundled.takeIf { presentation.font != updated.font }
            presentation = updated
            applyViewportSpacing()
            reader.submitPreferences(navigatorPreferences())

            // A mode switch rebuilds Readium's pager. Wait for the CSS of the new WebView before
            // returning to the quote, so Readium's own restoration cannot undo our jump.
            delay(if (switchedMode) 160 else 70)
            val layoutReady = "document.documentElement.style.cssText.includes('readium-scroll-on') === $shouldScroll"
            val ready = if (changedFont == null) layoutReady else """
                (() => {
                    if (!($layoutReady) || !document.body) return false;
                    const family = document.documentElement.style.getPropertyValue('--USER__fontFamily');
                    if (!family.includes('${changedFont.family}')) return false;
                    document.body.getBoundingClientRect();
                    return document.fonts.status === 'loaded';
                })()
            """.trimIndent()
            withTimeoutOrNull(1_700) {
                while (reader.evaluateJavascript(ready) != "true") delay(55)
            }
            restoreCustomizationCheckpoint(reader, checkpoint, shouldScroll)
        } finally {
            repositioning = false
            paginationEngine.onForegroundLayout(false)
            paginationEngine.requestStart()
            refreshBookmarkMatch()
        }
    }

    private fun navigatorConfiguration() = EpubNavigatorFragment.Configuration {
        val highlight = HtmlDecorationTemplate.highlight(
            defaultTint = HighlightColor.Yellow.argb, lineWeight = 0, cornerRadius = 2, alpha = 0.30,
        )
        // Readium appends these wrappers to the body. Their boxes can occupy a
        // column of their own even though the highlight marks are absolute.
        decorationTemplates[Decoration.Style.Highlight::class] = highlight.copy(
            stylesheet = """
                ${highlight.stylesheet.orEmpty()}
                [data-group="$HighlightGroup"], [data-group="$HighlightGroup"] > [data-style] {
                    display: contents !important;
                }
            """.trimIndent(),
        )
        // ReaderActivity already applies the display cutout and system insets.
        shouldApplyInsetsPadding = false
        addFontFamilyDeclaration(FontFamily.ACCESSIBLE_DFA) {
            addFontFace { addSource("readium/readium-css/fonts/AccessibleDfA.otf") }
        }
        addFontFamilyDeclaration(FontFamily.IA_WRITER_DUOSPACE) {
            addFontFace { addSource("readium/readium-css/fonts/iAWriterDuospace-Regular.ttf") }
        }
        servedAssets += "reader-fonts/.*"
        for (font in ReaderFont.entries.mapNotNull { it.bundled }) {
            addFontFamilyDeclaration(FontFamily(font.family)) {
                for ((path, style) in listOf("regular" to FontStyle.NORMAL, "italic" to FontStyle.ITALIC)) {
                    addFontFace {
                        setFontStyle(style)
                        val range = font.weightRange
                        if (range == null) setFontWeight(FontWeight.NORMAL) else setFontWeight(range)
                        addSource("${font.assetPath}/$path.ttf")
                    }
                }
                if (font.weightRange == null) {
                    addFontFace {
                        setFontStyle(FontStyle.NORMAL)
                        setFontWeight(FontWeight.BOLD)
                        addSource("${font.assetPath}/bold.ttf")
                    }
                    addFontFace {
                        setFontStyle(FontStyle.ITALIC)
                        setFontWeight(FontWeight.BOLD)
                        addSource("${font.assetPath}/bolditalic.ttf")
                    }
                }
            }
        }
    }

    private fun attachNavigator(book: OpenBook, initial: Locator?, inMemory: SavedLocation?) {
        expectedHref = initial?.href?.removeFragment()
        newest = inMemory
        if (inMemory != null) newestTime = System.currentTimeMillis()
        chapters = book.publication.tableOfContents.ifEmpty { book.publication.readingOrder }
        chaptersByResource = chapters.contentsWithDepth().map { it.first }
            .groupBy { it.url().removeFragment().normalize() }
        val factory = EpubNavigatorFactory(book.publication).createFragmentFactory(
            initialLocator = initial,
            initialPreferences = navigatorPreferences(),
            configuration = navigatorConfiguration(),
            listener = object : EpubNavigatorFragment.Listener {
                override fun onJumpToLocator(locator: Locator) {
                    if (reflowable) paginationEngine.onForegroundTurn()
                }

                override fun shouldFollowInternalLink(link: Link, context: HyperlinkNavigator.LinkContext?): Boolean {
                    readerNavigated()
                    return true
                }

                override fun onExternalLinkActivated(url: AbsoluteUrl) {
                    // Publications remain offline. Internal links are handled by Readium.
                }

                override fun onResourceLoadFailed(href: Url, error: ReadError) {
                    val required = expectedHref ?: book.publication.readingOrder.first().url()
                    if (!didDisplay && href.removeFragment().isEquivalent(required)) {
                        showMessage(R.string.book_corrupt)
                    }
                }
            },
            paginationListener = object : EpubNavigatorFragment.PaginationListener {
                override fun onPageChanged(pageIndex: Int, totalPages: Int, locator: Locator) {
                    if (isPageBeingDragged()) return
                    pageEvents.value++
                    paginationEngine.onPage(pageIndex, totalPages, locator)
                    val settings = navigator?.settings?.value
                    if (presentation.scroll || settings?.scroll == true) {
                        showPageNumber(0, 0, section = true)
                    } else {
                        if (reflowable) updateFullBookFooter()
                        alignPageFooter(locator)
                    }
                    if (!didDisplay) onLocation(locator)
                }
            },
        )
        supportFragmentManager.fragmentFactory = factory
        val fragment = factory.instantiate(classLoader, EpubNavigatorFragment::class.java.name)
            as EpubNavigatorFragment
        navigator = fragment
        val pageTurns = ReaderPageTurns(fragment)
        fragment.addInputListener(object : InputListener {
            override fun onTap(event: TapEvent): Boolean {
                if (showBookmarks) return true
                if (!didDisplay || preferenceTab != null || dictionarySelection != null || noteDraft != null ||
                    selectionMenu != null || highlightRemoval != null
                ) return false
                if (highlightMenu != null) closeHighlightMenu()
                if (pageTurns.onTap(event)) {
                    if (reflowable) paginationEngine.onForegroundTurn()
                    readerNavigated()
                    return true
                }
                val viewport = fragment.publicationView
                val x = event.point.x
                val y = event.point.y
                val inCenter = x > viewport.width * 0.3f && x < viewport.width * 0.7f &&
                    y > viewport.height * 0.15f && y < viewport.height * 0.85f
                if (!inCenter) return false
                setControlsVisible(!controlsVisible)
                if (controlsVisible) {
                    displayedLocation?.let(::updateChapterTitle)
                }
                else chapterTitleJob?.cancel()
                refreshBookmarkMatch()
                return true
            }

            override fun onDrag(event: DragEvent): Boolean {
                // Readium owns the paginated drag and settling. Only a new locator commits it.
                if (event.type == DragEvent.Type.Start && fragment.settings.value.scroll) readerNavigated()
                return false
            }

            override fun onKey(event: KeyEvent): Boolean {
                if (showBookmarks) return true
                val handled = pageTurns.onKey(event)
                if (handled) {
                    if (reflowable) paginationEngine.onForegroundTurn()
                    readerNavigated()
                }
                return handled
            }
        })
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            fragment.currentLocator.drop(1).collect { onLocation(it) }
        }
        supportFragmentManager.commitNow { add(R.id.publication_container, fragment, NavigatorTag) }
        if (reflowable) {
            paginationEngine.bind(
                fragment,
                findViewById(R.id.publication_container),
                preferences = ::navigatorPreferences,
                configuration = ::navigatorConfiguration,
                canStart = { didDisplay && !repositioning && !presentation.scroll },
                openPublication = { app.library.openPaginationPublication(book.book.assetSha256) },
                publication = book.publication,
                assetDigest = book.book.assetSha256,
                cache = app.paginationCache,
                fullscreen = { fullscreenViewport },
            )
            paginationEngine.onUpdate = {
                paginationProgress = paginationEngine.progress
                updateFullBookFooter()
            }
        }
        bindHighlights(fragment, book)
    }

    private fun updateChapterTitle(locator: Locator) {
        chapterTitleJob?.cancel()
        val entries = chaptersByResource[locator.href.removeFragment().normalize()].orEmpty()
        val fragments = listOfNotNull(locator.href.fragment) + locator.locations.fragments
        val fallback = entries.firstOrNull { it.url().fragment?.let(fragments::contains) == true }
            ?: entries.firstOrNull { it.url().fragment == null }
        fun selectChapter(link: Link?) {
            activeChapter = link
            chapterTitle = link?.title?.takeIf(String::isNotBlank) ?: locator.title
        }
        selectChapter(fallback)
        val anchored = entries.mapNotNull { link -> link.url().fragment?.let { it to link } }
        if (anchored.isEmpty() || anchored.size > 1_000) return
        val ids = JSONArray(anchored.map { it.first })
        val scrolling = navigator?.settings?.value?.scroll ?: presentation.scroll
        chapterTitleJob = lifecycleScope.launch {
            // Readium's page locator identifies the spine item. Resolve fragment-level TOC
            // titles from the active document without modifying or reloading its layout.
            val index = navigator?.evaluateJavascript(
                """
                (() => {
                    let current = null, index = -1;
                    const style = getComputedStyle(document.body);
                    if (style.writingMode !== 'horizontal-tb') return -1;
                    const rtl = style.direction === 'rtl';
                    $ids.forEach((id, i) => {
                        const node = document.getElementById(id);
                        const rect = node && node.getClientRects()[0];
                        const beforePageEnd = rect && ($scrolling ? rect.top < innerHeight : (rtl ? rect.right > 0 : rect.left < innerWidth));
                        if (beforePageEnd && (!current || (current.compareDocumentPosition(node) & Node.DOCUMENT_POSITION_FOLLOWING))) {
                            current = node;
                            index = i;
                        }
                    });
                    return index;
                })();
                """.trimIndent(),
            )?.toIntOrNull()
            if (displayedLocation == locator && controlsVisible) {
                selectChapter(index?.let { anchored.getOrNull(it)?.second } ?: fallback)
            }
        }
    }

    private fun onLocation(locator: Locator) {
        val book = opened ?: return
        if (repositioning || isPageBeingDragged() || (customizationCheckpoint != null && preferenceTab != null)) return
        if (!didDisplay && expectedHref?.isEquivalent(locator.href.removeFragment()) == false) return
        if (lastObserved == locator) return
        val previous = lastObserved
        if (previous != null && (previous.href != locator.href || previous.locations.progression != locator.locations.progression)) {
            readerNavigated()
            if (!locator.matchesBookmarkFallback(previous)) bookmarkIconOverride = null
        }
        if (!reflowable) {
            val spine = book.publication.readingOrder
            val index = spine.indexOfFirst { it.url().isEquivalent(locator.href.removeFragment()) }
            showPageNumber(index.toLong() + 1, spine.size.toLong(), section = false)
        }
        lastObserved = locator
        displayedLocation = locator
        if (controlsVisible) updateChapterTitle(locator)
        refreshBookmarkMatch()
        if (!didDisplay) {
            didDisplay = true
            paginationEngine.requestStart()
            val loading = findViewById<View>(R.id.reader_message)
            if (restoringReader) {
                loading.visibility = View.GONE
            } else {
                loading.animate().alpha(0f).setDuration(Motion.Panel.toLong())
                    .setInterpolator(AnimationUtils.loadInterpolator(this, android.R.interpolator.fast_out_slow_in))
                    .withEndAction { loading.visibility = View.GONE }
                    .start()
            }
            enqueue(null, System.currentTimeMillis())
            if (book.readingState?.locator != null || newest != null) return
        }
        if (customizationCheckpoint != null) return

        newest = SavedLocation(locator, layout = layoutKey)
        newestTime = System.currentTimeMillis()
        if (book.publication.metadata.layout != Layout.FIXED) {
            anchorJob?.cancel()
            anchorJob = lifecycleScope.launch {
                val anchor = navigator?.visiblePassage(locator)
                // Retain the native page locator for identical layouts. Only use a short textual
                // anchor across reflow so a malformed/huge document cannot balloon the checkpoint.
                if (newest?.locator == locator &&
                    anchor?.href?.isEquivalent(locator.href) == true &&
                    (anchor.text.highlight?.length ?: 0) in 1..4000
                ) {
                    newest = newest?.copy(reflowAnchor = anchor)
                }
            }
        }
        if (saveJob?.isActive != true) {
            saveJob = lifecycleScope.launch {
                delay((CheckpointInterval - (SystemClock.elapsedRealtime() - lastSaveTime)).coerceIn(150, CheckpointInterval))
                flush()
            }
        }
    }

    private fun flush() {
        val checkpoint = newest ?: return
        if (queued == checkpoint) return
        queued = checkpoint
        lastSaveTime = SystemClock.elapsedRealtime()
        enqueue(checkpoint, newestTime)
    }

    private fun enqueue(location: SavedLocation?, time: Long) {
        val session = opened ?: return
        val chapter = location?.locator?.let { locator ->
            val fragments = listOfNotNull(locator.href.fragment) + locator.locations.fragments
            val entries = chaptersByResource[locator.href.removeFragment().normalize()].orEmpty()
            chapterTitle?.takeIf { controlsVisible && displayedLocation == locator }
                ?: entries.firstOrNull { it.url().fragment?.let(fragments::contains) == true }?.title
                ?: locator.title
                ?: entries.firstOrNull { it.url().fragment == null }?.title
        }
        // Room writes outlive this Activity so pressing Back does not cancel the final checkpoint.
        app.scope.launch {
            try {
                app.library.recordReading(session, time, location, chapter)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (queued == location) queued = null
                Log.e("ReaderActivity", "Could not save reading position", error)
            }
        }
    }

    private fun showMessage(@StringRes message: Int) {
        findViewById<ComposeView>(R.id.reader_message).apply {
            animate().cancel()
            alpha = 1f
            visibility = View.VISIBLE
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { ReaderColors(palette) { ReaderMessage(message) } }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        paginationEngine.beforeStateSave()
        noteDraft?.let { draft ->
            outState.putBundle(NoteEditorState, Bundle().apply {
                putString("locator", draft.locator.toJSON().toString())
                putString("chapter", draft.chapter)
                putInt("spine", draft.spineIndex)
                putString("highlight", draft.highlightId)
                putString("original", draft.originalNote)
                putString("text", noteInput)
                putBoolean("failed", noteWriteFailed)
            })
        }
        newest?.let { location ->
            opened?.let { book ->
                outState.putString("readerProcess", readerProcess)
                outState.putString(Location, location.encode(book.book.assetSha256))
                outState.putLong(LocationTime, newestTime)
                book.readingGeneration?.let { outState.putLong(ReadingGeneration, it) }
            }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        app.setReaderStarted(this, true)
    }

    override fun onResume() {
        super.onResume()
        applyBarVisibility()
        paginationEngine.requestStart()
        registerBatteryReceiver()
    }

    override fun onPause() {
        paginationEngine.stop("Reader paused")
        paginationEngine.onForegroundPaused()
        unregisterBatteryReceiver()
        flush()
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) paginationEngine.onMemoryPressure()
    }

    override fun onStop() {
        app.setReaderStarted(this, false)
        flush()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }

    override fun onDestroy() {
        paginationEngine.close()
        super.onDestroy()
        opened?.close()
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < 34) overridePendingTransition(R.anim.reader_hold, R.anim.reader_fade_out)
    }

    companion object {
        private const val BookId = "bookId"
        private const val NoteEditorState = "noteEditor"
        private const val NavigatorTag = "epub"
        private const val Location = "location"
        private const val LocationTime = "locationTime"
        private val readerProcess = java.util.UUID.randomUUID().toString()
        private const val ReadingGeneration = "readingGeneration"
        private const val CheckpointInterval = 750L
        private const val HighlightGroup = "kana-highlights"

        fun intent(context: Context, bookId: String): Intent =
            Intent(context, ReaderActivity::class.java).putExtra(BookId, bookId)
    }
}
