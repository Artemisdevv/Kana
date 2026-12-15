package com.artemis.ebookreader.formats

import android.graphics.BitmapFactory
import android.util.Base64

// Decode in aligned blocks. Android's Base64 decoder silently skips punctuation,
// so validate the alphabet and padding before handing it any input.
internal class ImageDecoder {
    private val buffer = ByteArray(16384)
    private var used = 0
    private var padding = 0
    private val chunks = mutableListOf<ByteArray>()
    private var size = 0

    fun add(text: String) {
        for (c in text) {
            when (c) {
                ' ', '\r', '\n', '\t' -> continue
                '=' -> if (++padding > 2) invalid()
                in 'a'..'z', in 'A'..'Z', in '0'..'9', '+', '/' -> if (padding > 0) invalid()
                else -> invalid()
            }
            buffer[used++] = c.code.toByte()
            if (used == buffer.size) flush()
        }
    }

    private fun flush() {
        if (used == 0) return
        if (used % 4 != 0) invalid()
        val bytes = try { Base64.decode(buffer, 0, used, Base64.NO_WRAP) }
        catch (_: IllegalArgumentException) { invalid() }
        used = 0
        size += bytes.size
        limit(size <= 8 * 1024 * 1024)
        chunks += bytes
    }

    fun save(index: Int, output: EpubPackage): Resource? {
        flush()
        if (size == 0) invalid()
        val bytes = ByteArray(size)
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(bytes, pos)
            pos += chunk.size
        }
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, size, info)
        val ext = when (info.outMimeType) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/gif" -> "gif"
            else -> return null
        }
        limit(info.outWidth > 0 && info.outHeight > 0 && info.outWidth.toLong() * info.outHeight <= 32_000_000)
        return Resource("image-$index.$ext", info.outMimeType).also { output.image(it, bytes) }
    }
}

private val allowed = mapOf(
    "text-align" to setOf("left", "right", "center", "justify", "start", "end"),
    "font-weight" to setOf("bold", "normal", "700", "400"),
    "font-style" to setOf("italic", "normal", "oblique"),
    "text-decoration" to setOf("underline", "line-through", "none"),
    "vertical-align" to setOf("super", "sub", "middle", "top", "bottom"),
    "white-space" to setOf("pre-wrap", "normal"),
)
private val length = Regex("""-?[0-9](?:\.[0-9]{1,2})?(?:em|rem)""")
private val fontFamilyValue = Regex("""[a-zA-Z0-9 _.,'"-]{1,128}""")
internal val styleName = Regex("""[a-zA-Z_][a-zA-Z0-9_-]{0,63}""")

internal fun safeStyle(value: String): String = value.take(2048).split(';').mapNotNull { field ->
    val key = field.substringBefore(':').trim().lowercase()
    val raw = field.substringAfter(':', "").trim()
    val v = raw.lowercase()
    when {
        v in allowed[key].orEmpty() -> "$key:$v"
        key in listOf("text-indent", "margin-left", "margin-right") && length.matches(v) -> "$key:$v"
        key == "font-family" && fontFamilyValue.matches(raw) &&
            "url(" !in v && "expression(" !in v && "javascript:" !in v -> "$key:$raw"
        else -> null
    }
}.joinToString(";")

private val rule = Regex("""([.]?[a-zA-Z_][a-zA-Z_0-9-]{0,63})\s*\{([^{}]{1,2048})\}""")
internal fun publisherCss(source: String) = buildString {
    append("img{max-width:100%;height:auto}.v{white-space:pre-wrap;text-indent:0}.stanza{margin:1em 0}.text-author{text-align:end}table{border-collapse:collapse}td,th{padding:.2em}")
    for (match in rule.findAll(source)) {
        val (name, style) = match.destructured
        val selector = when (name) {
            "p", "table", "td", "th", "strong", "code" -> name
            else -> "." + name.removePrefix(".")
        }
        append("$selector{${safeStyle(style)}}")
    }
}
