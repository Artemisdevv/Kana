package com.artemis.ebookreader.pdf.isolation

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object RequestDeadline {
    private val timers = ScheduledThreadPoolExecutor(2) { task ->
        Thread(task, "pdf-deadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    fun <T> run(timeoutMs: Long, expire: () -> Unit, action: () -> T): T {
        val pending = AtomicBoolean(true)
        val timer = timers.schedule({
            if (pending.compareAndSet(true, false)) expire()
        }, timeoutMs, TimeUnit.MILLISECONDS)
        try {
            val result = action()
            if (!pending.compareAndSet(true, false)) throw ParserLost()
            return result
        } finally {
            pending.set(false)
            timer.cancel(false)
        }
    }
}
