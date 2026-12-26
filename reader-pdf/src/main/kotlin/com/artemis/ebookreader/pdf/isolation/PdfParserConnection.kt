package com.artemis.ebookreader.pdf.isolation

import com.artemis.ebookreader.pdf.PdfCapability
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Semaphore

internal class PdfParserConnection(private val context: Context, private val signal: CancellationSignal) :
    ServiceConnection, IBinder.DeathRecipient {
    private companion object {
        // Eight reader tasks plus inspection headroom. Never start unlimited isolated processes.
        val permits = Semaphore(10)
    }

    private val token = Binder()
    private val ready = CountDownLatch(1)
    val lifetime = Lifetime()
    private var bound = false
    @Volatile private var remote: IBinder? = null
    val stopped get() = lifetime.stopped() || signal.isCanceled

    fun connect() {
        PdfCapability.requireAvailable()
        check(Looper.myLooper() != Looper.getMainLooper())
        signal.throwIfCanceled()
        val intent = Intent(context, PdfParsingService::class.java)
        if (!permits.tryAcquire()) throw ParserLost()
        bound = true
        val accepted = if (Build.VERSION.SDK_INT >= 29) {
            context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE,
                "pdf" + UUID.randomUUID().toString().replace("-", ""), context.mainExecutor, this)
        } else context.bindService(intent, this, Context.BIND_AUTO_CREATE)
        if (!accepted) throw ParserLost()
        val until = SystemClock.elapsedRealtime() + 10000L
        while (!ready.await(100, TimeUnit.MILLISECONDS)) {
            signal.throwIfCanceled()
            if (SystemClock.elapsedRealtime() >= until) throw ParserLost()
        }
        if (stopped || remote == null) throw ParserLost()
    }

    @Synchronized
    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        if (lifetime.stopped()) return
        try {
            service.linkToDeath(this, 0)
            remote = service
            ready.countDown()
        } catch (_: RemoteException) {
            binderDied()
        }
    }

    override fun onNullBinding(name: ComponentName) = binderDied()
    override fun onBindingDied(name: ComponentName) = binderDied()
    override fun onServiceDisconnected(name: ComponentName) = binderDied()
    override fun binderDied() {
        lifetime.end(true)
        ready.countDown()
    }

    fun send(op: Int, write: Parcel.() -> Unit) {
        val binder = remote ?: throw ParserLost()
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

    @Synchronized
    fun close() {
        lifetime.end(false)
        if (bound) {
            bound = false
            runCatching { send(Wire.CLOSE) {} }
            runCatching { remote?.unlinkToDeath(this, 0) }
            runCatching { context.unbindService(this) }
            remote = null
            permits.release()
        }
    }
}
