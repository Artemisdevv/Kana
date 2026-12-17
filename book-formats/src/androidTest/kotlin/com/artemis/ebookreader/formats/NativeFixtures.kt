package com.artemis.ebookreader.formats

import android.util.Base64
import java.nio.ByteBuffer

// Original, generated Palm databases. Uncompressed text, big-endian offsets.
// The standalone KF8 FDST puts SVG in flow 1 and PNG in resource 1.
internal object NativeFixtures {
    private val eof = byteArrayOf(-23, -114, 13, 10)
    val png get() = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
        Base64.DEFAULT,
    )

    private fun header(
        version: Int, size: Int, records: Int = 1, boundary: Int? = null, fdst: Boolean = false,
    ): ByteArray {
        val length = if (version == 8) 264 else 232
        val title = "Kana sample".toByteArray()
        val titleOffset = 16 + length + if (boundary == null) 0 else 24
        return ByteBuffer.allocate(titleOffset + title.size + 2).apply {
            putShort(0, 1)
            putInt(4, size)
            putShort(8, records.toShort())
            putShort(10, 4096)
            position(16)
            put("MOBI".toByteArray()).putInt(length).putInt(2).putInt(65001).putInt(123).putInt(version)
            repeat(10) { putInt(-1) }
            putInt(80, records + 1)
            putInt(84, titleOffset).putInt(88, title.size).putInt(92, 0x409)
            putInt(104, version).putInt(108, if (fdst) 3 else -1)
            putInt(168, -1)
            if (version == 8) {
                putInt(192, if (fdst) 2 else -1).putInt(196, if (fdst) 2 else 0)
                for (field in listOf(248, 252, 256, 260)) putInt(field, -1)
            } else {
                putShort(192, 1).putShort(194, records.toShort())
            }
            for (field in listOf(200, 208, 224, 244)) putInt(field, -1)
            if (boundary != null) {
                putInt(128, 0x40)
                position(16 + length)
                put("EXTH".toByteArray()).putInt(24).putInt(1).putInt(121).putInt(12).putInt(boundary + 1)
            }
            position(titleOffset)
            put(title)
        }.array()
    }

    private fun pack(records: List<ByteArray>): ByteArray {
        var offset = 80 + records.size * 8
        return ByteBuffer.allocate(offset + records.sumOf { it.size }).apply {
            put("Kana".toByteArray())
            position(60)
            put("BOOKMOBI".toByteArray())
            position(76)
            putShort(records.size.toShort())
            records.forEachIndexed { i, bytes ->
                putInt(offset).putInt(i)
                offset += bytes.size
            }
            putShort(0)
            records.forEach { put(it) }
        }.array()
    }

    fun legacy(lines: Int = 1): ByteArray {
        val text = ("<html><body>" + "<p>Legacy rendition</p>".repeat(lines) + "</body></html>").toByteArray()
        val chunks = (text.indices step 4096).map { text.copyOfRange(it, minOf(it + 4096, text.size)) }
        return pack(listOf(header(6, text.size, chunks.size)) + chunks + listOf(eof))
    }

    fun hybrid(): ByteArray {
        val first = "<html><body><p>Legacy rendition</p></body></html>".toByteArray()
        val second = "<html><body><p>Alternate rendition</p></body></html>".toByteArray()
        return pack(listOf(header(6, first.size, boundary = 2), first, "BOUNDARY".toByteArray(),
            header(8, second.size), second, eof))
    }

    fun kf8(): ByteArray {
        val html = """<html><body><p>Standalone rendition</p><img src="kindle:flow:0001?mime=image/svg+xml"/>
            <img src="resource00001.png"/></body></html>""".toByteArray()
        val drawing = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><circle r="3"/></svg>""".toByteArray()
        val text = html + drawing
        val fdst = ByteBuffer.allocate(28).put("FDST".toByteArray()).putInt(12).putInt(2)
            .putInt(0).putInt(html.size).putInt(html.size).putInt(text.size).array()
        return pack(listOf(header(8, text.size, fdst = true), text, fdst, png, png, eof))
    }

    fun protectedBook() = legacy().apply {
        val buf = ByteBuffer.wrap(this)
        buf.putShort(buf.getInt(78) + 12, 2)
    }
}
