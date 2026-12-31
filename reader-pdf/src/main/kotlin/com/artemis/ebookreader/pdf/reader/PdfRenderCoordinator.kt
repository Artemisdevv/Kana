package com.artemis.ebookreader.pdf.reader

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.CancellationSignal
import android.net.Uri
import android.provider.OpenableColumns
import android.util.LruCache
import com.artemis.ebookreader.pdf.isolation.RemotePdfSession
import com.artemis.ebookreader.pdf.isolation.HostPixels
import com.artemis.ebookreader.pdf.isolation.PixelPressure
import com.artemis.ebookreader.pdf.isolation.fitWidth
import com.artemis.ebookreader.pdf.PdfDocumentSession
import com.artemis.ebookreader.pdf.PdfPageSize
import com.artemis.ebookreader.pdf.PdfiumDocumentOpener
import java.util.IdentityHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** One PDFium worker, viewport-prioritized requests and a shared byte budget for pages and tiles. */
internal class PdfRenderCoordinator(context: Context, private val onParserLost: () -> Unit = {}) {
    data class OpenResult(val sizes: List<PdfPageSize>, val elapsedMs: Long, val title: String, val digest: String? = null)
    data class SearchUpdate(
        val page: Int,
        val matches: List<List<android.graphics.RectF>>,
        val matchCount: Int = matches.size,
        val completed: Boolean = false,
        val error: Throwable? = null,
        val elapsedMs: Long = 0L,
    )

    data class RenderRequest(
        val page: Int,
        val width: Int,
        val tileLeft: Int = -1,
        val tileTop: Int = -1,
        val tileWidth: Int = 0,
        val tileHeight: Int = 0,
    ) {
        val isTile get() = tileLeft >= 0 && tileTop >= 0 && tileWidth > 0 && tileHeight > 0
    }

