package com.artemis.ebookreader.data.backup

import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

internal data class Payload(val path: String, val size: Long, val sha256: String, val method: String)

// Single-disk APPNOTE subset. Explicit ZIP64 for non-seekable streams even on old Android.
// STORE has known CRC and size. Raw DEFLATE uses a signed 64-bit data descriptor.
internal class StreamingZip(
    private val sink: OutputStream,
    private val limits: ReadLimits = ReadLimits(),
    private val checkActive: () -> Unit,
) {
    private var expanded = 0L
    private var metadata = 0L
    private var offset = 0L
    private val directory = mutableListOf<Central>()

    private data class Central(
        val name: ByteArray, val start: Long, val stored: Boolean,
        val crc: Long, val size: Long, val packed: Long,
    )

    private val output = object : OutputStream() {
        override fun write(b: Int) {
            withinLimit(offset < limits.compressed)
            sink.write(b)
            offset++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            checkActive()
            withinLimit(len <= limits.compressed - offset)
            sink.write(b, off, len)
            offset += len
        }
    }

    private fun number(value: Long, width: Int = 4) {
        repeat(width) { output.write((value ushr (8 * it)).toInt() and 255) }
    }

    private fun short(value: Int) = number(value.toLong(), 2)

    private fun header(stored: Boolean, crc: Long, name: ByteArray, extra: Int) {
        short(45)
        short(if (stored) 0 else 8)
        short(if (stored) 0 else 8)
        number(0x00210000) // DOS 1980-01-01
        number(crc)
        number(0xffffffff)
        number(0xffffffff)
        short(name.size)
        short(extra + 4)
        output.write(name)
        short(1)
        short(extra)
    }

    fun entry(
        path: String, level: Int, storedSize: Long? = null, storedCrc: Long = 0,
        write: (OutputStream) -> Unit,
    ): Payload {
        checkActive()
        val start = offset
        withinLimit(directory.size < limits.entries)
        val metadataEntry = path.startsWith("data/") || path == "manifest.json" || path == "complete.sha256"
        val name = path.toByteArray()
        withinLimit(name.size in 1..80)
        val stored = storedSize != null
        number(0x04034b50)
        header(stored, storedCrc, name, 16)
        number(storedSize ?: 0, 8)
        number(storedSize ?: 0, 8)
        val dataStart = offset
        val crc = CRC32()
        val hash = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val deflater = if (stored) null else Deflater(level, true)
        try {
            val compressed = deflater?.let { DeflaterOutputStream(output, it, 65536) }
            val target = compressed ?: output
            write(object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    checkActive()
                    withinLimit(len <= limits.expanded - expanded)
                    expanded += len
                    if (metadataEntry) {
                        withinLimit(len <= limits.metadata - metadata)
                        metadata += len
                        if (path == "manifest.json") withinLimit(len <= limits.manifest - size)
                    }
                    hash.update(b, off, len)
                    crc.update(b, off, len)
                    target.write(b, off, len)
                    size += len
                }
            })
            compressed?.finish()
        } finally {
            deflater?.end()
        }
        val packed = offset - dataStart
        if (stored) {
            check(size == storedSize && crc.value == storedCrc)
        } else {
            number(0x08074b50)
            number(crc.value)
            number(packed, 8)
            number(size, 8)
        }
        directory += Central(name, start, stored, crc.value, size, packed)
        return Payload(path, size, hash.digest().toHexString(), if (stored) "store" else "deflate")
    }

    // Deliberately never called from close/finally on a failed or cancelled export.
    fun finish() {
        val start = offset
        for (row in directory) {
            checkActive()
            number(0x02014b50)
            short(45)
            short(45)
            short(if (row.stored) 0 else 8)
            short(if (row.stored) 0 else 8)
            number(0x00210000)
            number(row.crc)
            number(0xffffffff)
            number(0xffffffff)
            short(row.name.size)
            short(28)
            short(0)
            short(0)
            short(0)
            number(0)
            number(0xffffffff)
            output.write(row.name)
            short(1)
            short(24)
            number(row.size, 8)
            number(row.packed, 8)
            number(row.start, 8)
        }
        val end = offset
        val count = directory.size.toLong()
        number(0x06064b50)
        number(44, 8)
        short(45)
        short(45)
        number(0)
        number(0)
        number(count, 8)
        number(count, 8)
        number(end - start, 8)
        number(start, 8)
        number(0x07064b50)
        number(0)
        number(end, 8)
        number(1)
        number(0x06054b50)
        number(0)
        number(0xffffffff)
        number(0xffffffff)
        number(0xffffffff)
        short(0)
        sink.flush()
    }
}
