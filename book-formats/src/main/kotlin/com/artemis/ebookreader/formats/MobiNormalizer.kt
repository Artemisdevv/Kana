package com.artemis.ebookreader.formats

import android.graphics.BitmapFactory
import java.io.InputStreamReader
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.parser.Tag

// All exchanges with the parser process, including generated NCX and metadata,
// are untrusted. Only generated paths and fragments reach the EPUB package.
internal fun normalizeMobi(book: MobiData, epub: EpubPackage, digest: String, check: () -> Unit) {
    if (book.variant !in 0..1) throw ConversionFailure(ConversionProblem.UnsupportedMobi)
    normalizeBook(book, epub, digest, kf8 = false, check)
}

internal fun normalizeKf8(book: MobiData, epub: EpubPackage, digest: String, check: () -> Unit) {
    if (book.variant != 2) throw ConversionFailure(ConversionProblem.UnsupportedMobi)
    normalizeBook(book, epub, digest, kf8 = true, check)
}

private val MobiPart.spineId: Int get() = if (key.collection == CollectionId.Flow) 65536 + uid else uid

private fun normalizeBook(book: MobiData, epub: EpubPackage, digest: String, kf8: Boolean, check: () -> Unit) {
    check()
    val markup = book.parts.filter { it.kind == "html" }
    if (markup.isEmpty()) invalid()
    limit(markup.size <= 256 && markup.sumOf { it.size.toLong() } <= 16L * 1024 * 1024)
    limit(markup.all { it.size <= 8 * 1024 * 1024 })
    val keys = mutableSetOf<PartKey>()
    for (part in book.parts) {
        if (!keys.add(part.key)) invalid()
    }
    val metadata = book.publicationMetadata()
    epub.start()
    val plain = !kf8 && book.first("palmdoc") == "1" && markup.size == 1 &&
        !htmlTags.containsMatchIn(markup.single().bytes.decodeToString(0, minOf(4096, markup.single().size)))
    if (plain) {
        writeTextBook(markup.single().bytes, metadata, epub, digest, check)
        return
    }

    val budget = MarkupBudget(check)
    val navigation = book.parts.firstOrNull { it.kind == "ncx" }?.let {
        limit(it.size <= 2 * 1024 * 1024)
        mobiNavigation(budget.parse(it.bytes, xml = true))
    }.orEmpty()
    val chapters = MobiSpine(metadata, navigation, kf8, check)
    for (part in markup) {
        val document = budget.parse(part.bytes)
        if (metadata.title.isBlank()) {
            metadata.title = document.title().cleanText()
            limit(metadata.title.length <= 4096)
        }
        chapters.index(part.spineId, document)
    }
    if (metadata.title.isBlank()) metadata.title = chapters.firstHeading ?: "Untitled"
    val stylesheets = book.parts.filter { it.kind == "css" }.associateBy { it.key }
    val selected = if (chapters.stylesheets.isEmpty()) stylesheets.values else chapters.stylesheets.mapNotNull(stylesheets::get)
    for (part in selected) {
        check()
        limit(part.size <= 256 * 1024)
        chapters.styles(part.bytes.decodeToString())
    }
    if (kf8) chapters.collectCssImageIds()
    val cover = book.first("cover")?.toIntOrNull()?.let { PartKey(CollectionId.Resource, it) } ?: chapters.coverImage
    val images = mutableMapOf<PartKey, Resource>()
    // Resolve raster dependencies before serializing any standalone drawing.
    val drawings = linkedMapOf<PartKey, MobiPart>()
    if (kf8) for (part in book.parts) {
        if (part.kind != "svg" || (part.key != cover && part.key !in chapters.imageIds)) continue
        check()
        limit(part.size <= 2 * 1024 * 1024)
        val doc = budget.parse(part.bytes, xml = true)
        val root = doc.children().singleOrNull()?.takeIf { it.normalName() == "svg" } ?: continue
        if (drawings.put(part.key, part) != null) invalid()
        root.collectRasters(chapters.imageIds)
    }
    for (part in book.parts) {
        if (part.kind !in imageTypes.values && part.kind != "jpeg") continue
        if (part.key != cover && part.key !in chapters.imageIds) continue
        check()
        limit(images.size < 2048 && part.uid >= 0 && part.size <= 8 * 1024 * 1024)
        if (part.key in images) invalid()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val bytes = part.bytes
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val ext = imageTypes[bounds.outMimeType] ?: continue
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) continue
        limit(bounds.outWidth.toLong() * bounds.outHeight <= 32_000_000)
        val image = Resource("image-${part.key}.$ext", bounds.outMimeType)
        epub.image(image, bytes)
        images[part.key] = image
    }
    val replay = MarkupBudget(check)
    for ((uid, part) in drawings) {
        val root = replay.parse(part.bytes, xml = true).children().single()
        if (uid in images) invalid()
        val svg = chapters.drawing(root, "s$uid", images)
        if (svg == null) {
            root.svgAlternative()?.let { chapters.alternatives[uid] = it }
            continue
        }
        val image = Resource("image-$uid.svg", "image/svg+xml")
        epub.image(image, svg.toByteArray())
        images[uid] = image
    }
    val extraCss = if (kf8) {
        emitKf8Fonts(book.parts, chapters.rawCss(), epub, images.size, check) +
            rewriteKf8CssImages(chapters.rawCss(), images)
    } else ""
    chapters.write(epub, images, markup, replay)
    epub.finish(metadata, chapters.toc(), images[cover], chapters.css() + extraCss, digest)
}