    private val main = Handler(Looper.getMainLooper())
    private val appContext = context.applicationContext
    private val sequence = AtomicLong()
    private val memoryClass = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).memoryClass
    private val debuggable = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val cacheLimit = (memoryClass * 1024L * 1024 / 8).coerceIn(16L * 1024 * 1024, 64L * 1024 * 1024).toInt()
    private val bitmapPins = IdentityHashMap<Bitmap, Int>()
    private val pendingRecycle = java.util.Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
    private val cache = object : LruCache<RenderRequest, Bitmap>(cacheLimit) {
        override fun sizeOf(key: RenderRequest, value: Bitmap): Int = value.allocationByteCount
        override fun entryRemoved(evicted: Boolean, key: RenderRequest, oldValue: Bitmap, newValue: Bitmap?) {
            if (oldValue !== newValue) main.post { recycleIfUnpinned(oldValue) }
        }
    }
    private var worker = newWorker()
    private val retired = mutableListOf<ThreadPoolExecutor>()

    private fun newWorker() = ThreadPoolExecutor(
        0, 1, 10L, TimeUnit.SECONDS, PriorityBlockingQueue(),
    ) { runnable -> Thread(runnable, "pdfium-render").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val queued = LinkedHashMap<RenderRequest, RenderTask>()
    private var baseDesired = linkedMapOf<RenderRequest, Int>()
    private var sharpDesired = linkedMapOf<RenderRequest, Int>()
    @Volatile private var wanted = emptySet<RenderRequest>()
    @Volatile private var session: PdfDocumentSession? = null
    @Volatile private var generation = 0L
    @Volatile private var searchGeneration = 0L
    @Volatile private var openPageCount = 0
    @Volatile private var geometry = emptyList<PdfPageSize>()
    private var sessionSignal: CancellationSignal? = null
    private var renders = 0L
    fun open(uri: Uri, title: String?, external: Boolean, fingerprint: Boolean = false, callback: (Result<OpenResult>) -> Unit) {
        val requestGeneration = invalidateDocument()
        retired.removeAll { it.isTerminated }
        if (retired.size >= 2) {
            callback(Result.failure(java.io.IOException("Too many stalled PDF requests. Close this reader and try again.")))
            return
        }
        val signal = CancellationSignal()
        sessionSignal = signal
        worker.execute(PriorityTask(2, sequence.getAndIncrement()) {
            if (generation != requestGeneration) return@PriorityTask
            val started = System.nanoTime()
            val result = runCatching {
                synchronized(this) {
                    if (generation != requestGeneration) return@PriorityTask
                    closeSession()
                }
                val opener = PdfiumDocumentOpener().apply {
                    onTimeout = { main.post { handleTimeout(requestGeneration) } }
                }
                val (opened, digest) = if (fingerprint) opener.openWithDigest(appContext, uri, external, signal)
                    else opener.open(appContext, uri, external, signal) to null
                try {
                    val sizes = opened.pageSizes()
                    signal.throwIfCanceled()
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000
                    val displayName = title?.takeIf(String::isNotBlank) ?: displayName(uri, signal)
                    synchronized(this) {
                        signal.throwIfCanceled()
                        if (generation != requestGeneration) throw android.os.OperationCanceledException()
                        session = opened
                        geometry = sizes
                        openPageCount = sizes.size
                        renders = 0
                    }
                    OpenResult(sizes, elapsedMs, displayName, digest)
                } catch (error: Throwable) {
                    opened.close()
                    throw error
                }
            }
            main.post {
                if (generation == requestGeneration) {
                    callback(result)
                    if (result.isSuccess && generation == requestGeneration) {
                        (session as? RemotePdfSession)?.watch {
                            main.post {
                                if (generation == requestGeneration) {
                                    closeDocument()
                                    onParserLost()
                                }
                            }
                        }
                    }
                }
            }
        })
    }

    private fun handleTimeout(run: Long) {
        if (generation != run) return
        // The old worker can still own a parcel or an in-flight bitmap. Let it
        // finish cleanup on return, but never queue a retry behind that call.
        invalidateDocument()
        closeSession()
        worker.shutdownNow()
        retired += worker
        worker = newWorker()
        synchronized(this) { queued.clear() }
        onParserLost()
    }

    private fun invalidateDocument(): Long {
        val requestGeneration = synchronized(this) {
            cache.evictAll()
            geometry = emptyList()
            openPageCount = 0
            ++searchGeneration
            ++generation
        }
        sessionSignal?.cancel()
        sessionSignal = null
        baseDesired.clear()
        sharpDesired.clear()
        scheduleDesired()
        return requestGeneration
    }

    private fun displayName(uri: Uri, signal: CancellationSignal): String {
        val name = if (uri.scheme == "content") runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull() else null
        return (name ?: uri.lastPathSegment?.substringAfterLast('/')).orEmpty()
            .filterNot { it.isISOControl() }.take(200).trim().ifBlank { "Document.pdf" }
    }

    fun bitmap(page: Int, width: Int): Bitmap? = cache.get(RenderRequest(page, width))
    fun bitmap(request: RenderRequest): Bitmap? = cache.get(request)
    fun isCached(request: RenderRequest) = cache.get(request) != null

    /** View holders pin all displayed pixels so cache trimming never recycles a bitmap in use. */
    fun pin(bitmap: Bitmap?) {
        if (bitmap == null) return
        bitmapPins[bitmap] = (bitmapPins[bitmap] ?: 0) + 1
    }

    fun unpin(bitmap: Bitmap?) {
        if (bitmap == null) return
        val remaining = (bitmapPins[bitmap] ?: 1) - 1
        if (remaining <= 0) {
            bitmapPins.remove(bitmap)
            if (pendingRecycle.remove(bitmap)) HostPixels.recycle(bitmap)
        } else bitmapPins[bitmap] = remaining
    }

    fun updateViewport(
        visible: IntRange,
        pageCount: Int,
        width: Int,
        onRendered: (RenderRequest) -> Unit,
    ) {
        baseDesired = linkedMapOf()
        if (pageCount > 0 && !visible.isEmpty()) {
            val first = visible.first.coerceIn(0, pageCount - 1)
            val last = visible.last.coerceIn(first, pageCount - 1)
            (first..last).forEach { baseDesired[RenderRequest(it, width)] = 0 }
            if (first > 0) baseDesired[RenderRequest(first - 1, width)] = 2
            if (last < pageCount - 1) baseDesired[RenderRequest(last + 1, width)] = 2
        }
        callback = onRendered
        scheduleDesired()
    }

    fun updateSharpRequests(requests: List<RenderRequest>, onRendered: (RenderRequest) -> Unit) {
        sharpDesired = requests.distinct().associateWithTo(linkedMapOf()) { 1 }
        callback = onRendered
        scheduleDesired()
    }

    /** Queue one page at a time at the lowest worker priority; visible renders can pass between pages. */
    fun search(query: String, onUpdate: (SearchUpdate) -> Unit) {
        val run = synchronized(this) { ++searchGeneration }
        val documentRun = generation
        val startedAt = android.os.SystemClock.elapsedRealtime()
        if (query.isBlank()) {
            main.post { if (searchGeneration == run) onUpdate(SearchUpdate(-1, emptyList(), completed = true)) }
            return
        }
        fun enqueuePage(page: Int) {
            if (page >= openPageCount) {
                main.post { if (generation == documentRun && searchGeneration == run) onUpdate(
                    SearchUpdate(-1, emptyList(), completed = true, elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt),
                ) }
                return
            }
            worker.execute(PriorityTask(3, sequence.getAndIncrement()) {
                if (generation != documentRun || searchGeneration != run) return@PriorityTask
                try {
                    val result = requireNotNull(session).searchPage(query, page)
                    main.post {
                        if (generation == documentRun && searchGeneration == run) {
                            onUpdate(SearchUpdate(page, result.matches, matchCount = result.matchCount))
                            enqueuePage(page + 1)
                        }
                    }
                } catch (error: Throwable) {
                    main.post {
                        if (generation == documentRun && searchGeneration == run) {
                            onUpdate(SearchUpdate(page, emptyList(), completed = true, error = error))
                        }
                    }
                }
            })
        }
        enqueuePage(0)
    }

    fun cancelSearch() { synchronized(this) { ++searchGeneration } }

    fun closeDocument() {
        invalidateDocument()
        worker.execute(PriorityTask(0, sequence.getAndIncrement(), ::closeSession))
    }

    private fun closeSession() {
        val previous = session
        session = null
        previous?.close()
    }

    fun shutdown() {
        closeDocument()
        worker.shutdown()
    }

    @Volatile private var callback: (RenderRequest) -> Unit = {}

    private fun scheduleDesired() {
        val combined = linkedMapOf<RenderRequest, Int>().apply {
            putAll(sharpDesired)
            baseDesired.forEach { (request, priority) ->
                val old = get(request)
                if (old == null || priority < old) put(request, priority)
            }
        }
        synchronized(this) {
            wanted = combined.keys
            queued.entries.toList().forEach { (request, task) ->
                val priority = combined[request]
                if (priority != task.priority && worker.remove(task)) {
                    queued.remove(request)
                    task.cancel(false)
                }
            }
        }
        combined.entries.sortedBy { it.value }.forEach { (request, priority) ->
            if (!isCached(request) && synchronized(this) { !queued.containsKey(request) }) {
                enqueue(request, priority)
            }
        }
    }

    private fun enqueue(request: RenderRequest, priority: Int, retry: Boolean = false) {
        val requestGeneration = generation
        lateinit var task: RenderTask
        task = RenderTask(priority, sequence.getAndIncrement()) {
            try {
                if (generation != requestGeneration || isCached(request)) return@RenderTask
                val activeSession = session ?: return@RenderTask
                val result = if (request.isTile) {
                    activeSession.renderPageTile(
                        request.page, request.width, request.tileLeft, request.tileTop,
                        request.tileWidth, request.tileHeight,
                    )
                } else {
                    val size = geometry.getOrNull(request.page) ?: return@RenderTask
                    val width = size.fitWidth(request.width, if (retry) cacheLimit / 4 else cacheLimit)
                    if (activeSession is RemotePdfSession) {
                        activeSession.renderPage(request.page, width, optional = priority > 0)
                    } else activeSession.renderPage(request.page, width)
                }
                val published = synchronized(this) {
                    if (queued[request] === task) queued.remove(request)
                    if (generation == requestGeneration && request in wanted) {
                        renders++
                        cache.put(request, result)
                        if (debuggable && (renders == 1L || renders % 16 == 0L)) {
                            android.util.Log.d("PdfRender", "renders=$renders cacheBytes=${cache.size()} limitBytes=$cacheLimit")
                        }
                        true
                    } else false
                }
                if (published) {
                    main.post {
                        if (generation == requestGeneration && request in wanted) callback(request)
                    }
                } else HostPixels.recycle(result)
            } catch (_: PixelPressure) {
                if (priority == 0 && !retry) main.post {
                    if (generation == requestGeneration && request in wanted) {
                        cache.trimToSize(cacheLimit / 2)
                        if (!isCached(request)) retryVisible(request, requestGeneration)
                    }
                }
            } catch (_: Exception) {
                // Failed work remains a stable lower-resolution page; a later settle may retry it.
            } finally {
                synchronized(this) { if (queued[request] === task) queued.remove(request) }
            }
        }
        synchronized(this) { queued[request] = task }
        worker.execute(task)
    }

    private fun retryVisible(request: RenderRequest, run: Long) {
        // Only one retry, after the main thread has released unpinned cache entries.
        main.postDelayed({
            if (run == generation && request in wanted && !isCached(request) &&
                synchronized(this) { request !in queued }) {
                enqueue(request, 0, retry = true)
            }
        }, 100)
    }

    private fun recycleIfUnpinned(bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        if ((bitmapPins[bitmap] ?: 0) > 0) pendingRecycle += bitmap else HostPixels.recycle(bitmap)
    }

    private open class PriorityTask(
        private val priorityOrder: Int,
        private val sequenceOrder: Long,
        action: () -> Unit,
    ) : FutureTask<Unit>(action, Unit), Comparable<PriorityTask> {
        override fun compareTo(other: PriorityTask): Int =
            compareValuesBy(this, other, PriorityTask::priorityOrder, PriorityTask::sequenceOrder)
    }

    private class RenderTask(
        val priority: Int,
        order: Long,
        action: () -> Unit,
    ) : PriorityTask(priority, order, action) {

    }
}
