package com.artemis.ebookreader.feature.reader

import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.view.children
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.commitNow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import com.artemis.ebookreader.BuildConfig
import com.artemis.ebookreader.data.library.PaginationCacheDao
import com.artemis.ebookreader.data.library.decodePageCounts
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
    )
    private data class Measurement(val count: Int, val viewport: WebViewport? = null)
    private data class Observation(val page: Page, val viewport: WebViewport)

    private class Run(
        val layout: Layout,
        val workerPreferences: EpubPreferences,
        val useCache: Boolean,
        val fullscreen: Boolean,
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
    }

    private var binding: Binding? = null
    private var run: Run? = null
    private var job: Job? = null
    private var visibleJob: Job? = null
    private var host: FrameLayout? = null
    private var worker: EpubNavigatorFragment? = null
    private var startJob: Job? = null
    private var lastPage: Page? = null
    private var lastNavigationAt = 0L
    private var layoutListener: View.OnLayoutChangeListener? = null
    private var settingsJob: Job? = null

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
            val source = binding ?: return@launch
            val active = run
            if (active?.failed == true && sameInputs(source, active)) return@launch
            if (active?.offsets != null && canMeasure(source) && sameInputs(source, active)) {
                active.acceptingVisible = true
                lastPage?.let { validateVisible(source, active, it) }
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

    internal fun start(useCache: Boolean = true): Boolean {
        val source = binding ?: return false
        if (job?.isCompleted == false || !canMeasure(source)) return false
        visibleJob?.cancel()
        val preferences = source.preferences()
        val active = Run(source.layout(preferences), preferences, useCache, source.fullscreen())
        run = active
        job = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) { measure(source, active) }
        job?.start()
        onUpdate?.invoke()
        return true
    }

    fun onNavigation() {
        lastNavigationAt = now()
    }

    fun onPage(index: Int, count: Int, locator: Locator) {
        if (BuildConfig.DEBUG) onNativePage?.invoke(index, count, locator)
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
        }
        lastPage = page
        val source = binding ?: return
        val active = run ?: return requestStart()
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
        run?.let {
            it.acceptingVisible = false
            it.latest = null
        }
        job?.cancel(CancellationException(reason))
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
        onUpdate = null
        onNativePage = null
        detach()
    }

    private suspend fun measure(source: Binding, active: Run) {
        var publication: Publication? = null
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
            awaitReaderIdle(active)
            check(matches(source, active)) { "Visible layout changed before opening worker publication" }
            publication = source.open()
            check(publication.readingOrder.map { it.url().removeFragment() } == active.resources) {
                "Worker reading order differs from the visible publication"
            }
            check(matches(source, active)) { "Visible layout changed while opening publication" }
            val callbacks = MutableStateFlow<Callback?>(null)
            var sequence = 0L
            var failed: Url? = null
            val factory = EpubNavigatorFactory(publication).createFragmentFactory(
                initialLocator = publication.locatorFromLink(spine[active.measurements.size]),
                initialPreferences = active.workerPreferences,
                configuration = source.configuration(),
                listener = object : EpubNavigatorFragment.Listener {
                    override fun shouldFollowInternalLink(link: Link, context: HyperlinkNavigator.LinkContext?) = false
                    override fun onExternalLinkActivated(url: AbsoluteUrl) = Unit
                    override fun onResourceLoadFailed(href: Url, error: ReadError) { failed = href }
                },
                paginationListener = object : EpubNavigatorFragment.PaginationListener {
                    override fun onPageChanged(pageIndex: Int, totalPages: Int, locator: Locator) {
                        callbacks.value = Callback(++sequence, Page(pageIndex, totalPages, locator))
                    }
                },
            )
            val navigator = factory.instantiate(activity.classLoader, EpubNavigatorFragment::class.java.name) as EpubNavigatorFragment
            awaitReaderIdle(active)
            check(matches(source, active)) { "Visible layout changed before attaching worker" }
            attach(source, navigator)
            for (index in active.measurements.size until spine.size) {
                val link = spine[index]
                awaitReaderIdle(active)
                coroutineContext.ensureActive()
                check(matches(source, active, navigator)) {
                    "Effective layout changed or differs"
                }
                active.status = "Measuring"
                val href = active.resources[index]
                val served = (publication.baseUrl ?: PackageBase).resolve(href)
                var stage = "waiting for the initial callback"
                val result = withTimeoutOrNull(15_000) {
                    val beforeGo = sequence
                    check(navigator.go(link, animated = false)) { "Readium rejected resource" }
                    callbacks.awaitPage(beforeGo, href)
                    while (true) {
                        stage = "waiting for assets and layout to settle"
                        val stable = settle(navigator, served, strictAssets = true)
                        stage = "waiting for the WebView visual checkpoint"
                        visualCheckpoint(stable.view)
                        val painted = sample(navigator, served) ?: continue
                        if (!sameLayout(stable, painted) || painted.pending != 0 || painted.failed != 0) continue
                        stage = "refreshing the native page count"
                        val beforeRefresh = sequence
                        check(navigator.go(link, animated = false)) { "Readium rejected count refresh" }
                        val page = callbacks.awaitPage(beforeRefresh, href)
                        val after = sample(navigator, served) ?: continue
                        if (!sameLayout(painted, after) || after.pending != 0 || after.failed != 0) continue
                        check(page.index in 0 until page.count) { "Invalid native page index/count" }
                        return@withTimeoutOrNull Measurement(page.count, after.viewport)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("Unreachable")
                } ?: error("Resource ${index + 1} timed out while $stage")
                check(failed == null) { "Readium reported a resource load failure: $failed" }
                check(matches(source, active, navigator)) { "Layout changed before accepting count" }
                active.measurements += result
                if (active.measurements.size == 1) lastPage?.let { validateVisible(source, active, it) }
                compare(source, active, index)
                coroutineContext.ensureActive()
                if (index < spine.lastIndex) savePrefix(source, active, result.count)
                onUpdate?.invoke()
            }
            check(failed == null) { "Readium reported a resource load failure: $failed" }
            check(matches(source, active)) { "Visible layout changed before completing map" }
            savePrefix(source, active, active.measurements.last().count)
            check(matches(source, active, navigator)) { "Layout changed before publishing map" }
            finishMap(active, "Worker complete")
        } catch (cancelled: CancellationException) {
            active.status = "Cancelled: ${cancelled.message}"
            throw cancelled
        } catch (failure: Exception) {
            active.acceptingVisible = false
            active.failed = true
            active.status = "Failed: ${failure.message}"
            if (BuildConfig.DEBUG) Log.w(Tag, active.status, failure)
        } finally {
            try {
                detach()
            } finally {
                try {
                    publication?.close()
                } finally {
                    active.elapsed = now() - active.started
                    if (run === active) onUpdate?.invoke()
                }
            }
        }
    }

    private suspend fun awaitReaderIdle(active: Run) {
        while (true) {
            val remaining = ReaderIdleWindow - (now() - maxOf(active.started, lastNavigationAt))
            if (remaining <= 0) return
            delay(remaining)
        }
    }

    private suspend fun loadCache(source: Binding, active: Run) {
        if (!active.useCache) return
        val renderer = WebViewCompat.getCurrentWebViewPackage(activity) ?: return
        val configuration = Configuration(activity.resources.configuration)
        val identity = PaginationCacheIdentity(
            protocolVersion = PaginationCacheProtocolVersion,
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
        host = shield
        worker = navigator
        activity.supportFragmentManager.commitNow { add(container.id, navigator, WorkerTag) }
    }

    private fun detach() {
        val shield = host ?: return
        val navigator = worker
        try {
            if (navigator?.isAdded == true) {
                activity.supportFragmentManager.commitNow(allowStateLoss = true) { remove(navigator) }
            }
        } finally {
            worker = null
            (shield.parent as? ViewGroup)?.removeView(shield)
            host = null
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

    private suspend fun MutableStateFlow<Callback?>.awaitPage(sequence: Long, href: Url): Page =
        checkNotNull(first { it != null && it.sequence > sequence && it.page.locator.href.removeFragment().isEquivalent(href) }).page

    private suspend fun settle(reader: EpubNavigatorFragment, url: Url, strictAssets: Boolean = false): Sample {
        var previous: Sample? = null
        while (true) {
            val current = sample(reader, url)
            if (strictAssets && current != null) check(current.failed == 0) { "Document image or font failed to load" }
            if (current != null && previous != null && sameLayout(previous, current) &&
                current.quietMs >= 300 && current.pending == 0 && current.failed == 0
            ) return current
            previous = current
            delay(120)
        }
    }

    private fun sameLayout(first: Sample, second: Sample): Boolean =
        first.revision == second.revision && sameGeometry(first, second)

    private fun sameGeometry(first: Sample, second: Sample): Boolean =
        first.view === second.view && first.viewport == second.viewport && first.geometry == second.geometry

    private suspend fun sample(reader: EpubNavigatorFragment, expected: Url): Sample? {
        val raw = reader.evaluateJavascript(LayoutProbe) ?: return null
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
        private const val PaginationCacheProtocolVersion = "pagination-v2"
        private const val ReaderIdleWindow = 850L
        private const val Tag = "KanaPagination"
        private val PackageBase = checkNotNull(AbsoluteUrl("https://readium_package/"))
        private fun now() = SystemClock.elapsedRealtime()

        private val LayoutProbe = """
            (() => {
                const root = document.documentElement, body = document.body;
                if (!body) return null;
                if (!window.__kanaPaginationProbe) {
                    const state = { changed: performance.now(), revision: 0 };
                    const mark = () => { state.changed = performance.now(); state.revision++; };
                    const resize = new ResizeObserver(mark);
                    resize.observe(root);
                    resize.observe(body);
                    new MutationObserver(mark).observe(root, {
                        subtree: true, childList: true, characterData: true, attributes: true
                    });
                    document.addEventListener('load', mark, true);
                    document.addEventListener('error', mark, true);
                    if (document.fonts) {
                        document.fonts.addEventListener('loading', mark);
                        document.fonts.addEventListener('loadingdone', mark);
                        document.fonts.addEventListener('loadingerror', mark);
                    }
                    window.__kanaPaginationProbe = state;
                }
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
                    pending, failed, revision: state.revision,
                    quiet: performance.now() - state.changed,
                    geometry: [root.scrollWidth, root.scrollHeight, body.scrollWidth, body.scrollHeight,
                        css.columnCount, css.columnWidth, css.columnGap, css.writingMode, css.direction,
                        css.fontFamily, css.fontSize, visualViewport?.scale].join('|')
                };
            })()
        """.trimIndent()
    }
}
