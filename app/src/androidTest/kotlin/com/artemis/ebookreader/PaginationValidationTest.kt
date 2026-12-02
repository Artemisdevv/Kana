package com.artemis.ebookreader

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.widget.TextView
import android.util.Log
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.library.Book
import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.data.preferences.ReaderFont
import com.artemis.ebookreader.data.preferences.ReaderLayout
import com.artemis.ebookreader.data.preferences.ReaderTheme
import com.artemis.ebookreader.data.preferences.ReaderWeight
import com.artemis.ebookreader.feature.reader.PaginationEngine
import com.artemis.ebookreader.feature.reader.ReaderActivity
import java.io.File
import java.util.UUID
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.preferences.Theme
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator

@OptIn(ExperimentalReadiumApi::class)
class PaginationValidationTest {
    private val geometryScript = "JSON.stringify([innerWidth,innerHeight,document.documentElement.scrollWidth," +
        "document.documentElement.scrollHeight,document.body.scrollWidth,document.body.scrollHeight])"
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as EBookReaderApplication
    private val defaults = ReaderLayout(publisherStyles = false)
    private val corpus get() = File(app.filesDir, "pagination-validation")

    @Before
    fun requireExplicitOptIn() {
        assumeTrue("Stage the validation EPUBs and pass paginationValidation=true",
            InstrumentationRegistry.getArguments().getString("paginationValidation") == "true")
    }

