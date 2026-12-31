package com.artemis.ebookreader.feature.reader

import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.JavascriptInterface
import android.widget.FrameLayout
import androidx.core.view.children
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.commitNow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import com.artemis.ebookreader.BuildConfig
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.library.PaginationCacheDao
import com.artemis.ebookreader.data.library.decodePageCounts
import com.artemis.ebookreader.data.preferences.PaginationWorkerPreference
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.json.JSONException
import org.json.JSONObject
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.epub.EpubSettings
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.navigator.preferences.ReadingProgression
import org.readium.r2.navigator.HyperlinkNavigator
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.util.AbsoluteUrl
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.data.ReadError
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.floor
import kotlin.math.roundToInt

@OptIn(ExperimentalReadiumApi::class)
internal class PaginationEngine(private val activity: ReaderActivity) {
    private data class Binding(
        val reader: EpubNavigatorFragment,
        val viewport: View,
        val preferences: () -> EpubPreferences,
        val configuration: () -> EpubNavigatorFragment.Configuration,
        val canStart: () -> Boolean,
        val open: suspend () -> Publication,
        val publication: Publication,
        val assetDigest: String,
        val cache: PaginationCacheDao,
        val fullscreen: () -> Boolean,
    )

    private data class Page(val index: Int, val count: Int, val locator: Locator)
    private data class Callback(val sequence: Long, val page: Page)
    private data class Viewport(val width: Int, val height: Int, val padding: List<Int>, val density: Int, val fontScale: Float)
    private data class WebViewport(val width: Int, val height: Int, val zoom: Int, val cssWidth: Int, val cssHeight: Int, val dpr: Double)
    private data class Layout(val viewport: Viewport, val preferences: EpubPreferences, val settings: EpubSettings)
    private data class Sample(
        val view: WebView,
        val viewport: WebViewport,
        val geometry: String,
        val revision: Long,
        val quietMs: Double,
        val pending: Int,
        val failed: Int,
        val attempt: String?,
    )
    private data class Measurement(val count: Int, val viewport: WebViewport? = null)
    private data class Observation(val page: Page, val viewport: WebViewport)
    private data class ResourceGeometry(val page: Page, val sample: Sample, val url: AbsoluteUrl)

    private class Worker(val navigator: EpubNavigatorFragment, val baseUrl: AbsoluteUrl, val events: WorkerEvents)
    private class WorkerEvents : EpubNavigatorFragment.PaginationListener, EpubNavigatorFragment.Listener {
        data class Readiness(val attempt: String, val resource: Url, val payload: String)
        val readiness = Channel<Readiness>(Channel.CONFLATED)
        @Volatile var readinessAttempt: String? = null
        var evaluations = 0
        var resources = 0
        var readinessMs = 0L
        var snapshotMs = 0L
        var snapshotRequests = 0
        var refreshes = 0
        var measurementMs = 0L

        fun bridge(link: Link): Any = object {
            @JavascriptInterface
            fun ready(attempt: String, payload: String) {
                if (attempt == readinessAttempt && payload.length <= 4096) {
                    readiness.trySend(Readiness(attempt, link.url().removeFragment(), payload))
                }
            }
        }
        val callbacks = MutableStateFlow<Callback?>(null)
        var sequence = 0L
        var failed: Url? = null

        override fun onPageChanged(pageIndex: Int, totalPages: Int, locator: Locator) {
            callbacks.value = Callback(++sequence, Page(pageIndex, totalPages, locator))
        }

        override fun shouldFollowInternalLink(link: Link, context: HyperlinkNavigator.LinkContext?) = false
        override fun onExternalLinkActivated(url: AbsoluteUrl) = Unit
        override fun onResourceLoadFailed(href: Url, error: ReadError) { failed = href }
    }

    internal enum class MeasurementPolicy(
        val quietMs: Int, val pollMs: Long, val reuseCount: Boolean, val eventDriven: Boolean = false,
        val nativeSnapshot: Boolean = false,
    ) {
        Baseline(300, 120, false),
        FasterReadiness(150, 50, false),
        NoRefresh(300, 120, true),
        Optimized(150, 50, true),
        EventRefresh(150, 50, false, eventDriven = true),
        EventSnapshot(150, 50, false, eventDriven = true, nativeSnapshot = true),
    }

    private class Run(
        val layout: Layout,
        val workerPreferences: EpubPreferences,
        val useCache: Boolean,
        val fullscreen: Boolean,
        val policy: MeasurementPolicy,
        val workerCount: Int,
        val partitionedWorkerReadingOrder: Boolean,
    ) {
        val started = now()
        var elapsed: Long? = null
        var status = "Opening independent publication"
        var resources: List<Url> = emptyList()
        var indices: Map<Url, Int> = emptyMap()
        val measurements = mutableListOf<Measurement>()
        val visible = mutableMapOf<Int, Observation>()
        val compared = mutableSetOf<Int>()
        val mismatches = mutableMapOf<Int, String>()
        var cacheKey: String? = null
        var cachedPrefix = ""
        var resumedResources = 0
        var latest: Observation? = null
        var offsets: LongArray? = null
        var acceptingVisible = true
        var failed = false
        // This run already embodies the content digest and complete pagination inputs.
        val passageOrdinals = object : LruCache<PassagePageAnchor, Int>(512 * 1024) {
            override fun sizeOf(key: PassagePageAnchor, value: Int): Int {
                return 256 + 2 * (key.textLength + key.href.toString().length +
                    (key.range?.start?.cssSelector?.length ?: 0) + (key.range?.end?.cssSelector?.length ?: 0))
            }
        }
        // Pin the current window so long quotes cannot evict one another while
        // the dialog is still asking for them.
        val requestedOrdinals = mutableMapOf<PassagePageAnchor, Int>()
        fun passageOrdinal(anchor: PassagePageAnchor) = requestedOrdinals[anchor] ?: passageOrdinals.get(anchor)
        var passageMapMismatch = false
    }

