package com.artemis.ebookreader.formats

import org.xmlpull.v1.XmlPullParser
import java.io.File

internal class Fb2Converter(private val source: XmlSource) : BookConverter {
    override val version = ConversionVersion
    override val extension = if (source.zipped) "fb2.zip" else "fb2"

    override fun convert(output: File, sourceDigest: String, check: () -> Unit) {
        require(sourceDigest.matches(Regex("[0-9a-f]{64}")))
        EpubPackage(output).use { epub ->
            epub.start()
            val index = Index(epub)
            source.parse(check, index::event)
            index.complete()
            val writer = BodyWriter(epub, index)
            source.parse(check, writer::event)
            check()
            writer.content.finish()
            epub.finish(index.metadata, index.toc, index.images[index.cover], publisherCss(index.styles.toString()), sourceDigest)
        }
    }
}

private fun XmlPullParser.attr(key: String): String? {
    for (i in 0 until attributeCount) if (getAttributeName(i) == key) {
        val value = getAttributeValue(i)
        limit(value.length <= 4096)
        return value
    }
    return null
}

private fun XmlPullParser.ref() = attr("href")?.takeIf { it.startsWith('#') }?.drop(1)
private fun path(n: Int) = "chapter-$n.xhtml"
private fun anchor(n: Int) = "a$n"
private fun XmlPullParser.isText() = eventType == XmlPullParser.TEXT ||
    eventType == XmlPullParser.CDSECT || eventType == XmlPullParser.ENTITY_REF

// Both passes number elements in source order. Paths and anchors never depend on
// filenames, translated UI strings or metadata, and input IDs never become paths.
private class Index(private val epub: EpubPackage) {
    val metadata = Metadata()
    val toc = mutableListOf<Heading>()
    val chapters = mutableMapOf<Int, Int>()
    val targets = mutableMapOf<String, String>()
    val images = mutableMapOf<String, Resource>()
    val styles = StringBuilder()
    var cover: String? = null
    private val stack = mutableListOf<String>()
    private val sections = mutableListOf<Heading>()
    private var number = 0
    private var chapter = 0
    private var body = 0
    private var bodyStart = 0
    private val description = StringBuilder()
    private var sectionCount = 0
    private var weight = 0
    private var binary: ImageDecoder? = null
    private var imageId = ""
    private var imageCount = 0
    private val text = StringBuilder()
    private val author = StringBuilder()
    private var title: Heading? = null
    private var metadataLength = 0
    private var retained = 0
    private var bodyHeading: Heading? = null

    fun event(p: XmlPullParser) {
        when {
            p.eventType == XmlPullParser.START_TAG -> {
                number++
                stack += p.name
                if (binary != null) invalid()
                when {
                    stack.getOrNull(1) == "body" -> startBodyElement(p)
                    p.depth == 2 && p.name == "binary" -> {
                        limit(++imageCount <= 2048)
                        imageId = p.attr("id") ?: invalid()
                        retained += imageId.length
                        limit(retained <= 2_000_000)
                        if (imageId in images) invalid()
                        binary = ImageDecoder()
                    }
                    "coverpage" in stack && p.name == "image" && cover == null -> cover = p.ref()
                    p.name == "author" -> author.clear()
                }
            }
            p.isText() -> {
                val value = p.text ?: invalid()
                when {
                    binary != null -> binary!!.add(value)
                    stack.getOrNull(1) == "stylesheet" -> {
                        limit(styles.length + value.length <= 65536)
                        styles.append(value)
                    }
                    stack.getOrNull(1) == "description" -> {
                        if ("annotation" in stack && "title-info" in stack) description.append(value)
                        metadataLength += value.length
                        limit(metadataLength <= 524288)
                        text.append(value)
                    }
                    stack.getOrNull(1) == "body" -> {
                        weight += value.length * 4
                        if (title != null && text.length < 256) text.append(value.take(256 - text.length))
                    }
                }
            }
            p.eventType == XmlPullParser.END_TAG -> {
                when {
                    binary != null -> {
                        binary!!.save(imageCount, epub)?.let { images[imageId] = it }
                        binary = null
                    }
                    stack.getOrNull(1) == "description" -> field(p.name)
                    stack.getOrNull(1) == "body" -> when (p.name) {
                        "title" -> {
                            text.toString().trim().takeIf { it.isNotEmpty() }?.let { title?.title = it }
                            title = null
                            text.clear()
                        }
                        "p" -> if (title != null && text.length < 256) text.append(' ')
                        "section" -> sections.removeAt(sections.lastIndex)
                        "body" -> if (p.depth == 2 && sectionCount == 0) toc += bodyHeading!!
                    }
                }
                stack.removeAt(stack.lastIndex)
            }
        }
    }