    @Test
    fun footerRetainsValidPageDuringTransitionsAndClearsOnInvalidation() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            withBook("rtl") { book ->
                app.library.openBook(book.bookId).use { opened ->
                    val links = opened.publication.readingOrder
                    check(links.size > 1)
                    withReader(book, automatic = true) { activity, navigator ->
                        val engine = activity.paginationEngine
                        val completed = awaitFinished(engine)
                        assertTrue(completed.total != null)
                        waitFor { engine.bookPage() }
                        val footer = main { activity.findViewById<TextView>(R.id.reader_page_number) }
                        val unavailable = activity.getString(R.string.reader_page_number_unavailable)
                        val changes = mutableListOf<String>()
                        val watcher = object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                                changes.add(s.toString())
                            }
                            override fun afterTextChanged(s: Editable?) = Unit
                        }
                        main {
                            footer.addTextChangedListener(watcher)
                            val original = footer.text.toString()
                            engine.onPage(-1, 0, navigator.currentLocator.value)
                            val update = ReaderActivity::class.java.getDeclaredMethod("updateFullBookFooter")
                            update.isAccessible = true
                            update.invoke(activity)
                            assertEquals(original, footer.text.toString())

                            val locator = navigator.currentLocator.value
                            val resource = links.indexOfFirst {
                                locator.href.removeFragment().isEquivalent(it.url().removeFragment())
                            }
                            check(resource >= 0)
                            val count = completed.counts[resource]
                            val expected = completed.counts.take(resource).sumOf { it.toLong() } + count
                            engine.onPage(0, count, locator)
                            assertEquals(expected to completed.total, engine.bookPage())
                            update.invoke(activity)
                            assertEquals(activity.getString(R.string.reader_page_number, expected, completed.total),
                                footer.text.toString())

                            engine.onPage(0, count + 1, locator)
                            assertEquals(null, engine.bookPage())
                            update.invoke(activity)
                            assertEquals(activity.getString(R.string.reader_page_number, expected, completed.total),
                                footer.text.toString())
                        }
                        for (link in listOf(links.last(), links.first(), links.last())) {
                            main { check(navigator.go(link, false)) }
                            waitFor {
                                engine.bookPage()?.takeIf {
                                    navigator.currentLocator.value.href.removeFragment().isEquivalent(link.url().removeFragment())
                                }
                            }
                        }
                        main {
                            check(navigator.go(links.first(), false))
                            check(navigator.go(links.last(), false))
                        }
                        waitFor {
                            engine.bookPage()?.takeIf {
                                navigator.currentLocator.value.href.removeFragment().isEquivalent(links.last().url().removeFragment())
                            }
                        }
                        main {
                            assertTrue("Unavailable footer during page transitions: $changes", unavailable !in changes)
                            engine.invalidate("Regression test")
                            assertEquals(unavailable, footer.text.toString())
                            footer.removeTextChangedListener(watcher)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun newFontsLoadAllStylesAndMatchWorkerPagination() = runBlocking {
        preservingPreferences {
            withBook("bench") { book ->
                app.library.openBook(book.bookId).use { publication ->
                    val links = publication.publication.readingOrder
                    for (font in listOf(ReaderFont.EBGaramond, ReaderFont.SourceSerif4, ReaderFont.Bitter,
                        ReaderFont.SourceSans3, ReaderFont.IBMPlexSans)) {
                        app.readerAppearance.updateLayout { defaults.copy(font = font, fontWeight = ReaderWeight.Medium) }
                        withReader(book) { activity, navigator ->
                            val family = checkNotNull(font.bundled).family
                            val script = """
                                (() => {
                                    window.kanaFontCheck = false;
                                    const family = '$family';
                                    const weights = ['400', '500', '600', '700'];
                                    Promise.all(['normal', 'italic'].flatMap(style =>
                                        weights.map(weight => document.fonts.load(style + ' ' + weight +
                                            ' 20px "' + family + '"', 'Reading sample').then(faces =>
                                            faces.some(face => face.status === 'loaded' && face.style === style)
                                        ))
                                    )).then(results => {
                                        window.kanaFontCheck = results.every(Boolean);
                                    });
                                    return getComputedStyle(document.documentElement)
                                        .getPropertyValue('--USER__fontFamily').includes(family);
                                })()
                            """.trimIndent()
                            withContext(Dispatchers.Main.immediate) {
                                assertEquals("true", navigator.evaluateJavascript(script))
                                assertEquals(1.25, navigator.settings.value.fontWeight)
                                withTimeout(10_000) {
                                    while (navigator.evaluateJavascript("window.kanaFontCheck") != "true") delay(100)
                                }
                            }
                            val engine = activity.paginationEngine
                            startUncached(engine)
                            val result = awaitFinished(engine)
                            check(result.total != null) { "$family: ${result.status}" }
                            for ((index, link) in links.withIndex()) {
                                assertTrue("$family: spine item $index", awaitParity(engine, navigator, index, link))
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun renderingMatrix() = runBlocking {
        val alternate = defaults.copy(font = ReaderFont.Literata, fontSize = 145, horizontalMargins = 130,
            verticalMargins = 12, lineHeight = 180, paragraphSpacing = 70)
        val compact = defaults.copy(font = ReaderFont.Inter, fontSize = 85, horizontalMargins = 80,
            verticalMargins = 4, lineHeight = 120, paragraphSpacing = 20)
        val cases = listOf(
            Case("novel", defaults, fullscreen = true, repeats = 2),
            Case("novel", alternate, fullscreen = false),
            Case("images", defaults.copy(publisherStyles = true), fullscreen = true),
            Case("fonts", defaults.copy(publisherStyles = true), fullscreen = true),
            Case("fonts", alternate, fullscreen = false, repeats = 2),
            Case("rtl", compact, fullscreen = false, repeats = 2),
            Case("rtl", defaults, fullscreen = true, landscape = true),
            Case("long", compact, fullscreen = true),
        )
        val failures = mutableListOf<String>()
        preservingPreferences {
            for ((index, case) in cases.withIndex()) {
                val name = "${index + 1}-${case.fixture}"
                val selected = InstrumentationRegistry.getArguments().getString("paginationCases")
                if (selected != null && (index + 1).toString() !in selected.split(',')) continue
                try {
                    app.readerAppearance.updateLayout { case.layout }
                    app.readerAppearance.setFullscreen(case.fullscreen)
                    withBook(case.fixture) { book ->
                        app.library.openBook(book.bookId).use { publication ->
                            val links = publication.publication.readingOrder
                            withReader(book, case.landscape) { activity, navigator ->
                                val experiment = activity.paginationEngine
                                var previous: List<Int>? = null
                                repeat(case.repeats) { iteration ->
                                    startUncached(experiment)
                                    val finished = awaitFinished(experiment, 480_000)
                                    check(finished.total != null) { finished.status }
                                    check(previous == null || previous == finished.counts) {
                                        "Repeated count vector changed: $previous vs ${finished.counts}"
                                    }
                                    previous = finished.counts
                                    val missing = mutableListOf<Int>()
                                    if (iteration == 0) {
                                        for ((i, link) in links.withIndex()) {
                                            if (!awaitParity(experiment, navigator, i, link)) missing += i + 1
                                        }
                                        val checked = main { checkNotNull(experiment.snapshot()) }
                                        Log.i(Tag, "parity case=$name ${checked.matched.size}/${links.size} missing=$missing mismatches=${checked.mismatches}")
                                        if (missing.isNotEmpty() || checked.mismatches.isNotEmpty()) {
                                            failures += "$name missing=$missing mismatches=${checked.mismatches}"
                                        }
                                    }
                                    Log.i(Tag, "matrix case=$name run=${iteration + 1} fullscreen=${case.fullscreen} landscape=${case.landscape} " +
                                        "resources=${links.size} total=${finished.total} elapsedMs=${finished.elapsedMs} counts=${finished.counts}")
                                }
                            }
                        }
                    }
                } catch (failure: Exception) {
                    Log.w(Tag, "case $name failed", failure)
                    failures += "$name ${failure.message}"
                }
            }
        }
        assertTrue(failures.joinToString(), failures.isEmpty())
    }

    @Test
    fun responsiveness() = runBlocking {
        val transitions = 20
        val args = InstrumentationRegistry.getArguments()
        val trials = args.getString("paginationTrials")?.toInt() ?: 5
        val modes = listOf(false, true)
        val injectTouches = args.getString("paginationTouch") == "true"
        val intervalMs = args.getString("paginationIntervalMs")?.toLong() ?: if (injectTouches) 1_100L else 550L
        val samples = mutableMapOf<Boolean, MutableList<Trial>>()
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            app.readerAppearance.setFullscreen(true)
            withBook("bench") { book ->
                app.library.openBook(book.bookId).use { publication ->
                    val anchor = publication.publication.readingOrder[20]
                    withReader(book) { activity, navigator ->
                        val experiment = activity.paginationEngine
                        val tapPoint = main {
                            val view = navigator.publicationView
                            val origin = IntArray(2).also(view::getLocationOnScreen)
                            (origin[0] + view.width * .85f) to (origin[1] + view.height * .5f)
                        }
                        // Warm the reading path before the paired, counterbalanced samples.
                        repeat(4) { main { navigator.goForward(false) }; delay(550) }
                        repeat(trials) { pair ->
                            val conditions = if (pair % 2 == 0) modes else modes.reversed()
                            for (active in conditions) {
                                main { navigator.go(anchor, false) }
                                delay(850)
                                val metrics = FrameSamples()
                                val thread = HandlerThread("pagination-frame-sampler").apply { start() }
                                main {
                                    activity.window.addOnFrameMetricsAvailableListener(metrics, Handler(thread.looper))
                                }
                                if (active) startUncached(experiment)
                                val latencies = mutableListOf<Long>()
                                var previous: NativePage? = null
                                var callback: NativePage? = null
                                main { experiment.onNativePage = { index, _, locator -> callback = NativePage(index, locator, SystemClock.elapsedRealtime()) } }
                                try {
                                    for (turn in 1..transitions) {
                                        val started = main {
                                            callback = null
                                            SystemClock.elapsedRealtime().also {
                                                if (!injectTouches) check(navigator.goForward(false))
                                            }
                                        }
                                        if (injectTouches) tap(tapPoint.first, tapPoint.second)
                                        val page = waitFor(2_500) {
                                            callback?.takeIf { previous?.let { old -> old.index != it.index || old.locator.href != it.locator.href } != false }
                                        }
                                        previous = page
                                        latencies += page.timestamp - started
                                        delay((intervalMs - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0))
                                    }
                                } finally {
                                    main {
                                        experiment.onNativePage = null
                                        activity.window.removeOnFrameMetricsAvailableListener(metrics)
                                    }
                                    thread.quitSafely()
                                    thread.join()
                                }
                                val measured = if (!active) 0 else main {
                                    val snapshot = checkNotNull(experiment.snapshot())
                                    check(snapshot.running) { snapshot.status }
                                    experiment.stop("Benchmark interval ended")
                                    snapshot.counts.size
                                }
                                if (active) awaitFinished(experiment)
                                val sample = Trial(latencies, metrics.frames, metrics.missed, metrics.reportDrops, measured)
                                samples.getOrPut(active) { mutableListOf() }.add(sample)
                                Log.i(Tag, "bench pair=${pair + 1} worker=$active ${summary(listOf(sample))}")
                            }
                        }
                        // After a continuous turn burst the selected worker must resume on idle.
                        startUncached(experiment)
                        waitFor { true.takeIf { (experiment.snapshot()?.counts?.size ?: 0) > 0 } }
                        main { experiment.stop("Verified progress after idle") }
                        awaitFinished(experiment)
                    }
                }
            }
        }
        samples.forEach { (active, runs) ->
            Log.i(Tag, "bench pooled worker=$active touch=$injectTouches intervalMs=$intervalMs ${summary(runs)}")
        }
    }

    private fun tap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    @Test
    fun lifecycleStress() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            withBook("bench") { book ->
                withBook("rtl") { other ->
                    val before = savedLocation(book)
                    withReader(book) { activity, _ ->
                        val experiment = activity.paginationEngine
                        val readingBefore = withTimeout(15_000) {
                            var state = app.library.openBook(book.bookId).use { it.readingState }
                            while (state?.locator == null) {
                                delay(150)
                                state = app.library.openBook(book.bookId).use { it.readingState }
                            }
                            state
                        }
                        val bookmarksBefore = app.library.bookmarks(book).first()
                        repeat(4) {
                            startUncached(experiment)
                            waitFor { activity.supportFragmentManager.findFragmentByTag(WorkerTag) }
                            main { experiment.stop("Stress cancellation") }
                            assertCancelled(activity, experiment)
                        }
                        assertEquals(readingBefore, app.library.openBook(book.bookId).use { it.readingState })
                        assertEquals(bookmarksBefore, app.library.bookmarks(book).first())
                        startUncached(experiment)
                        waitFor { activity.supportFragmentManager.findFragmentByTag(WorkerTag) }
                        app.readerAppearance.setTheme(ReaderTheme.SoftDark)
                        app.readerAppearance.updateLayout { it.copy(fontSize = 105) }
                        assertCancelled(activity, experiment)
                        for (size in listOf(115, 125, 100)) {
                            app.readerAppearance.updateLayout { it.copy(fontSize = size) }
                        }
                        delay(900)
                        startUncached(experiment)
                        val oldWorker = waitFor { activity.supportFragmentManager.findFragmentByTag(WorkerTag) }
                        main { activity.recreate() }
                        val recreated = waitFor {
                            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                                .filterIsInstance<ReaderActivity>().firstOrNull { it !== activity }
                        }
                        try {
                            assertCancelled(activity, experiment)
                            val newWorker = waitFor { recreated.supportFragmentManager.findFragmentByTag(WorkerTag) }
                            check(newWorker !== oldWorker)
                        } finally {
                            close(recreated)
                        }
                    }
                    val established = savedLocation(book)
                    if (before != null) assertEquals("Worker moved the saved location", before, established)
                    checkNotNull(established) { "Reader did not establish its initial checkpoint" }
                    repeat(3) {
                        withReader(book) { activity, _ ->
                            val experiment = activity.paginationEngine
                            startUncached(experiment)
                            waitFor { activity.supportFragmentManager.findFragmentByTag(WorkerTag) }
                            close(activity)
                            assertCancelled(activity, experiment)
                        }
                        assertEquals("Worker moved the saved location on reopen", established, savedLocation(book))
                        withReader(other) { activity, _ ->
                            val experiment = activity.paginationEngine
                            startUncached(experiment)
                            val completed = awaitFinished(experiment)
                            checkNotNull(completed.total) { completed.status }
                            Log.i(Tag, "stress iteration=${it + 1} total=${completed.total} appPssKb=${Debug.getPss()}")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun persistentResumeAndCompleteHit() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            var digest = ""
            withBook("rtl") { book ->
                digest = book.assetSha256
                val cache = app.paginationCache
                cache.append(digest, "test-cas", "", "1,")
                cache.append(digest, "test-cas", "1,", "1,2,")
                cache.append(digest, "test-cas", "1,", "1,9,")
                assertEquals("1,2,", cache.read(digest, "test-cas"))
                cache.discard(digest, "test-cas", "1,")
                assertEquals("1,2,", cache.read(digest, "test-cas"))

                var completedPrefix = 0
                withReader(book, automatic = true) { activity, _ ->
                    val engine = activity.paginationEngine

                    completedPrefix = waitFor {
                        engine.snapshot()?.counts?.size?.takeIf { it in 1..2 }?.also {
                            engine.stop("Checkpoint test")
                        }
                    }
                    assertCancelled(activity, engine)
                }
                var expected: List<Int> = emptyList()
                withReader(book, automatic = true) { activity, _ ->
                    val engine = activity.paginationEngine

                    val completed = awaitFinished(engine)
                    assertEquals("Worker complete", completed.status)
                    assertTrue(completed.resumedResources >= completedPrefix)
                    assertTrue(completed.resumedResources < 3)
                    assertEquals(3, completed.counts.size)
                    expected = completed.counts
                }
                withReader(book, automatic = true) { activity, _ ->
                    val engine = activity.paginationEngine

                    val hit = awaitFinished(engine)
                    assertEquals("Cache hit", hit.status)
                    assertEquals(expected, hit.counts)
                    assertEquals(expected.sum().toLong(), hit.total)
                    assertEquals(1L to hit.total, waitFor { engine.bookPage() })
                    check(main { activity.supportFragmentManager.findFragmentByTag(WorkerTag) == null })
                }
                app.readerAppearance.updateLayout { it.copy(fontSize = 145) }
                withReader(book, automatic = true) { activity, _ ->
                    val engine = activity.paginationEngine

                    val changed = awaitFinished(engine)
                    assertEquals("Worker complete", changed.status)
                    assertEquals(0, changed.resumedResources)
                }
            }
            assertEquals(null, app.paginationCache.read(digest, "test-cas"))
            app.paginationCache.append(digest, "test-cas", "", "1,")
            assertEquals(null, app.paginationCache.read(digest, "test-cas"))
        }
    }

    @Test
    fun retainedInactiveSpacingDoesNotInvalidateButTypographyDoes() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            withBook("bench") { book ->
                withReader(book, automatic = true) { activity, _ ->
                    val engine = activity.paginationEngine
                    val worker = waitFor { activity.supportFragmentManager.findFragmentByTag(WorkerTag) }
                    waitFor { engine.snapshot()?.takeIf { it.running } }

                    app.readerAppearance.updateLayout {
                        it.copy(customLineHeight = 180, customParagraphSpacing = 75)
                    }
                    delay(350)
                    assertEquals("Inactive retained values restarted pagination", worker,
                        main { activity.supportFragmentManager.findFragmentByTag(WorkerTag) })
                    assertTrue("Worker stopped after changing inactive values", main { engine.snapshot()?.running == true })

                    app.readerAppearance.updateLayout { it.copy(fontSize = 145) }
                    val restarted = waitFor {
                        val replacement = activity.supportFragmentManager.findFragmentByTag(WorkerTag)
                        engine.snapshot()?.takeIf { it.running && it.resumedResources == 0 }?.let {
                            replacement?.takeIf { it !== worker }
                        }
                    }
                    assertTrue("Effective font size did not restart pagination", restarted !== worker)
                }
            }
        }
    }

    @Test
    fun automaticPublisherStylesChangeAndRestoreRealEpubCss() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { ReaderLayout() }
            withBook("novel") { book ->
                withReader(book) { _, navigator ->
                    val cssState = """
                        (() => {
                            const p = document.querySelector('p');
                            const style = getComputedStyle(p);
                            return getComputedStyle(document.documentElement).getPropertyValue('--USER__lineHeight').trim()
                                + '|' + style.lineHeight + '|' + style.textIndent;
                        })()
                    """.trimIndent()
                    suspend fun readCss(): String = withContext(Dispatchers.Main.immediate) {
                        navigator.evaluateJavascript(cssState).orEmpty()
                    }
                    val original = readCss()
                    assertTrue("No live paragraph CSS: $original", original.contains("|"))
                    assertTrue(app.readerAppearance.appearance.value!!.layout.publisherStyles)

                    app.readerAppearance.updateLayout { it.copy(lineHeight = 180) }
                    withTimeout(10_000) {
                        while (!readCss().contains("1.8")) delay(50)
                    }
                    val customized = readCss()
                    assertTrue("Custom line-height not applied: $customized", customized != original)
                    assertTrue(!app.readerAppearance.appearance.value!!.layout.publisherStyles)

                    app.readerAppearance.updateLayout { it.copy(lineHeight = null) }
                    withTimeout(10_000) {
                        while (!app.readerAppearance.appearance.value!!.layout.publisherStyles) delay(50)
                        while (readCss().substringAfter('"').substringBefore('"') != original.substringAfter('"').substringBefore('"')) delay(50)
                    }
                    assertEquals(original, readCss())
                }
            }
        }
    }

    @Test
    fun paletteChangesKeepRunAndReuseCache() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            app.readerAppearance.setTheme(ReaderTheme.ClassicLight)
            withBook("rtl") { book ->
                var expected = emptyList<Int>()
                withReader(book, automatic = true) { activity, navigator ->
                    val engine = activity.paginationEngine
                    val worker = waitFor { activity.supportFragmentManager.findFragmentByTag(WorkerTag) }
                    app.readerAppearance.setTheme(ReaderTheme.SoftDark)
                    waitFor {
                        Unit.takeIf {
                            navigator.settings.value.theme == Theme.DARK &&
                                activity.supportFragmentManager.findFragmentByTag(WorkerTag) === worker
                        }
                    }
                    val completed = awaitFinished(engine)
                    assertEquals("Worker complete", completed.status)
                    expected = completed.counts
                    val page = waitFor { engine.bookPage() }
                    val locator = main { navigator.currentLocator.value }
                    val geometry = withContext(Dispatchers.Main.immediate) {
                        navigator.evaluateJavascript(geometryScript)
                    }
                    assertEquals("\"rgb(48, 50, 56)\"", withContext(Dispatchers.Main.immediate) {
                        navigator.evaluateJavascript("getComputedStyle(document.documentElement).backgroundColor")
                    })
                    app.readerAppearance.setTheme(ReaderTheme.ClassicLight)
                    waitFor { Unit.takeIf { navigator.settings.value.theme == Theme.LIGHT } }
                    app.readerAppearance.setTheme(ReaderTheme.SoftDark)
                    app.readerAppearance.setTheme(ReaderTheme.ClassicLight)
                    waitFor {
                        Unit.takeIf { navigator.settings.value.theme == Theme.LIGHT }
                    }
                    delay(500)
                    assertEquals(completed.elapsedMs, main { engine.snapshot()?.elapsedMs })
                    assertEquals(page, main { engine.bookPage() })
                    assertEquals(locator, main { navigator.currentLocator.value })
                    assertEquals(geometry, withContext(Dispatchers.Main.immediate) {
                        navigator.evaluateJavascript(geometryScript)
                    })
                    assertEquals("\"rgb(255, 255, 255)\"", withContext(Dispatchers.Main.immediate) {
                        navigator.evaluateJavascript("getComputedStyle(document.documentElement).backgroundColor")
                    })
                }
                app.readerAppearance.setTheme(ReaderTheme.SoftDark)
                withReader(book, automatic = true) { activity, navigator ->
                    val engine = activity.paginationEngine
                    val hit = awaitFinished(engine)
                    assertEquals("Cache hit", hit.status)
                    assertEquals(expected, hit.counts)
                    app.readerAppearance.updateLayout { it.copy(horizontalMargins = 140) }
                    waitFor { Unit.takeIf { navigator.settings.value.pageMargins == 1.4 } }
                    val changed = waitFor {
                        engine.snapshot()?.takeIf { !it.running && it.total != null }
                    }
                    assertEquals("Worker complete", changed.status)
                    assertEquals(0, changed.resumedResources)
                    app.readerAppearance.updateLayout { it.copy(scroll = true) }
                    waitFor { Unit.takeIf { navigator.settings.value.scroll && engine.snapshot()?.total == null } }
                    assertEquals(null, main { engine.bookPage() })
                }
            }
        }
    }

    @Test
    fun followSystemKeepsCompletedPagination() = runBlocking {
        preservingPreferences {
            val previous = nightMode("").substringAfter("Night mode: ").trim()
            assumeTrue(previous in setOf("yes", "no", "auto", "custom"))
            try {
                nightMode("no")
                app.readerAppearance.updateLayout { defaults }
                app.readerAppearance.setTheme(ReaderTheme.FollowSystem)
                withBook("rtl") { book ->
                    withReader(book, automatic = true) { activity, navigator ->
                        val engine = activity.paginationEngine
                        waitFor { Unit.takeIf { navigator.settings.value.theme == Theme.LIGHT } }
                        val completed = awaitFinished(engine)
                        val page = waitFor { engine.bookPage() }
                        nightMode("yes")
                        waitFor { Unit.takeIf { navigator.settings.value.theme == Theme.DARK } }
                        assertEquals(completed, main { engine.snapshot() })
                        assertEquals(page, main { engine.bookPage() })
                    }
                }
            } finally {
                nightMode(previous)
            }
        }
    }

    private fun nightMode(mode: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cmd uimode night $mode"),
        ).bufferedReader().use { it.readText() }

    @Test
    fun memoryRecovery() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            withBook("fonts") { book ->
                withReader(book) { activity, _ ->
                    val experiment = activity.paginationEngine
                    repeat(6) { iteration ->
                        val complete = iteration % 2 == 0
                        Log.i(Tag, "memory iteration=${iteration + 1} complete=$complete beforeKb=${Debug.getPss()}")
                        startUncached(experiment)
                        if (!complete) {
                            waitFor { true.takeIf { (experiment.snapshot()?.counts?.size ?: 0) >= 2 } }
                            main { experiment.stop("Memory recovery cancellation") }
                            assertCancelled(activity, experiment)
                        }
                        val result = awaitFinished(experiment, 45_000)
                        if (complete) checkNotNull(result.total) { result.status }
                        check(main { activity.supportFragmentManager.findFragmentByTag(WorkerTag) == null })
                        delay(if (iteration >= 4) 30_000 else 3_000)
                        Log.i(Tag, "memory iteration=${iteration + 1} complete=$complete recoveredKb=${Debug.getPss()}")
                    }
                }
            }
        }
    }

    private suspend fun savedLocation(book: Book): String? =
        app.library.openBook(book.bookId).use { it.readingState?.locator }

    private suspend fun assertCancelled(activity: ReaderActivity, experiment: PaginationEngine) {
        val result = awaitFinished(experiment)
        check(result.status.startsWith("Cancelled") && result.total == null) { result.status }
        check(main { activity.supportFragmentManager.findFragmentByTag(WorkerTag) == null })
        Log.i(Tag, "stress ${result.status} elapsedMs=${result.elapsedMs}")
    }

    private suspend fun awaitParity(experiment: PaginationEngine, navigator: EpubNavigatorFragment, index: Int, link: Link): Boolean {
        repeat(2) {
            main { check(navigator.go(link, false)) }
            if (withTimeoutOrNull(1_700) {
                    waitFor {
                        val state = checkNotNull(experiment.snapshot())
                        true.takeIf { index in state.matched || index in state.mismatches }
                    }
                } == true
            ) return true
        }
        return false
    }

    private suspend fun awaitFinished(experiment: PaginationEngine, timeout: Long = 15_000): PaginationEngine.Snapshot =
        waitFor(timeout) { experiment.snapshot()?.takeIf { !it.running } }

    private suspend fun startUncached(experiment: PaginationEngine) {
        waitFor { true.takeIf { experiment.start(useCache = false) } }
    }

    private suspend fun <T : Any> waitFor(timeout: Long = 15_000, read: () -> T?): T = withTimeout(timeout) {
        var result = main(read)
        while (result == null) {
            delay(25)
            result = main(read)
        }
        checkNotNull(result)
    }

    private suspend fun <T> main(read: () -> T): T = withContext(Dispatchers.Main.immediate) { read() }

    private suspend fun withReader(
        book: Book,
        landscape: Boolean = false,
        automatic: Boolean = false,
        block: suspend (ReaderActivity, EpubNavigatorFragment) -> Unit,
    ) {
        var activity = instrumentation.startActivitySync(
            ReaderActivity.intent(app, book.bookId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ReaderActivity
        try {
            if (landscape) {
                val first = activity
                main { first.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                activity = waitFor {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<ReaderActivity>()
                        .firstOrNull { it.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE }
                }
            }
            val navigator = waitFor {
                (activity.supportFragmentManager.findFragmentByTag("epub") as? EpubNavigatorFragment)
                    ?.takeIf { it.view?.width ?: 0 > 0 }
            }
            if (!automatic) {
                val engine = activity.paginationEngine
                val started = main {
                    engine.automaticStartEnabled = false
                    engine.stop("Preparing explicit validation runs")
                    engine.snapshot() != null
                }
                if (started) awaitFinished(engine)
                delay(750)
            }
            block(activity, navigator)
        } finally {
            close(activity)
        }
    }

    private suspend fun close(activity: ReaderActivity) {
        main { if (!activity.isDestroyed && !activity.isFinishing) activity.finish() }
        waitFor { true.takeIf { activity.isDestroyed } }
    }

    private suspend fun withBook(fixture: String, block: suspend (Book) -> Unit) {
        val file = File(corpus, "$fixture.epub")
        check(file.isFile) { "Stage ${file.name} in $corpus first" }
        val source = "pagination-validation-${UUID.randomUUID()}-$fixture.epub"
        check(app.library.importBook(source) { file.inputStream() } == ImportResult.Added) {
            "Import requires a unique fixture digest. Remove an interrupted validation import or stage a distinct copy."
        }
        val book = withTimeout(10_000) {
            app.library.library.first { entries -> entries.any { it.book.sourceName == source } }
                .single { it.book.sourceName == source }.book
        }
        try {
            block(book)
        } finally {
            app.library.deleteBook(book.bookId)
        }
    }

    private suspend fun preservingPreferences(block: suspend () -> Unit) {
        val before = app.readerAppearance.appearance.filterNotNull().first()
        try {
            block()
        } finally {
            app.readerAppearance.updateLayout { before.layout }
            app.readerAppearance.setTheme(before.theme)
            app.readerAppearance.setFullscreen(before.fullscreen)
        }
    }

    private data class Case(val fixture: String, val layout: ReaderLayout, val fullscreen: Boolean, val repeats: Int = 1, val landscape: Boolean = false)
    private data class NativePage(val index: Int, val locator: Locator, val timestamp: Long)
    private data class Trial(val latency: List<Long>, val frames: List<Long>, val missed: Int, val drops: Int, val measured: Int)

    private class FrameSamples : Window.OnFrameMetricsAvailableListener {
        val frames = mutableListOf<Long>()
        var missed = 0
        var reportDrops = 0

        override fun onFrameMetricsAvailable(window: Window, metrics: FrameMetrics, dropCount: Int) {
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
            if (duration >= 0) {
                frames += duration
                if (deadline > 0 && duration > deadline) missed++
            }
            reportDrops += dropCount
        }
    }

    private fun summary(runs: List<Trial>): String {
        val latency = runs.flatMap(Trial::latency).sorted()
        val frames = runs.flatMap(Trial::frames).sorted()
        fun List<Long>.p95() = getOrNull(ceil(size * 0.95).toInt() - 1)
        return "turns=${latency.size} turnP95Ms=${latency.p95()} frames=${frames.size} frameP95Ms=${frames.p95()?.div(1_000_000.0)} " +
            "framesOver50Ms=${frames.count { it >= 50_000_000 }} " +
            "missed=${runs.sumOf(Trial::missed)} reportDrops=${runs.sumOf(Trial::drops)} measured=${runs.sumOf(Trial::measured)}"
    }

    private companion object {
        const val Tag = "KanaValidation"
        const val WorkerTag = PaginationEngine.WorkerTag
    }
}
