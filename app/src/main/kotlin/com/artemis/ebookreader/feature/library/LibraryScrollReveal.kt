package com.artemis.ebookreader.feature.library

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.ui.Motion
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

internal class LibraryScrollReveal {
    private val seen = mutableStateSetOf<String>()
    private val running = mutableStateMapOf<String, Reveal>()

    fun settle() = running.clear()

    fun update(visible: List<String>, animate: Boolean, settle: Boolean) {
        if (settle) settle()
        else if (running.isNotEmpty()) running.keys.retainAll(visible.toSet())
        var index = 0
        for (id in visible) {
            if (seen.add(id) && animate) {
                running[id] = Reveal(stagger = index.coerceAtMost(2) * 36)
                index++
            }
        }
    }

    @Composable
    fun modifier(bookId: String, hideUntilVisible: () -> Boolean): Modifier {
        val reveal = running[bookId]
        if (reveal != null) {
            LaunchedEffect(reveal) {
                reveal.progress.animateTo(1f, Motion.reveal(reveal.stagger))
                if (running[bookId] === reveal) running.remove(bookId)
            }
        }
        return Modifier.graphicsLayer {
            val progress = running[bookId]?.progress?.value
                ?: if (hideUntilVisible() && bookId !in seen) 0f else 1f
            alpha = progress
            translationY = 16.dp.toPx() * (1f - progress)
        }
    }

    private class Reveal(val stagger: Int) {
        val progress = Animatable(0f)
    }
}

private data class VisibleBook(val id: String, val top: Int)
private data class LibraryViewport(
    val books: List<VisibleBook>,
    val scrolling: Boolean,
    val animationsEnabled: Boolean,
)

@Composable
internal fun trackLibraryViewport(
    reveals: LibraryScrollReveal,
    books: List<*>,
    active: Boolean,
    grid: LazyGridState?,
    list: LazyListState?,
    columns: Int,
    wide: Boolean,
    bottomPadding: Dp,
): () -> Boolean {
    val fastScrollPxPerSecond = with(LocalDensity.current) { 1800.dp.toPx() }
    val excludedBottom = with(LocalDensity.current) { bottomPadding.roundToPx() }
    var tracking by remember(books, grid, list, columns, wide, active, excludedBottom) { mutableStateOf(false) }
    LaunchedEffect(reveals, books, grid, list, columns, wide, active, fastScrollPxPerSecond, excludedBottom) {
        if (!active) return@LaunchedEffect
        val scale = coroutineContext[MotionDurationScale]
        var previous = emptyList<VisibleBook>()
        var previousTime = 0L
        snapshotFlow {
            LibraryViewport(
                books = if (grid != null) {
                    val layout = grid.layoutInfo
                    val bottom = layout.viewportEndOffset - excludedBottom
                    layout.visibleItemsInfo.mapNotNull {
                        if (it.key != OperationKey && it.offset.y < bottom) VisibleBook(it.key as String, it.offset.y) else null
                    }
                } else {
                    val layout = checkNotNull(list).layoutInfo
                    val bottom = layout.viewportEndOffset - excludedBottom
                    layout.visibleItemsInfo.mapNotNull {
                        if (it.key != OperationKey && it.offset < bottom) VisibleBook(it.key as String, it.offset) else null
                    }
                },
                scrolling = grid?.isScrollInProgress ?: (list?.isScrollInProgress == true),
                animationsEnabled = scale?.scaleFactor != 0f,
            )
        }.collect { viewport ->
            val now = System.nanoTime()
            val first = previous.isEmpty()
            val fast = viewport.scrolling && !first &&
                isFastScroll(previous, viewport.books, now - previousTime, fastScrollPxPerSecond)
            reveals.update(
                viewport.books.map { it.id },
                animate = viewport.animationsEnabled && viewport.scrolling && !first && !fast,
                settle = first || fast || !viewport.animationsEnabled,
            )
            tracking = viewport.animationsEnabled && viewport.books.isNotEmpty()
            previous = viewport.books
            previousTime = now
        }
    }
    return { active && tracking && (grid?.isScrollInProgress ?: (list?.isScrollInProgress == true)) }
}

private fun isFastScroll(
    previous: List<VisibleBook>,
    current: List<VisibleBook>,
    elapsedNanos: Long,
    limitPxPerSecond: Float,
): Boolean {
    for (book in current) {
        val before = previous.firstOrNull { it.id == book.id } ?: continue
        val elapsedSeconds = elapsedNanos.coerceAtLeast(8_000_000L) / 1_000_000_000f
        return abs(book.top - before.top) > limitPxPerSecond * elapsedSeconds
    }
    return current.isNotEmpty()
}
