package com.artemis.ebookreader.formats

import org.jsoup.nodes.Element

// libmobi replaces filepos with a ten-digit fragment and inserts a matching
// anchor. NCX links also carry a zero-padded source part number.
internal data class MobiLink(val key: String, val title: String, val level: Int)

private val partName = Regex("""part(\d{1,10})\.html""")
private fun localKey(source: String, uid: Int): String? {
    if (source.isBlank() || source.length > 1024) return null
    val normalized = source.removePrefix("./")
    val part = normalized.substringBefore('#')
    val target = if (part.isEmpty()) uid else {
        partName.matchEntire(part)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    }
    val fragment = normalized.substringAfter('#', "")
    return "$target#$fragment"
}

internal fun Element.targetKey(uid: Int): String? {
    localKey(attr("href"), uid)?.let { return it }
    val pos = attr("filepos").toLongOrNull()?.takeIf { it in 0..0xffffffffL } ?: return null
    return "$uid#${pos.toString().padStart(10, '0')}"
}

internal fun mobiNavigation(ncx: Element): List<MobiLink> {
    val items = mutableListOf<MobiLink>()
    val nav = ncx.getElementsByTag("navMap").firstOrNull() ?: return items
    fun visit(parent: Element, depth: Int) {
        limit(depth <= 64)
        for (point in parent.children()) {
            if (point.normalName() != "navpoint") continue
            var key: String? = null
            var title = ""
            for (element in point.children()) when (element.normalName()) {
                "content" -> key = localKey(element.attr("src"), 0)
                "navlabel" -> title = element.text().cleanText().trim()
            }
            if (key != null && title.isNotEmpty()) {
                limit(items.size < 10000 && title.length <= 4096)
                items += MobiLink(key, title, depth)
            }
            visit(point, depth + 1)
        }
    }
    visit(nav, 1)
    return items
}

internal fun nestedToc(items: List<MobiLink>): List<Heading> {
    val roots = mutableListOf<Heading>()
    val stack = mutableListOf<Pair<Int, Heading>>()
    var length = 0
    for ((href, title, level) in items) {
        length += title.length
        limit(length <= 524288)
        while (stack.isNotEmpty() && level <= stack.last().first) stack.removeAt(stack.lastIndex)
        val heading = Heading(href, title)
        (stack.lastOrNull()?.second?.children ?: roots).add(heading)
        stack += level to heading
    }
    return roots
}

internal val emptyTags = setOf("img", "br", "hr", "wbr")
private val passthrough = setOf(
    "div", "p", "h1", "h2", "h3", "h4", "h5", "h6", "pre", "blockquote",
    "ul", "ol", "li", "dl", "dt", "dd", "em", "strong", "small", "s", "cite",
    "q", "abbr", "code", "kbd", "samp", "i", "b", "u", "sup", "sub", "mark",
    "table", "caption", "thead", "tbody", "tfoot", "tr", "td", "th",
    "aside", "figure", "figcaption", "ruby", "rp", "rt", "br", "hr", "wbr",
)

internal fun Element.outputTag(image: Resource?, target: String?): String = when (val name = normalName()) {
    in passthrough -> name
    "body", "section", "article", "main", "center", "header", "footer", "nav", "address" -> "div"
    "a" -> if (target != null) "a" else "span"
    "img" -> if (image != null) "img" else "span"
    "tt" -> "code"
    "strike", "del" -> "s"
    else -> "span"
}

private val languageTag = Regex("""[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8})*""")

// Build attributes from scratch. Never forward arbitrary source URIs, inline
// event handlers, stylesheets, scriptable elements or namespace attributes.
internal fun Element.outputAttributes(id: String?, image: Resource?, target: String?): String {
    val name = normalName()
    val classes = attr("class").take(512).split(' ').filter { styleName.matches(it) }.toMutableList()
    when (name) {
        "big" -> classes += "mobi-large"
        "mbp:pagebreak" -> if (nextElementSibling()?.normalName() !in setOf("h1", "h2")) classes += "mobi-break"
        "font" -> attr("size").toIntOrNull()?.let { n ->
            if (n < 0 || n in 1..2 && !attr("size").startsWith('+')) classes += "mobi-small"
            else if (n > 3 || attr("size").startsWith('+')) classes += "mobi-large"
        }
    }
    val align = if (name == "center") "center" else attr("align")
    val style = if (hasAttr("style") || align.isNotEmpty() || hasAttr("width")) {
        safeStyle(attr("style") + ";text-align:$align" +
            if (name == "p") ";text-indent:" + attr("width") else "")
    } else ""
    return buildString {
        if (id != null) append(" id=\"$id\"")
        if (target != null) append(" href=\"$target\"")
        if (image != null) {
            append(" src=\"${image.href}\" alt=\"${attr("alt").cleanText().xml()}\"")
        }
        if (classes.isNotEmpty()) append(" class=\"${classes.joinToString(" ")}\"")
        if (style.isNotEmpty()) append(" style=\"${style.xml()}\"")
        val lang = attr("lang").ifBlank { attr("xml:lang") }
        if (lang.length <= 64 && languageTag.matches(lang)) append(" xml:lang=\"$lang\"")
        val dir = attr("dir")
        if (dir == "rtl" || dir == "ltr") append(" dir=\"$dir\"")
        if (name == "td" || name == "th") {
            for (key in listOf("colspan", "rowspan")) {
                attr(key).toIntOrNull()?.takeIf { it in 1..1000 }?.let { append(" $key=\"$it\"") }
            }
        }
        if (name == "ol") attr("start").toIntOrNull()?.let { append(" start=\"$it\"") }
    }
}