    private fun startBodyElement(p: XmlPullParser) {
        if (p.depth == 2) {
            body++
            bodyStart = number
            sectionCount = 0
        }
        if (p.depth == 2 || (p.depth == 3 && p.name == "section" && number > bodyStart + 1) ||
            (weight >= 1_500_000 && p.name in splitTags && stack.dropLast(1).all { it in containers })) {
            limit(++chapter <= 4096)
            chapters[number] = chapter
            weight = 0
        }
        weight += 128
        val href = "${path(chapter)}#${anchor(number)}"
        p.attr("id")?.let {
            retained += it.length
            limit(targets.size < 100000 && retained <= 2_000_000)
            if (targets.put(it, href) != null) invalid()
        }
        when (p.name) {
            "body" -> {
                if (p.depth != 2) invalid()
                bodyHeading = Heading(href, p.attr("name")?.take(128) ?: metadata.title.ifBlank { "$body" })
            }
            "section" -> {
                sectionCount++
                limit(++totalSections <= 10000)
                val h = Heading(href, "$sectionCount")
                (sections.lastOrNull()?.children ?: toc).add(h)
                sections += h
            }
            "title" -> {
                title = sections.lastOrNull() ?: bodyHeading
                text.clear()
            }
        }
    }

    private var totalSections = 0

    private fun field(name: String) {
        val value = text.toString().trim()
        text.clear()
        val parent = stack.getOrNull(stack.lastIndex - 1)
        val key = when {
            name == "book-title" && parent == "title-info" -> { metadata.title = value.take(1024); return }
            name == "lang" && parent == "title-info" -> {
                value.replace('_', '-').takeIf { language.matches(it) }?.let { metadata.language = it }
                return
            }
            parent == "author" && name in authorParts -> {
                if (name != "nickname" || author.isEmpty()) author.append(value).append(' ')
                return
            }
            name == "author" && parent == "title-info" -> "creator"
            name == "keywords" && parent == "title-info" -> "subject"
            name == "publisher" && parent == "publish-info" -> "publisher"
            name == "isbn" && parent == "publish-info" -> "identifier"
            name == "id" && parent == "document-info" -> "identifier"
            name == "genre" && parent == "title-info" -> "subject"
            name == "year" && parent == "publish-info" && value.matches(Regex("[0-9]{4}")) -> "date"
            else -> return
        }
        val field = if (key == "creator") author.toString().trim() else value
        if (field.isNotBlank()) {
            limit(metadata.fields.size < 512)
            metadata.fields += key to field
        }
    }

    fun complete() {
        if (body == 0) invalid()
        if (description.isNotBlank()) metadata.fields += "description" to description.toString().trim()
        if (metadata.title.isBlank()) metadata.title = toc.firstOrNull()?.title ?: "Untitled"
    }

    companion object {
        val splitTags = setOf("section", "p", "poem", "table", "cite", "image", "stanza", "v")
        val containers = setOf("FictionBook", "body", "section", "poem", "stanza", "cite", "epigraph")
        val authorParts = setOf("first-name", "middle-name", "last-name", "nickname")
        val language = Regex("[A-Za-z]{2,8}(-[a-zA-Z0-9]{1,8})*")
    }
}

private data class Frame(val name: String, val reopen: String, val end: String, var hadTitleLine: Boolean = false)

