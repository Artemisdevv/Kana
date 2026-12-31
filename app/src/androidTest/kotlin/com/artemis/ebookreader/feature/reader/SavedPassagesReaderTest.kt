package com.artemis.ebookreader.feature.reader

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.view.Choreographer
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.artemis.ebookreader.R
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.library.Book
import com.artemis.ebookreader.data.library.HighlightColor
import com.artemis.ebookreader.data.library.ImportResult
import com.artemis.ebookreader.data.library.ResolvedBookmark
import com.artemis.ebookreader.data.preferences.ReaderFont
import com.artemis.ebookreader.data.preferences.ReaderLayout
import com.artemis.ebookreader.publication.SavedLocation
import com.artemis.ebookreader.publication.bookmarkPoint
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.html.domRange

@OptIn(ExperimentalReadiumApi::class)
class SavedPassagesReaderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as EBookReaderApplication
    private val library = app.library
    private val large = ReaderLayout(fontSize = 200, publisherStyles = false)

    @Test fun bookmarksReachTheirCharactersAndMultipleVisibleBookmarksRequireExplicitDeletion() = runBlocking {
        withFixture { book, size ->
            val activity = launchReader(book)
            val reader = navigator(activity)
            val first = saveVisibleBookmark(book, activity)
            stage("first bookmark created through the reader")
            assertEquals("body > :nth-child(1)", first.location.bookmarkPoint?.cssSelector)
            main { reader.goForward(animated = false) }
            await("next page within the long paragraph") {
                main { reader.currentLocator.value.locations.progression }?.takeIf {
                    it > checkNotNull(first.location.locator.locations.progression)
                }
            }
            val second = saveVisibleBookmark(book, activity)
            assertNotEquals(first.location.bookmarkPoint?.charOffset, second.location.bookmarkPoint?.charOffset)
            stage("second bookmark created in the same long paragraph")

            val variants = listOf(
                large.copy(font = ReaderFont.Lora, fontSize = 145),
                large.copy(fontSize = 150, lineHeight = 170, paragraphSpacing = 120, horizontalMargins = 150, verticalMargins = 12),
                large.copy(fontSize = 85, publisherStyles = true),
            )
            for (layout in variants) {
                applyLayout(activity, layout)
                verifyBookmark(reader, second.location)
                assertEquals(listOf(first.record.bookmarkId, second.record.bookmarkId),
                    library.bookmarks(book).first().map { it.record.bookmarkId })
            }
            stage("typography variants verified")
            val repeatedOffset = checkNotNull(main {
                reader.evaluateJavascript("document.getElementById('long').textContent.lastIndexOf('Lantern')")
            }).toInt()
            val anchor = checkNotNull(second.location.reflowAnchor)
            val range = mapOf("start" to mapOf("cssSelector" to "body > :nth-child(1)", "textNodeIndex" to 0, "charOffset" to repeatedOffset))
            val ambiguous = anchor.copy(
                locations = anchor.locations.copy(otherLocations = mapOf("domRange" to range)),
                text = Locator.Text(highlight = "Lantern"),
            )
            main { reader.go(first.location.locator, animated = false) }
            verifyBookmark(reader, second.location.copy(reflowAnchor = ambiguous))
            stage("DOM correction reached the last occurrence of an ambiguous quote")
            main { reader.go(first.location.locator, animated = false) }
            showControls(activity)
            tap(app.getString(R.string.saved_passages))
            tap(checkNotNull(second.record.excerpt))
            await("Saved passages closes after a verified jump") {
                true.takeIf { node(app.getString(R.string.close)) == null }
            }
            assertBookmarkGlyph(reader, second.location)

            main { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            val rotated = await("landscape reader") {
                main {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<ReaderActivity>().firstOrNull {
                            it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        }
                }
            }
            val wideReader = navigator(rotated)
            verifyBookmark(wideReader, second.location)
            assertTrue(main { wideReader.visibleBookmarks(wideReader.currentLocator.value, listOf(first, second)) }.size == 2)
            showControls(rotated)
            tap(app.getString(R.string.reader_bookmarks_manage_visible))
            find(app.getString(R.string.reader_bookmarks_visible))
            assertEquals(2, library.bookmarks(book).first().size)
            tap(app.getString(R.string.reader_bookmark_delete_description, "Anchor fixture"), occurrence = 1)
            await("delete the second of two visible bookmarks") {
                library.bookmarks(book).first().singleOrNull()?.takeIf { it.record.bookmarkId == first.record.bookmarkId }
            }
            tap(app.getString(R.string.undo))
            await("restore both bookmarks") { library.bookmarks(book).first().takeIf { it.size == 2 } }
            close(rotated)

            withBook("Other fixture") { other ->
                val differentBook = launchReader(other)
                navigator(differentBook)
                assertTrue(library.bookmarks(other).first().isEmpty())
                close(differentBook)
            }
            val reopened = launchReader(book)
            val reopenedReader = navigator(reopened)
            verifyBookmark(reopenedReader, second.location)
            val old = main { reopenedReader.currentLocator.value }.copy(text = Locator.Text())
            val legacy = SavedLocation(old)
            val weak = library.saveBookmark(book, legacy, "Progression only", 0, 1)
            val restored = library.bookmarks(book).first().single { it.record.bookmarkId == weak.bookmarkId }
            assertEquals(PassageArrival.Verified, main { reopenedReader.goToPassage(restored.location.locator, null) })
            close(reopened)
            size.putString("bookmark_checks", "UI create, delete and undo, actual character rectangles after typography and rotation, other book, legacy progression")
        }
    }

    @Test fun savedPassagesAcrossProcessRestart() = runBlocking {
        val phase = InstrumentationRegistry.getArguments().getString("savedPassagesRestart")
        assumeTrue("Run the stage and verify phases in separate app processes", phase == "stage" || phase == "verify")
        val checkpoint = java.io.File(app.cacheDir, "saved-passages-restart")
        if (phase == "stage") {
            check(!checkpoint.exists()) { "Verify or clean up the staged restart fixture first" }
            val original = app.readerAppearance.appearance.filterNotNull().first()
            val book = importFixture("Restart fixture")
            app.readerAppearance.updateLayout { large }
            val activity = launchReader(book)
            try {
                val reader = navigator(activity)
                // Create via the actual toolbar, once Readium has started delivering locations.
                val saved = saveVisibleBookmark(book, activity)
                val selection = selectQuote(reader, "repeat-b")
                assertTrue(library.saveHighlight(book.bookId, selection, "Restart note", 0, HighlightColor.Green, "Kept after process restart"))
                checkpoint.writeText(book.bookId + "\n" + saved.record.bookmarkId + "\n" + android.os.Process.myPid())
            } finally {
                close(activity)
                app.readerAppearance.updateLayout { original.layout }
                if (!checkpoint.exists()) library.deleteBook(book.bookId)
            }
        } else {
            val (bookId, bookmarkId, pid) = checkpoint.readLines()
            assertNotEquals(pid.toInt(), android.os.Process.myPid())
            val book = library.library.first().single { it.book.bookId == bookId }.book
            val activity = launchReader(book)
            try {
                val reader = navigator(activity)
                val bookmark = library.bookmarks(book).first().single { it.record.bookmarkId == bookmarkId }
                verifyBookmark(reader, bookmark.location)
                val highlight = library.highlights(bookId).first().single()
                assertEquals("Kept after process restart", highlight.record.note)
                assertEquals(HighlightColor.Green, highlight.color)
                assertEquals(PassageArrival.Verified, main { reader.goToPassage(highlight.locator, highlight.locator) })
                assertEquals("true", main { reader.evaluateJavascript(visibleElement("repeat-b")) })
            } finally {
                close(activity)
                library.deleteBook(bookId)
                checkpoint.delete()
            }
        }
    }

    @Test fun repeatedSelectionsRemainDistinctAndFailedNoteSaveCanBeRetried() = runBlocking {
        withFixture { book, size ->
            val activity = launchReader(book)
            val reader = navigator(activity)
            val first = selectQuote(reader, "repeat-a")
            val second = selectQuote(reader, "repeat-b")
            assertEquals(first.text.highlight, second.text.highlight)
            assertNotEquals(first.locations.domRange, second.locations.domRange)
            assertTrue(library.saveHighlight(book.bookId, first, "First repeated quote", 0, HighlightColor.Green, "First original note"))
            assertTrue(library.saveHighlight(book.bookId, second, "Second repeated quote", 0, HighlightColor.Blue, "Second original note"))
            assertEquals(2, library.highlights(book.bookId).first().size)
            assertTrue(library.saveHighlight(book.bookId, second, "Second repeated quote", 0, HighlightColor.Purple))
            assertEquals(2, library.highlights(book.bookId).first().size)

            applyLayout(activity, large.copy(font = ReaderFont.Lora, fontSize = 145, lineHeight = 160, paragraphSpacing = 120))
            val entry = library.highlights(book.bookId).first().single { it.record.chapter == "Second repeated quote" }
            assertEquals(PassageArrival.Verified, main { reader.goToPassage(entry.locator, entry.locator) })
            assertEquals("true", main { reader.evaluateJavascript(visibleElement("repeat-b")) })
            assertEquals("false", main { reader.evaluateJavascript(visibleElement("repeat-a")) })
            await("Readium highlight decorations at the correct repeat") {
                main { reader.evaluateJavascript("document.querySelectorAll('[data-group=kana-highlights] > [data-style]').length") }
                    ?.toIntOrNull()?.takeIf { it >= 2 }
            }
            assertEquals("true", main { reader.evaluateJavascript(highlightCoversQuote("repeat-b")) })
            assertEquals(PassageArrival.Verified, main { reader.goToPassage(first, first) })
            assertEquals("true", main { reader.evaluateJavascript(highlightCoversQuote("repeat-a")) })

            showControls(activity)
            tap(app.getString(R.string.saved_passages))
            tap(app.getString(R.string.saved_notes))
            tap(app.getString(R.string.saved_passage_actions), occurrence = 1)
            activate(app.getString(R.string.highlight_edit_note))
            val typed = "Draft kept for retry"
            val editor = find("android.widget.EditText", byClass = true)
            assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, typed) }))
            val removed = checkNotNull(library.removeHighlight(book.bookId, entry.record.highlightId))
            tap(app.getString(R.string.highlight_save_note))
            find(app.getString(R.string.saved_note_write_error))
            assertEquals(typed, find("android.widget.EditText", byClass = true).text.toString())
            assertTrue(library.restoreHighlight(removed))
            tap(app.getString(R.string.highlight_save_note))
            val saved = await("retry persists the draft") {
                library.highlights(book.bookId).first().singleOrNull {
                    it.record.highlightId == entry.record.highlightId && it.record.note == typed
                }
            }
            assertEquals(HighlightColor.Purple, saved.color)
            assertEquals(entry.record.selectedText, saved.record.selectedText)
            val selected = selectQuote(reader, "legacy", "Older saved passage")
            val legacy = selected.copy(locations = selected.locations.copy(otherLocations = emptyMap()))
            assertTrue(library.saveHighlight(book.bookId, legacy, "Legacy quote locator", 0, HighlightColor.Pink))
            val storedLegacy = library.highlights(book.bookId).first().single { it.record.chapter == "Legacy quote locator" }
            assertEquals(null, storedLegacy.locator.locations.domRange)
            assertEquals(PassageArrival.Verified, main { reader.goToPassage(storedLegacy.locator, storedLegacy.locator) })
            assertEquals("true", main { reader.evaluateJavascript(visibleElement("legacy")) })
            close(activity)
            size.putString("highlight_checks", "real DOM selections, repeated ranges, rendered arrival and decorations, failed note save and UI retry")
        }
    }

    @Test fun savedPageLabelsMatchRenderedFooterAcrossLayoutsAndCacheStates() = runBlocking {
        withFixture(secondResource = true) { book, report ->
            var activity = launchReader(book)
            var reader = navigator(activity)
            var engine = activity.paginationEngine
            main {
                engine.automaticStartEnabled = false
                engine.invalidate("Saved page validation")
            }
            await("count worker stopped") { main { true.takeIf { engine.snapshot()?.running != true } } }
            val links = library.openBook(book.bookId).use { it.publication.readingOrder }
            check(links.size == 2)
            val early = saveVisibleBookmark(book, activity)
            main { reader.go(links.last(), animated = false) }
            await("second spine resource in view") {
                main { reader.currentLocator.value }.takeIf { it.href.removeFragment().isEquivalent(links.last().url()) }
            }
            val first = saveVisibleBookmark(book, activity)
            main { reader.goForward(animated = false) }
            await("next page of the long chapter") {
                main { reader.currentLocator.value.locations.progression }?.takeIf {
                    it > checkNotNull(first.location.locator.locations.progression)
                }
            }
            val second = saveVisibleBookmark(book, activity)
            val longSelection = selectTextRange(reader, "long", 1_100, 3_500)
            checkNotNull(longSelection.locations.domRange)
            assertTrue(library.saveHighlight(book.bookId, longSelection, "A long selection", 1, HighlightColor.Green, "A note over several pages"))
            val highlight = library.highlights(book.bookId).first().single()
            val bookmarkAnchors = listOf(early, first, second).map { checkNotNull(it.passagePageAnchor()) }
            val highlightAnchor = checkNotNull(highlight.locator.passagePageAnchor())
            val weak = library.saveBookmark(book, SavedLocation(second.location.locator), "Legacy without text", 1, 1)
            assertEquals(null, library.bookmarks(book).first().single { it.record.bookmarkId == weak.bookmarkId }.passagePageAnchor())

            showControls(activity)
            tap(app.getString(R.string.saved_passages))
            find(checkNotNull(early.record.excerpt))
            assertTrue(engine.savedPassagePages.value.isEmpty())
            assertEquals(null, pageLabelFor(checkNotNull(early.record.excerpt)))
            // Count the first resource sequentially so the test can interrupt before the second completes.
            await("reader ready to start the page-count worker") {
                main { true.takeIf { engine.start(useCache = true, workerCount = 1) } }
            }
            await("an incomplete cold map") {
                main { engine.snapshot()?.takeIf { it.running && it.counts.size == 1 && it.total == null } }
            }
            assertTrue(engine.savedPassagePages.value.isEmpty())
            main { engine.stop("Preserve the measured prefix") }
            await("interrupted count worker") { main { true.takeIf { engine.snapshot()?.running == false } } }
            startPageCount(engine, useCache = true)
            val resumed = await("completed pagination from incomplete cache") { main { engine.snapshot()?.takeIf { it.total != null } } }
            assertEquals(1, resumed.resumedResources)
            stage("resumed counts ${resumed.counts}")
            val before = checkedBookmarkLabel(activity, reader, early, dialogOpen = true)
            val firstLong = checkedBookmarkLabel(activity, reader, first)
            val secondLong = checkedBookmarkLabel(activity, reader, second)
            assertTrue(firstLong > resumed.counts.first() && secondLong > firstLong)
            showControls(activity)
            tap(app.getString(R.string.saved_passages))
            showPassageRow("Legacy without text")
            assertEquals(null, pageLabelFor("Legacy without text"))
            tap(app.getString(R.string.close))
            report.putString("cold_pages", "early=$before firstLong=$firstLong secondLong=$secondLong prefix=${resumed.resumedResources}")

            val layouts = listOf(
                large.copy(font = ReaderFont.Lora, fontSize = 150, lineHeight = 170, paragraphSpacing = 120, horizontalMargins = 150, verticalMargins = 12),
                large.copy(fontSize = 85, publisherStyles = true),
            )
            for (layout in layouts) {
                applyLayout(activity, layout)
                stage("layout font=${layout.font} size=${layout.fontSize}")
                assertTrue(engine.savedPassagePages.value.isEmpty())
                showControls(activity)
                tap(app.getString(R.string.saved_passages))
                find(checkNotNull(first.record.excerpt))
                assertEquals(null, pageLabelFor(checkNotNull(first.record.excerpt)))
                startPageCount(engine, useCache = true)
                checkedBookmarkLabel(activity, reader, first, dialogOpen = true)
                val highlightPage = checkedHighlightLabel(activity, "A long selection", notes = false)
                assertBookmarkGlyph(reader, SavedLocation(highlight.locator, highlight.locator))
                if (layout.font == ReaderFont.Lora) {
                    val endOffset = checkNotNull(longSelection.locations.domRange?.end?.charOffset)
                    assertEquals("false", main {
                        reader.evaluateJavascript("""
                            (() => {
                                const node = document.getElementById('long').firstChild;
                                const range = document.createRange();
                                range.setStart(node, ${endOffset - 1});
                                range.setEnd(node, $endOffset);
                                const rect = range.getBoundingClientRect();
                                return rect.right > 0 && rect.left < innerWidth;
                            })()
                        """.trimIndent())
                    })
                }
                assertEquals(highlightPage, checkedHighlightLabel(activity, "A note over several pages", notes = true))
                assertBookmarkGlyph(reader, SavedLocation(highlight.locator, highlight.locator))
            }

            close(activity)
            activity = launchReader(book)
            reader = navigator(activity)
            engine = activity.paginationEngine
            val warm = await("warm complete page-count cache") {
                main { engine.snapshot()?.takeIf { it.total != null && !it.running } }
            }
            assertEquals(warm.totalResources, warm.resumedResources)
            val distinct = main {
                engine.requestSavedPassagePages(bookmarkAnchors + highlightAnchor)
                engine.savedPassagePages.value
            }
            assertTrue(distinct.isEmpty())
            val warmPages = await("warm reference resolution") { engine.savedPassagePages.value.takeIf { it.size == 4 } }
            assertEquals(warmPages[bookmarkAnchors[1]], warmPages[bookmarkAnchors[2]])
            stage("warm map ${warm.resumedResources}/${warm.totalResources}; both bookmarks share page ${warmPages[bookmarkAnchors[1]]}")
            checkedBookmarkLabel(activity, reader, second)

            main { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            activity = await("landscape reader with new geometry") {
                main {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<ReaderActivity>()
                        .firstOrNull { it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
                }
            }
            reader = navigator(activity)
            engine = activity.paginationEngine
            checkedBookmarkLabel(activity, reader, second)
            checkedHighlightLabel(activity, "A note over several pages", notes = true)
            applyLayout(activity, layouts.last().copy(fontSize = 90, scroll = true))
            assertTrue(engine.savedPassagePages.value.isEmpty())
            showControls(activity)
            await("reader settled in scroll mode") {
                listOf(R.string.reader_bookmark_add, R.string.reader_bookmark_remove, R.string.reader_bookmarks_manage_visible)
                    .firstNotNullOfOrNull { node(app.getString(it))?.takeIf(AccessibilityNodeInfo::isEnabled) }
            }
            tap(app.getString(R.string.saved_passages))
            val scrollExcerpt = checkNotNull(second.record.excerpt)
            showPassageRow(scrollExcerpt)
            assertEquals(null, pageLabelFor(scrollExcerpt))
            activate(scrollExcerpt)
            await("scroll-mode passage opens independently of numbering") { true.takeIf { node(app.getString(R.string.close)) == null } }
            assertBookmarkGlyph(reader, second.location)
            close(activity)
            report.putString("cache_and_layout", "warm=${warm.resumedResources}/${warm.totalResources}, cold and invalidated labels checked against footer, warm same-page bookmarks, scroll fallback")
        }
    }

    @Test fun largePassageCollectionUsesBatchedResolutionAndWarmReferences() = runBlocking {
        withFixture(secondResource = true) { book, report ->
            val activity = launchReader(book)
            val reader = navigator(activity)
            val engine = activity.paginationEngine
            val links = library.openBook(book.bookId).use { it.publication.readingOrder }
            main {
                engine.automaticStartEnabled = false
                engine.invalidate("Benchmark uncached layout")
            }
            await("initial count worker stopped") { main { true.takeIf { engine.snapshot()?.running != true } } }
            startPageCount(engine, useCache = false)
            val baseline = await("baseline map without requests") { main { engine.snapshot()?.takeIf { it.total != null && !it.running } } }
            val anchorGroups = mutableListOf<List<PassagePageAnchor>>()
            for ((spineIndex, link) in links.withIndex()) {
                main { reader.go(link, animated = false) }
                await("resource $spineIndex") {
                    main { reader.currentLocator.value }.takeIf { it.href.removeFragment().isEquivalent(link.url()) }
                }
                val native = main { reader.currentLocator.value }
                val dom = main {
                    reader.evaluateJavascript("""
                        (() => {
                            const node = document.getElementById('long').firstChild;
                            return [...node.data.matchAll(/Lantern \d+/g)].slice(0, 180).map(match => [match.index, match[0]]);
                        })()
                    """.trimIndent())
                }
                val points = JSONArray(dom)
                val anchors = (0 until points.length()).map { i ->
                    val point = points.getJSONArray(i)
                    val offset = point.getInt(0)
                    val range = mapOf("start" to mapOf("cssSelector" to "body > :nth-child(1)", "textNodeIndex" to 0, "charOffset" to offset))
                    val locator = native.copy(
                        locations = native.locations.copy(otherLocations = mapOf("domRange" to range, "kanaTextOffset" to offset)),
                        text = Locator.Text(highlight = point.getString(1)),
                    )
                    library.saveBookmark(book, SavedLocation(native, locator), "Batch $spineIndex", spineIndex, i.toLong())
                    checkNotNull(locator.passagePageAnchor())
                }
                anchorGroups += anchors
            }
            assertEquals(360, library.bookmarks(book).first().size)
            main { engine.invalidate("Benchmark with visible passage requests") }
            val firstWindow = anchorGroups.first().take(16)
            main { engine.requestSavedPassagePages(firstWindow) }
            startPageCount(engine, useCache = false)
            val measured = await("count map with an opportunistic batch") { main { engine.snapshot()?.takeIf { it.total != null && !it.running } } }
            assertEquals(baseline.counts, measured.counts)
            await("first batch during pagination") { engine.savedPassagePages.value.takeIf { it.keys.containsAll(firstWindow) } }
            val windows = anchorGroups.flatMap { it.chunked(16) }
            val pssBefore = Debug.getPss()
            var pssPeak = pssBefore
            val frameIntervals = mutableListOf<Long>()
            val trace = object : Choreographer.FrameCallback {
                var previous = 0L
                override fun doFrame(frameTimeNanos: Long) {
                    if (previous != 0L) frameIntervals.add((frameTimeNanos - previous) / 1_000_000)
                    previous = frameTimeNanos
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
            val times = coroutineScope {
                val memory = launch(Dispatchers.Default) {
                    while (true) {
                        pssPeak = maxOf(pssPeak, Debug.getPss())
                        delay(200)
                    }
                }
                main { Choreographer.getInstance().postFrameCallback(trace) }
                try {
                    windows.map { window ->
                        val start = SystemClock.elapsedRealtime()
                        main { engine.requestSavedPassagePages(window) }
                        val pages = withTimeout(15_000) {
                            engine.savedPassagePages.first { it.keys.containsAll(window) }
                        }
                        assertTrue(pages.values.all { it in 1L..checkNotNull(measured.total) })
                        SystemClock.elapsedRealtime() - start
                    }
                } finally {
                    main { Choreographer.getInstance().removeFrameCallback(trace) }
                    memory.cancel()
                }
            }
            main { engine.requestSavedPassagePages(emptyList()) }
            await("passage worker released") {
                main { true.takeIf { activity.supportFragmentManager.findFragmentByTag(PaginationEngine.WorkerTag) == null } }
            }
            val warmStart = SystemClock.elapsedRealtime()
            main { engine.requestSavedPassagePages(firstWindow) }
            assertTrue(engine.savedPassagePages.value.keys.containsAll(firstWindow))
            val warmMs = SystemClock.elapsedRealtime() - warmStart
            val sorted = times.sorted()
            report.putString("saved_page_benchmark",
                "entries=360 windows=${times.size} baselineCountMs=${baseline.elapsedMs} countWithDemandMs=${measured.elapsedMs} " +
                    "medianWindowMs=${sorted[sorted.size / 2]} maxWindowMs=${sorted.last()} warmWindowMs=$warmMs " +
                    "appPssBeforeKiB=$pssBefore appPssPeakKiB=$pssPeak frameIntervals=${frameIntervals.size} " +
                    "frameIntervalsOver32ms=${frameIntervals.count { it > 32 }} maxFrameIntervalMs=${frameIntervals.maxOrNull()}")
            close(activity)
        }
    }

    @Test fun rtlSavedPageMatchesTheReaderFooter() = runBlocking {
        withFixture(secondResource = true, rtl = true) { book, report ->
            val activity = launchReader(book)
            val reader = navigator(activity)
            val spine = library.openBook(book.bookId).use { it.publication.readingOrder }
            main { reader.go(spine.last(), animated = false) }
            await("second RTL resource") {
                main { reader.currentLocator.value }.takeIf { it.href.removeFragment().isEquivalent(spine.last().url()) }
            }
            main { reader.goForward(animated = false) }
            await("page in RTL resource") {
                main { reader.currentLocator.value.locations.progression }?.takeIf { it > 0 }
            }
            val bookmark = saveVisibleBookmark(book, activity)
            val page = checkedBookmarkLabel(activity, reader, bookmark)
            val completed = checkNotNull(main { activity.paginationEngine.snapshot() })
            assertTrue(page > completed.counts.first())
            report.putString("rtl_page", "$page / ${completed.total}")
            close(activity)
        }
    }

    @Test fun fixedLayoutBookmarksRemainUsableWithoutDerivedReferences() = runBlocking {
        withBook("Fixed layout fixture", fixed = true) { book ->
            val activity = launchReader(book)
            await("fixed-layout reader footer") {
                main {
                    activity.findViewById<TextView>(R.id.reader_page_number).text.toString().takeIf { it == "1 / 1" }
                }
            }
            val bookmark = saveVisibleBookmark(book, activity)
            assertEquals(null, bookmark.passagePageAnchor())
            tap(app.getString(R.string.saved_passages))
            val chapter = bookmark.record.chapter ?: app.getString(R.string.reader_bookmark_unknown_chapter)
            showPassageRow(chapter)
            assertEquals(null, pageLabelFor(chapter))
            assertTrue(activity.paginationEngine.savedPassagePages.value.isEmpty())
            tap(chapter)
            checkFooter(activity, 1)
            close(activity)
        }
    }

    private suspend fun startPageCount(engine: PaginationEngine, useCache: Boolean) {
        await("reader ready to start the page-count worker") { main { true.takeIf { engine.start(useCache) } } }
    }

    private suspend fun checkedBookmarkLabel(
        activity: ReaderActivity,
        reader: EpubNavigatorFragment,
        bookmark: ResolvedBookmark,
        dialogOpen: Boolean = false,
    ): Long {
        if (!dialogOpen) {
            showControls(activity)
            tap(app.getString(R.string.saved_passages))
        }
        val excerpt = checkNotNull(bookmark.record.excerpt)
        showPassageRow(excerpt)
        val page = awaitPageLabel(activity, excerpt)
        stage("bookmark ${bookmark.location.locator.href} offset=${bookmark.location.bookmarkPoint?.charOffset} label=$page")
        activate(excerpt)
        checkFooter(activity, page)
        assertBookmarkGlyph(reader, bookmark.location)
        return page
    }

    private suspend fun checkedHighlightLabel(activity: ReaderActivity, label: String, notes: Boolean): Long {
        showControls(activity)
        tap(app.getString(R.string.saved_passages))
        tap(app.getString(if (notes) R.string.saved_notes else R.string.saved_highlights))
        val page = awaitPageLabel(activity, label)
        stage("$label label=$page")
        activate(label)
        checkFooter(activity, page)
        return page
    }

    private suspend fun checkFooter(activity: ReaderActivity, page: Long) {
        val footer = withTimeoutOrNull(5_000) {
            while (true) {
                val number = main {
                    activity.findViewById<TextView>(R.id.reader_page_number).text.toString().substringBefore('/').trim().toLongOrNull()
                }
                if (number == page && node(app.getString(R.string.close)) == null) return@withTimeoutOrNull number
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        if (footer == null) {
            val number = main {
                activity.findViewById<TextView>(R.id.reader_page_number).text.toString()
            }
            val engine = main { activity.paginationEngine.snapshot() }
            error("Expected saved page $page, saw footer $number, dialogOpen=${node(app.getString(R.string.close)) != null}, snapshot=$engine")
        }
    }

    private fun pageLabelFor(label: String): Long? {
        val row = generateSequence(node(label)) { it.parent }.firstOrNull { it.isClickable } ?: return null
        return descendants(row).mapNotNull {
            it.text?.toString()?.takeIf { text -> text.startsWith("Page ") }?.substringAfter("Page ")?.toLongOrNull()
        }.singleOrNull()
    }

    private suspend fun awaitPageLabel(activity: ReaderActivity, label: String): Long {
        return withTimeoutOrNull(9_000) {
            while (true) {
                val page = pageLabelFor(label)
                if (page != null) return@withTimeoutOrNull page
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } ?: run {
            val snapshot = main { activity.paginationEngine.snapshot() }
            val pages = activity.paginationEngine.savedPassagePages.value.map { (anchor, page) ->
                "${anchor.href}:${anchor.range?.start?.charOffset}=$page"
            }
            error("No label for '${label.take(40)}'. Derived pages=$pages, snapshot=$snapshot")
        }
    }

    private suspend fun showPassageRow(label: String) {
        repeat(5) {
            if (node(label) != null) return
            val list = descendants(instrumentation.uiAutomation.rootInActiveWindow).firstOrNull { it.isScrollable }
            list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            delay(250)
        }
        find(label)
    }

    private suspend fun saveVisibleBookmark(book: Book, activity: ReaderActivity): ResolvedBookmark {
        val prior = library.bookmarks(book).first().map { it.record.bookmarkId }.toSet()
        showControls(activity)
        tap(app.getString(R.string.reader_bookmark_add))
        return await("bookmark write from top-bar action") {
            library.bookmarks(book).first().singleOrNull { it.record.bookmarkId !in prior }
        }
    }

    private suspend fun verifyBookmark(reader: EpubNavigatorFragment, saved: SavedLocation) {
        val anchor = checkNotNull(saved.reflowAnchor)
        assertEquals(PassageArrival.Verified, main { reader.goToPassage(anchor, anchor) })
        assertBookmarkGlyph(reader, saved)
    }

    private suspend fun assertBookmarkGlyph(reader: EpubNavigatorFragment, saved: SavedLocation) {
        val point = checkNotNull(saved.bookmarkPoint)
        // Inspect the actual glyph independently of the production probe and Readium return value.
        val visible = main {
            reader.evaluateJavascript("""
                (() => {
                    const node = document.querySelector(${JSONObject.quote(point.cssSelector)}).firstChild;
                    const range = document.createRange();
                    range.setStart(node, ${point.charOffset ?: 0});
                    range.setEnd(node, ${(point.charOffset ?: 0) + 1});
                    const rect = range.getBoundingClientRect();
                    return rect.width > 0 && rect.left < innerWidth && rect.right > 0 && rect.bottom > 0 && rect.top < innerHeight;
                })()
            """.trimIndent())
        }
        assertEquals("true", visible)
    }

    private fun visibleElement(id: String) = """
        (() => {
            const rect = document.getElementById('$id').getBoundingClientRect();
            return rect.width > 0 && rect.left < innerWidth && rect.right > 0 && rect.bottom > 0 && rect.top < innerHeight;
        })()
    """.trimIndent()

    private fun highlightCoversQuote(id: String) = """
        (() => {
            const text = document.getElementById('$id').firstChild;
            const start = text.data.indexOf('Same repeated quotation');
            const range = document.createRange();
            range.setStart(text, start);
            range.setEnd(text, start + 4);
            const quote = range.getBoundingClientRect();
            return [...document.querySelectorAll('[data-group=kana-highlights] > [data-style] > *')].some(box => {
                const marker = box.getBoundingClientRect();
                return marker.left < quote.right && marker.right > quote.left &&
                    marker.top < quote.bottom && marker.bottom > quote.top;
            });
        })()
    """.trimIndent()

    private suspend fun selectQuote(
        reader: EpubNavigatorFragment,
        id: String,
        quote: String = "Same repeated quotation",
    ): Locator = main {
        reader.evaluateJavascript("""
            (() => {
                const node = document.getElementById('$id').firstChild;
                const quote = ${JSONObject.quote(quote)};
                const offset = node.data.indexOf(quote);
                const range = document.createRange();
                range.setStart(node, offset);
                range.setEnd(node, offset + quote.length);
                window.getSelection().removeAllRanges();
                window.getSelection().addRange(range);
            })()
        """.trimIndent())
        reader.withSelectionRange(checkNotNull(reader.currentSelection()).locator).also { reader.clearSelection() }
    }

    private suspend fun selectTextRange(reader: EpubNavigatorFragment, id: String, start: Int, end: Int): Locator = main {
        reader.evaluateJavascript("""
            (() => {
                const node = document.getElementById('$id').firstChild;
                let start = $start;
                while (/\s/.test(node.data[start])) start++;
                const range = document.createRange();
                range.setStart(node, start);
                range.setEnd(node, $end);
                window.getSelection().removeAllRanges();
                window.getSelection().addRange(range);
            })()
        """.trimIndent())
        reader.withSelectionRange(checkNotNull(reader.currentSelection()).locator).also { reader.clearSelection() }
    }

    private suspend fun applyLayout(activity: ReaderActivity, layout: ReaderLayout) {
        app.readerAppearance.updateLayout { layout }
        val reader = navigator(activity)
        await("effective font size ${layout.fontSize}") {
            main { reader.settings.value.fontSize }.takeIf {
                kotlin.math.abs(it - layout.fontSize / 100.0 * activity.resources.configuration.fontScale) < 0.01
            }
        }
        delay(850)
    }

    private suspend fun showControls(activity: ReaderActivity) {
        val label = app.getString(R.string.saved_passages)
        val tapHeights = listOf(0.5, 0.78, 0.22, 0.65, 0.32)
        var attempt = 0
        await("visible floating reader controls") {
            node(label) ?: run {
                val rect = main {
                    Rect().also { activity.findViewById<android.view.View>(R.id.publication_container).getGlobalVisibleRect(it) }
                }
                // A highlighted passage can intercept the tap. Try another part
                // of the reader's central tap area while keeping away from page-turn edges.
                val y = rect.top + (rect.height() * tapHeights[attempt++ % tapHeights.size]).toInt()
                input("input tap ${rect.centerX()} $y")
                delay(600)
                node(label)
            }
        }
    }

    private fun launchReader(book: Book) = instrumentation.startActivitySync(
        ReaderActivity.intent(app, book.bookId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ) as ReaderActivity

    private suspend fun navigator(activity: ReaderActivity): EpubNavigatorFragment = await("loaded EPUB navigator") {
        val reader = main { activity.supportFragmentManager.findFragmentByTag("epub") as? EpubNavigatorFragment }
        reader?.takeIf {
            withTimeoutOrNull(1200) { main { it.evaluateJavascript("document.readyState") } } == "\"complete\""
        }
    }

    private suspend fun close(activity: ReaderActivity) {
        main { if (!activity.isDestroyed) activity.finish() }
        await("reader closed") { main { true.takeIf { activity.isDestroyed } } }
    }

    private suspend fun tap(label: String, occurrence: Int = 0) {
        val target = find(label, occurrence)
        val rect = Rect().also(target::getBoundsInScreen)
        input("input tap ${rect.centerX()} ${rect.centerY()}")
    }

    private suspend fun activate(label: String) {
        val target = find(label)
        val clickable = generateSequence(target) { it.parent }.first { it.isClickable }
        assertTrue("Could not activate '$label'", clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun input(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).use { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).readBytes()
        }
    }

    private suspend fun find(label: String, occurrence: Int = 0, byClass: Boolean = false) =
        await("control '$label' at index $occurrence") { node(label, occurrence, byClass) }

    private fun descendants(node: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
        if (node != null) {
            yield(node)
            for (index in 0 until node.childCount) yieldAll(descendants(node.getChild(index)))
        }
    }

    private fun node(label: String, occurrence: Int = 0, byClass: Boolean = false): AccessibilityNodeInfo? {
        return descendants(instrumentation.uiAutomation.rootInActiveWindow).filter {
            if (byClass) it.className?.toString() == label
            else it.text?.toString() == label || it.contentDescription?.toString() == label
        }.drop(occurrence).firstOrNull()
    }

    private suspend fun <T : Any> await(description: String, check: suspend () -> T?): T =
        checkNotNull(withTimeoutOrNull(15_000) {
            var result = check()
            while (result == null) {
                delay(100)
                result = check()
            }
            result
        }) { "Timed out waiting for $description" }

    private suspend fun <T> main(block: suspend () -> T) = withContext(Dispatchers.Main.immediate) { block() }

    private fun stage(label: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("saved_passages", label) })
    }

    private suspend fun withFixture(
        secondResource: Boolean = false,
        rtl: Boolean = false,
        block: suspend (Book, Bundle) -> Unit,
    ) {
        val original = app.readerAppearance.appearance.filterNotNull().first()
        val report = Bundle()
        try {
            app.readerAppearance.updateLayout { large }
            withBook("Anchor fixture", secondResource, rtl) { block(it, report) }
            instrumentation.sendStatus(0, report)
        } finally {
            app.readerAppearance.updateLayout { original.layout }
        }
    }

    private suspend fun withBook(
        title: String,
        secondResource: Boolean = false,
        rtl: Boolean = false,
        fixed: Boolean = false,
        block: suspend (Book) -> Unit,
    ) {
        val book = importFixture(title, secondResource, rtl, fixed)
        try {
            block(book)
        } finally {
            val active = main {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<ReaderActivity>().firstOrNull { it.intent.getStringExtra("bookId") == book.bookId }
            }
            active?.let { close(it) }
            library.deleteBook(book.bookId)
        }
    }

    private suspend fun importFixture(
        title: String,
        secondResource: Boolean = false,
        rtl: Boolean = false,
        fixed: Boolean = false,
    ): Book {
        val name = "saved-passages-${UUID.randomUUID()}.epub"
        val epub = fixture(title, secondResource, rtl, fixed)
        assertEquals(ImportResult.Added, library.importBook(name) { epub.inputStream() })
        return library.library.first { rows -> rows.any { it.book.sourceName == name } }
            .single { it.book.sourceName == name }.book
    }

    private fun fixture(title: String, secondResource: Boolean, rtl: Boolean, fixed: Boolean): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun entry(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
            val longText = (1..380).joinToString(" ") {
                if (rtl) "أضاء المصباح $it النهر بينما عادت القوارب بهدوء إلى المنزل."
                else "Lantern $it glowed on the river as the boats drifted quietly home."
            }
            val repeat = "quiet background before the passage ".repeat(9) +
                "Same repeated quotation " + "and quiet background after the passage ".repeat(9)
            val firstItem = if (secondResource) """<item id="first" href="first.xhtml" media-type="application/xhtml+xml"/>""" else ""
            val firstRef = if (secondResource) """<itemref idref="first"/>""" else ""
            val direction = if (rtl) "rtl" else "ltr"
            val language = if (rtl) "ar" else "en"
            val layout = if (fixed) """<meta property="rendition:layout">pre-paginated</meta>""" else ""
            val viewport = if (fixed) """<meta name="viewport" content="width=600,height=800"/>""" else ""
            val content = if (fixed) "<p>A fixed-layout page.</p>" else """
                <p id="long">$longText</p><p id="repeat-a">$repeat</p><p>$longText</p><p id="repeat-b">$repeat</p>
                <p id="legacy">Older saved passage from the quote-only format.</p>
            """.trimIndent()
            entry("mimetype", "application/epub+zip")
            entry("META-INF/container.xml", """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent())
            entry("OEBPS/content.opf", """
                <package version="3.0" unique-identifier="id" xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>$title</dc:title><dc:language>$language</dc:language><dc:identifier id="id">${UUID.randomUUID()}</dc:identifier>
                    <meta property="dcterms:modified">2026-01-01T00:00:00Z</meta>
                    $layout
                  </metadata>
                  <manifest>
                    $firstItem
                    <item id="text" href="text.xhtml" media-type="application/xhtml+xml"/>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                  </manifest>
                  <spine page-progression-direction="$direction">$firstRef<itemref idref="text"/></spine>
                </package>
            """.trimIndent())
            entry("OEBPS/nav.xhtml", """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                  <head><title>$title</title></head>
                  <body><nav epub:type="toc"><ol><li><a href="text.xhtml">$title</a></li></ol></nav></body>
                </html>
            """.trimIndent())
            entry("OEBPS/text.xhtml", """
                <html xmlns="http://www.w3.org/1999/xhtml">
                  <head><title>$title</title>$viewport<style>p { line-height: 1.45; margin-bottom: 1em; }</style></head>
                  <body dir="$direction">$content</body>
                </html>
            """.trimIndent())
            if (secondResource) {
                entry("OEBPS/first.xhtml", """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                      <head><title>Earlier resource</title></head>
                      <body dir="$direction"><p id="long">Introduction to the lantern tale. $longText</p></body>
                    </html>
                """.trimIndent())
            }
        }
        return output.toByteArray()
    }
}
