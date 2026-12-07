package com.artemis.ebookreader.pdf

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.IllformedLocaleException
import java.util.Locale

/**
 * PDFium 2.0.3 does not expose the catalog language. Read an explicit /Lang from the
 * catalog referenced by a conventional cross-reference table. Unsupported layouts
 * can still be read and imported by PDFium with the language left unknown.
 */
internal object PdfCatalogLanguage {
    private const val MaxTail = 64 * 1024
    private const val MaxTable = 4 * 1024 * 1024
    private const val MaxDictionary = 64 * 1024
    private val startXref = Regex("""startxref\s+(\d+)\s+%%EOF""")
    private val trailer = Regex("""(?m)^trailer\b""")
    private val subsection = Regex("""(\d+)\s+(\d+)""")
    private val entry = Regex("""(\d{10})\s+(\d{5})\s+([nf])""")
    private val tokens = Regex(
        """%[^\r\n]*|<<|>>|\[|]|\((?:\\[\s\S]|[^\\()])*+\)|<[\dA-Fa-f\s]*>|/[^\s()<>\[\]{}/%]+|[^\s()<>\[\]{}/%]+|[()]""",
    )
    private data class Reference(val number: Long, val generation: Int)

    fun read(file: File): String? = try {
        RandomAccessFile(file, "r").use(::read)
    } catch (_: IOException) {
        null
    }

    private fun read(file: RandomAccessFile): String? {
        val tail = file.readText(maxOf(0, file.length() - MaxTail), MaxTail) ?: return null
        var offset = startXref.findAll(tail).lastOrNull()?.groupValues?.get(1)?.toLongOrNull() ?: return null
        var root: Reference? = null
        val visited = mutableSetOf<Long>()
        repeat(8) {
            if (!visited.add(offset)) return null
            val table = file.readText(offset, MaxTable)?.takeIf { it.startsWith("xref") } ?: return null
            val trailerStart = trailer.find(table) ?: return null
            val dictionary = fields(table.substring(trailerStart.range.last + 1).take(MaxDictionary))
            if ("/Encrypt" in dictionary) return null
            val rootTokens = dictionary["/Root"]
            if (root == null && rootTokens?.getOrNull(2) == "R") {
                val number = rootTokens[0].toLongOrNull() ?: return null
                val generation = rootTokens[1].toIntOrNull() ?: return null
                root = Reference(number, generation)
            }
            val target = root
            if (target != null) {
                val location = objectOffset(table.substring(4, trailerStart.range.first), target)
                if (location != null) return languageAt(file, location, target)
            }
            offset = dictionary["/Prev"]?.firstOrNull()?.toLongOrNull() ?: return null
        }
        return null
    }

    private fun objectOffset(table: String, target: Reference): Long? {
        val lines = table.lineSequence().map(String::trim).filter(String::isNotEmpty).iterator()
        while (lines.hasNext()) {
            val header = subsection.matchEntire(lines.next()) ?: return -1L
            val first = header.groupValues[1].toLongOrNull() ?: return -1L
            val count = header.groupValues[2].toIntOrNull() ?: return -1L
            val index = target.number - first
            repeat(count) { row ->
                if (!lines.hasNext()) return -1L
                val line = lines.next()
                if (row.toLong() == index) {
                    val record = entry.matchEntire(line) ?: return -1L
                    return record.groupValues[1].toLong().takeIf {
                        record.groupValues[2].toInt() == target.generation && record.groupValues[3] == "n"
                    } ?: -1L
                }
            }
        }
        return null
    }

    private fun languageAt(file: RandomAccessFile, offset: Long, root: Reference): String? {
        val data = file.readText(offset, MaxDictionary) ?: return null
        val objectHeader = Regex("""^\s*${root.number}\s+${root.generation}\s+obj\b""").find(data) ?: return null
        val catalog = fields(data.substring(objectHeader.range.last + 1))
        if (catalog["/Type"]?.singleOrNull() != "/Catalog") return null
        val tag = decode(catalog["/Lang"]?.singleOrNull() ?: return null) ?: return null
        return try {
            Locale.Builder().setLanguageTag(tag).build()
            tag
        } catch (_: IllformedLocaleException) {
            null
        }
    }

    private fun decode(token: String): String? {
        if (token.startsWith('(') && token.endsWith(')')) return token.substring(1, token.length - 1)
            .takeIf { it.length in 1..128 }
        if (!token.startsWith('<') || !token.endsWith('>')) return null
        val hex = token.substring(1, token.length - 1).filterNot(Char::isWhitespace)
        if (hex.length !in 2..512 || hex.length % 2 != 0) return null
        val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return when {
            hex.startsWith("FEFF", ignoreCase = true) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            hex.startsWith("FFFE", ignoreCase = true) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            else -> String(bytes, Charsets.US_ASCII)
        }.takeIf(String::isNotBlank)
    }

    private fun fields(data: String): Map<String, List<String>> {
        val result = mutableMapOf<String, List<String>>()
        val symbols = tokens.findAll(data).map(MatchResult::value).filterNot { it.startsWith('%') }.iterator()
        if (!symbols.hasNext() || symbols.next() != "<<") return emptyMap()
        var key: String? = null
        var depth = 1
        var value = mutableListOf<String>()
        while (symbols.hasNext()) {
            val token = symbols.next()
            if (depth == 1 && (token == ">>" || (token.startsWith('/') && (key == null || value.isNotEmpty())))) {
                key?.let { result[it] = value }
                if (token == ">>") return result
                key = token
                value = mutableListOf()
                continue
            }
            if (depth == 1 && key != null) value += token
            when (token) {
                "<<", "[" -> depth++
                ">>", "]" -> depth--
                "(", ")" -> return emptyMap()
            }
        }
        return emptyMap()
    }

    private fun RandomAccessFile.readText(offset: Long, maxLength: Int): String? {
        if (offset < 0 || offset >= length()) return null
        val bytes = ByteArray(minOf(length() - offset, maxLength.toLong()).toInt())
        seek(offset)
        readFully(bytes)
        return String(bytes, Charsets.ISO_8859_1)
    }
}
