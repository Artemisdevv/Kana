package com.artemis.ebookreader.pdf.isolation

import com.artemis.ebookreader.pdf.PdfPageSize
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

internal class ParserLost : IOException("PDF parser unavailable. Reopen the document to retry.")

// Each request owns a fresh pipe. The Binder token scopes the session and the
// sequence binds this reply to one request, including after a document switch.
internal object Wire {
    const val VERSION = 2
    const val SLOT_BYTES = 8 * 1024 * 1024

    fun shared(mode: Int, offered: Boolean, bytes: Int): Boolean {
        require(mode == 0 || (mode == 1 && offered && bytes in 1..SLOT_BYTES))
        return mode == 1
    }
    const val OPEN = 1
    const val SIZE = 2
    const val SIZES = 3
    const val PAGE = 4
    const val TILE = 5
    const val SEARCH = 6
    const val META = 7
    const val COVER = 8
    const val CLOSE = 9
    const val OK = 0
    const val PASSWORD = 1
    const val FAILED = 2
    const val END = 0x50444621
    const val MAX_MATCHES = 20_000
    const val MAX_RECTS = 40_000
    const val MAX_QUERY = 8192
    const val TIMEOUT_MS = 30_000L

    fun header(input: DataInputStream, op: Int, sequence: Long): Int {
        require(input.readInt() == VERSION && input.readInt() == op && input.readLong() == sequence)
        return input.readInt().also { require(it in OK..FAILED) }
    }

    fun finish(input: DataInputStream) {
        require(input.readInt() == END && input.read() == -1)
    }

    fun count(n: Int) = n.also { require(it in 1..250_000) }
    fun pollTime(remaining: Long, cancelled: Boolean): Int {
        if (cancelled || remaining <= 0) throw ParserLost()
        return minOf(remaining, 100L).toInt()
    }

    fun pixelHeader(input: DataInputStream, width: Int, height: Int, tolerance: Int = 0): Pair<Int, Int> {
        val w = input.readInt()
        val h = input.readInt()
        require(input.readInt() == bytes(w, h))
        require(w == width && height > 0 && tolerance in 0..1)
        require(kotlin.math.abs(h.toLong() - height) <= tolerance)
        return w to h
    }

    fun coordinate(n: Float) = n.also { require(it.isFinite() && it in -1_000_000f..1_000_000f) }
    fun size(w: Float, h: Float): PdfPageSize {
        require(w.isFinite() && h.isFinite() && w in 1f..1_000_000f && h in 1f..1_000_000f)
        require(w <= h * 1024 && h <= w * 1024)
        return PdfPageSize(w, h)
    }

    fun bytes(w: Int, h: Int): Int {
        require(w in 1..32768 && h in 1..32768)
        val bytes = w.toLong() * h * 4
        require(bytes <= 64L * 1024 * 1024)
        return bytes.toInt()
    }

    fun tile(full: Int, left: Int, top: Int, w: Int, h: Int) {
        bytes(w, h)
        require(full in 1..1_000_000 && left >= 0 && top >= 0)
        require(left.toLong() + w <= full && top.toLong() + h <= Int.MAX_VALUE)
    }

    fun string(out: DataOutputStream, value: String?) {
        val bytes = value?.toByteArray()
        require((bytes?.size ?: 0) <= 16384)
        out.writeInt(bytes?.size ?: -1)
        if (bytes != null) out.write(bytes)
    }

    fun string(input: DataInputStream): String? {
        val n = input.readInt()
        if (n == -1) return null
        require(n in 0..16384)
        return ByteArray(n).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
    }

    fun matches(total: Int, retained: Int) {
        require(total in 0..10_000_000 && retained in 0..minOf(total, MAX_MATCHES))
    }

    fun rectangles(used: Int, next: Int) = next.also { require(it in 0..(MAX_RECTS - used)) }

    fun checkDescriptor(mode: Int, mask: Int, readOnly: Int, regular: Boolean) {
        require(regular && (mode and mask) == readOnly)
    }
}

internal class Lifetime {
    private var ended = false
    private var lost = false
    private var listener: (() -> Unit)? = null

    @Synchronized fun stopped() = ended

    fun watch(action: () -> Unit) {
        val notify = synchronized(this) {
            if (!ended) listener = action
            lost
        }
        if (notify) action()
    }

    fun end(failure: Boolean) {
        val notify = synchronized(this) {
            if (ended) return
            ended = true
            lost = failure
            listener.also { listener = null }
        }
        if (failure) notify?.invoke()
    }
}
