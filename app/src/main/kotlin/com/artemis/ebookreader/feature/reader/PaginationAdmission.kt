package com.artemis.ebookreader.feature.reader

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Main-thread admission state. Waiting never stops an already admitted WebView operation. */
internal class PaginationAdmission(private val now: () -> Long) {
    private data class Foreground(val touching: Boolean, val rendering: Boolean, val layout: Boolean, val settledAt: Long)
    private val foreground = MutableStateFlow(Foreground(false, false, false, now()))

    fun touch(active: Boolean) {
        val state = foreground.value
        if (state.touching != active) foreground.value = state.copy(touching = active, settledAt = now())
    }

    fun rendering(active: Boolean, updateSettleTime: Boolean = true) {
        val state = foreground.value
        foreground.value = state.copy(rendering = active, settledAt = if (updateSettleTime) now() else state.settledAt)
    }

    fun layout(active: Boolean) {
        val state = foreground.value
        foreground.value = state.copy(layout = active, settledAt = now())
    }

    fun reset() {
        foreground.value = Foreground(false, false, false, now())
    }

    suspend fun await(quietMs: Long, earliestSettle: Long): Long {
        while (true) {
            val state = foreground.value
            if (state.touching || state.rendering || state.layout) {
                foreground.first { it != state }
            } else {
                val remaining = maxOf(state.settledAt, earliestSettle) + quietMs - now()
                if (remaining <= 0) return maxOf(state.settledAt, earliestSettle)
                withTimeoutOrNull(remaining) { foreground.first { it != state } }
            }
        }
    }
}
