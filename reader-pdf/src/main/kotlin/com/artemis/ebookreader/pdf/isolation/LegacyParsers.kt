package com.artemis.ebookreader.pdf.isolation

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// A service component is exclusive from before binding through process death.
// A binding with no confirmed death remains unavailable until the host restarts.
internal class LegacyParsers(services: List<Class<*>>) {
    private val available = ArrayBlockingQueue(services.size, true, services)

    fun acquire(stopped: () -> Boolean): Lease {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!stopped() && System.nanoTime() - until < 0) {
            val service = available.poll(100, TimeUnit.MILLISECONDS)
            if (service != null) return Lease(service)
        }
        throw ParserLost()
    }

    inner class Lease(val service: Class<*>) {
        private val returned = AtomicBoolean()

        fun release() {
            if (returned.compareAndSet(false, true)) check(available.offer(service))
        }
    }
}
