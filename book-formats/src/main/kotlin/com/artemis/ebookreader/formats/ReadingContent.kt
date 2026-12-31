package com.artemis.ebookreader.formats

import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

// Count output, never source tags. Keep no book text in diagnostics. An isolated
// unlabeled broken image may be an ornament. Repeated loss stops the import.
internal class ReadingContent {
    private var readable = false
    private var unresolved = 0

    fun text(value: String): String {
        if (value.isNotBlank()) readable = true
        return value
    }

    fun visual() { readable = true }

    fun missing(alt: String?, essential: Boolean = false): String {
        if (!alt.isNullOrBlank()) return text(alt)
        if (essential) lostContent(ConversionDetail.EssentialResource)
        if (alt == null && ++unresolved >= 3) lostContent(ConversionDetail.RepeatedMissingResources)
        return ""
    }

    fun finish() {
        if (!readable) {
            if (unresolved > 0) lostContent(ConversionDetail.NoReadableContent)
            invalid()
        }
    }
}

private fun lostContent(detail: ConversionDetail): Nothing =
    throw ConversionFailure(ConversionProblem.ContentLoss, detail = detail)

// Presentation MathML only. Do not flatten unknown operators, fractions or
// scripts into ambiguous plain text. Use an explicit alternative or fail.
private val mathTags = setOf(
    "math", "mrow", "mi", "mn", "mo", "mtext", "ms", "mspace", "mfrac", "msqrt", "mroot",
    "msub", "msup", "msubsup", "munder", "mover", "munderover", "mtable", "mtr", "mtd",
    "mstyle", "semantics", "annotation",
)
private val variants = setOf("normal", "bold", "italic", "bold-italic", "double-struck", "fraktur",
    "script", "sans-serif", "monospace")

internal fun writeMath(root: Element, epub: EpubPackage, check: () -> Unit): Boolean {
    var readable = false
    for (el in root.getAllElements()) {
        check()
        val tag = el.normalName()
        if (tag !in mathTags || (tag == "math" && el !== root)) return false
        if (tag == "annotation" && (el.parent()?.normalName() != "semantics" || el.childrenSize() != 0)) return false
        if (tag != "annotation" && el.ownText().cleanText().isNotBlank()) readable = true
        if (tag == "mfrac" && el.hasAttr("linethickness") && el.attr("linethickness") != "medium") return false
    }
    if (!readable) return false
    fun emit(el: Element) {
        check()
        val tag = el.normalName()
        if (tag == "annotation") return
        // Unwrap semantics once alternate encodings have been removed.
        if (tag != "semantics") {
            epub.write("<$tag")
            if (el === root) {
                epub.write(""" xmlns="http://www.w3.org/1998/Math/MathML"""")
                if (el.attr("display") == "block") epub.write(" display=\"block\"")
                val alt = el.attr("alttext").cleanText()
                if (alt.isNotBlank()) epub.write(" alttext=\"${alt.xml()}\"")
            }
            val variant = el.attr("mathvariant")
            if (variant in variants) epub.write(" mathvariant=\"$variant\"")
            epub.write(">")
        }
        for (child in el.childNodes()) when (child) {
            is Element -> emit(child)
            is TextNode -> epub.write(child.wholeText.cleanText().xml())
        }
        if (tag != "semantics") epub.write("</$tag>")
    }
    emit(root)
    return true
}
