package com.artemis.ebookreader.pdf.isolation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import com.artemis.ebookreader.pdf.PdfCapability
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

internal class PdfParserConnection(
    private val context: Context,
    private val signal: CancellationSignal,
    private val onTimeout: () -> Unit = {},
) :
    ServiceConnection, IBinder.DeathRecipient {
    private companion object {
        val permits = Semaphore(10)
        val legacy = LegacyParsers(listOf(
            PdfParsingService::class.java, LegacyParser2::class.java,
            LegacyParser3::class.java, LegacyParser4::class.java,
        ))
        // A stuck framework unbind must never occupy a deadline thread.
        val cleanup = Executors.newFixedThreadPool(10) { Thread(it, "pdf-unbind") }
    }

    private val token = Binder()
    private val ready = CountDownLatch(1)
    val lifetime = Lifetime()
    private val state = Any()
    private var bound = false
    private var unbound = false
    private var dead = false
    private var submitted = false
    private var lease: LegacyParsers.Lease? = null
    @Volatile private var remote: IBinder? = null
    val stopped get() = lifetime.stopped() || signal.isCanceled

    fun connect() {
        PdfCapability.requireAvailable()
        check(Looper.myLooper() != Looper.getMainLooper())
        signal.throwIfCanceled()
        HostPixels.initialize(context)
        signal.setOnCancelListener { close() }
        val slot = if (Build.VERSION.SDK_INT < 29) legacy.acquire { stopped } else null
        synchronized(state) {
            if (stopped || !permits.tryAcquire()) {
                slot?.release()
                throw ParserLost()
            }
            lease = slot
            bound = true
        }
        deadline(10_000L) {
            val intent = Intent(context, slot?.service ?: PdfParsingService::class.java)
            synchronized(state) {
                if (!bound) throw ParserLost()
            }
            val accepted = if (Build.VERSION.SDK_INT >= 29) {
                context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE,
                    "pdf" + UUID.randomUUID().toString().replace("-", ""), context.mainExecutor, this)
            } else context.bindService(intent, this, Context.BIND_AUTO_CREATE)
            if (!accepted) throw ParserLost()
            ready.await()
            if (stopped || remote == null) throw ParserLost()
        }
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        if (stopped) return
        try {
            service.linkToDeath(this, 0)
            synchronized(state) {
                if (bound && !stopped && remote == null) {
                    remote = service
                    ready.countDown()
                    return
                }
            }
            if (!stopped) fail()
        } catch (_: RemoteException) {
            binderDied()
        }
    }

    override fun onNullBinding(name: ComponentName) = fail()
    override fun onBindingDied(name: ComponentName) = fail()
    override fun onServiceDisconnected(name: ComponentName) = fail()
    override fun binderDied() {
        fail()
        synchronized(state) {
            dead = true
            if (unbound) lease?.release()
        }
    }

    fun <T> deadline(timeoutMs: Long = Wire.TIMEOUT_MS, action: () -> T): T {
        if (stopped) throw ParserLost()
        return RequestDeadline.run(timeoutMs, { disconnect(!signal.isCanceled, timedOut = true) }, action)
    }

    fun send(op: Int, write: Parcel.() -> Unit) {
        val binder = synchronized(state) {
            if (!bound || stopped) throw ParserLost()
            submitted = true
            remote ?: throw ParserLost()
        }
        val data = Parcel.obtain()
        try {
            data.writeInt(Wire.VERSION)
            data.writeStrongBinder(token)
            data.write()
            if (!binder.transact(op, data, null, IBinder.FLAG_ONEWAY)) throw ParserLost()
        } finally {
            data.recycle()
        }
    }

    fun fail() = disconnect(!signal.isCanceled)
    fun close() = disconnect(false)

    private fun disconnect(failure: Boolean, timedOut: Boolean = false) {
        synchronized(state) {
            if (!bound) return
            bound = false
            remote = null
            ready.countDown()
        }
        // Never submit CLOSE here. The parser may be stuck inside Binder.
        cleanup.execute {
            try {
                context.unbindService(this)
                synchronized(state) {
                    unbound = true
                    if (dead || !submitted) lease?.release()
                }
            } catch (_: IllegalArgumentException) {
                // A failed bind may have no registered ServiceConnection.
                synchronized(state) { if (!submitted) lease?.release() }
            } finally {
                permits.release()
            }
        }
        try {
            if (timedOut && failure) onTimeout()
        } finally {
            lifetime.end(failure)
        }
    }
}