private class BodyWriter(private val out: EpubPackage, private val index: Index) {
    private var number = 0
    private val stack = mutableListOf<Frame>()
    val content = ReadingContent()
    private var notes = false

    fun event(p: XmlPullParser) {
        if (p.eventType == XmlPullParser.START_TAG) {
            number++
            if (p.depth == 2 && p.name == "body") {
                notes = p.attr("name") in setOf("notes", "comments")
            } else if (stack.isEmpty()) return
            index.chapters[number]?.let { chapter ->
                if (stack.isNotEmpty()) closeChapter()
                out.chapter(path(chapter), index.metadata.title, index.metadata.language)
                for (frame in stack) out.write(frame.reopen)
            }
            start(p)
        } else if (stack.isNotEmpty()) {
            when {
                p.isText() -> out.write(content.text(p.text ?: invalid()).xml())
                p.eventType == XmlPullParser.END_TAG -> {
                    if (p.depth == 2) {
                        closeChapter()
                        stack.clear()
                    } else out.write(stack.removeAt(stack.lastIndex).end)
                }
            }
        }
    }

    private fun closeChapter() {
        for (i in stack.indices.reversed()) out.write(stack[i].end)
        out.endChapter()
    }

    private fun start(p: XmlPullParser) {
        val name = p.name
        val depth = stack.count { it.name == "section" }
        val link = if (name == "a") index.targets[p.ref()] else null
        val image = if (name == "image") index.images[p.ref()] else null
        val tag = when (name) {
            "body", "poem", "stanza", "annotation", "history" -> "div"
            "section" -> if (notes) "aside" else "section"
            "title" -> "h${depth.coerceIn(1, 6)}"
            "p" -> if (stack.last().name == "title") "span" else "p"
            "v", "subtitle", "text-author", "date" -> "p"
            "empty-line" -> "br"
            "cite", "epigraph" -> "blockquote"
            "emphasis" -> "em"
            "strikethrough" -> "s"
            "strong", "sup", "sub", "code", "table", "tr", "td", "th" -> name
            "a" -> if (link == null) "span" else "a"
            "image" -> if (image == null) "span" else "img"
            else -> "span"
        }
        val id = if (name == "body" || name == "section" || p.attr("id") != null) {
            " id=\"${anchor(number)}\""
        } else ""
        val attributes = buildString {
            val styleClass = if (name == "style") p.attr("name") else name
            if (styleClass != null && styleName.matches(styleClass)) append(" class=\"$styleClass\"")
            p.attr("lang")?.takeIf { Index.language.matches(it) }?.let { append(" xml:lang=\"$it\"") }
            val style = p.attr("style")
            val align = p.attr("align")
            if (style != null || align != null) {
                safeStyle(style.orEmpty() + ";text-align:" + align.orEmpty())
                    .takeIf { it.isNotEmpty() }?.let { append(" style=\"${it.xml()}\"") }
            }
            if (name == "td" || name == "th") for (key in listOf("colspan", "rowspan")) {
                p.attr(key)?.toIntOrNull()?.takeIf { it in 1..1000 }?.let { append(" $key=\"$it\"") }
            }
            if (notes && name == "section") append(" epub:type=\"footnote\"")
            if (link != null) {
                append(" href=\"$link\"")
                if (p.attr("type") == "note") append(" epub:type=\"noteref\"")
            }
            if (image != null) append(" src=\"${image.href}\" alt=\"${p.attr("alt").orEmpty().xml()}\"")
        }
        val empty = tag == "br" || tag == "img"
        val end = when {
            empty -> ""
            name == "p" && tag == "span" -> "</span>"
            else -> "</$tag>"
        }
        val suffix = if (empty) "/>" else ">"
        if (name == "p" && tag == "span" && stack.last().hadTitleLine) out.write("<br/>")
        if (name == "p" && tag == "span") stack.last().hadTitleLine = true
        out.write("<$tag$id$attributes$suffix")
        if (name == "image") {
            if (image != null) content.visual() else out.write(content.missing(p.attr("alt")).xml())
        }
        stack += Frame(name, "<$tag$attributes$suffix", end)
    }
}
