package com.artemis.ebookreader.formats

import java.io.Closeable
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun String.xml() = replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;")

internal class Metadata {
    var title = ""
    var language = "und"
    val fields = mutableListOf<Pair<String, String>>()
}

internal data class Resource(val href: String, val mime: String)
internal data class Heading(val href: String, var title: String, val children: MutableList<Heading> = mutableListOf())

internal class EpubPackage(file: File) : Closeable {
    private val zip = ZipOutputStream(file.outputStream().buffered(65536))
    private val resources = mutableListOf<Resource>()
    private val inlineSvgXhtml = mutableSetOf<String>()
    private val mathXhtml = mutableSetOf<String>()
    private val spine = mutableListOf<Int>()
    private var size = 0
    private var total = 0L

    fun start() {
        val mime = "application/epub+zip".toByteArray()
        zip.putNextEntry(entry("mimetype").apply {
            method = ZipEntry.STORED
            size = mime.size.toLong()
            compressedSize = size
            crc = CRC32().apply { update(mime) }.value
        })
        zip.write(mime)
        zip.closeEntry()
        put("META-INF/container.xml", """<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
    }

    private fun entry(name: String) = ZipEntry(name).apply {
        // Fixed local DOS date, independent of import time and device timezone.
        time = java.util.GregorianCalendar(2000, 0, 1).timeInMillis
    }

    fun image(resource: Resource, bytes: ByteArray) {
        resources += resource
        zip.putNextEntry(entry(resource.href))
        account(bytes.size)
        zip.write(bytes)
        zip.closeEntry()
    }

    internal fun markInlineSvgXhtml(href: String) {
        inlineSvgXhtml += href
    }

    fun markMath(href: String) {
        mathXhtml += href
    }

    fun chapter(path: String, title: String, language: String) {
        resources += Resource(path, "application/xhtml+xml")
        spine += resources.size
        zip.putNextEntry(entry(path))
        size = 0
        write("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="$language"><head><title>${title.xml()}</title><link rel="stylesheet" href="style.css" type="text/css"/></head><body>""")
    }

    fun write(text: String) {
        val bytes = text.toByteArray()
        size += bytes.size
        limit(size <= 8 * 1024 * 1024)
        account(bytes.size)
        zip.write(bytes)
    }

    private fun account(n: Int) {
        total += n
        limit(total <= 512L * 1024 * 1024)
    }

    fun endChapter() {
        write("</body></html>")
        zip.closeEntry()
    }

    private fun put(name: String, text: String) {
        zip.putNextEntry(entry(name))
        size = 0
        write(text)
        zip.closeEntry()
    }

    fun finish(metadata: Metadata, headings: List<Heading>, cover: Resource?, css: String, digest: String) {
        if (spine.isEmpty() || headings.isEmpty()) invalid()
        put("style.css", css)
        put("nav.xhtml", buildString {
            append("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Contents</title></head><body><nav epub:type="toc">""")
            fun list(items: List<Heading>) {
                append("<ol>")
                for (item in items) {
                    append("""<li><a href="${item.href}">${item.title.xml()}</a>""")
                    if (item.children.isNotEmpty()) list(item.children)
                    append("</li>")
                }
                append("</ol>")
            }
            list(headings)
            append("</nav></body></html>")
        })
        put("book.opf", buildString {
            append("""<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">""")
            val primary = metadata.fields.firstOrNull { it.first == "identifier" }
            // Different source files with equivalent content must remain distinct reading assets.
            val uid = primary?.second?.xml() ?: "urn:sha256:$digest"
            append("""<dc:identifier id="uid">$uid</dc:identifier>""")
            if (primary != null) append("<!-- source $digest -->")
            append("<dc:title>${metadata.title.xml()}</dc:title><dc:language>${metadata.language}</dc:language>")
            for ((key, value) in metadata.fields) {
                if (key to value != primary) append("<dc:$key>${value.xml()}</dc:$key>")
            }
            append("""<meta property="dcterms:modified">2000-01-01T00:00:00Z</meta></metadata><manifest>""")
            append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="css" href="style.css" media-type="text/css"/>""")
            resources.forEachIndexed { i, resource ->
                append("""<item id="r${i+1}" href="${resource.href}" media-type="${resource.mime}"""")
                val properties = mutableListOf<String>()
                if (resource == cover) properties += "cover-image"
                if (resource.mime == "application/xhtml+xml" && resource.href in inlineSvgXhtml) properties += "svg"
                if (resource.href in mathXhtml) properties += "mathml"
                if (properties.isNotEmpty()) append(" properties=\"${properties.joinToString(" ")}\"")
                append("/>")
            }
            append("</manifest><spine>")
            spine.forEach { append("""<itemref idref="r$it"/>""") }
            append("</spine></package>")
        })
    }

    override fun close() = zip.close()
}
