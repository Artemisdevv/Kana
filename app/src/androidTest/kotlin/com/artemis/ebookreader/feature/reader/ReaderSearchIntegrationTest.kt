package com.artemis.ebookreader.feature.reader

import android.content.Intent
import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.webkit.WebView
import android.view.Choreographer
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.app.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderSearchIntegrationTest {
    @Test fun narrowToolbarKeepsAllControlsAccessible() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    Box(Modifier.width(200.dp)) {
                        BrowserToolbar(false, true, true, {}, {}, {}, {}, {}, {})
                    }
                }
            }
            val labels = listOf("Close search", "Back", "Forward", "Refresh", "Open in browser", "Expand browser")
            withTimeout(10_000) {
                while (labels.any { !instrumentation.uiAutomation.rootInActiveWindow.hasDescription(it) }) delay(100)
            }
            val root = instrumentation.uiAutomation.rootInActiveWindow
            val bounds = labels.map { label -> Rect().also { checkNotNull(root.findDescription(label)).getBoundsInScreen(it) } }
            val screen = context.resources.displayMetrics
            assertTrue(bounds.all { it.width() > 0 && it.height() > 0 && it.left >= 0 && it.right <= screen.widthPixels })
            val minimumTouch = (48 * screen.density).toInt() - 2
            assertTrue(bounds.all { it.width() >= minimumTouch && it.height() >= minimumTouch })
            assertTrue(bounds.distinct().size == labels.size)
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }

    @Test fun expansionRetainsBrowserHistoryAndScrollAndDisposesOnce() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val visible = mutableStateOf(true)
        val browser = AtomicReference<WebView>()
        val created = AtomicInteger()
        val disposed = AtomicInteger()
        fun <T> onMain(block: () -> T): T {
            val value = AtomicReference<T>()
            instrumentation.runOnMainSync { value.set(block()) }
            return value.get()
        }
        suspend fun tap(label: String) {
            var target: AccessibilityNodeInfo? = null
            withTimeout(10_000) {
                while (target == null) { target = instrumentation.uiAutomation.rootInActiveWindow.findDescription(label); if (target == null) delay(50) }
            }
            val bounds = Rect().also { checkNotNull(target).getBoundsInScreen(it) }
            instrumentation.uiAutomation.executeShellCommand("input tap ${bounds.centerX()} ${bounds.centerY()}").close()
        }
        try {
            instrumentation.runOnMainSync {
                activity.setContent { if (visible.value) ReaderSearch("test", onBrowserCreated = { browser.set(it); created.incrementAndGet() },
                    onBrowserDisposed = { disposed.incrementAndGet() }) { visible.value = false } }
            }
            withTimeout(10_000) { while (browser.get() == null) delay(50) }
            instrumentation.sendStatus(0, Bundle().apply { putString("browser_stage", "created") })
            val original = browser.get()
            val page = "<html><head><meta name='viewport' content='width=device-width, initial-scale=1'></head><body style='height:8000px'><input style='font-size:22px' placeholder='test input'><div style='margin-top:4000px'>Middle</div></body></html>"
            onMain { original.stopLoading(); original.webViewClient = android.webkit.WebViewClient(); original.loadDataWithBaseURL("https://example.test/one", page, "text/html", "UTF-8", "https://example.test/one") }
            delay(1000)
            instrumentation.sendStatus(0, Bundle().apply { putString("browser_debug", "url=${onMain { original.url }} progress=${onMain { original.progress }} height=${onMain { original.height }} content=${onMain { original.contentHeight }} created=${created.get()} disposed=${disposed.get()}") })
            withTimeout(10_000) { while (onMain { original.contentHeight } < 1000 || onMain { original.progress } < 100) delay(50) }
            instrumentation.sendStatus(0, Bundle().apply { putString("browser_stage", "first page") })
            onMain { original.loadDataWithBaseURL("https://example.test/two", page, "text/html", "UTF-8", "https://example.test/two") }
            withTimeout(10_000) { while (!onMain { original.canGoBack() } || onMain { original.contentHeight } < 1000 || onMain { original.progress } < 100) delay(50) }
            instrumentation.sendStatus(0, Bundle().apply { putString("browser_stage", "second page and history") })
            val currentUrl = onMain { original.url }
            val history = onMain { original.copyBackForwardList().size }
            onMain { original.scrollTo(0, 500) }
            delay(300)
            val beforeScroll = onMain { original.scrollY }
            val partialHeight = onMain { original.height }
            assertTrue(beforeScroll > 0)
            val pageTop = onMain { IntArray(2).also(original::getLocationOnScreen)[1] }
            instrumentation.uiAutomation.executeShellCommand("input tap 100 ${pageTop / 4}").close()
            delay(200)
            assertTrue(visible.value)
            val frameGaps = mutableListOf<Long>()
            var previousFrame = 0L
            var collectFrames = true
            val frameCallback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (previousFrame != 0L) frameGaps.add(frameTimeNanos - previousFrame)
                    previousFrame = frameTimeNanos
                    if (collectFrames) Choreographer.getInstance().postFrameCallback(this)
                }
            }
            onMain { Choreographer.getInstance().postFrameCallback(frameCallback) }
            repeat(2) {
                tap("Expand browser")
                delay(500)
                val fullHeight = onMain { original.height }
                if (it == 0) instrumentation.sendStatus(0, Bundle().apply { putString("browser_viewport", "partial=$partialHeight expanded=$fullHeight") })
                assertTrue(fullHeight > partialHeight)
                assertTrue(partialHeight.toFloat() / fullHeight in 0.65f..0.83f)
                assertSame(original, browser.get())
                assertEquals(currentUrl, onMain { original.url })
                assertTrue(onMain { original.canGoBack() })
                tap("Collapse browser")
                delay(500)
            }
            onMain { collectFrames = false; Choreographer.getInstance().removeFrameCallback(frameCallback) }
            instrumentation.sendStatus(0, Bundle().apply { putString("browser_frames", "samples=${frameGaps.size} gapsOver24ms=${frameGaps.count { it > 24_000_000 }} maxMs=${(frameGaps.maxOrNull() ?: 0) / 1_000_000.0}") })
            assertEquals(1, created.get())
            assertEquals(currentUrl, onMain { original.url })
            assertEquals(history, onMain { original.copyBackForwardList().size })
            assertTrue(onMain { original.canGoBack() })
            assertTrue(kotlin.math.abs(onMain { original.scrollY } - beforeScroll) < 100)
            onMain { original.scrollTo(0, 0) }
            delay(250)
            val location = onMain { IntArray(2).also(original::getLocationOnScreen) }
            instrumentation.uiAutomation.executeShellCommand("input tap ${location[0] + 80} ${location[1] + 60}").close()
            withTimeout(8_000) { while (!onMain { ViewCompat.getRootWindowInsets(original)?.isVisible(WindowInsetsCompat.Type.ime()) == true }) delay(50) }
            instrumentation.sendStatus(0, Bundle().apply { putString("browser_stage", "keyboard shown") })
            assertTrue(instrumentation.uiAutomation.rootInActiveWindow.hasDescription("Expand browser"))
            val historyIndex = onMain { original.copyBackForwardList().currentIndex }
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            withTimeout(5_000) { while (onMain { ViewCompat.getRootWindowInsets(original)?.isVisible(WindowInsetsCompat.Type.ime()) == true }) delay(50) }
            instrumentation.sendStatus(0, Bundle().apply { putString("browser_stage", "keyboard dismissed") })
            assertEquals(historyIndex, onMain { original.copyBackForwardList().currentIndex })
            assertTrue(visible.value)
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            withTimeout(5_000) { while (onMain { original.copyBackForwardList().currentIndex } >= historyIndex) delay(50) }
            instrumentation.sendStatus(0, Bundle().apply { putString("browser_stage", "history navigated") })
            assertTrue(visible.value)
            delay(800)
            tap("Close search")
            withTimeout(5_000) { while (disposed.get() != 1) delay(50) }
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }

    @Test fun externalOpeningAllowsOnlyWebUrls() {
        assertTrue(isWebUrl("https://example.com/path"))
        assertTrue(isWebUrl("http://example.com/"))
        for (url in listOf("file:///sdcard/book", "content://provider/item", "javascript:alert(1)", "intent://example.com", "https:///missing-host")) {
            assertFalse(isWebUrl(url))
        }
    }

    @Test fun browserShowsControlsAndCloseDismisses() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val visible = mutableStateOf(true)
        try {
            instrumentation.runOnMainSync {
                activity.setContent { if (visible.value) ReaderSearch("test & café") { visible.value = false } }
            }
            withTimeout(15_000) {
                while (instrumentation.uiAutomation.rootInActiveWindow?.hasDescription("Close search") != true) delay(100)
            }
            val root = instrumentation.uiAutomation.rootInActiveWindow
            assertTrue(root.hasDescription("Forward"))
            assertTrue(root.hasDescription("Refresh"))
            assertTrue(root.hasDescription("Open in browser"))
            val bounds = Rect().also { checkNotNull(root.findDescription("Close search")).getBoundsInScreen(it) }
            instrumentation.uiAutomation.executeShellCommand("input tap ${bounds.centerX()} ${bounds.centerY()}").close()
            withTimeout(5_000) { while (visible.value) delay(50) }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}

private fun AccessibilityNodeInfo?.hasDescription(text: String): Boolean {
    return findDescription(text) != null
}

private fun AccessibilityNodeInfo?.findDescription(text: String): AccessibilityNodeInfo? {
    if (this == null) return null
    if (contentDescription?.toString() == text) return this
    for (index in 0 until childCount) getChild(index).findDescription(text)?.let { return it }
    return null
}
