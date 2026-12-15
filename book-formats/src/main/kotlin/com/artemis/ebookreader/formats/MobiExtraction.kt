package com.artemis.ebookreader.formats

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.DataInputStream
import java.io.File
import java.io.FilterInputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class MobiPart(val kind: String, val uid: Int, val bytes: ByteArray)
internal class MobiData(
    val metadata: Map<String, List<String>>,
    val parts: List<MobiPart>,
    val variant: Int,
    val isolatedUid: Int,
    val peakKiB: Int,
)

private class ParserConnection : ServiceConnection {
    val ready = CountDownLatch(1)
    @Volatile var endpoint: IBinder? = null
    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        endpoint = service
        ready.countDown()
    }
    override fun onServiceDisconnected(name: ComponentName) {
        endpoint = null
        ready.countDown()
    }
    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
}

private fun IBinder.request(code: Int, write: (Parcel) -> Unit = {}) {
    val data = Parcel.obtain()
    try {
        write(data)
        if (!transact(code, data, null, IBinder.FLAG_ONEWAY)) invalid()
    } finally {
        data.recycle()
    }
}

// Run on the repository's IO dispatcher. Polling bounds cancellation latency even
// when the isolated native decoder has not yet produced a single output record.
internal fun extractMobi(context: Context, file: File, check: () -> Unit): MobiData {
    check(Looper.myLooper() != Looper.getMainLooper())
    limit(file.length() in 78L..96L * 1024 * 1024)
    check()
    val connection = ParserConnection()
    val intent = Intent(context, MobiExtractionService::class.java)
    val bound = if (Build.VERSION.SDK_INT >= 29) {
        context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE,
            UUID.randomUUID().toString().replace("-", ""), context.mainExecutor, connection)
    } else context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    if (!bound) throw ConversionFailure(ConversionProblem.Parser)
    var complete = false
    try {
        val deadline = SystemClock.elapsedRealtime() + 90000
        fun active() {
            check()
            if (SystemClock.elapsedRealtime() >= deadline) throw ConversionFailure(ConversionProblem.Parser)
        }
        while (!connection.ready.await(100, TimeUnit.MILLISECONDS)) active()
        val endpoint = connection.endpoint ?: throw ConversionFailure(ConversionProblem.Parser)
        val (read, write) = ParcelFileDescriptor.createPipe()
        read.use {
            write.use {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { source ->
                    endpoint.request(EXTRACT) { parcel ->
                        parcel.writeFileDescriptor(source.fileDescriptor)
                        parcel.writeFileDescriptor(write.fileDescriptor)
                    }
                }
            }
            val poll = arrayOf(StructPollfd().apply {
                fd = read.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            })
            val stream = object : FilterInputStream(ParcelFileDescriptor.AutoCloseInputStream(read)) {
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    do { active() } while (Os.poll(poll, 100) == 0)
                    return super.read(bytes, off, minOf(len, 65536))
                }
            }
            return DataInputStream(stream.buffered(65536)).use { input ->
                readExtraction(input).also { complete = true }
            }
        }
    } catch (error: ConversionFailure) {
        throw error
    } catch (error: java.util.concurrent.CancellationException) {
        throw error
    } catch (error: Exception) {
        throw ConversionFailure(ConversionProblem.Parser, error)
    } finally {
        if (!complete) runCatching { connection.endpoint?.request(ABORT) }
        context.unbindService(connection)
    }
}

// An isolated decoder is untrusted too. Validate lengths before allocating and
// never accept its filenames, URLs or serialized objects.
private fun readExtraction(input: DataInputStream): MobiData {
    val uid = input.readInt()
    safe(uid != Process.myUid())
    val metadata = mutableMapOf<String, MutableList<String>>()
    val parts = mutableListOf<MobiPart>()
    var remaining = 64 * 1024 * 1024
    var markup = 16 * 1024 * 1024
    var fields = 0
    while (true) {
        val kind = input.readUTF()
        if (kind.isEmpty()) break
        val index = input.readInt()
        val length = input.readInt()
        limit(length in 0..remaining && kind.length <= 32)
        remaining -= length
        if (index == -1) {
            limit(++fields <= 512 && length <= 65536)
            val value = ByteArray(length).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
            metadata.getOrPut(kind) { mutableListOf() }.add(value)
        } else {
            limit(index in 0..65535 && parts.size < 2048)
            if (kind == "html") {
                limit(length <= markup)
                markup -= length
            } else limit(length <= 8 * 1024 * 1024)
            parts += MobiPart(kind, index, ByteArray(length).also(input::readFully))
        }
    }
    val status = input.readInt()
    val peak = input.readInt()
    return when (status) {
        0, 1, 2 -> MobiData(metadata, parts, status, uid, peak)
        -2 -> throw ConversionFailure(ConversionProblem.Protected)
        -3 -> throw ConversionFailure(ConversionProblem.UnsupportedMobi)
        -4 -> throw ConversionFailure(ConversionProblem.Limit)
        else -> throw ConversionFailure(ConversionProblem.Invalid)
    }
}
