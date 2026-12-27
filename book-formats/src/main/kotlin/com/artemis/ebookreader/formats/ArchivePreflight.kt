package com.artemis.ebookreader.formats

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun ByteBuffer.u16(offset: Int) = getShort(offset).toInt() and 0xffff
private fun ByteBuffer.u32(offset: Int) = getInt(offset).toLong() and 0xffffffffL

// Inspect the end records before ZipFile can allocate its entry index. Only
// single-disk archives are supported. ZIP64 values must agree with classic
// fields when those fields are not sentinels.
internal fun preflight(file: File, check: () -> Unit) = RandomAccessFile(file, "r").use { input ->
    val size = input.length()
    fun block(at: Long, length: Int): ByteBuffer {
        if (at < 0 || at > size - length) invalid()
        input.seek(at)
        return ByteBuffer.wrap(ByteArray(length).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
    }
    val n = minOf(size, 65535L + 22).toInt()
    val tail = block(size - n, n)
    val i = (n - 22 downTo 0).firstOrNull {
        tail.getInt(it) == 0x06054b50 && it + 22 + tail.u16(it + 20) == n
    } ?: invalid()
    if (tail.getInt(i + 4) != 0 || tail.u16(i + 8) != tail.u16(i + 10)) invalid()
    var end = size - n + i
    var count = tail.u16(i + 10).toLong()
    var length = tail.u32(i + 12)
    var start = tail.u32(i + 16)
    val locator = if (end >= 20) block(end - 20, 20) else null
    if (locator != null && locator.getInt(0) == 0x07064b50) {
        if (locator.getInt(4) != 0 || locator.getInt(16) != 1) invalid()
        val offset = locator.getLong(8)
        val record = block(offset, 56)
        if (record.getInt(0) != 0x06064b50 || record.getLong(4) != end - 32 - offset ||
            record.getLong(4) < 44 || record.getLong(16) != 0L || record.getLong(24) != record.getLong(32)) invalid()
        fun expanded(classic: Long, sentinel: Long, field: Int): Long {
            val actual = record.getLong(field)
            if (actual < 0 || (classic != sentinel && classic != actual)) invalid()
            return actual
        }
        count = expanded(count, 65535, 32)
        length = expanded(length, 0xffffffffL, 40)
        start = expanded(start, 0xffffffffL, 48)
        end = offset
    }
    limit(count <= 10000 && length <= 16L * 1024 * 1024)
    if (start > end || length != end - start || count < 1) invalid()
    val header = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
    repeat(count.toInt()) {
        if (it % 128 == 0) check()
        if (start > end - 46) invalid()
        input.seek(start)
        input.readFully(header.array())
        if (header.getInt(0) != 0x02014b50 || header.u16(34) != 0) invalid()
        if (header.u16(8) and 1 != 0) throw ConversionFailure(ConversionProblem.Protected)
        val nameLen = header.u16(28).toInt()
        val extraLen = header.u16(30).toInt()
        val commentLen = header.u16(32).toInt()
        if (nameLen + extraLen + commentLen > end - start - 46) invalid()
        val name = String(ByteArray(nameLen).also(input::readFully), Charsets.UTF_8)
        // ZIP directories have exactly one terminal slash. Keep leading, repeated
        // and trailing backslash separators visible to the segment checks.
        val path = name.removeSuffix("/")
        if (path.split('/', '\\').any { it == ".." || it.isEmpty() || ':' in it || '\u0000' in it }) {
            throw ConversionFailure(ConversionProblem.Unsafe, detail = ConversionDetail.ArchivePath)
        }
        if (name.endsWith('/') && header.u32(24) != 0L) invalid()
        start += 46 + nameLen + extraLen + commentLen
    }
    if (start != end) invalid()
    count.toInt()
}