private val imageTypes = mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/gif" to "gif")
private val htmlTags = Regex("""(?i)<(?:html|body|div|p|h[1-6]|br|blockquote|img)\b""")
private val language = Regex("""[a-zA-Z]{2,8}(?:-[a-zA-Z0-9]{1,8})*""")
private val nonXml = Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F\uFFFE\uFFFF]""")

internal fun String.cleanText(): String = replace(nonXml, "")
private fun MobiData.first(key: String) = metadata[key]?.firstOrNull()?.cleanText()?.trim()

private fun MobiData.publicationMetadata(): Metadata {
    val result = Metadata()
    result.title = first("title").orEmpty()
    limit(result.title.length <= 4096)
    first("language")?.replace('_', '-')?.takeIf { it.length <= 64 && language.matches(it) }?.let {
        result.language = it
    }
    var size = 0L
    for (key in listOf("author", "publisher", "identifier", "subject", "description", "rights", "date", "asin")) {
        val name = when (key) {
            "author" -> "creator"
            "asin" -> "identifier"
            else -> key
        }
        for (value in metadata[key].orEmpty()) {
            size += value.length
            limit(size <= 524288)
            // libmobi joins repeated author EXTH records using "; ".
            val values = if (key == "author") value.splitToSequence("; ") else sequenceOf(value)
            for (field in values) {
                val text = field.cleanText().trim()
                limit(result.fields.size < 512)
                if (text.isNotEmpty()) result.fields += name to text
            }
        }
    }
    return result
}

private fun ByteArray.utf8(check: () -> Unit) = object : InputStreamReader(inputStream(), Charsets.UTF_8.newDecoder()) {
    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        check()
        return super.read(buffer, offset, length)
    }
}

// Count potential objects before allocating a DOM. A short, tag-dense book can
// require much more memory than a longer novel. Start tags and text also have
// independent limits to bound attribute parsing and subsequent XML escaping.
private class MarkupBudget(private val check: () -> Unit) {
    private var tags = 0
    private var attributes = 0

    fun parse(bytes: ByteArray, xml: Boolean = false): Document {
        var localTags = 0
        var localAttributes = 0
        var run = 0
        var tag = false
        var fields = 0
        for (i in bytes.indices) {
            if (i and 65535 == 0) check()
            when (bytes[i].toInt()) {
                60 -> { // <
                    if (++tags > 200000) {
                        throw ConversionFailure(ConversionProblem.Limit, detail = ConversionDetail.PublicationTags)
                    }
                    if (++localTags > 100000) {
                        throw ConversionFailure(ConversionProblem.Limit, detail = ConversionDetail.MarkupTags)
                    }
                    tag = true
                    run = 0
                    fields = 0
                }
                62 -> if (tag) { // >
                    tag = false
                    run = 0
                }
                61 -> if (tag) { // =
                    if (++fields > 64) {
                        throw ConversionFailure(ConversionProblem.Limit, detail = ConversionDetail.AttributesPerTag)
                    }
                    if (++attributes > 200000) {
                        throw ConversionFailure(ConversionProblem.Limit, detail = ConversionDetail.PublicationAttributes)
                    }
                    if (++localAttributes > 65536) {
                        throw ConversionFailure(ConversionProblem.Limit, detail = ConversionDetail.MarkupAttributes)
                    }
                }
            }
            limit(++run <= if (tag) 32768 else 1024 * 1024)
        }
        val parser = if (xml) Parser.xmlParser() else Parser.htmlParser()
        // Unknown self-closing HTML tags otherwise consume all following
        // siblings, corrupting chapter structure in typical Mobipocket HTML.
        if (!xml) parser.tagSet().add(Tag("mbp:pagebreak").set(Tag.Void)).add(Tag("reference").set(Tag.Void))
        return bytes.utf8(check).use { parser.setMaxDepth(128).parseInput(it, "") }
    }
}

private fun writeTextBook(bytes: ByteArray, metadata: Metadata, epub: EpubPackage, digest: String, check: () -> Unit) {
    if (metadata.title.isBlank()) metadata.title = "Untitled"
    var part = 0
    var size = 0
    var readable = false
    var run = 0
    for (i in bytes.indices) {
        if (i and 65535 == 0) check()
        if (bytes[i].toInt() == 10 || bytes[i].toInt() == 13) run = 0
        limit(++run <= 1024 * 1024)
    }
    bytes.utf8(check).buffered().useLines { lines ->
        for (line in lines) {
            check()
            limit(line.length <= 524288)
            if (part == 0 || size >= 1024 * 1024) {
                if (part != 0) epub.endChapter()
                epub.chapter(path(++part), metadata.title, metadata.language)
                size = 0
            }
            val text = line.cleanText()
            if (text.isNotBlank()) readable = true
            val xhtml = if (text.isBlank()) "<br/>" else "<p>${text.xml()}</p>"
            size += xhtml.length
            epub.write(xhtml)
        }
    }
    if (!readable) invalid()
    epub.endChapter()
    epub.finish(metadata, listOf(Heading(path(1), metadata.title)), null, "p{white-space:pre-wrap}", digest)
}

private fun path(chapter: Int) = "chapter-$chapter.xhtml"
private val resource = Regex("""(resource|flow)(\d{1,10})\.(?:png|jpe?g|gif|svg)""", RegexOption.IGNORE_CASE)
private val stylesheet = Regex("""(resource|flow)(\d{1,10})\.css""", RegexOption.IGNORE_CASE)
private fun Element.imageId(): PartKey? {
    val source = attr("src").removePrefix("./")
    if (source.isNotEmpty()) return resource.matchEntire(source)?.partKey()
    return attr("recindex").toIntOrNull()?.takeIf { it > 0 }?.let { PartKey(CollectionId.Resource, it - 1) }
}

private val fontTypes = mapOf("ttf" to "font/ttf", "otf" to "font/otf")
private val fontFaceRule = Regex("""@font-face\s*\{([^{}]{1,2048})\}""", RegexOption.IGNORE_CASE)
private val fontUrl = Regex("""url\(\s*['"]?(?:\./)?(resource|flow)(\d{1,10})\.(ttf|otf)['"]?\s*\)""", RegexOption.IGNORE_CASE)
private val fontFamilyName = Regex("""[A-Za-z0-9 _.-]{1,128}""")

private fun emitKf8Fonts(
    parts: List<MobiPart>,
    css: String,
    epub: EpubPackage,
    existingCount: Int,
    check: () -> Unit,
): String {
    val available = mutableMapOf<PartKey, MobiPart>()
    for (part in parts) {
        if (part.kind !in fontTypes || part.uid < 0 || part.size > 8 * 1024 * 1024) continue
        if (available.size >= 64) break
        available.putIfAbsent(part.key, part)
    }
    if (available.isEmpty() || css.isBlank()) return ""
    val emitted = mutableMapOf<PartKey, Resource>()
    return buildString {
        for (match in fontFaceRule.findAll(css)) {
            check()
            val body = match.groupValues[1]
            val urlMatch = fontUrl.find(body) ?: continue
            val uid = urlMatch.partKey()
            val part = available[uid] ?: continue
            if (!part.kind.equals(urlMatch.groupValues[3], true)) continue
            val font = emitted.getOrPut(uid) {
                limit(existingCount + emitted.size < 2048)
                val mime = fontTypes.getValue(part.kind)
                Resource("font-$uid.${part.kind}", mime).also { epub.image(it, part.bytes) }
            }
            var family: String? = null
            var weight: String? = null
            var style: String? = null
            for (field in body.split(';')) {
                val key = field.substringBefore(':').trim().lowercase()
                val value = field.substringAfter(':', "").trim()
                when (key) {
                    "font-family" -> {
                        val cleaned = value.trim('"', '\'').trim()
                        if (fontFamilyName.matches(cleaned)) family = cleaned
                    }
                    "font-weight" -> if (value.lowercase() in setOf("normal", "bold", "100", "200", "300", "400", "500", "600", "700", "800", "900")) {
                        weight = value.lowercase()
                    }
                    "font-style" -> if (value.lowercase() in setOf("normal", "italic", "oblique")) {
                        style = value.lowercase()
                    }
                }
            }
            val safeFamily = family ?: continue
            append("@font-face{font-family:\"")
            append(safeFamily)
            append("\";src:url(\"")
            append(font.href)
            append("\")")
            if (weight != null) append(";font-weight:$weight")
            if (style != null) append(";font-style:$style")
            append("}")
        }
    }
}

private val cssImageUrl = Regex("""url\(\s*['"]?(?:\./)?(resource|flow)(\d{1,10})\.(?:jpe?g|png|gif|svg)['"]?\s*\)""", RegexOption.IGNORE_CASE)
private val cssRuleBlock = Regex("""([.]?[a-zA-Z_][a-zA-Z_0-9-]{0,63})\s*\{([^{}]{1,2048})\}""")
private val cssBgImage = Regex("""background(?:-image)?\s*:\s*([^;}{]{1,512})""", RegexOption.IGNORE_CASE)

private fun rewriteKf8CssImages(css: String, images: Map<PartKey, Resource>): String {
    if (css.isBlank() || images.isEmpty()) return ""
    return buildString {
        for (match in cssRuleBlock.findAll(css)) {
            val (name, body) = match.destructured
            val bg = cssBgImage.find(body) ?: continue
            val url = cssImageUrl.find(bg.groupValues[1]) ?: continue
            val uid = url.partKey()
            val image = images[uid] ?: continue
            val selector = when (name) {
                "p", "table", "td", "th", "strong", "code" -> name
                else -> "." + name.removePrefix(".")
            }
            append("$selector{background-image:url(\"${image.href}\")}")
        }
    }
}

private val skip = setOf("script", "style", "iframe", "template", "link", "meta", "guide", "reference")
private val fallbackTags = setOf("object", "embed", "applet", "audio", "video", "canvas")
private val splitParents = setOf("body", "div", "section", "article", "main", "blockquote", "center")
private val headingTags = setOf("h1", "h2", "h3", "h4", "h5", "h6")
private val blockTags = setOf("p", "div", "section", "table", "ul", "ol", "blockquote", "pre", "center")
private val blockOutputTags = setOf("p", "div", "table", "ul", "ol", "dl", "blockquote", "pre", "aside", "figure", "hr")

// The legacy rendition is usually one HTML part. First resolve the complete
// source-order anchor index, then emit XHTML with only validated destinations.
private class MobiSpine(
    private val metadata: Metadata,
    private val navigation: List<MobiLink>,
    private val kf8: Boolean,
    private val check: () -> Unit,
) {
    private val documents = mutableSetOf<Int>()
    private val breaks = mutableMapOf<Int, Int>()
    private val ids = mutableMapOf<Int, String>()
    private val targets = mutableMapOf<String, String>()
    private val headingList = mutableListOf<MobiLink>()
    private val tocLinks = mutableListOf<MobiLink>()
    private val navTargets = navigation.mapTo(mutableSetOf()) { it.key }
    private val css = StringBuilder()
    val imageIds = mutableSetOf<PartKey>()
    val stylesheets = linkedSetOf<PartKey>()
    var coverImage: PartKey? = null
    val firstHeading get() = headingList.firstOrNull()?.title

    private var nodes = 0
    private var chapter = 0
    private var weight = 0
    private var inContents = false
    private var contentsKey: String? = null
    private var haveContent = false
    private var idChars = 0
    private val content = ReadingContent()
    private var currentPart = 0
    val alternatives = mutableMapOf<PartKey, String>()

    fun drawing(root: Element, prefix: String, images: Map<PartKey, Resource>): String? {
        var missing = 0
        val svg = safeSvg(root, prefix, images, check) { missing++ }
        if (svg != null && root.attr("aria-hidden") != "true") repeat(missing) { content.missing(null) }
        return svg
    }

    fun styles(text: String) {
        limit(css.length + text.length <= 256 * 1024)
        css.append(text).append('\n')
    }

    fun rawCss() = css.toString()

    fun collectCssImageIds() {
        for (match in cssImageUrl.findAll(css)) {
            imageIds += match.partKey()
        }
    }

    fun css() = publisherCss(css.toString()) +
        ".mobi-break{display:block;break-before:page}.mobi-large{font-size:1.2em}.mobi-small{font-size:.85em}"

    fun index(uid: Int, doc: Element) {
        if (uid < 0 || uid in documents) invalid()
        currentPart = uid
        val body = doc.selectFirst("body") ?: invalid()
        documents += uid
        for (link in doc.getElementsByTag("link")) {
            if (!link.attr("rel").equals("stylesheet", true)) continue
            if (link.parents().any { it.normalName() in setOf("svg", "math") }) continue
            stylesheet.matchEntire(link.attr("href").removePrefix("./"))?.let { stylesheets += it.partKey() }
        }
        for (style in doc.getElementsByTag("style")) {
            if (style.parents().none { it.normalName() == "svg" || it.normalName() == "math" }) styles(style.data())
        }
        val guide = doc.getElementsByTag("reference").firstOrNull { it.attr("type").equals("toc", true) }
        contentsKey = guide?.targetKey(uid)
        inContents = false
        start(nodes + 1)
        targets["$uid#"] = path(chapter)
        targets["$uid#0000000000"] = path(chapter)
        walk(body, 0, true)
    }

    private fun start(ordinal: Int) {
        limit(++chapter <= 4096)
        breaks[ordinal] = chapter
        weight = 0
        haveContent = false
    }

    private val blockWrappers = mutableSetOf<Int>()

    private fun walk(node: Node, depth: Int, canSplit: Boolean): Boolean {
        if (++nodes % 256 == 0) check()
        limit(depth <= 96 && nodes <= 400000)
        if (node is TextNode) {
            if (!node.isBlank) haveContent = true
            weight += node.wholeText.length * 4
            return false
        }
        if (node !is Element) return false
        val tag = node.normalName()
        if (tag == "svg" || tag == "math") {
            if (tag == "svg") node.collectRasters(imageIds)
            haveContent = true
            return false
        }
        if (tag in skip) return false
        val ordinal = nodes
        val level = if (tag in headingTags) tag[1].digitToInt() else 0
        val names = listOfNotNull(
            node.id().takeIf { it.isNotBlank() },
            node.attr("aid").takeIf { kf8 && it.isNotBlank() },
            node.attr("name").takeIf { tag == "a" && it.isNotBlank() },
        )
        val keys = names.map { "$currentPart#$it" }
        if (canSplit && haveContent && (
            level in 1..2 || keys.any { it in navTargets } ||
            (tag == "a" && keys.isNotEmpty() && node.nextElementSibling()?.normalName() in headingTags) ||
            (weight >= 1_500_000 && tag in blockTags)
        )) start(nodes)
        weight += 128
        if (keys.isNotEmpty() || level > 0) {
            val id = "a$nodes"
            val href = "${path(chapter)}#$id"
            ids[nodes] = id
            for (key in keys) {
                idChars += key.length
                limit(key.length <= 1024 && idChars <= 2_000_000 && targets.size < 100000)
                targets.putIfAbsent(key, href)
                if (key == contentsKey) inContents = true
            }
            if (level > 0) {
                val text = node.text().cleanText().trim()
                if (text.isNotBlank()) {
                    limit(headingList.size < 10000 && text.length <= 4096)
                    headingList += MobiLink(href, text, level)
                }
            }
        }
        if (tag == "mbp:pagebreak") inContents = false
        if (inContents && tag == "a") {
            node.targetKey(currentPart)?.let { key ->
                val text = node.text().cleanText().trim()
                if (text.isNotBlank()) {
                    limit(tocLinks.size < 10000 && text.length <= 4096)
                    tocLinks += MobiLink(key, text, node.parents().count { it.normalName() == "li" })
                }
            }
        }
        if (tag == "img") node.imageId()?.let { uid ->
            imageIds += uid
            if (node.attr("alt").equals("cover", true)) coverImage = uid
            haveContent = true
        }
        val childSplit = canSplit && tag in splitParents
        val outputTag = node.outputTag(null, null)
        var hasBlockChild = false
        for (i in 0 until node.childNodeSize()) {
            if (walk(node.childNode(i), depth + 1, childSplit)) hasBlockChild = true
        }
        // Legacy wrappers can enclose whole sections. A fallback span can
        // only hold phrasing content, so preserve these wrappers as divs.
        if (hasBlockChild && outputTag == "span" && tag !in setOf("a", "img")) blockWrappers += ordinal
        return hasBlockChild || outputTag in blockOutputTags || level > 0
    }

    fun toc(): List<Heading> {
        fun resolved(items: List<MobiLink>) = items.mapNotNull { item ->
            targets[item.key]?.let { item.copy(key = it) }
        }
        return nestedToc(resolved(navigation).ifEmpty { resolved(tocLinks) }.ifEmpty { headingList })
            .ifEmpty { listOf(Heading(path(1), metadata.title)) }
    }

    private data class Frame(val reopen: String, val end: String)

    fun write(epub: EpubPackage, images: Map<PartKey, Resource>, parts: List<MobiPart>, replay: MarkupBudget) {
        // The exact same immutable parts and parser settings yield the same
        // preorder ordinals. The first pass retains no DOM nodes.
        val expected = nodes
        nodes = 0
        val parents = mutableListOf<Frame>()
        var currentChapter = ""
        fun writeNode(node: Node) {
            if (++nodes % 256 == 0) check()
            if (node is TextNode) {
                val value = node.wholeText.cleanText()
                epub.write(content.text(value).xml())
                return
            }
            if (node !is Element) return
            if (node.normalName() == "svg") {
                val raster = images[node.bareRaster()]?.takeIf { it.mime != "image/svg+xml" }
                if (raster != null) {
                    epub.write("""<img src="${raster.href}" alt=""/>""")
                    content.visual()
                } else {
                    val markup = drawing(node, "v$nodes", images)
                    if (markup != null) {
                        epub.write(markup)
                        epub.markInlineSvgXhtml(currentChapter)
                        content.visual()
                    } else if (node.attr("aria-hidden") != "true") {
                        val essential = node.attr("role") in setOf("img", "math") || node.closest("figure") != null
                        epub.write(content.missing(node.svgAlternative(), essential).xml())
                    }
                }
                return
            }
            if (node.normalName() == "math") {
                if (writeMath(node, epub, check)) {
                    epub.markMath(currentChapter)
                    content.visual()
                } else {
                    val alt = node.attr("alttext").ifBlank {
                        node.getElementsByTag("annotation").firstOrNull {
                            it.attr("encoding") in setOf("application/x-tex", "text/plain")
                        }?.text().orEmpty()
                    }
                    epub.write(content.missing(alt.cleanText(), essential = true).xml())
                }
                return
            }
            if (node.normalName() in skip) return
            breaks[nodes]?.let { n ->
                if (n > 1) {
                    for (frame in parents.asReversed()) epub.write(frame.end)
                    epub.endChapter()
                }
                epub.chapter(path(n), metadata.title, metadata.language)
                currentChapter = path(n)
                for (frame in parents) epub.write(frame.reopen)
            }
            val image = if (node.normalName() == "img") images[node.imageId()] else null
            if (image != null) content.visual()
            val target = if (node.normalName() == "a") targets[node.targetKey(currentPart)] else null
            val tag = if (nodes in blockWrappers) "div" else node.outputTag(image, target)
            val attributes = node.outputAttributes(ids[nodes], image, target)
            if (tag in emptyTags) {
                epub.write("<$tag$attributes/>")
                return
            }
            epub.write("<$tag$attributes>")
            if (node.normalName() == "img") {
                val alt = when {
                    node.hasAttr("alt") -> node.attr("alt").cleanText()
                    node.attr("aria-hidden") == "true" || node.attr("role") in setOf("presentation", "none") -> ""
                    else -> alternatives[node.imageId()] ?: node.attr("aria-label").ifBlank { node.attr("title") }
                        .cleanText().ifBlank { null }
                }
                val essential = node.attr("role") == "math" || (alt == null && node.closest("figure") != null)
                epub.write(content.missing(alt, essential).xml())
            } else if (node.normalName() in fallbackTags && !node.hasText() && node.selectFirst("img, svg, math") == null) {
                val alt = node.attr("alt").ifBlank { node.attr("aria-label") }.ifBlank { node.attr("title") }
                epub.write(content.missing(alt.cleanText().ifBlank { null }).xml())
            }
            val inherited = if (ids[nodes] == null) attributes else node.outputAttributes(null, image, target)
            parents += Frame("<$tag$inherited>", "</$tag>")
            for (i in 0 until node.childNodeSize()) writeNode(node.childNode(i))
            parents.removeAt(parents.lastIndex)
            epub.write("</$tag>")
        }
        for (part in parts) {
            currentPart = part.spineId
            val body = replay.parse(part.bytes).selectFirst("body") ?: invalid()
            writeNode(body)
        }
        if (nodes != expected) invalid()
        content.finish()
        epub.endChapter()
    }
}
