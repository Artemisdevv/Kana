package com.artemis.ebookreader.feature.reader

import com.artemis.ebookreader.data.preferences.ReaderAlignment
import com.artemis.ebookreader.data.preferences.ReaderFont
import com.artemis.ebookreader.data.preferences.ReaderLayout
import com.artemis.ebookreader.data.preferences.ReaderPalette
import com.artemis.ebookreader.data.preferences.ReaderScale
import com.artemis.ebookreader.data.preferences.ReaderWeight
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.preferences.Color
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.TextAlign
import org.readium.r2.navigator.preferences.Theme
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.html.DomRange

internal fun ReaderLayout.effectivePresentation(): ReaderLayout = copy(
    // Retained spacing is for restoring the Custom slider value. It has no effect until selected.
    customLineHeight = if (publisherStyles) ReaderScale.LineHeight.default else lineHeight ?: ReaderScale.LineHeight.default,
    customParagraphSpacing = if (publisherStyles) ReaderScale.ParagraphSpacing.default else paragraphSpacing ?: ReaderScale.ParagraphSpacing.default,
    lineHeight = lineHeight.takeUnless { publisherStyles },
    paragraphSpacing = paragraphSpacing.takeUnless { publisherStyles },
    alignment = if (publisherStyles) ReaderAlignment.Publisher else alignment,
)

@OptIn(ExperimentalReadiumApi::class)
internal fun ReaderLayout.toNavigatorPreferences(palette: ReaderPalette, fontScale: Double): EpubPreferences {
    val layout = effectivePresentation()
    return EpubPreferences(
        theme = if (palette.dark) Theme.DARK else Theme.LIGHT,
        backgroundColor = Color(palette.background),
        textColor = Color(palette.text),
        fontFamily = when (layout.font) {
            ReaderFont.Publisher -> null
            ReaderFont.AccessibleDfA -> FontFamily.ACCESSIBLE_DFA
            ReaderFont.Duospace -> FontFamily.IA_WRITER_DUOSPACE
            ReaderFont.OpenDyslexic -> FontFamily.OPEN_DYSLEXIC
            else -> FontFamily(checkNotNull(layout.font.bundled).family)
        },
        fontSize = fontScale * layout.fontSize / 100.0,
        fontWeight = when (layout.fontWeight) {
            ReaderWeight.Publisher -> null
            ReaderWeight.Regular -> 1.0
            ReaderWeight.Medium -> 1.25
            ReaderWeight.Semibold -> 1.5
        },
        lineHeight = layout.lineHeight?.div(100.0),
        paragraphSpacing = layout.paragraphSpacing?.div(100.0),
        pageMargins = layout.horizontalMargins / 100.0,
        publisherStyles = layout.publisherStyles,
        scroll = layout.scroll,
        textAlign = when (layout.alignment) {
            ReaderAlignment.Publisher -> null
            ReaderAlignment.Left -> TextAlign.LEFT
            ReaderAlignment.Justified -> TextAlign.JUSTIFY
        },
    )
}

/** Uses a quote at the visible edge of the page, even when the paragraph began on an earlier page. */
@OptIn(ExperimentalReadiumApi::class)
internal suspend fun EpubNavigatorFragment.visiblePassage(
    locator: Locator,
    includeBookmarkPoint: Boolean = false,
): Locator? = withTimeoutOrNull(700) {
    val passage = evaluateJavascript("$VisiblePassageScript($includeBookmarkPoint)")?.let { result ->
        try {
            val data = JSONObject(result)
            val text = data.getString("highlight")
            val point = DomRange.Point.fromJSON(data.optJSONObject("point"))
            val locations = if (point == null) emptyMap() else mapOf(
                "cssSelector" to point.cssSelector,
                "domRange" to mapOf("start" to pointLocations(point)),
                "kanaTextOffset" to data.getInt("textOffset"),
            )
            locator.copy(
                locations = locator.locations.copy(fragments = emptyList(), otherLocations = locations),
                text = Locator.Text(before = data.optString("before"), highlight = text, after = data.optString("after")),
            ).takeIf { text.isNotBlank() }
        } catch (_: JSONException) {
            null
        }
    }
    passage ?: firstVisibleElementLocator()?.takeIf {
        it.href.removeFragment().isEquivalent(locator.href.removeFragment()) &&
            (it.text.highlight?.length ?: 0) in 1..4_000
    }
}

