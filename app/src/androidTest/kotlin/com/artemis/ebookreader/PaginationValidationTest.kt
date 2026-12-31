package com.artemis.ebookreader

import android.content.Intent
import android.content.pm.ActivityInfo
import android.app.KeyguardManager
import android.hardware.display.DisplayManager
import android.os.PowerManager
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
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.view.Window
import android.view.WindowManager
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
import com.artemis.ebookreader.data.preferences.PaginationWorkerPreference
import com.artemis.ebookreader.feature.reader.PaginationEngine
import com.artemis.ebookreader.feature.reader.PaginationWorkerPolicy
import com.artemis.ebookreader.feature.reader.readNativePaginationSnapshot
import com.artemis.ebookreader.feature.reader.ReaderActivity
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private var activeConditionMonitor: ForegroundConditionMonitor? = null

    @Before
    fun requireExplicitOptIn() {
        assumeTrue("Stage the validation EPUBs and pass paginationValidation=true",
            InstrumentationRegistry.getArguments().getString("paginationValidation") == "true")
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val interactive = power.isInteractive
        val unlocked = !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
        val fixtures = instrumentation.context.assets.list("pagination-validation").orEmpty()
        Log.i(Tag, "preflight interactive=$interactive unlocked=$unlocked fixtures=${fixtures.size}")
        check(interactive && unlocked) {
            "INVALID BENCHMARK CONDITIONS: device must be awake and unlocked before instrumentation starts"
        }
        check(fixtures.isNotEmpty()) { "Instrumentation APK has no pagination-validation fixtures" }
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
        ) + if (InstrumentationRegistry.getArguments().getString("paginationCases")?.split(',')?.contains("9") == true) {
            listOf(Case("war", defaults, fullscreen = true))
        } else emptyList()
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
                                val conditions = checkNotNull(activeConditionMonitor)
                                var previous: List<Int>? = null
                                repeat(case.repeats) { iteration ->
                                    val caseStarted = SystemClock.elapsedRealtime()
                                    val paginationStarted = SystemClock.elapsedRealtime()
                                    Log.i(Tag, "phase start case=$name run=${iteration + 1} phase=pagination resources=${links.size}")
                                    val finished = try {
                                        startUncached(experiment)
                                        awaitFinished(experiment, 480_000)
                                    } catch (failure: Exception) {
                                        Log.e(Tag, "phase end case=$name run=${iteration + 1} phase=pagination " +
                                            "outcome=failed wallMs=${SystemClock.elapsedRealtime() - paginationStarted}", failure)
                                        throw failure
                                    }
                                    Log.i(Tag, "phase end case=$name run=${iteration + 1} phase=pagination " +
                                        "outcome=${finished.status} wallMs=${SystemClock.elapsedRealtime() - paginationStarted} " +
                                        "engineMs=${finished.elapsedMs} resources=${finished.counts.size} total=${finished.total}")
                                    check(finished.total != null) { finished.status }
                                    check(previous == null || previous == finished.counts) {
                                        "Repeated count vector changed: $previous vs ${finished.counts}"
                                    }
                                    previous = finished.counts
                                    val missing = mutableListOf<Int>()
                                    if (case.fixture == "war" &&
                                        InstrumentationRegistry.getArguments().getString("paginationRetainedVector") == "true"
                                    ) {
                                        val expected = instrumentation.context.assets.open("war-baseline-counts.txt")
                                            .bufferedReader().use { it.readText() }
                                            .trim().split(',').map { it.trim().toInt() }
                                        check(expected.size == 393 && expected.sum() == 2187)
                                        check(expected == finished.counts) {
                                            val first = expected.zip(finished.counts)
                                                .indexOfFirst { (reference, measured) -> reference != measured }
                                            "War vector mismatch at spine index $first, " +
                                                "measured ${finished.counts.size} resources, total ${finished.total}"
                                        }
                                        Log.i(Tag, "retained parity case=$name 393/393")
                                    } else if (iteration == 0) {
                                        val parityStarted = SystemClock.elapsedRealtime()
                                        var lastProgress = parityStarted
                                        Log.i(Tag, "phase start case=$name run=${iteration + 1} phase=visible-parity resources=${links.size}")
                                        for ((i, link) in links.withIndex()) {
                                            if (!awaitParity(experiment, navigator, i, link)) missing += i + 1
                                            val now = SystemClock.elapsedRealtime()
                                            if ((i + 1) % 10 == 0 || now - lastProgress >= 5_000 || i == links.lastIndex) {
                                                val snapshot = checkNotNull(experiment.snapshot())
                                                conditions.sample("parity-progress")
                                                Log.i(Tag, "phase progress case=$name phase=visible-parity " +
                                                    "checked=${i + 1}/${links.size} matched=${snapshot.matched.size} " +
                                                    "mismatches=${snapshot.mismatches.size} missing=${missing.size} " +
                                                    "elapsedMs=${now - parityStarted}")
                                                lastProgress = now
                                            }
                                        }
                                        val checked = main { checkNotNull(experiment.snapshot()) }
                                        val parityElapsed = SystemClock.elapsedRealtime() - parityStarted
                                        Log.i(Tag, "parity case=$name ${checked.matched.size}/${links.size} missing=$missing mismatches=${checked.mismatches}")
                                        Log.i(Tag, "phase end case=$name run=${iteration + 1} phase=visible-parity " +
                                            "outcome=${if (missing.isEmpty() && checked.mismatches.isEmpty()) "complete" else "mismatch"} " +
                                            "wallMs=$parityElapsed matched=${checked.matched.size}/${links.size}")
                                        if (missing.isNotEmpty() || checked.mismatches.isNotEmpty()) {
                                            failures += "$name missing=$missing mismatches=${checked.mismatches}"
                                        }
                                    }
                                    val caseEnded = SystemClock.elapsedRealtime()
                                    val valid = conditions.validBetween(caseStarted, caseEnded)
                                    Log.i(Tag, "case conditions case=$name run=${iteration + 1} valid=$valid " +
                                        "invalid=${conditions.invalidBetween(caseStarted, caseEnded)}")
                                    if (!valid) failures += "$name INVALID BENCHMARK CONDITIONS " +
                                        conditions.invalidBetween(caseStarted, caseEnded).joinToString()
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
        val args = InstrumentationRegistry.getArguments()
        val transitions = args.getString("paginationTurns")?.toInt()?.also { require(it in 1..20) } ?: 20
        val trials = args.getString("paginationTrials")?.toInt() ?: 5
        val modes = listOf(false, true)
        val fixture = args.getString("paginationFixture") ?: "long"
        val injectTouches = args.getString("paginationTouch") == "true"
        val intervalMs = args.getString("paginationIntervalMs")?.toLong() ?: if (injectTouches) 1_100L else 550L
        val samples = mutableMapOf<Boolean, MutableList<Trial>>()
        Log.i(Tag, "bench config fixture=$fixture trials=$trials turnsPerTrial=$transitions intervalMs=$intervalMs " +
            "touch=$injectTouches " +
            "turnP95BudgetPct=5 missedFrameBudgetPp=2")
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            app.readerAppearance.setFullscreen(true)
            withBook(fixture) { book ->
                app.library.openBook(book.bookId).use { publication ->
                    val anchor = publication.publication.readingOrder[20]
                    withReader(book) { activity, navigator ->
                        val experiment = activity.paginationEngine
                        val conditions = checkNotNull(activeConditionMonitor)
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
                                val trialStarted = SystemClock.elapsedRealtime()
                                checkNotNull(activeConditionMonitor).sample("trial-start")
                                main { experiment.stop("Resetting pagination benchmark trial") }
                                var callback: NativePage? = null
                                main {
                                    experiment.onNativePage = { index, _, locator ->
                                        callback = NativePage(index, locator, SystemClock.elapsedRealtime())
                                    }
                                }
                                main { navigator.go(anchor, false) }
                                var previous = waitFor {
                                    callback?.takeIf { it.locator.href.removeFragment().isEquivalent(anchor.url().removeFragment()) }
                                }
                                val metrics = FrameSamples()
                                val thread = HandlerThread("pagination-frame-sampler").apply { start() }
                                main {
                                    activity.window.addOnFrameMetricsAvailableListener(metrics, Handler(thread.looper))
                                }
                                if (active) startUncached(experiment)
                                val latencies = mutableListOf<Long>()
                                try {
                                    for (turn in 1..transitions) {
                                        val started = main {
                                            callback = null
                                            SystemClock.elapsedRealtime().also {
                                                if (!injectTouches) check(navigator.goForward(false))
                                            }
                                        }
                                        if (injectTouches) tap(tapPoint.first, tapPoint.second)
                                        val page = withTimeoutOrNull(2_500) {
                                            waitFor {
                                                callback?.takeIf {
                                                    it.timestamp >= started &&
                                                        (previous.index != it.index || previous.locator.href != it.locator.href)
                                                }
                                            }
                                        } ?: error("No native callback for turn $turn, worker=$active, touch=$injectTouches, " +
                                            "previous=$previous, current=${main { navigator.currentLocator.value.href }}")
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
                                var workerCompletedEarly = false
                                val measured = if (!active) 0 else main {
                                    val snapshot = checkNotNull(experiment.snapshot())
                                    workerCompletedEarly = !snapshot.running && snapshot.status == "Worker complete"
                                    if (snapshot.running) experiment.stop("Benchmark interval ended")
                                    snapshot.counts.size
                                }
                                if (active) awaitFinished(experiment)
                                val trialEnded = SystemClock.elapsedRealtime()
                                checkNotNull(activeConditionMonitor).sample("trial-end")
                                val invalid = buildList {
                                    addAll(checkNotNull(activeConditionMonitor).invalidBetween(trialStarted, trialEnded))
                                    if (workerCompletedEarly) add("worker-completed-before-trial-end")
                                }.distinct()
                                val sample = Trial(latencies, metrics.frames, metrics.missed, metrics.reportDrops, measured,
                                    valid = invalid.isEmpty(), invalidReasons = invalid)
                                samples.getOrPut(active) { mutableListOf() }.add(sample)
                                Log.i(Tag, "bench pair=${pair + 1} worker=$active valid=${sample.valid} " +
                                    "invalid=${sample.invalidReasons} ${summary(listOf(sample))}")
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
        val visible = samples[false].orEmpty()
        val worker = samples[true].orEmpty()
        val validPairs = mutableListOf<Pair<Trial, Trial>>()
        for (index in 0 until minOf(visible.size, worker.size)) {
            val base = visible[index]
            val candidate = worker[index]
            val baseP95 = percentile(base.latency, .95)
            val candidateP95 = percentile(candidate.latency, .95)
            val baseMissRate = missRate(base)
            val candidateMissRate = missRate(candidate)
            val valid = base.valid && candidate.valid && baseP95 != null && candidateP95 != null &&
                baseMissRate != null && candidateMissRate != null
            val turnRegression = if (valid) (candidateP95 - baseP95) * 100.0 / baseP95 else null
            val missedDelta = if (valid) candidateMissRate - baseMissRate else null
            val pass = turnRegression?.let { it <= 5.0 } == true && missedDelta?.let { it <= 2.0 } == true
            Log.i(Tag, "bench gate pair=${index + 1} valid=$valid turnP95RegressionPct=$turnRegression " +
                "missedDeltaPp=$missedDelta turnBudgetPct=5 missedBudgetPp=2 pass=$pass")
            if (valid) validPairs += base to candidate
        }
        check(validPairs.size == trials) {
            "INVALID BENCHMARK CONDITIONS: expected $trials valid paired trials, found ${validPairs.size}"
        }
        val validBase = validPairs.map { it.first }
        val validWorker = validPairs.map { it.second }
        val pooledTurnRegression = regressionPct(validBase.flatMap(Trial::latency), validWorker.flatMap(Trial::latency))
        val pooledMissDelta = pooledMissRate(validWorker) - pooledMissRate(validBase)
        val pooledPass = pooledTurnRegression <= 5.0 && pooledMissDelta <= 2.0
        Log.i(Tag, "bench gate pooled validPairs=${validPairs.size} turnP95RegressionPct=$pooledTurnRegression " +
            "missedDeltaPp=$pooledMissDelta turnBudgetPct=5 missedBudgetPp=2 pass=$pooledPass")
        check(pooledPass) { "Foreground acceptance gate failed: turnP95RegressionPct=$pooledTurnRegression " +
            "missedDeltaPp=$pooledMissDelta" }
    }

    @Test
    fun delayedGeometryMismatchInvalidatesMapAndPreventsCacheResume() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { ReaderLayout(publisherStyles = true) }
            val delayedContent = """
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Late geometry</title>
                <style>
                  #late { height: 48px; }
                  #late img { display: block; width: 1px; height: 3200px; }
                </style></head><body><div id="late"><p>Content before the delayed layout change.</p></div></body></html>
            """.trimIndent()
            withGeneratedBook("late-geometry", delayedContent) { book ->
                var expectedWorkerCount = 0
                var invalidatedForMismatch = false
                app.library.openBook(book.bookId).use { publication ->
                    val link = publication.publication.readingOrder.single()
                    withReader(book) { activity, navigator ->
                        val engine = activity.paginationEngine
                        startUncached(engine)
                        val mapped = awaitFinished(engine, 45_000)
                        assertTrue("Delayed-layout map did not complete: ${mapped.status}", mapped.total != null)
                        assertEquals(1, mapped.counts.size)
                        expectedWorkerCount = mapped.counts.single()
                        withContext(Dispatchers.Main.immediate) {
                            navigator.evaluateJavascript("setTimeout(function(){var target=document.getElementById('late');var source='data:image/svg+xml,%3Csvg xmlns=%22http://www.w3.org/2000/svg%22 width=%221%22 height=%223200%22/%3E';var background=new Image();background.onload=function(){target.style.backgroundImage='url(\\\"'+source+'\\\")';var image=document.createElement('img');image.id='late-image';image.loading='lazy';image.onload=function(){target.appendChild(image);};image.src=source;};background.src=source;},1200);true")
                        }
                        val lateImage = withTimeout(8_000) {
                            while (true) {
                                val state = withContext(Dispatchers.Main.immediate) {
                                    navigator.evaluateJavascript("(function(){var image=document.getElementById('late-image');var target=document.getElementById('late');return !!(image&&image.naturalHeight===3200&&image.complete&&getComputedStyle(target).backgroundImage.indexOf('data:image/svg+xml')>=0);})()")
                                }
                                if (state == "true") {
                                    return@withTimeout state
                                }
                                delay(50)
                            }
                            error("Unreachable")
                        }
                        Log.i(Tag, "delayed SVG image loaded state=$lateImage workerCount=$expectedWorkerCount")

                        var visibleCount: Int? = null
                        main {
                            engine.onNativePage = { _, count, locator ->
                                if (locator.href.removeFragment().isEquivalent(link.url().removeFragment())) visibleCount = count
                            }
                            check(navigator.go(link, false))
                        }
                        val count = waitFor(15_000) { visibleCount }
                        val checked = waitFor(15_000) {
                            engine.snapshot()?.takeIf { 0 in it.mismatches || it.total == null }
                        }
                        main { engine.onNativePage = null }
                        Log.i(Tag, "delayed parity worker=$expectedWorkerCount visible=$count matched=${0 in checked.matched} " +
                            "mismatch=${checked.mismatches[0]} total=${checked.total}")
                        if (count == expectedWorkerCount) {
                            assertTrue("Matching late geometry was not retained", 0 in checked.matched)
                            assertEquals(expectedWorkerCount.toLong(), checked.total)
                        } else {
                            invalidatedForMismatch = true
                            assertTrue("A late native count mismatch was not reported", 0 in checked.mismatches)
                            assertEquals("A stale map remained publishable", null, checked.total)
                        }
                    }
                }

                if (invalidatedForMismatch) {
                    withReader(book, automatic = true) { activity, _ ->
                        val retry = awaitFinished(activity.paginationEngine, 45_000)
                        if (retry.resumedResources > 0) {
                            Log.e(Tag, "delayed cache contamination resumed=${retry.resumedResources} status=${retry.status}")
                        }
                        assertEquals("A stale measurement survived late-geometry invalidation", 0, retry.resumedResources)
                    }
                }
            }
        }
    }

    @Test
    fun delayedFontLoadInvalidatesMapAndPreventsCacheResume() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            val text = buildString {
                repeat(320) { append("Readable sample words for delayed font pagination. ") }
            }
            val content = """
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Late font</title></head>
                <body><p>$text</p></body></html>
            """.trimIndent()
            withGeneratedBook("late-font", content) { book ->
                var expectedWorkerCount = 0
                var invalidatedForMismatch = false
                app.library.openBook(book.bookId).use { publication ->
                    val link = publication.publication.readingOrder.single()
                    withReader(book) { activity, navigator ->
                        val engine = activity.paginationEngine
                        startUncached(engine)
                        val mapped = awaitFinished(engine, 45_000)
                        assertTrue("Late-font map did not complete: ${mapped.status}", mapped.total != null)
                        assertEquals(1, mapped.counts.size)
                        expectedWorkerCount = mapped.counts.single()

                        val fontData = app.assets.open("reader-fonts/atkinsonhyperlegible/regular.ttf")
                            .use { android.util.Base64.encodeToString(it.readBytes(), android.util.Base64.NO_WRAP) }
                        delay(1_200)
                        val fontLoaded = withContext(Dispatchers.Main.immediate) {
                            navigator.evaluateJavascript("(function(){var face=new FontFace('KanaLateAsset','url(data:font/ttf;base64,$fontData)');document.fonts.add(face);document.body.style.setProperty('font-family','KanaLateAsset','important');document.body.style.setProperty('font-size','64px','important');face.load();return true;})()")
                        }
                        assertEquals("true", fontLoaded)
                        withTimeout(10_000) {
                            while (true) {
                                val ready = withContext(Dispatchers.Main.immediate) {
                                    navigator.evaluateJavascript("document.fonts.check('64px KanaLateAsset') && getComputedStyle(document.body).fontFamily.includes('KanaLateAsset')")
                                }
                                if (ready == "true") break
                                delay(50)
                            }
                        }
                        Log.i(Tag, "delayed font loaded family=KanaLateAsset workerCount=$expectedWorkerCount")

                        var visibleCount: Int? = null
                        main {
                            engine.onNativePage = { _, count, locator ->
                                if (locator.href.removeFragment().isEquivalent(link.url().removeFragment())) visibleCount = count
                            }
                            check(navigator.go(link, false))
                        }
                        val count = waitFor(15_000) { visibleCount }
                        val checked = waitFor(15_000) {
                            engine.snapshot()?.takeIf { 0 in it.mismatches || it.total == null }
                        }
                        main { engine.onNativePage = null }
                        Log.i(Tag, "delayed font parity worker=$expectedWorkerCount visible=$count " +
                            "matched=${0 in checked.matched} mismatch=${checked.mismatches[0]} total=${checked.total}")
                        if (count != expectedWorkerCount) {
                            invalidatedForMismatch = true
                            assertTrue("A late font page-count mismatch was not reported", 0 in checked.mismatches)
                            assertEquals("A stale font map remained publishable", null, checked.total)
                        } else {
                            assertTrue("Matching delayed-font count was not retained", 0 in checked.matched)
                        }
                    }
                }

                if (invalidatedForMismatch) {
                    withReader(book, automatic = true) { activity, _ ->
                        val retry = awaitFinished(activity.paginationEngine, 45_000)
                        assertEquals("A stale font measurement survived invalidation", 0, retry.resumedResources)
                    }
                }
            }
        }
    }

    @Test
    fun staleNativeSnapshotIsRejectedAfterNavigation() = runBlocking {
        withBook("bench") { book ->
            app.library.openBook(book.bookId).use { publication ->
                val links = publication.publication.readingOrder
                withReader(book) { _, navigator ->
                    val pending = withContext(Dispatchers.Main.immediate) {
                        val href = navigator.currentLocator.value.href.removeFragment()
                        val destination = links.first { !it.url().removeFragment().isEquivalent(href) }
                        val packageBase = checkNotNull(org.readium.r2.shared.util.AbsoluteUrl("https://readium_package/"))
                        val servedHref = checkNotNull(publication.publication.baseUrl?.resolve(href) ?: packageBase.resolve(href))
                        val view = waitFor(5_000) {
                            navigator.publicationView.webViews().firstOrNull {
                                it.url?.let { url -> org.readium.r2.shared.util.Url(url)?.removeFragment()?.isEquivalent(servedHref) } == true
                            }
                        }
                        checkNotNull(view) { "First resource WebView is not attached" }
                        val request = async { navigator.readNativePaginationSnapshot(href, view) }
                        check(navigator.go(destination, false))
                        request
                    }
                    assertEquals("A snapshot from the previous resource survived navigation", null,
                        withTimeout(5_000) { pending.await() })
                }
            }
        }
    }

    @Test
    fun requiredAssetFailureDoesNotPublishOrResumeCachePrefix() = runBlocking {
        preservingPreferences {
            app.readerAppearance.updateLayout { defaults }
            val missingAssetContent = """
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Required asset failure</title></head>
                <body><img src="required-but-missing.png" alt="required fixture image" width="1200" height="900"/>
                <p>This document must not receive a complete page map when its required image fails.</p></body></html>
            """.trimIndent()
            withGeneratedBook("required-asset-failure", missingAssetContent) { book ->
                repeat(2) { attempt ->
                    withReader(book, automatic = true) { activity, _ ->
                        val result = awaitFinished(activity.paginationEngine, 45_000)
                        Log.i(Tag, "required asset attempt=${attempt + 1} status=${result.status} " +
                            "total=${result.total} counts=${result.counts} resumed=${result.resumedResources}")
                        assertTrue("Required missing asset did not fail qualification: ${result.status}",
                            result.status.startsWith("Failed:"))
                        assertEquals("Failed map exposed a full-book total", null, result.total)
                        assertTrue("Failed resource contributed a cached count", result.counts.isEmpty())
                        assertEquals("Failed resource was resumed from cache", 0, result.resumedResources)
                    }
                }
            }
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
                    fun workerFragments() = activity.supportFragmentManager.fragments.filter { it.tag == WorkerTag }
                    val workers = waitFor {
                        workerFragments().takeIf { it.size == PaginationWorkerPolicy.workerCount(app) }
                    }
                    waitFor { engine.snapshot()?.takeIf { it.running } }

                    app.readerAppearance.updateLayout {
                        it.copy(customLineHeight = 180, customParagraphSpacing = 75)
                    }
                    delay(350)
                    assertEquals("Inactive retained values restarted pagination", workers,
                        main { workerFragments() })
                    assertTrue("Worker stopped after changing inactive values", main { engine.snapshot()?.running == true })

                    app.readerAppearance.updateLayout { it.copy(fontSize = 145) }
                    val restarted = waitFor {
                        val replacement = workerFragments()
                        engine.snapshot()?.takeIf { it.running && it.resumedResources == 0 }?.let {
                            replacement.takeIf { current ->
                                current.size == workers.size && current.isNotEmpty() && current.none(workers::contains)
                            }
                        }
                    }
                    assertTrue("Effective font size did not restart all pagination workers", restarted.none(workers::contains))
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
        val args = InstrumentationRegistry.getArguments()
        val policy = args.getString("paginationPolicy")?.let(PaginationEngine.MeasurementPolicy::valueOf)
            ?: PaginationEngine.MeasurementPolicy.Optimized
        val preference = app.paginationWorkerSettings.preference.value ?: PaginationWorkerPreference.Automatic
        val workers = args.getString("paginationWorkers")?.toInt()
            ?: PaginationWorkerPolicy.workerCount(app, preference)
        val partitionedWorkerReadingOrder = workers == 2
        waitFor {
            true.takeIf {
                experiment.start(
                    useCache = false,
                    policy = policy,
                    workerCount = workers,
                    partitionedWorkerReadingOrder = partitionedWorkerReadingOrder,
                )
            }
        }
    }

    private suspend fun <T : Any> waitFor(timeout: Long = 15_000, read: () -> T?): T = withTimeout(timeout) {
        var result = main(read)
        while (result == null) {
            delay(25)
            result = main(read)
        }
        checkNotNull(result)
    }

    private fun View.webViews(): Sequence<WebView> = when (this) {
        is WebView -> sequenceOf(this)
        is ViewGroup -> (0 until childCount).asSequence().flatMap { getChildAt(it).webViews() }
        else -> emptySequence()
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
            main { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val monitor = ForegroundConditionMonitor(activity)
            activeConditionMonitor = monitor
            coroutineScope {
                val monitorJob = launch(Dispatchers.Default) {
                    while (isActive) {
                        monitor.sample()
                        delay(1_000)
                    }
                }
                try {
                    monitor.sample("reader-ready")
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
                    monitor.sample("reader-exit")
                    monitorJob.cancelAndJoin()
                    activeConditionMonitor = null
                }
            }
        } finally {
            close(activity)
        }
    }

    private suspend fun close(activity: ReaderActivity) {
        main { if (!activity.isDestroyed && !activity.isFinishing) activity.finish() }
        waitFor { true.takeIf { activity.isDestroyed } }
    }

    private suspend fun withBook(fixture: String, block: suspend (Book) -> Unit) {
        val name = "$fixture.epub"
        check(name in instrumentation.context.assets.list("pagination-validation").orEmpty()) {
            "Instrumentation APK is missing pagination-validation/$name"
        }
        val asset = "pagination-validation/$name"
        val source = "pagination-validation-${UUID.randomUUID()}-$fixture.epub"
        check(app.library.importBook(source) { instrumentation.context.assets.open(asset) } == ImportResult.Added) {
            "Import requires a unique fixture digest. Remove an interrupted validation import or stage a distinct copy."
        }
        try {
            val book = withTimeout(10_000) {
                app.library.library.first { entries -> entries.any { it.book.sourceName == source } }
                    .single { it.book.sourceName == source }.book
            }
            block(book)
        } finally {
            val importedBook = withTimeoutOrNull(10_000) {
                app.library.library.first { entries -> entries.any { it.book.sourceName == source } }
                    .singleOrNull { it.book.sourceName == source }?.book
            }
            importedBook?.let { app.library.deleteBook(it.bookId) }
        }
    }

    private suspend fun withGeneratedBook(title: String, chapter: String, block: suspend (Book) -> Unit) {
        val bytes = generatedEpub(title, chapter)
        val source = "pagination-validation-${UUID.randomUUID()}-$title.epub"
        check(app.library.importBook(source) { bytes.inputStream() } == ImportResult.Added) {
            "Could not import generated qualification EPUB: $title"
        }
        try {
            val book = withTimeout(10_000) {
                app.library.library.first { entries -> entries.any { it.book.sourceName == source } }
                    .single { it.book.sourceName == source }.book
            }
            block(book)
        } finally {
            val importedBook = withTimeoutOrNull(10_000) {
                app.library.library.first { entries -> entries.any { it.book.sourceName == source } }
                    .singleOrNull { it.book.sourceName == source }?.book
            }
            importedBook?.let { app.library.deleteBook(it.bookId) }
        }
    }

    private fun generatedEpub(title: String, chapter: String): ByteArray {
        val escapedTitle = title.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            val mimetype = "application/epub+zip".toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(mimetype) }
            zip.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimetype.size.toLong()
                compressedSize = mimetype.size.toLong()
                this.crc = crc.value
            })
            zip.write(mimetype)
            zip.closeEntry()

            fun entry(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            entry("META-INF/container.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="EPUB/book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent())
            entry("EPUB/book.opf", """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="book">urn:kana:qualification:$escapedTitle</dc:identifier>
                    <dc:title>$escapedTitle</dc:title><dc:language>en</dc:language>
                    <meta property="dcterms:modified">2026-12-14T00:00:00Z</meta>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="content" href="content.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="content"/></spine>
                </package>
            """.trimIndent())
            entry("EPUB/nav.xhtml", """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                  <head><title>$escapedTitle</title></head><body><nav epub:type="toc"><ol>
                    <li><a href="content.xhtml">$escapedTitle</a></li>
                  </ol></nav></body>
                </html>
            """.trimIndent())
            entry("EPUB/content.xhtml", chapter)
        }
        return bytes.toByteArray()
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

    private data class ConditionSample(
        val elapsedMs: Long,
        val elapsedRealtimeMs: Long,
        val screenInteractive: Boolean,
        val displayOn: Boolean,
        val unlocked: Boolean,
        val readerResumed: Boolean,
        val readerVisible: Boolean,
        val windowFocused: Boolean,
        val keepScreenOn: Boolean,
        val reasons: List<String>,
    )

    private inner class ForegroundConditionMonitor(private val activity: ReaderActivity) {
        private val power = activity.getSystemService(PowerManager::class.java)
        private val keyguard = activity.getSystemService(KeyguardManager::class.java)
        private val startedAt = SystemClock.elapsedRealtime()
        private val lock = Any()
        private val samples = mutableListOf<ConditionSample>()
        private var lastLogAt = 0L

        suspend fun sample(label: String? = null): ConditionSample {
            val sample = withContext(Dispatchers.Main.immediate) {
                val decor = activity.window.decorView
                val resumed = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).any { it === activity }
                val interactive = power.isInteractive
                val displayOn = activity.getSystemService(DisplayManager::class.java)
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY)?.state?.let { it != android.view.Display.STATE_OFF } == true
                val unlocked = !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
                val visible = decor.isShown && decor.windowVisibility == View.VISIBLE && !activity.isDestroyed
                val focused = activity.hasWindowFocus()
                val keepAwake = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
                val reasons = buildList {
                    if (!interactive || !displayOn) add("display-not-awake")
                    if (!unlocked) add("device-locked")
                    if (!resumed) add("reader-not-resumed")
                    if (!visible) add("reader-not-visible")
                    if (!focused) add("reader-window-not-focused")
                    if (!keepAwake) add("keep-screen-on-flag-missing")
                    if (activity.isFinishing || activity.isDestroyed) add("reader-finishing")
                }
                val sampledAt = SystemClock.elapsedRealtime()
                ConditionSample(sampledAt - startedAt, sampledAt, interactive, displayOn, unlocked,
                    resumed, visible, focused, keepAwake, reasons)
            }
            synchronized(lock) { samples += sample }
            val shouldLog = synchronized(lock) {
                if (label != null || sample.elapsedMs - lastLogAt >= 5_000) {
                    lastLogAt = sample.elapsedMs
                    true
                } else false
            }
            if (shouldLog) {
                Log.i(Tag, "device condition phase=${label ?: "periodic"} elapsedMs=${sample.elapsedMs} " +
                    "interactive=${sample.screenInteractive} displayOn=${sample.displayOn} unlocked=${sample.unlocked} " +
                    "readerResumed=${sample.readerResumed} readerVisible=${sample.readerVisible} " +
                    "windowFocused=${sample.windowFocused} keepScreenOn=${sample.keepScreenOn} " +
                    "valid=${sample.reasons.isEmpty()} invalid=${sample.reasons}")
            }
            return sample
        }

        fun invalidBetween(startMs: Long, endMs: Long): List<String> = synchronized(lock) {
            samples.asSequence().filter { it.elapsedRealtimeMs in startMs..endMs }
                .flatMap { it.reasons.asSequence() }.distinct().toList()
        }

        fun validBetween(startMs: Long, endMs: Long): Boolean = invalidBetween(startMs, endMs).isEmpty()
    }

    private data class Case(val fixture: String, val layout: ReaderLayout, val fullscreen: Boolean, val repeats: Int = 1, val landscape: Boolean = false)
    private data class NativePage(val index: Int, val locator: Locator, val timestamp: Long)
    private data class Trial(
        val latency: List<Long>, val frames: List<Long>, val missed: Int, val drops: Int, val measured: Int,
        val valid: Boolean = true, val invalidReasons: List<String> = emptyList(),
    )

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

    private fun percentile(values: List<Long>, fraction: Double): Double? {
        val sorted = values.sorted()
        return sorted.getOrNull(ceil(sorted.size * fraction).toInt() - 1)?.toDouble()
    }

    private fun missRate(trial: Trial): Double? = trial.frames.takeIf { it.isNotEmpty() }
        ?.let { trial.missed * 100.0 / it.size }

    private fun pooledMissRate(runs: List<Trial>): Double {
        val frames = runs.sumOf { it.frames.size }
        return if (frames == 0) Double.NaN else runs.sumOf(Trial::missed) * 100.0 / frames
    }

    private fun regressionPct(baseline: List<Long>, candidate: List<Long>): Double {
        val baseP95 = percentile(baseline, .95) ?: return Double.NaN
        val candidateP95 = percentile(candidate, .95) ?: return Double.NaN
        return (candidateP95 - baseP95) * 100.0 / baseP95
    }

    private fun summary(runs: List<Trial>): String {
        val valid = runs.filter(Trial::valid)
        val latency = valid.flatMap(Trial::latency)
        val frames = valid.flatMap(Trial::frames)
        return "trials=${runs.size} validTrials=${valid.size} invalidTrials=${runs.size - valid.size} " +
            "turns=${latency.size} turnP50Ms=${percentile(latency, .50)} " +
            "turnP95Ms=${percentile(latency, .95)} turnP99Ms=${percentile(latency, .99)} " +
            "frames=${frames.size} frameP95Ms=${percentile(frames, .95)?.div(1_000_000.0)} " +
            "framesOver50Ms=${frames.count { it >= 50_000_000 }} " +
            "missed=${valid.sumOf(Trial::missed)} missedRatePct=${pooledMissRate(valid)} " +
            "reportDrops=${valid.sumOf(Trial::drops)} measured=${valid.sumOf(Trial::measured)} " +
            "invalidReasons=${runs.filterNot(Trial::valid).flatMap(Trial::invalidReasons).distinct()}"
    }

    private companion object {
        const val Tag = "KanaValidation"
        const val WorkerTag = PaginationEngine.WorkerTag
    }
}
