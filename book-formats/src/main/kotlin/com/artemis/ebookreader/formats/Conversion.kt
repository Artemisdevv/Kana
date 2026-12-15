package com.artemis.ebookreader.formats

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.Reader
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.util.zip.CheckedInputStream
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipFile

enum class ConversionProblem { Invalid, Limit, Unsafe, Unsupported, Protected, UnsupportedMobi, Parser }

class ConversionFailure(val problem: ConversionProblem, cause: Throwable? = null) :
    IOException(problem.name, cause)

internal fun invalid(): Nothing = throw ConversionFailure(ConversionProblem.Invalid)
internal fun limit(ok: Boolean) { if (!ok) throw ConversionFailure(ConversionProblem.Limit) }
internal fun safe(ok: Boolean) { if (!ok) throw ConversionFailure(ConversionProblem.Unsafe) }

interface BookConverter {
    val extension: String
    val version: Int
    fun convert(output: File, sourceDigest: String, check: () -> Unit)
}

object BookFormats {
    // Ordinary EPUB archives stay on the existing EpubEngine path.
    fun identify(context: android.content.Context, file: File, check: () -> Unit): BookConverter? {
        check()
        if (MobiConverter.matches(file)) return MobiConverter(context.applicationContext, file)
        val zipped = file.inputStream().use { it.read() == 80 && it.read() == 75 }
        if (zipped) {
            try {
                ZipFile(file).use { zip ->
                    if (zip.getEntry("META-INF/container.xml") != null) return null
                    limit(zip.size() <= 10000)
                    if (zip.size() != 1) return null
                    val entry = zip.entries().nextElement()
                    safe(entry.name.length <= 1024 && entry.name.split('/', '\\').none {
                        it == ".." || it.isEmpty() || ':' in it
                    })
                    limit(entry.size in 1..MAX_XML && entry.size <= entry.compressedSize * 500 + 65536)
                }
            } catch (_: ZipException) {
                return null
            }
        }
        val source = XmlSource(file, zipped)
        return if (source.isFictionBook(check)) Fb2Converter(source) else null
    }
}

private const val MAX_XML = 256L * 1024 * 1024

internal class XmlSource(private val file: File, val zipped: Boolean) {
    fun isFictionBook(check: () -> Unit): Boolean = read(false, check) { input ->
        val head = input.readNBytesCompat(8192)
        val prefix = head.toString(encoding(head)).removePrefix("\uFEFF").trimStart()
        prefix.startsWith("<") && ("FictionBook" in prefix || prefix.startsWith("<?xml") ||
            prefix.startsWith("<!DOCTYPE") || prefix.startsWith("<!--"))
    }

    fun parse(check: () -> Unit, event: (XmlPullParser) -> Unit) {
        try {
            read(true, check) { stream ->
                val input = stream.buffered()
                input.mark(1024)
                val head = input.readNBytesCompat(512)
                input.reset()
                val decoded = InputStreamReader(input, encoding(head).newDecoder()).buffered()
                decoded.mark(1)
                if (decoded.read() != 0xfeff) decoded.reset()
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                val guarded = GuardedReader(decoded, check)
                parser.setInput(guarded)
                var roots = 0
                var events = 0
                var binary = false
                while (parser.nextToken() != XmlPullParser.END_DOCUMENT) {
                    if (++events % 256 == 0) check()
                    limit(parser.depth <= 96 && parser.attributeCount <= 64 && events <= 6_000_000)
                    when (parser.eventType) {
                        XmlPullParser.DOCDECL -> safe(false)
                        XmlPullParser.ENTITY_REF -> safe(parser.text != null)
                        XmlPullParser.START_TAG -> if (parser.depth == 1) {
                            if (++roots != 1 || parser.name != "FictionBook") invalid()
                        }
                    }
                    if (parser.depth == 2 && parser.name == "binary") {
                        binary = parser.eventType == XmlPullParser.START_TAG
                    }
                    guarded.nextToken(binary)
                    event(parser)
                }
                if (roots != 1) invalid()
            }
        } catch (e: XmlPullParserException) {
            throw ConversionFailure(ConversionProblem.Invalid, e)
        } catch (e: java.nio.charset.CharacterCodingException) {
            throw ConversionFailure(ConversionProblem.Invalid, e)
        }
    }

    private fun <T> read(verify: Boolean, check: () -> Unit, block: (InputStream) -> T): T {
        check()
        if (!zipped) {
            if (verify) limit(file.length() <= MAX_XML)
            return file.inputStream().use(block)
        }
        return ZipFile(file).use { zip ->
            val entry = zip.entries().nextElement()
            val crc = CRC32()
            val input = object : FilterInputStream(CheckedInputStream(zip.getInputStream(entry), crc)) {
                var count = 0L
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(bytes, off, len)
                    if (n > 0) count += n
                    limit(count <= entry.size && count <= MAX_XML)
                    return n
                }
            }
            input.use {
                val result = block(it)
                if (verify && (input.count != entry.size || crc.value != entry.crc)) invalid()
                result
            }
        }
    }
}

private fun InputStream.readNBytesCompat(size: Int): ByteArray {
    val data = ByteArray(size)
    var used = 0
    while (used < size) {
        val n = read(data, used, size - used)
        if (n <= 0) break
        used += n
    }
    return data.copyOf(used)
}

private val declaration = Regex("""^<\?xml\s[^?]*?encoding\s*=\s*["']([\w.-]+)["']""", RegexOption.IGNORE_CASE)

private fun encoding(bytes: ByteArray): Charset {
    val start = bytes.toString(Charsets.ISO_8859_1)
    return when {
        start.startsWith("\u00ff\u00fe") || start.startsWith("<\u0000") -> Charsets.UTF_16LE
        start.startsWith("\u00fe\u00ff") || start.startsWith("\u0000<") -> Charsets.UTF_16BE
        else -> {
            val name = declaration.find(start)?.groupValues?.get(1) ?: return Charsets.UTF_8
            try { Charset.forName(name) } catch (_: IllegalArgumentException) {
                throw ConversionFailure(ConversionProblem.Unsupported)
            }
        }
    }
}

// Reject declarations before the platform parser sees them and cap contiguous parser buffers.
private class GuardedReader(private val source: Reader, private val check: () -> Unit) : Reader() {
    private var run = 0
    private var token = 0
    private var tokenLimit = 512 * 1024
    private var markup = false
    private var quote = ' '
    private var tagLength = 0

    fun nextToken(binary: Boolean) {
        token = 0
        tokenLimit = if (binary) 12 * 1024 * 1024 else 512 * 1024
    }

    private var match = 0
    private val forbidden = "<!DOCTYPE"
    override fun read(buf: CharArray, off: Int, len: Int): Int {
        check()
        val n = source.read(buf, off, len)
        token += n
        limit(token <= tokenLimit)
        for (i in off until off + n) {
            val c = buf[i]
            match = if (c == forbidden[match]) match + 1 else if (c == '<') 1 else 0
            safe(match < forbidden.length)
            safe(c >= ' ' || c == '\n' || c == '\t' || c == '\r')
            if (c == '<') {
                run = 0
                markup = true
                quote = ' '
                tagLength = 0
            }
            if (markup) {
                limit(++tagLength <= 32768)
                if (quote != ' ') {
                    if (c == quote) quote = ' '
                } else if (c == '"' || c == '\'') quote = c
                else if (c == '>') markup = false
            }
            limit(++run <= 12 * 1024 * 1024)
        }
        return n
    }
    override fun close() = source.close()
}
