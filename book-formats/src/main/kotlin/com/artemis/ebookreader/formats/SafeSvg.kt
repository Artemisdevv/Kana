package com.artemis.ebookreader.formats

import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

private const val SVG = "http://www.w3.org/2000/svg"
private const val XLINK = "http://www.w3.org/1999/xlink"
private val shapes = setOf("path", "circle", "ellipse", "rect", "line", "polyline", "polygon")
private val svgTags = (shapes + setOf(
    "svg", "g", "image", "text", "tspan", "defs", "linearGradient", "radialGradient", "stop",
    "title", "desc",
)).associateBy { it.lowercase() }
private val svgAttributes = setOf(
    "viewBox", "width", "height", "preserveAspectRatio", "d", "cx", "cy", "r", "rx", "ry",
    "x", "y", "x1", "y1", "x2", "y2", "points", "fill", "stroke", "stroke-width", "fill-rule",
    "stroke-linecap", "stroke-linejoin", "opacity", "fill-opacity", "stroke-opacity",
    "transform", "offset", "stop-color", "stop-opacity", "gradientUnits", "gradientTransform",
    "spreadMethod", "fx", "fy", "dx", "dy", "text-anchor", "font-size", "font-weight",
).associateBy { it.lowercase() }
private val svgValue = Regex("""[a-zA-Z0-9 #.,%()_+*/-]{1,4096}""")
private val paint = Regex("""(?:[a-zA-Z]+|#[a-fA-F0-9]{3,8}|rgba?\([0-9.,% ]+\))""")
private val fragment = Regex("""url\(\s*#([a-zA-Z_][a-zA-Z0-9_.-]{0,127})\s*\)""")
private val localId = Regex("""[a-zA-Z_][a-zA-Z0-9_.-]{0,127}""")
private val gradientTags = setOf("lineargradient", "radialgradient")
private val rasterPath = Regex("""(resource|flow)(\d{1,10})\.(?:png|jpe?g|gif)""", RegexOption.IGNORE_CASE)

internal fun Element.svgRasterId(): PartKey? {
    val xlink = attr("xlink:href")
    if (xlink.isNotBlank() && hasAttr("href") && attr("href") != xlink) invalid()
    val href = xlink.ifBlank { attr("href") }.removePrefix("./")
    return rasterPath.matchEntire(href)?.partKey()
}

internal fun Element.collectRasters(ids: MutableSet<PartKey>) {
    for (image in getElementsByTag("image")) image.svgRasterId()?.let { ids += it }
}

internal fun Element.svgAlternative(): String? {
    val label = attr("aria-label").ifBlank { selectFirst("desc, title")?.text().orEmpty() }
    val value = label.ifBlank {
        buildString {
            for (element in getElementsByTag("text")) {
                if (isNotEmpty()) append(' ')
                append(element.text())
                limit(length <= 65536)
            }
        }
    }
    limit(value.length <= 65536)
    return value.cleanText().ifBlank { null }
}

// Keep the legacy XHTML shortcut only for a bare, unstyled raster wrapper.
internal fun Element.bareRaster(): PartKey? {
    if (childrenSize() != 1 || attributes().any { !it.key.startsWith("xmlns") } || hasText()) return null
    val image = child(0)
    if (image.normalName() != "image" || image.childrenSize() != 0 ||
        image.attributes().any { it.key != "href" && it.key != "xlink:href" }) return null
    return image.svgRasterId()
}

// Both forms use this serializer. Namespaces are regenerated, paint servers
// are scoped to this drawing and only packaged raster bytes can be referenced.
internal fun safeSvg(
    root: Element, prefix: String, images: Map<PartKey, Resource>, check: () -> Unit,
    missingRaster: () -> Unit,
): String? {
    val gradients = mutableMapOf<String, String>()
    for (el in root.getAllElements()) {
        check()
        val name = el.normalName().lowercase()
        if (name !in svgTags) return null
        if (name in gradientTags && localId.matches(el.id())) {
            if (el.id() in gradients) return null
            gradients[el.id()] = "$prefix-g${gradients.size}"
        }
    }
    val out = StringBuilder()
    var visible = false
    fun emit(el: Element, inDefs: Boolean) {
        check()
        val tag = svgTags.getValue(el.normalName().lowercase())
        val hidden = inDefs || tag == "defs" || tag == "title" || tag == "desc"
        val raster = if (tag == "image") {
            val id = el.svgRasterId() ?: return
            val image = images[id]
            if (image == null || image.mime == "image/svg+xml") {
                if (!hidden && el.attr("aria-hidden") != "true") missingRaster()
                return
            }
            image
        } else null
        out.append("<$tag")
        if (el === root) out.append(""" xmlns="$SVG" xmlns:xlink="$XLINK"""")
        if (raster != null) out.append(""" xlink:href="${raster.href}"""")
        if (el.normalName().lowercase() in gradientTags) gradients[el.id()]?.let { out.append(""" id="$it"""") }
        val emitted = mutableSetOf<String>()
        for (attr in el.attributes()) {
            val key = svgAttributes[attr.key.lowercase()] ?: continue
            if (!emitted.add(key)) continue
            val raw = attr.value.trim()
            if (!svgValue.matches(raw)) continue
            val value = when (key) {
                "fill", "stroke", "stop-color" -> {
                    if (paint.matches(raw)) raw else {
                        val id = fragment.matchEntire(raw)?.groupValues?.get(1) ?: continue
                        val local = gradients[id] ?: continue
                        "url(#$local)"
                    }
                }
                else -> if ("url" in raw.lowercase()) continue else raw
            }
            out.append(" $key=\"${value.xml()}\"")
        }
        out.append('>')
        if (!hidden && (raster != null || tag in shapes)) visible = true
        for (child in el.childNodes()) when (child) {
            is Element -> emit(child, hidden)
            is TextNode -> if (tag == "text" || tag == "tspan" || tag == "title" || tag == "desc") {
                val text = child.wholeText.cleanText()
                if (!hidden && text.isNotBlank()) visible = true
                out.append(text.xml())
            }
        }
        out.append("</$tag>")
        limit(out.length <= 2 * 1024 * 1024)
    }
    emit(root, false)
    return if (visible) out.toString() else null
}
