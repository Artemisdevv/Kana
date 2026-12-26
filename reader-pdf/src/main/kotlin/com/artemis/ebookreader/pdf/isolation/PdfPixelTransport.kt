package com.artemis.ebookreader.pdf.isolation

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Os.fcntlInt only became public in API 30. Keep the same kernel checks on
// earlier devices without relying on hidden APIs or accepting writable inputs.
@androidx.annotation.Keep
private object LegacyDescriptor {
    init { System.loadLibrary("kana_descriptor") }
    external fun flags(fd: Int, nonBlocking: Boolean): Int
}

private fun ParcelFileDescriptor.flags(nonBlocking: Boolean = false): Int {
    if (android.os.Build.VERSION.SDK_INT < 30) return LegacyDescriptor.flags(fd, nonBlocking)
    val flags = Os.fcntlInt(fileDescriptor, OsConstants.F_GETFL, 0)
    if (nonBlocking) Os.fcntlInt(fileDescriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
    return flags
}

internal fun ParcelFileDescriptor.verifyDocument() {
    val fd = fileDescriptor
    Wire.checkDescriptor(
        flags(), OsConstants.O_ACCMODE, OsConstants.O_RDONLY,
        OsConstants.S_ISREG(Os.fstat(fd).st_mode),
    )
}

// Only the creating side closes its descriptor. Polling avoids cross-thread
// close races and limits both a silent peer and a continuously trickling peer.
internal class Pipe(end: ParcelFileDescriptor, writing: Boolean, private val cancelled: () -> Boolean) {
    private val deadline = SystemClock.elapsedRealtime() + Wire.TIMEOUT_MS
    private val file = end.fileDescriptor
    private val watch = arrayOf(StructPollfd().apply {
        fd = file
        events = (if (writing) OsConstants.POLLOUT else OsConstants.POLLIN).toShort()
    })

    init {
        require(OsConstants.S_ISFIFO(Os.fstat(file).st_mode))
        end.flags(nonBlocking = true)
    }

    private fun ready() {
        do {
            val remaining = deadline - SystemClock.elapsedRealtime()
            val wait = Wire.pollTime(remaining, cancelled())
        } while (Os.poll(watch, wait) == 0)
    }

    fun input() = DataInputStream(object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            ready()
            val n = Os.read(file, b, off, len)
            return if (n == 0) -1 else n
        }
    }.buffered(32768))

    fun output() = DataOutputStream(object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            var sent = 0
            while (sent < len) {
                ready()
                // This nonblocking pipe has one writer per request. Offer the
                // remaining stripe and account for short writes before polling again.
                sent += Os.write(file, b, off + sent, len - sent)
            }
        }
    }.buffered(32768))
}

internal fun allocatePixels(width: Int, height: Int): Bitmap {
    Wire.bytes(width, height)
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
}

// Bounded stripes, independent of frame height. No codec or full-frame byte array.
private inline fun stripes(bitmap: Bitmap, block: (Int, Int, IntArray, ByteBuffer) -> Unit) {
    val rows = maxOf(1, 16384 / bitmap.width)
    val colors = IntArray(rows * bitmap.width)
    val bytes = ByteBuffer.allocate(colors.size * 4).order(ByteOrder.nativeOrder())
    for (y in 0 until bitmap.height step rows) {
        block(y, minOf(rows, bitmap.height - y), colors, bytes)
    }
}

internal fun DataOutputStream.pixels(bitmap: Bitmap, slot: PdfPixelSlot?) {
    try {
        writeInt(bitmap.width)
        writeInt(bitmap.height)
        writeInt(Wire.bytes(bitmap.width, bitmap.height))
        if (slot?.store(bitmap) == true) {
            writeInt(1)
            return
        }
        writeInt(0)
        stripes(bitmap) { y, rows, colors, bytes ->
            bitmap.getPixels(colors, 0, bitmap.width, 0, y, bitmap.width, rows)
            val count = bitmap.width * rows
            bytes.asIntBuffer().put(colors, 0, count)
            write(bytes.array(), 0, count * 4)
        }
    } finally {
        bitmap.recycle()
    }
}

internal fun DataInputStream.pixels(
    width: Int, height: Int, slot: PdfPixelSlot? = null, tolerance: Int = 0,
): Bitmap {
    val (w, h) = Wire.pixelHeader(this, width, height, tolerance)
    val shared = Wire.shared(readInt(), slot != null, Wire.bytes(w, h))
    val bitmap = allocatePixels(w, h)
    try {
        if (shared) {
            requireNotNull(slot).copyInto(bitmap)
            return bitmap
        }
        stripes(bitmap) { y, rows, colors, bytes ->
            val count = w * rows
            readFully(bytes.array(), 0, count * 4)
            bytes.asIntBuffer().get(colors, 0, count)
            bitmap.setPixels(colors, 0, w, 0, y, w, rows)
        }
        return bitmap
    } catch (failure: Throwable) {
        bitmap.recycle()
        throw failure
    }
}