private val VisiblePassageScript = """
    ((bookmark) => {
        const body = document.body;
        if (!body || getComputedStyle(body).writingMode !== 'horizontal-tb') return null;
        const first = readium.findFirstVisibleLocator();
        const selector = first && first.locations.cssSelector;
        const root = (selector && document.querySelector(selector)) || body;
        const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
        const range = document.createRange();
        const visible = () => Array.from(range.getClientRects()).some(rect =>
            rect.width > 0 && rect.height > 0 && rect.right > 1 && rect.left < innerWidth - 1 &&
            rect.bottom > 1 && rect.top < innerHeight - 1
        );
        for (let i = 0, node; i < 400 && (node = walker.nextNode()); i++) {
            const text = node.data;
            if (!text.trim()) continue;
            range.selectNodeContents(node);
            if (!visible()) continue;
            let start = 0, end = text.length;
            while (start + 1 < end) {
                const mid = Math.floor((start + end) / 2);
                range.setEnd(node, mid);
                if (visible()) end = mid;
                else start = mid;
            }
            let offset = Math.max(0, end - 1);
            if (bookmark) while (offset < text.length && /\s/.test(text[offset])) offset++;
            const highlight = text.slice(offset, offset + 100).trimEnd();
            if (highlight.trim().length < 4) continue;
            if (bookmark) {
                range.setStart(node, offset);
                range.setEnd(node, offset + (text.codePointAt(offset) > 0xFFFF ? 2 : 1));
                if (!visible()) continue;
            }
            const passage = { highlight, before: text.slice(Math.max(0, offset - 70), offset),
                after: text.slice(offset + highlight.length, offset + highlight.length + 70) };
            if (bookmark) {
                passage.point = $PassageDomPoint(node, offset);
                if (passage.point) {
                    const prefix = document.createRange();
                    prefix.setStart(body, 0);
                    prefix.setEnd(node, offset);
                    passage.textOffset = prefix.toString().length;
                }
            }
            return passage;
        }
        return null;
    })
""".trimIndent()

/** Capture the actual selected range before clearing the WebView selection. */
@OptIn(ExperimentalReadiumApi::class)
internal suspend fun EpubNavigatorFragment.withSelectionRange(locator: Locator): Locator {
    val quote = locator.text.highlight ?: return locator
    val result = withTimeoutOrNull(400) {
        evaluateJavascript("$SelectionRange(${JSONObject.quote(quote)})")
    } ?: return locator
    val data = runCatching { JSONObject(result) }.getOrNull() ?: return locator
    val range = DomRange.fromJSON(data) ?: return locator
    val end = range.end ?: return locator
    val commonPath = range.start.cssSelector.split(" > ").zip(end.cssSelector.split(" > "))
        .takeWhile { (start, finish) -> start == finish }.joinToString(" > ") { it.first }
    return locator.copy(locations = locator.locations.copy(otherLocations = buildMap {
        put("domRange", mapOf("start" to pointLocations(range.start), "end" to pointLocations(end)))
        if (commonPath.isNotEmpty() && commonPath != "body") put("cssSelector", commonPath)
        if (data.optBoolean("uniqueQuote")) put("kanaUniqueQuote", true)
    }))
}

private fun pointLocations(point: DomRange.Point) = mapOf(
    "cssSelector" to point.cssSelector,
    "textNodeIndex" to point.textNodeIndex,
    "charOffset" to (point.charOffset ?: 0),
)

private val SelectionRange = """
    ((quote) => {
        const selection = window.getSelection();
        if (!selection || selection.rangeCount !== 1 || selection.isCollapsed) return null;
        const normalize = text => text.trim().replace(/\s+/g, ' ');
        quote = normalize(quote);
        if (normalize(selection.toString()) !== quote) return null;
        const range = selection.getRangeAt(0);
        const point = $PassageDomPoint;
        const start = point(range.startContainer, range.startOffset);
        const end = point(range.endContainer, range.endOffset);
        if (!start || !end) return null;
        const text = normalize(document.body.textContent);
        const index = text.indexOf(quote);
        return {start, end, uniqueQuote: index !== -1 && text.indexOf(quote, index + 1) === -1};
    })
""".trimIndent()
