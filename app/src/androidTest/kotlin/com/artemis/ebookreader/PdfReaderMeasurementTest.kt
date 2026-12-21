package com.artemis.ebookreader

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.*
import android.util.Log
import android.view.*
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.pdf.reader.PdfReaderActivity
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Test

// Same test APK on all three builds. A committed frame is the earliest point
// we count a page as visible. A loaded document or a cache entry is insufficient.
class PdfReaderMeasurementTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val app = context.applicationContext as Application

    private fun View.findPages(): ViewGroup? {
        if (this !is ViewGroup) return null
        if (javaClass.simpleName == "ZoomablePdfRecyclerView") return this
        for (i in 0 until childCount) getChildAt(i).findPages()?.let { return it }
        return null
    }

    private fun motion(action: Int, down: Long, vararg points: Pair<Float, Float>) {
        val properties = Array(points.size) { index ->
            MotionEvent.PointerProperties().apply { id = index; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(points.size) { index ->
            MotionEvent.PointerCoords().apply {
                x = points[index].first
                y = points[index].second
                pressure = 1f
                size = 1f
            }
        }
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, points.size,
            properties, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
    }

    private fun gesture(rect: Rect, pinch: Boolean, dx: Float, dy: Float, steps: Int) {
        val x = rect.exactCenterX()
        val y = rect.exactCenterY()
        val down = SystemClock.uptimeMillis()
        fun point(f: Float) = x + dx * (f - .5f) to y + dy * (f - .5f)
        fun finger(f: Float, sign: Int) = x + sign * rect.width() * (.12f + .16f * f) to y
        motion(MotionEvent.ACTION_DOWN, down, if (pinch) finger(0f, -1) else point(0f))
        if (pinch) motion(261, down, finger(0f, -1), finger(0f, 1))
        for (i in 1..steps) {
            SystemClock.sleep(12)
            val f = i.toFloat() / steps
            if (pinch) motion(MotionEvent.ACTION_MOVE, down, finger(f, -1), finger(f, 1))
            else motion(MotionEvent.ACTION_MOVE, down, point(f))
        }
        if (pinch) motion(262, down, finger(1f, -1), finger(1f, 1))
        motion(MotionEvent.ACTION_UP, down, if (pinch) finger(1f, -1) else point(1f))
    }

    @Test fun visibleFrames() {
        check(context.packageName == "com.artemis.ebookreader.debug")
        val file = File.createTempFile("visible", ".pdf", context.cacheDir)
        try {
            for ((index, name) in listOf("text.pdf", "text.pdf", "scan-like-image.pdf", "text.pdf").withIndex()) {
                runner.context.assets.open(name).use { input -> file.outputStream().use(input::copyTo) }
                measure(index, name, file)
            }
        } finally { file.delete() }
    }

    private fun measure(index: Int, name: String, file: File) {
        val ready = CountDownLatch(1)
        val sharp = CountDownLatch(1)
        val commit = AtomicLong()
        val detail = AtomicLong()
        val frames = mutableListOf<Long>()
        val slow = mutableListOf<Long>()
        var dropped = 0
        var phase = "launch"
        var blank = 0
        var partial = 0
        var drawn = 0
        val bounds = Rect()
        val metrics = Window.OnFrameMetricsAvailableListener { _, m, missed ->
            val ns = m.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = m.getMetric(FrameMetrics.DEADLINE)
            if (phase == "gesture") {
                frames += ns
                if (ns > deadline) slow += ns
                dropped += missed
            }
        }
        val page = Class.forName("com.artemis.ebookreader.pdf.reader.PdfPageView")
        fun field(key: String) = page.getDeclaredField(key).apply { isAccessible = true }
        val base = field("base")
        val upgrade = field("sharp")
        val tiles = field("tiles")
        var firstPending = false
        var detailPending = false
        var pinchEnded = false
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {
                if (a !is PdfReaderActivity) return
                val root = a.window.decorView
                a.window.addOnFrameMetricsAvailableListener(metrics, Handler(Looper.getMainLooper()))
                root.viewTreeObserver.addOnPreDrawListener {
                    val list = root.findPages() ?: return@addOnPreDrawListener true
                    if (!list.getGlobalVisibleRect(bounds)) return@addOnPreDrawListener true
                    var visible = 0
                    var filled = 0
                    var high = false
                    for (i in 0 until list.childCount) {
                        val child = list.getChildAt(i)
                        if (!page.isInstance(child) || !child.getGlobalVisibleRect(Rect())) continue
                        visible++
                        val detailed = upgrade.get(child) != null || (tiles.get(child) as List<*>).isNotEmpty()
                        if (base.get(child) != null || detailed) filled++
                        high = high || detailed
                    }
                    if (filled > 0 && !firstPending) {
                        firstPending = true
                        root.viewTreeObserver.registerFrameCommitCallback {
                            commit.set(System.nanoTime())
                            ready.countDown()
                        }
                    }
                    if (phase == "gesture") {
                        drawn++
                        if (filled == 0) blank++
                        if (filled in 1 until visible) partial++
                        if (high && pinchEnded && !detailPending) {
                            detailPending = true
                            root.viewTreeObserver.registerFrameCommitCallback {
                                detail.set(System.nanoTime())
                                sharp.countDown()
                            }
                        }
                    }
                    true
                }
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        val intent = Intent(context, PdfReaderActivity::class.java).setData(Uri.fromFile(file))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val start = System.nanoTime()
        val activity = runner.startActivitySync(intent)
        try {
            check(ready.await(10, TimeUnit.SECONDS)) { "No committed PDF frame $bounds" }
            Log.i("KanaMeasure", "visible=$index file=$name elapsedNs=${commit.get()-start} bounds=$bounds")
            if (index == 3) {
                val rect = Rect()
                runner.runOnMainSync { rect.set(bounds); phase = "gesture" }
                gesture(rect, false, 0f, -rect.height() * .6f, 24)
                SystemClock.sleep(350)
                gesture(rect, false, 0f, rect.height() * .6f, 7)
                SystemClock.sleep(600)
                gesture(rect, true, 0f, 0f, 18)
                val release = System.nanoTime()
                runner.runOnMainSync { pinchEnded = true; activity.window.decorView.invalidate() }
                val settled = sharp.await(4, TimeUnit.SECONDS)
                gesture(rect, false, -rect.width() * .45f, -rect.height() * .15f, 20)
                SystemClock.sleep(600)
                runner.runOnMainSync {
                    phase = "done"
                    val zoom = activity.window.decorView.findPages()!!
                    val scale = zoom.javaClass.getDeclaredField("zoomScale").apply { isAccessible = true }.get(zoom)
                    Log.i("KanaMeasure", "gesture scale=$scale sharpNs=${if (settled) detail.get()-release else -1} " +
                        "blank=$blank partial=$partial draws=$drawn jank=${slow.size} dropped=$dropped frames=${frames.size}")
                    frames.chunked(80).forEach { Log.i("KanaMeasure", "times=" + it.joinToString(",")) }
                }
                PdfMeasurementTest().memory("visible", 1)
            }
        } finally {
            app.unregisterActivityLifecycleCallbacks(callbacks)
            runner.runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(metrics); activity.finish() }
            runner.waitForIdleSync()
            SystemClock.sleep(400)
        }
    }
}
