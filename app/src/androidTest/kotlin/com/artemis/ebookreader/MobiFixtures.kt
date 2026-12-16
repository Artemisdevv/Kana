package com.artemis.ebookreader

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

// Original, deterministic test data. No Kindle tools, accounts or third-party content.
internal fun mobiNovel(title: String) = mobiFixture(
    title,
    """<html><body><h1>First chapter</h1><p>A lantern floated out of the bay.</p>
       <mbp:pagebreak/><h1>Second chapter</h1><p>It returned with the tide.</p></body></html>""",
    compressed = true,
)

internal fun mobiIllustrated(): ByteArray {
    // filepos points to bytes in the uncompressed text. Use fixed-width slots to
    // exercise forward and backward references following multibyte UTF-8 text.
    val html = """<html><body><h1>Tide</h1><p><b>Waves</b> over 海</p>
        <img recindex="00001" alt="Moon"/><h2>Night</h2>
        <p style="text-align:center"><i>Moonlight</i> Луна <a filepos="1111111111">1</a></p>
        <table><tr><th>Time</th><td>Midnight</td></tr></table>
        <p>A note <a filepos="2222222222">Return</a></p>
        <script>alert(42)</script><a href="javascript:alert(1)">Unsafe</a>
        <img src="https://invalid.example/picture.png"/></body></html>"""
    fun offset(marker: String) = html.substringBefore(marker).toByteArray().size.toString().padStart(10, '0')
    return mobiFixture(
        "潮 & Tide",
        html.replace("1111111111", offset("<p>A note")).replace("2222222222", offset("<p style=")),
        compressed = true, image = true,
    )
}

internal fun largeMobi(paragraphs: Int = 30000) = mobiFixture("Stations", buildString {
    append("<html><body><h1>Stations</h1>")
    repeat(paragraphs) {
        append("<p>Station $it received the final dispatch in the evening, as the sun fell below the horizon.</p>")
    }
    append("</body></html>")
})

internal fun mobiFixture(
    title: String = "River",
    html: String = "<html><body><p>The light returned.</p></body></html>",
    compressed: Boolean = false,
    cp1252: Boolean = false,
    image: Boolean = false,
    palmDoc: Boolean = false,
): ByteArray {
    val charset = if (cp1252 || palmDoc) charset("windows-1252") else Charsets.UTF_8
    val body = html.toByteArray(charset)
    val name = title.toByteArray(charset)
    val text = (body.indices step 4096).map { first ->
        val bytes = body.copyOfRange(first, minOf(first + 4096, body.size))
        if (compressed) palmDocEncode(bytes) else bytes
    }
    val exth = if (palmDoc) byteArrayOf() else {
        val fields = mutableMapOf(
            100 to "Ada River".toByteArray(), 101 to "Harbor Press".toByteArray(),
            503 to name, 524 to "en".toByteArray(),
        )
        if (image) fields[201] = ByteArray(4) // zero-based offset of the cover
        val size = 12 + fields.values.sumOf { 8 + it.size }
        ByteBuffer.allocate((size + 3) and -4).apply {
            put("EXTH".toByteArray()).putInt(size).putInt(fields.size)
            fields.forEach { (type, bytes) -> putInt(type).putInt(8 + bytes.size).put(bytes) }
        }.array()
    }
    val header = ByteBuffer.allocate(if (palmDoc) 16 else 248 + exth.size + name.size + 2).apply {
        putShort(0, if (compressed) 2 else 1)
        putInt(4, body.size)
        putShort(8, text.size.toShort())
        putShort(10, 4096)
        if (!palmDoc) {
            position(16)
            put("MOBI".toByteArray()).putInt(232).putInt(2).putInt(if (cp1252) 1252 else 65001)
            putInt(0x01020304).putInt(6)
            repeat(10) { putInt(-1) } // no dictionary or auxiliary indices
            putInt(80, text.size + 1)
            putInt(84, 248 + exth.size).putInt(88, name.size)
            putInt(92, 0x409).putInt(104, 6)
            putInt(108, if (image) text.size + 1 else -1)
            putInt(128, 0x40)
            putInt(168, -1) // no DRM data
            putShort(192, 1).putShort(194, text.size.toShort())
            for (field in listOf(200, 208, 224, 244)) putInt(field, -1)
            position(248)
            put(exth).put(name)
        }
    }.array()
    val records = mutableListOf(header)
    records.addAll(text)
    if (image) records.add(Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
        Base64.DEFAULT,
    ))
    if (!palmDoc) records.add(byteArrayOf(-23, -114, 13, 10))
    val pdb = ByteBuffer.allocate(80 + 8 * records.size + records.sumOf { it.size })
    pdb.put(name, 0, minOf(name.size, 31))
    pdb.position(60)
    pdb.put((if (palmDoc) "TEXtREAd" else "BOOKMOBI").toByteArray())
    pdb.position(76)
    pdb.putShort(records.size.toShort())
    var offset = 80 + 8 * records.size
    records.forEachIndexed { i, bytes ->
        pdb.putInt(offset).putInt(i)
        offset += bytes.size
    }
    pdb.putShort(0)
    records.forEach { pdb.put(it) }
    return pdb.array()
}

// PalmDOC literals and literal-run escapes. Published fixtures also exercise
// dictionary back references, shorthand spaces and HUFF/CDIC decompression.
private fun palmDocEncode(bytes: ByteArray) = ByteArrayOutputStream().also { out ->
    for (byte in bytes) {
        val value = byte.toInt() and 255
        if (value in 1..8 || value >= 128) out.write(1)
        out.write(value)
    }
}.toByteArray()

internal fun mobiProtected() = mobiFixture().apply {
    val data = ByteBuffer.wrap(this)
    data.putShort(data.getInt(78) + 12, 2)
}

internal fun malformedMobis(): List<ByteArray> {
    val valid = mobiFixture()
    val record = ByteBuffer.wrap(valid).getInt(78)
    fun altered(change: ByteBuffer.() -> Unit) = valid.copyOf().also { change(ByteBuffer.wrap(it)) }
    return listOf(
        valid.copyOf(78),
        valid.copyOf(record + 10),
        altered { putInt(86, record - 1) },
        altered { putInt(86, Int.MAX_VALUE) },
        altered { putShort(76, -1) },
        altered { putInt(record + 4, -1) },
        altered { putShort(record + 8, Short.MAX_VALUE) },
        altered { putShort(record, 99) },
    )
}
