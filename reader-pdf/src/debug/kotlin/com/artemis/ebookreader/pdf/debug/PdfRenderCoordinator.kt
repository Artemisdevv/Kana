package com.artemis.ebookreader.pdf.debug

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.LruCache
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
internal class PdfRenderCoordinator(context: Context) {
    data class OpenResult(val sizes: List<PdfPageSize>, val elapsedMs: Long)
    data class Stats(val cachedBytes: Int, val cacheLimitBytes: Int, val renders: Long, val renderMs: Long)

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
    private val sequence = AtomicLong()
    private val memoryClass = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).memoryClass
    private val cacheLimit = (memoryClass * 1024 * 1024 / 8).coerceIn(16 * 1024 * 1024, 64 * 1024 * 1024)
    private val bitmapPins = IdentityHashMap<Bitmap, Int>()
    private val pendingRecycle = java.util.Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
    private val cache = object : LruCache<RenderRequest, Bitmap>(cacheLimit) {
        override fun sizeOf(key: RenderRequest, value: Bitmap): Int = value.allocationByteCount
        override fun entryRemoved(evicted: Boolean, key: RenderRequest, oldValue: Bitmap, newValue: Bitmap?) {
            if (evicted && oldValue !== newValue) main.post { recycleIfUnpinned(oldValue) }
        }
    }
    private val worker = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, PriorityBlockingQueue(),
    ) { runnable -> Thread(runnable, "pdfium-render").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val queued = LinkedHashMap<RenderRequest, RenderTask>()
    private var baseDesired = linkedMapOf<RenderRequest, Int>()
    private var sharpDesired = linkedMapOf<RenderRequest, Int>()
    @Volatile private var wanted = emptySet<RenderRequest>()
    @Volatile private var session: PdfDocumentSession? = null
    @Volatile private var generation = 0L
    private var renders = 0L
    private var renderMs = 0L

    fun open(context: Context, uri: android.net.Uri, callback: (Result<OpenResult>) -> Unit) {
        val requestGeneration = synchronized(this) {
            cache.evictAll()
            ++generation
        }
        baseDesired.clear()
        sharpDesired.clear()
        scheduleDesired()
        worker.execute(PriorityTask(2, sequence.getAndIncrement()) {
            if (generation != requestGeneration) return@PriorityTask
            val started = System.nanoTime()
            try {
                session?.close()
                session = null
                val opened = PdfiumDocumentOpener().open(context.applicationContext, uri)
                val sizes = try {
                    opened.pageSizes()
                } catch (error: Throwable) {
                    opened.close()
                    throw error
                }
                if (generation != requestGeneration) {
                    opened.close()
                } else {
                    session = opened
                    synchronized(this) { renders = 0; renderMs = 0 }
                    main.post {
                        if (generation == requestGeneration) callback(Result.success(
                            OpenResult(sizes, (System.nanoTime() - started) / 1_000_000),
                        ))
                    }
                }
            } catch (error: Throwable) {
                main.post { if (generation == requestGeneration) callback(Result.failure(error)) }
            }
        })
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
            if (pendingRecycle.remove(bitmap)) bitmap.recycle()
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

    fun stats(): Stats = synchronized(this) { Stats(cache.size(), cacheLimit, renders, renderMs) }

    fun shutdown() {
        synchronized(this) {
            ++generation
            cache.evictAll()
        }
        baseDesired.clear()
        sharpDesired.clear()
        scheduleDesired()
        worker.execute(PriorityTask(2, sequence.getAndIncrement()) { session?.close(); session = null })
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

    private fun enqueue(request: RenderRequest, priority: Int) {
        val requestGeneration = generation
        lateinit var task: RenderTask
        task = RenderTask(priority, sequence.getAndIncrement()) {
            val startedAt = System.nanoTime()
            try {
                if (generation != requestGeneration || isCached(request)) return@RenderTask
                val activeSession = session ?: return@RenderTask
                val result = if (request.isTile) {
                    activeSession.renderPageTile(
                        request.page, request.width, request.tileLeft, request.tileTop,
                        request.tileWidth, request.tileHeight,
                    )
                } else activeSession.renderPage(request.page, request.width)
                val elapsed = (System.nanoTime() - startedAt) / 1_000_000
                val published = synchronized(this) {
                    if (queued[request] === task) queued.remove(request)
                    renders++
                    renderMs += elapsed
                    if (generation == requestGeneration && request in wanted) {
                        cache.put(request, result)
                        true
                    } else false
                }
                if (published) {
                    main.post {
                        if (generation == requestGeneration && request in wanted) callback(request)
                    }
                } else result.recycle()
            } catch (_: Exception) {
                // Failed work remains a stable lower-resolution page; a later settle may retry it.
            } finally {
                synchronized(this) { if (queued[request] === task) queued.remove(request) }
            }
        }
        synchronized(this) { queued[request] = task }
        worker.execute(task)
    }

    private fun recycleIfUnpinned(bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        if ((bitmapPins[bitmap] ?: 0) > 0) pendingRecycle += bitmap else bitmap.recycle()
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