    private var binding: Binding? = null
    private var run: Run? = null
    private var job: Job? = null
    private var visibleJob: Job? = null
    private val workerHosts = mutableMapOf<EpubNavigatorFragment, FrameLayout>()
    private var startJob: Job? = null
    private var lastPage: Page? = null
    private var lastNavigationAt = 0L
    private val admission = PaginationAdmission(::now)
    private var pendingTurn: Job? = null
    private var layoutListener: View.OnLayoutChangeListener? = null
    private var settingsJob: Job? = null
    private var passageJob: Job? = null
    @Volatile private var memoryPressureSignaled = false
    private val passageDemand = MutableStateFlow(emptyList<PassagePageAnchor>())
    private val passageRequests get() = passageDemand.value
    private val passagePages = MutableStateFlow<Map<PassagePageAnchor, Long>>(emptyMap())
    val savedPassagePages = passagePages.asStateFlow()

    fun bind(
        reader: EpubNavigatorFragment,
        viewport: View,
        preferences: () -> EpubPreferences,
        configuration: () -> EpubNavigatorFragment.Configuration,
        canStart: () -> Boolean,
        openPublication: suspend () -> Publication,
        publication: Publication,
        assetDigest: String,
        cache: PaginationCacheDao,
        fullscreen: () -> Boolean,
    ) {
        val source = Binding(reader, viewport, preferences, configuration, canStart, openPublication,
            publication, assetDigest, cache, fullscreen)
        binding = source
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val active = run
            if (active == null) {
                requestStart()
            } else if (active.layout.viewport != viewport.signature()) {
                publishPassagePages()
                // Cancellation can remove the worker's view from the viewport's parent.
                // Let that parent finish laying out its children before invalidating.
                viewport.post {
                    if (binding !== source) return@post
                    val current = run
                    if (current != null && current.layout.viewport != viewport.signature()) {
                        invalidate("Viewport changed")
                    }
                    requestStart()
                }
            }
        }
        layoutListener = listener
        viewport.addOnLayoutChangeListener(listener)
        settingsJob = activity.lifecycleScope.launch {
            reader.settings.collect {
                if (run?.let { active -> !sameInputs(source, active) } == true) {
                    invalidate("Effective settings changed")
                    requestStart()
                }
            }
        }
        requestStart()
    }

    internal data class Snapshot(
        val status: String,
        val running: Boolean,
        val counts: List<Int>,
        val matched: Set<Int>,
        val mismatches: Map<Int, String>,
        val total: Long?,
        val elapsedMs: Long?,
        val resumedResources: Int,
        val currentPage: Long?,
        val totalResources: Int?,
    )

    internal fun snapshot(): Snapshot? = run?.let {
        Snapshot(it.status, it.elapsed == null, it.measurements.map(Measurement::count),
            it.compared.toSet(), it.mismatches.toMap(), it.offsets?.last(), it.elapsed, it.resumedResources,
            currentPage(it), it.resources.size)
    }

    internal var onNativePage: ((Int, Int, Locator) -> Unit)? = null
    internal var automaticStartEnabled = true
    internal var onUpdate: (() -> Unit)? = null

    val progress: Double?
        get() = run?.takeIf { it.elapsed == null && it.acceptingVisible }?.let { active ->
            val total = active.resources.size
            if (total > 0 && active.measurements.size < total) active.measurements.size.toDouble() / total else null
        }

    fun bookPage(): Pair<Long, Long>? {
        val active = run ?: return null
        val page = currentPage(active) ?: return null
        return page to checkNotNull(active.offsets).last()
    }

    // A page callback can precede validation of the newly visible resource. Keep the
    // old footer only while the same completed pagination map is still usable.
    fun canRetainBookPage(): Boolean {
        val source = binding ?: return false
        val active = run ?: return false
        return active.offsets != null && !active.failed && matches(source, active)
    }

    fun requestStart() {
        if (BuildConfig.DEBUG && !automaticStartEnabled) return
        if (binding == null || startJob?.isActive == true) return
        startJob = activity.lifecycleScope.launch {
            yield()
            job?.join()
            (activity.application as EBookReaderApplication).paginationWorkerSettings.preference.first { it != null }
            val source = binding ?: return@launch
            val active = run
            if (active?.failed == true && sameInputs(source, active)) return@launch
            if (active?.offsets != null && canMeasure(source) && sameInputs(source, active)) {
                active.acceptingVisible = true
                lastPage?.let { validateVisible(source, active, it) }
                publishPassagePages()
                requestPassageResolution()
            } else if (active?.acceptingVisible != true || !sameInputs(source, active)) {
                start()
            }
        }
    }

    private fun canMeasure(source: Binding): Boolean =
        source.canStart() && !activity.isFinishing && !activity.supportFragmentManager.isStateSaved &&
            !source.reader.settings.value.scroll && !source.viewport.isLayoutRequested &&
            source.viewport.width > 0 && source.viewport.height > 0 &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    internal fun start(
        useCache: Boolean = true,
        policy: MeasurementPolicy = DefaultMeasurementPolicy,
        workerCount: Int = PaginationWorkerPolicy.workerCount(
            activity,
            (activity.application as EBookReaderApplication).paginationWorkerSettings.preference.value
                ?: PaginationWorkerPreference.Automatic,
        ),
        partitionedWorkerReadingOrder: Boolean = workerCount == 2,
    ): Boolean {
        require(!useCache || policy == DefaultMeasurementPolicy)
        require(workerCount in 1..2)
        require(!policy.nativeSnapshot || NativePaginationSnapshotAvailable) { "Build with -PreadiumSnapshot=true" }
        val selectedWorkerCount = if (workerCount == 2 && memoryPressurePresent()) 1 else workerCount
        val usePartitionedOrder = partitionedWorkerReadingOrder && selectedWorkerCount == 2
        require(!partitionedWorkerReadingOrder || workerCount == 2)
        if (BuildConfig.DEBUG) {
            Log.i(Tag, "start workers=$selectedWorkerCount partitioned=$usePartitionedOrder " +
                "policy=$policy automaticWorkers=${PaginationWorkerPolicy.workerCount(activity)}")
        }
        val source = binding ?: return false
        if (job?.isCompleted == false || !canMeasure(source)) return false
        visibleJob?.cancel()
        val previousPassageJob = passageJob
        previousPassageJob?.cancel()
        val preferences = source.preferences()
        val active = Run(
            source.layout(preferences), preferences, useCache, source.fullscreen(), policy, selectedWorkerCount,
            usePartitionedOrder,
        )
        memoryPressureSignaled = false
        run = active
        job = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            previousPassageJob?.join()
            measure(source, active)
        }
        publishPassagePages()
        job?.start()
        onUpdate?.invoke()
        return true
    }

    fun onNavigation() {
        lastNavigationAt = now()
    }

    fun onMemoryPressure() {
        memoryPressureSignaled = true
    }

    fun onForegroundTouch(active: Boolean) {
        if (NativePaginationSnapshotAvailable) admission.touch(active)
    }

    fun onForegroundLayout(active: Boolean) {
        if (NativePaginationSnapshotAvailable) admission.layout(active)
    }

    fun onForegroundTurn() {
        if (!NativePaginationSnapshotAvailable) return
        admission.rendering(true)
        pendingTurn?.cancel()
        pendingTurn = activity.lifecycleScope.launch {
            // Some accepted jumps target the current page and emit no fresh callback.
            delay(750)
            admission.rendering(false, updateSettleTime = false)
            pendingTurn = null
        }
    }

    fun onForegroundPaused() {
        if (!NativePaginationSnapshotAvailable) return
        pendingTurn?.cancel()
        pendingTurn = null
        admission.reset()
    }

    fun onPage(index: Int, count: Int, locator: Locator) {
        if (BuildConfig.DEBUG) onNativePage?.invoke(index, count, locator)
        val active = run
        if (count < 1 || index !in 0 until count) {
            lastPage = null
            visibleJob?.cancel()
            run?.latest = null
            return
        }
        val page = Page(index, count, locator)
        val previous = lastPage
        if (previous == null || previous.index != index ||
            !previous.locator.href.removeFragment().isEquivalent(locator.href.removeFragment())
        ) {
            onNavigation()
            if (NativePaginationSnapshotAvailable) admission.rendering(false)
        }
        if (pendingTurn != null) {
            pendingTurn?.cancel()
            pendingTurn = null
            admission.rendering(false)
        }
        lastPage = page
        val source = binding ?: return
        if (active == null) return requestStart()
        if (passageRequests.isNotEmpty()) publishPassagePages()
        if (canMeasure(source) && matches(source, active)) validateVisible(source, active, page)
    }

    private fun validateVisible(source: Binding, active: Run, page: Page) {
        if (active.measurements.isEmpty()) return
        val index = active.indexOf(page.locator.href)
        val resource = active.resources.getOrNull(index) ?: return
        val previous = active.latest
        if (previous != null && active.indexOf(previous.page.locator.href) == index && previous.page.count == page.count) {
            active.latest = previous.copy(page = page)
            return
        }
        active.latest = null
        active.visible.remove(index)
        visibleJob?.cancel()
        visibleJob = activity.lifecycleScope.launch {
            val sample = withTimeoutOrNull(2500) {
                val first = sample(source.reader, resource) ?: return@withTimeoutOrNull null
                val stable = settle(source.reader, resource)
                // A late reflow can invalidate the callback. Wait for a fresh callback in that case.
                stable.takeIf { first.pending == 0 && first.failed == 0 && sameGeometry(first, it) }
            } ?: return@launch
            if (!matches(source, active) || !canMeasure(source)) return@launch
            val observation = Observation(page, sample.viewport)
            active.latest = observation
            active.visible[index] = observation
            compare(source, active, index)
            requestPassageResolution()
            onUpdate?.invoke()
        }
    }

    fun invalidate(reason: String) {
        lastPage = null
        stop(reason)
        run?.offsets = null
        onUpdate?.invoke()
    }

    fun stop(reason: String) {
        startJob?.cancel()
        startJob = null
        visibleJob?.cancel()
        passageJob?.cancel()
        run?.let {
            it.acceptingVisible = false
            it.latest = null
        }
        job?.cancel(CancellationException(reason))
        publishPassagePages()
        onUpdate?.invoke()
    }

    fun beforeStateSave() {
        stop("Reader state saved")
        // Keep the temporary worker out of FragmentManager's saved state.
        detach()
    }

    fun close() {
        stop("Reader destroyed")
        layoutListener?.let { binding?.viewport?.removeOnLayoutChangeListener(it) }
        settingsJob?.cancel()
        binding = null
        passageDemand.value = emptyList()
        onUpdate = null
        onNativePage = null
        detach()
    }

    private suspend fun measure(source: Binding, active: Run) {
        try {
            val spine = source.publication.readingOrder
            active.resources = spine.map { it.url().removeFragment() }
            check(active.resources.isNotEmpty()) { "Empty reading order" }
            active.indices = active.resources.mapIndexed { i, href -> href.normalize() to i }.toMap()
            check(active.indices.size == spine.size) {
                "Repeated spine hrefs are ambiguous in Readium's public navigator"
            }
            loadCache(source, active)
            lastPage?.let { validateVisible(source, active, it) }
            onUpdate?.invoke()
            coroutineContext.ensureActive()
            check(matches(source, active)) { "Visible layout changed during cache lookup" }
            if (active.measurements.size == spine.size) {
                finishMap(active, "Cache hit")
                return
            }
            if (active.workerCount == 2 && spine.size - active.measurements.size >= 2) {
                try {
                    val first = active.measurements.size
                    withWorker(source, active, first, partitionedReadingOrder = active.partitionedWorkerReadingOrder) { left ->
                        withWorker(source, active, first + 1, partitionedReadingOrder = active.partitionedWorkerReadingOrder) { right ->
                            measureRemaining(source, active, spine, listOf(left, right))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    coroutineContext.ensureActive()
                    if (!matches(source, active) || active.measurements.size == spine.size) throw failure
                    active.passageOrdinals.evictAll()
                    active.requestedOrdinals.clear()
                    memoryPressureSignaled = false
                    val fallbackCount = PaginationWorkerPolicy.fallbackWorkerCountAfterFailure(active.workerCount)
                    if (BuildConfig.DEBUG) Log.w(Tag, "Retrying pagination with $fallbackCount worker", failure)
                    withWorker(source, active, active.measurements.size) { worker ->
                        measureRemaining(source, active, spine, listOf(worker))
                    }
                }
            } else {
                withWorker(source, active, active.measurements.size) { worker ->
                    measureRemaining(source, active, spine, listOf(worker))
                }
            }
        } catch (cancelled: CancellationException) {
            active.status = "Cancelled: ${cancelled.message}"
            throw cancelled
        } catch (failure: Exception) {
            active.acceptingVisible = false
            active.failed = true
            active.status = "Failed: ${failure.message}"
            if (BuildConfig.DEBUG) Log.w(Tag, active.status, failure)
        } finally {
            active.elapsed = now() - active.started
            if (run === active) {
                publishPassagePages()
                requestPassageResolution()
                onUpdate?.invoke()
            }
        }
    }

    private suspend fun measureRemaining(
        source: Binding, active: Run, spine: List<Link>, workers: List<Worker>,
    ) = coroutineScope {
        for (batch in (active.measurements.size until spine.size).chunked(workers.size)) {
            check(workers.size == 1 || !memoryPressurePresent()) { "Memory pressure requires single-worker pagination" }
            awaitReaderIdle(active)
            val pending = batch.mapIndexed { slot, index ->
                async { measureIndex(source, active, spine, workers[slot], index) }
            }
            active.status = "Measuring"
            for ((slot, index) in batch.withIndex()) {
                val rendered = pending[slot].await()
                check(matches(source, active, workers[slot].navigator))
                check(workers[slot].events.failed == null)
                check(workers.size == 1 || !memoryPressurePresent()) { "Memory pressure requires single-worker pagination" }
                acceptIndex(source, active, index, rendered)
            }
        }
        check(workers.all { it.events.failed == null })
        finishMeasurements(source, active)
    }

    private suspend fun measureIndex(
        source: Binding, active: Run, spine: List<Link>, worker: Worker, index: Int,
    ): ResourceGeometry {
        check(matches(source, active, worker.navigator))
        val rendered = measureResource(worker, spine[index], active.resources[index], 15_000, active.policy)
        val anchors = pendingPassages(active, index)
        if (anchors.isNotEmpty()) {
            try {
                withTimeoutOrNull(250) { resolvePassageBatch(source, active, worker, rendered, anchors) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (BuildConfig.DEBUG) Log.w(Tag, "Could not check saved passages during pagination", failure)
            }
        }
        check(matches(source, active, worker.navigator))
        check(worker.events.failed == null)
        return rendered
    }

    private suspend fun acceptIndex(source: Binding, active: Run, index: Int, rendered: ResourceGeometry) {
        coroutineContext.ensureActive()
        check(matches(source, active) && index == active.measurements.size)
        active.measurements += Measurement(rendered.page.count, rendered.sample.viewport)
        if (active.measurements.size == 1) lastPage?.let { validateVisible(source, active, it) }
        compare(source, active, index)
        coroutineContext.ensureActive()
        if (index < active.resources.lastIndex) savePrefix(source, active, rendered.page.count)
        onUpdate?.invoke()
    }

    private suspend fun finishMeasurements(source: Binding, active: Run) {
        check(matches(source, active))
        savePrefix(source, active, active.measurements.last().count)
        coroutineContext.ensureActive()
        check(matches(source, active))
        finishMap(active, "Worker complete")
    }

    private suspend fun withWorker(
        source: Binding, active: Run, first: Int, slot: Int = 0,
        partitionedReadingOrder: Boolean = false,
        block: suspend (Worker) -> Unit,
    ) {
        awaitReaderIdle(active)
        check(matches(source, active)) { "Visible layout changed before opening worker publication" }
        val publication = source.open()
        var attached: EpubNavigatorFragment? = null
        val events = WorkerEvents()
        try {
            check(publication.readingOrder.map { it.url().removeFragment() } == active.resources) {
                "Worker reading order differs from the visible publication"
            }
            val initial = source.publication.readingOrder[first]
            val partitionBase = first - slot
            val factory = EpubNavigatorFactory(publication).createFragmentFactory(
                initialLocator = publication.locatorFromLink(initial),
                readingOrder = if (partitionedReadingOrder) {
                    publication.readingOrder.filterIndexed { index, _ ->
                        index >= partitionBase && (index - partitionBase) % 2 == slot
                    }
                } else null,
                initialPreferences = active.workerPreferences,
                configuration = source.configuration().apply {
                    if (active.policy.eventDriven) {
                        registerJavascriptInterface("KanaPaginationReady", events::bridge)
                    }
                },
                listener = events,
                paginationListener = events,
            )
            val navigator = factory.instantiate(activity.classLoader, EpubNavigatorFragment::class.java.name) as EpubNavigatorFragment
            awaitReaderIdle(active)
            check(matches(source, active)) { "Visible layout changed before attaching worker" }
            attached = navigator
            attach(source, navigator)
            block(Worker(navigator, publication.baseUrl ?: PackageBase, events))
        } finally {
            if (BuildConfig.DEBUG && events.resources > 0) {
                Log.i(Tag, "policy=${active.policy} resources=${events.resources} " +
                    "evaluations=${events.evaluations} readinessMs=${events.readinessMs} " +
                    "snapshotMs=${events.snapshotMs} snapshots=${events.snapshotRequests} refreshes=${events.refreshes}")
            }
            events.readiness.close()
            try {
                attached?.let(::detach)
            } finally {
                publication.close()
            }
        }
    }

private suspend fun measureResource(
        worker: Worker, link: Link, href: Url, timeout: Long,
        policy: MeasurementPolicy = MeasurementPolicy.Baseline,
    ): ResourceGeometry {
        val navigator = worker.navigator
        val events = worker.events
        val served = worker.baseUrl.resolve(href)
        suspend fun readSample(): Sample? {
            events.evaluations++
            return sample(navigator, served)
        }
        var stage = "waiting for the initial callback"
        val result = withTimeoutOrNull(timeout) {
            val beforeGo = events.sequence
            check(navigator.go(link, animated = false)) { "Readium rejected resource" }
            val initialCallback = events.callbacks.awaitCallback(beforeGo, href)
            val initialPage = initialCallback.page
            val initialSample = if (policy.reuseCount) readSample() else null
            while (true) {
                stage = "waiting for assets and layout to settle"
                val readyStarted = now()
                val stable = if (policy.eventDriven) awaitReadiness(worker, href, served, policy.quietMs)
                    else settle(navigator, served, strictAssets = true, policy = policy, read = ::readSample)
                events.readinessMs += now() - readyStarted
                if (policy.nativeSnapshot) {
                    stage = "waiting for a native pagination snapshot"
                    val snapshotStarted = now()
                    events.snapshotRequests++
                    val count = checkNotNull(navigator.readNativePaginationSnapshot(href, stable.view)) {
                        "Native pagination snapshot failed or was invalidated"
                    }
                    events.snapshotMs += now() - snapshotStarted
                    val after = readSample() ?: continue
                    if (!sameLayout(stable, after) || after.pending != 0 || after.failed != 0) continue
                    return@withTimeoutOrNull ResourceGeometry(
                        Page(count.first, count.second, initialPage.locator), after, served,
                    )
                }
                stage = "waiting for the WebView visual checkpoint"
                visualCheckpoint(stable.view)
                val painted = readSample() ?: continue
                if (!sameLayout(stable, painted) || painted.pending != 0 || painted.failed != 0) continue
                if (initialSample != null && initialSample.pending == 0 && initialSample.failed == 0 &&
                    sameLayout(initialSample, painted) && events.sequence == initialCallback.sequence &&
                    initialPage.index in 0 until initialPage.count
                ) {
                    return@withTimeoutOrNull ResourceGeometry(initialPage, painted, served)
                }
                stage = "refreshing the native page count"
                events.refreshes++
                val beforeRefresh = events.sequence
                check(navigator.go(link, animated = false)) { "Readium rejected count refresh" }
                val page = events.callbacks.awaitCallback(beforeRefresh, href).page
                val after = readSample() ?: continue
                if (!sameLayout(painted, after) || after.pending != 0 || after.failed != 0) continue
                check(page.index in 0 until page.count) { "Invalid native page index/count" }
                return@withTimeoutOrNull ResourceGeometry(page, after, served)
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        } ?: error("Resource $href timed out while $stage")
        check(events.failed == null) { "Readium reported a resource load failure: ${events.failed}" }
        events.resources++
        return result
    }

    private suspend fun awaitReadiness(worker: Worker, href: Url, served: Url, quietMs: Int): Sample {
        val attempt = java.util.UUID.randomUUID().toString()
        val events = worker.events
        events.readinessAttempt = attempt
        try {
            events.evaluations++
            val installed = worker.navigator.evaluateJavascript(
                "($LayoutProbe)(${JSONObject.quote(attempt)}, $quietMs) != null"
            )
            check(installed == "true") { "Could not install pagination readiness probe" }
            while (true) {
                val event = events.readiness.receive()
                if (event.attempt != attempt || !event.resource.isEquivalent(href)) continue
                val data = try { JSONObject(event.payload) } catch (_: JSONException) { continue }
                val detected = try { parseSample(worker.navigator, served, data) } catch (_: JSONException) { null }
                    ?: continue
                if (detected.attempt != attempt) continue
                check(detected.failed == 0) { "Document image or font failed to load" }
                if (detected.pending == 0 && detected.quietMs >= quietMs) return detected
            }
        } finally {
            events.readinessAttempt = null
        }
    }

    fun requestSavedPassagePages(anchors: List<PassagePageAnchor>) {
        passageDemand.value = anchors.asSequence().distinct().take(24).toList()
        run?.requestedOrdinals?.keys?.retainAll(passageRequests.toSet())
        publishPassagePages()
        if (passageRequests.isEmpty()) passageJob?.cancel()
        else requestPassageResolution()
    }

    private fun publishPassagePages() {
        val source = binding
        val active = run
        val offsets = active?.offsets
        passagePages.value = if (source == null || active == null || offsets == null ||
            active.passageMapMismatch || visibleCountMismatch(active) || !matches(source, active)
        ) emptyMap() else buildMap {
            for (anchor in passageRequests) {
                val slot = active.indexOf(anchor.href)
                val ordinal = active.passageOrdinal(anchor) ?: continue
                active.requestedOrdinals[anchor] = ordinal
                if (slot >= 0 && ordinal > 0) put(anchor, offsets[slot] + ordinal)
            }
        }
    }

    private fun visibleCountMismatch(active: Run): Boolean {
        val page = lastPage ?: return false
        val measured = active.measurements.getOrNull(active.indexOf(page.locator.href)) ?: return false
        return measured.count != page.count
    }

    private fun pendingPassages(active: Run, index: Int): List<PassagePageAnchor> = buildList {
        var characters = 0
        for (anchor in passageRequests) {
            if (active.indexOf(anchor.href) != index || active.passageOrdinal(anchor) != null) continue
            if (isNotEmpty() && characters + anchor.textLength > 64 * 1024) break
            characters += anchor.textLength
            add(anchor)
        }
    }

    private fun nextPassageResource(active: Run): Int? = passageRequests.firstNotNullOfOrNull { anchor ->
        active.indexOf(anchor.href).takeIf { it >= 0 && active.passageOrdinal(anchor) == null }
    }

    private fun requestPassageResolution() {
        val source = binding ?: return
        val active = run ?: return
        if (passageJob?.isCompleted == false || active.offsets == null || active.passageMapMismatch ||
            !matches(source, active) || nextPassageResource(active) == null
        ) return
        val counting = job
        val resolving = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            var retry = true
            try {
                counting?.join()
                val first = nextPassageResource(active) ?: return@launch
                if (!canMeasure(source) || !matches(source, active)) {
                    retry = false
                    return@launch
                }
                withWorker(source, active, first) { worker ->
                    var currentResource = -1
                    var rendered: ResourceGeometry? = null
                    while (matches(source, active, worker.navigator)) {
                        val index = nextPassageResource(active)
                        if (index == null) {
                            // Briefly reuse the loaded resource as another list window arrives.
                            val previous = passageRequests
                            withTimeoutOrNull(350) { passageDemand.first { it != previous } } ?: break
                            continue
                        }
                        awaitReaderIdle(active)
                        coroutineContext.ensureActive()
                        val anchors = pendingPassages(active, index)
                        if (anchors.isEmpty()) continue
                        if (index != currentResource || rendered == null) {
                            worker.events.failed = null
                            rendered = try {
                                measureResource(worker, source.publication.readingOrder[index], active.resources[index], 5_000)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                if (BuildConfig.DEBUG) Log.w(Tag, "Could not measure saved passages in resource $index", failure)
                                null
                            }
                            currentResource = index
                        }
                        val geometry = rendered
                        if (geometry != null && geometry.page.count != active.measurements[index].count) {
                            // A stale count can also affect the offsets of later resources.
                            active.passageMapMismatch = true
                            break
                        }
                        val measured = geometry != null && withTimeoutOrNull(800) {
                            resolvePassageBatch(source, active, worker, geometry, anchors)
                        } == true
                        if (!measured) {
                            anchors.forEach { rememberPassageOrdinal(active, it, 0) }
                            rendered = null
                        }
                        publishPassagePages()
                        yield()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                retry = false
                if (BuildConfig.DEBUG) Log.w(Tag, "Could not open saved passage renderer", failure)
            } finally {
                passageJob = null
                if (run === active) {
                    publishPassagePages()
                    if (retry) requestPassageResolution()
                }
            }
        }
        passageJob = resolving
        resolving.start()
    }

    private suspend fun resolvePassageBatch(
        source: Binding,
        active: Run,
        worker: Worker,
        geometry: ResourceGeometry,
        anchors: List<PassagePageAnchor>,
    ): Boolean {
        val before = geometry.sample
        val viewport = before.viewport
        val origin = before.view.scrollX
        val rtl = active.layout.settings.readingProgression == ReadingProgression.RTL
        // Readium's native page index uses this physical viewport and scroll origin.
        if (viewport.dpr <= 0 || (origin.toDouble() / viewport.width).roundToInt() != geometry.page.index) return false
        val glyphs = worker.navigator.passageGlyphPositions(geometry.url, anchors, viewport.width / viewport.dpr) ?: return false
        val after = sample(worker.navigator, geometry.url) ?: return false
        if (!sameLayout(before, after) || after.pending != 0 || after.failed != 0 || after.view.scrollX != origin ||
            !matches(source, active, worker.navigator)
        ) return false
        for ((anchor, glyph) in anchors.zip(glyphs)) {
            val physicalPage = glyph?.let { floor((origin + it * viewport.dpr) / viewport.width).toInt() }
            val ordinal = physicalPage?.takeIf { it in 0 until geometry.page.count }?.let {
                if (rtl) geometry.page.count - it else it + 1
            }
            rememberPassageOrdinal(active, anchor, ordinal ?: 0)
        }
        return true
    }

    private fun rememberPassageOrdinal(active: Run, anchor: PassagePageAnchor, ordinal: Int) {
        active.passageOrdinals.put(anchor, ordinal)
        if (anchor in passageRequests) active.requestedOrdinals[anchor] = ordinal
    }

    private suspend fun awaitReaderIdle(active: Run): Long {
        while (true) {
            val settledAt = maxOf(active.started, lastNavigationAt)
            val remaining = ReaderIdleWindow - (now() - settledAt)
            if (remaining <= 0) return settledAt
            delay(remaining)
        }
    }

    private fun memoryPressurePresent(): Boolean = memoryPressureSignaled ||
        PaginationWorkerPolicy.deviceRamInfo(activity)?.lowMemory == true

    private suspend fun loadCache(source: Binding, active: Run) {
        if (!active.useCache) return
        val renderer = WebViewCompat.getCurrentWebViewPackage(activity) ?: return
        val configuration = Configuration(activity.resources.configuration)
        val identity = PaginationCacheIdentity(
            protocolVersion = when (active.policy) {
                MeasurementPolicy.Baseline -> "pagination-v2"
                MeasurementPolicy.EventSnapshot -> "pagination-v4"
                else -> PaginationCacheProtocolVersion
            },
            buildFingerprint = Build.FINGERPRINT,
            rendererPackageName = renderer.packageName,
            rendererVersionName = renderer.versionName,
            rendererLastUpdateTime = renderer.lastUpdateTime,
            locales = configuration.locales.toLanguageTags(),
            locale = Locale.getDefault().toLanguageTag(),
            layoutDirection = configuration.layoutDirection,
            uiMode = configuration.uiMode.paginationUiMode(),
            fullscreen = active.fullscreen,
            layout = active.layout.toString(),
            normalizedResources = active.resources.map { it.normalize().toString() },
        )
        val key = withContext(Dispatchers.Default) { identity.key() }
        active.cacheKey = key
        // v1.2.0 (version code 6) stored maps with the application version in the key.
        // Probe that exact legacy key; the canonical identity still includes every current
        // pagination compatibility input and is always preferred.
        val legacyKey = identity.legacyKey(LegacyPaginationCacheApplicationVersionCode)
        val canonical = source.cache.read(source.assetDigest, key)
        val canonicalCounts = canonical?.let {
            withContext(Dispatchers.Default) { decodePageCounts(it, active.resources.size) }
        }
        if (canonical != null && canonicalCounts == null) source.cache.discard(source.assetDigest, key, canonical)
        val (storedKey, encoded, counts) = if (canonicalCounts != null) {
            Triple(key, checkNotNull(canonical), canonicalCounts)
        } else {
            val legacy = source.cache.read(source.assetDigest, legacyKey) ?: return
            val legacyCounts = withContext(Dispatchers.Default) {
                decodePageCounts(legacy, active.resources.size)
            }
            if (legacyCounts == null) {
                source.cache.discard(source.assetDigest, legacyKey, legacy)
                return
            }
            Triple(legacyKey, legacy, legacyCounts)
        }
        val reusablePrefix = checkNotNull(encoded)
        val reusableCounts = checkNotNull(counts)
        if (storedKey != key) {
            // Preserve maps produced by this app version before VERSION_CODE left the key.
            // The exact legacy fingerprint still includes protocol and every rendering input.
            source.cache.append(source.assetDigest, key, "", reusablePrefix)
        }
        active.cachedPrefix = reusablePrefix
        active.resumedResources = reusableCounts.size
        active.measurements.addAll(reusableCounts.map { Measurement(it) })
    }

    private suspend fun savePrefix(source: Binding, active: Run, count: Int) {
        val key = active.cacheKey ?: return
        val updated = active.cachedPrefix + "$count,"
        source.cache.append(source.assetDigest, key, active.cachedPrefix, updated)
        active.cachedPrefix = updated
    }

    private fun finishMap(active: Run, status: String) {
        active.offsets = LongArray(active.resources.size + 1).also { offsets ->
            active.measurements.forEachIndexed { i, result -> offsets[i + 1] = offsets[i] + result.count }
        }
        active.status = status
    }

    private fun attach(source: Binding, navigator: EpubNavigatorFragment) {
        val foreground = source.viewport
        val parent = foreground.parent as ViewGroup
        val container = FragmentContainerView(activity).apply {
            id = View.generateViewId()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            isFocusable = false
            // Keep the renderer attached and visible to WebView. The active reader covers it.
            setPadding(foreground.paddingLeft, foreground.paddingTop, foreground.paddingRight, foreground.paddingBottom)
        }
        val shield = object : FrameLayout(activity) {
            override fun dispatchTouchEvent(event: MotionEvent) = false
            override fun dispatchGenericMotionEvent(event: MotionEvent) = false
        }.apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            addView(container, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        parent.addView(shield, parent.indexOfChild(foreground), FrameLayout.LayoutParams(foreground.layoutParams))
        workerHosts[navigator] = shield
        activity.supportFragmentManager.commitNow { add(container.id, navigator, WorkerTag) }
    }

    private fun detach() = workerHosts.keys.toList().forEach(::detach)

    private fun detach(navigator: EpubNavigatorFragment) {
        val shield = workerHosts.remove(navigator) ?: return
        try {
            if (navigator.isAdded) {
                activity.supportFragmentManager.commitNow(allowStateLoss = true) { remove(navigator) }
            }
        } finally {
            (shield.parent as? ViewGroup)?.removeView(shield)
        }
    }

    private fun matches(source: Binding, active: Run, worker: EpubNavigatorFragment? = null): Boolean =
        run === active && active.acceptingVisible && sameInputs(source, active) &&
            (worker == null || worker.settings.value.paginationInputs() == active.layout.settings)

    private fun Binding.layout(preferences: EpubPreferences = this.preferences()) =
        Layout(viewport.signature(), preferences.paginationInputs(), reader.settings.value.paginationInputs())

    private fun sameInputs(source: Binding, active: Run): Boolean = source.layout() == active.layout

    private fun compare(source: Binding, active: Run, index: Int) {
        val worker = active.measurements.getOrNull(index) ?: return
        val visible = active.visible.remove(index) ?: return
        val difference = when {
            worker.viewport != null && worker.viewport != visible.viewport -> "viewport/zoom differs: ${worker.viewport} vs ${visible.viewport}"
            worker.count != visible.page.count -> "worker=${worker.count}, visible=${visible.page.count}"
            else -> null
        }
        if (difference == null) {
            if (BuildConfig.DEBUG) active.compared.add(index)
        } else {
            active.mismatches[index] = difference
            active.compared.remove(index)
            active.failed = true
            active.status = "Visible page count or viewport differs"
            invalidate(active.status)
            active.cacheKey?.let { key ->
                val measuring = job
                activity.lifecycleScope.launch {
                    // Let an in-flight prefix write finish before inspecting the persisted count.
                    measuring?.join()
                    val encoded = source.cache.read(source.assetDigest, key) ?: return@launch
                    val storedCount = withContext(Dispatchers.Default) {
                        decodePageCounts(encoded, active.resources.size)?.getOrNull(index)
                    }
                    if (storedCount != null && (storedCount != visible.page.count || encoded == active.cachedPrefix)) {
                        source.cache.discard(source.assetDigest, key, encoded)
                    }
                }
            }
        }
    }

    private fun currentPage(active: Run): Long? {
        val offsets = active.offsets ?: return null
        val source = binding ?: return null
        if (!matches(source, active)) return null
        // The native callback provides the actual page, and the completed map supplies
        // its offset. Visible geometry is still checked asynchronously by validateVisible.
        val page = lastPage ?: return null
        val pageIndex = page.index
        if (pageIndex < 0 || pageIndex >= page.count) return null
        val index = active.indexOf(page.locator.href)
        if (index < 0 || index >= offsets.size - 1) return null
        if (active.mismatches.isNotEmpty()) return null
        if (active.measurements[index].count != page.count) return null
        val ordinal = if (active.layout.settings.readingProgression == ReadingProgression.RTL) page.count - pageIndex else pageIndex + 1
        return offsets[index] + ordinal
    }

    private fun Run.indexOf(href: Url): Int = indices[href.removeFragment().normalize()] ?: -1

    private fun View.signature() = Viewport(
        width, height, listOf(paddingLeft, paddingTop, paddingRight, paddingBottom),
        resources.configuration.densityDpi, resources.configuration.fontScale,
    )

    private suspend fun MutableStateFlow<Callback?>.awaitCallback(sequence: Long, href: Url): Callback =
        checkNotNull(first { it != null && it.sequence > sequence && it.page.locator.href.removeFragment().isEquivalent(href) })

private suspend fun settle(
        reader: EpubNavigatorFragment, url: Url, strictAssets: Boolean = false,
        policy: MeasurementPolicy = MeasurementPolicy.Baseline,
        read: suspend () -> Sample? = { sample(reader, url) },
    ): Sample {
        var previous: Sample? = null
        while (true) {
            val current = read()
            if (strictAssets && current != null) check(current.failed == 0) { "Document image or font failed to load" }
            if (current != null && previous != null && sameLayout(previous, current) &&
                current.quietMs >= policy.quietMs && current.pending == 0 && current.failed == 0
            ) return current
            previous = current
            delay(policy.pollMs)
        }
    }

    private fun sameLayout(first: Sample, second: Sample): Boolean =
        first.attempt == second.attempt && first.revision == second.revision && sameGeometry(first, second)

    private fun sameGeometry(first: Sample, second: Sample): Boolean =
        first.view === second.view && first.viewport == second.viewport && first.geometry == second.geometry

    private suspend fun sample(reader: EpubNavigatorFragment, expected: Url): Sample? {
        val raw = reader.evaluateJavascript("($LayoutProbe)()") ?: return null
        if (!raw.startsWith("{")) return null
        return try {
            parseSample(reader, expected, JSONObject(raw))
        } catch (_: JSONException) {
            null
        }
    }

    private fun parseSample(reader: EpubNavigatorFragment, expected: Url, data: JSONObject): Sample? {
        val url = data.getString("url")
        val actual = Url(url)?.removeFragment() ?: return null
        val served = if (expected is AbsoluteUrl) expected else PackageBase.resolve(expected)
        if (!actual.isEquivalent(served)) return null
        val view = reader.publicationView.webViews().firstOrNull {
            it.url?.let { value -> Url(value)?.removeFragment()?.isEquivalent(actual) } == true
        } ?: return null
        val width = data.getInt("width")
        val height = data.getInt("height")
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0 || width <= 0 || height <= 0 ||
            data.getBoolean("scroll")
        ) return null
        return Sample(
            view, WebViewport(view.width, view.height, view.settings.textZoom, width, height, data.getDouble("dpr")),
            data.getString("geometry"), data.getLong("revision"), data.getDouble("quiet"),
            data.getInt("pending"), data.getInt("failed"),
            data.optString("attempt").takeIf(String::isNotEmpty),
        )
    }

    private fun View.webViews(): Sequence<WebView> = when (this) {
        is WebView -> sequenceOf(this)
        is ViewGroup -> children.flatMap { it.webViews() }
        else -> emptySequence()
    }

    private suspend fun visualCheckpoint(view: WebView) = suspendCancellableCoroutine { continuation ->
        view.postVisualStateCallback(now(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (continuation.isActive) continuation.resume(Unit)
            }
        })
    }

    companion object {
        internal const val WorkerTag = "pagination-worker"
        // Increment only when a rendering or measurement change can alter page counts for
        // identical remaining identity inputs (Readium/CSS/fonts/native count/probe semantics).
        private const val PaginationCacheProtocolVersion = "pagination-v3"
        // Keep release on the qualified policy until active-reading benchmarks pass.
        private val DefaultMeasurementPolicy = if (NativePaginationSnapshotAvailable) {
            MeasurementPolicy.EventSnapshot
        } else MeasurementPolicy.Optimized
        private const val ReaderIdleWindow = 850L
        private const val Tag = "KanaPagination"
        private val PackageBase = checkNotNull(AbsoluteUrl("https://readium_package/"))
        private fun now() = SystemClock.elapsedRealtime()

        private val LayoutProbe = """
            (attempt, quietMs) => {
                const root = document.documentElement, body = document.body;
                if (!body) return null;
                if (!window.__kanaPaginationProbe) {
                    const state = { changed: performance.now(), revision: 0 };
                    const mark = () => {
                        state.changed = performance.now();
                        state.revision++;
                        state.schedule?.();
                    };
                    const resize = new ResizeObserver(mark);
                    resize.observe(root);
                    resize.observe(body);
                    new MutationObserver(mark).observe(root, {
                        subtree: true, childList: true, characterData: true, attributes: true
                    });
                    document.addEventListener('load', mark, true);
                    document.addEventListener('error', mark, true);
                    window.addEventListener('load', mark);
                    if (document.fonts) {
                        document.fonts.addEventListener('loading', mark);
                        document.fonts.addEventListener('loadingdone', mark);
                        document.fonts.addEventListener('loadingerror', mark);
                    }
                    window.__kanaPaginationProbe = state;
                }
                const collect = () => {
                let pending = document.readyState === 'complete' ? 0 : 1;
                let failed = 0;
                if (document.fonts) {
                    if (document.fonts.status !== 'loaded') pending++;
                    for (const face of document.fonts) if (face.status === 'error') failed++;
                }
                for (const image of document.images) {
                    if (!image.currentSrc && !image.getAttribute('src') && !image.getAttribute('srcset')) continue;
                    if (!image.complete) pending++;
                    else if (image.naturalWidth === 0) failed++;
                }
                const css = getComputedStyle(root);
                const state = window.__kanaPaginationProbe;
                return {
                    url: location.href, width: innerWidth, height: innerHeight, dpr: devicePixelRatio,
                    scroll: root.getAttribute("style")?.includes("readium-scroll-on") === true,
                    pending, failed, revision: state.revision, attempt: state.attempt || "",
                    quiet: performance.now() - state.changed,
                    geometry: [root.scrollWidth, root.scrollHeight, body.scrollWidth, body.scrollHeight,
                        css.columnCount, css.columnWidth, css.columnGap, css.writingMode, css.direction,
                        css.fontFamily, css.fontSize, visualViewport?.scale].join('|')
                };
                };
                const state = window.__kanaPaginationProbe;
                if (attempt) {
                    state.attempt = attempt;
                    state.cancel?.();
                    let timer;
                    state.cancel = () => clearTimeout(timer);
                    state.schedule = () => {
                        clearTimeout(timer);
                        timer = setTimeout(() => {
                            const report = collect();
                            if (report.failed || (!report.pending && report.quiet >= quietMs)) {
                                state.schedule = null;
                                KanaPaginationReady.ready(attempt, JSON.stringify(report));
                            } else if (!report.pending) {
                                state.schedule();
                            }
                        }, Math.max(1, Math.ceil(quietMs - (performance.now() - state.changed))));
                    };
                    state.schedule();
                }
                return attempt ? true : collect();
            }
        """.trimIndent()
    }
}
