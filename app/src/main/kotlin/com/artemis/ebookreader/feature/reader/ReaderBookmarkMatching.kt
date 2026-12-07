package com.artemis.ebookreader.feature.reader

import com.artemis.ebookreader.data.library.ResolvedBookmark
import com.artemis.ebookreader.publication.matchesBookmarkFallback
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.html.DomRange
import org.readium.r2.shared.publication.html.domRange
import org.readium.r2.shared.util.AbsoluteUrl
import org.readium.r2.shared.util.Url

internal enum class PassageArrival { Verified, Approximate, Unavailable }

private val PackageBase by lazy { checkNotNull(AbsoluteUrl("https://readium_package/")) }

private fun Locator.hasPassageAnchor() =
    locations.domRange != null || !text.highlight.isNullOrBlank()

/** Only the parts that identify content are relevant to a derived page reference. */
internal data class PassagePageAnchor(val href: Url, val range: DomRange?, val quote: Locator.Text) {
    val textLength get() = quote.highlight.orEmpty().length + quote.before.orEmpty().length + quote.after.orEmpty().length
}

internal fun Locator.passagePageAnchor(): PassagePageAnchor? =
    takeIf(Locator::hasPassageAnchor)?.let {
        PassagePageAnchor(href.removeFragment().normalize(), locations.domRange, text)
    }

internal fun ResolvedBookmark.passagePageAnchor(): PassagePageAnchor? =
    location.reflowAnchor
        ?.takeIf { it.href.removeFragment().isEquivalent(location.locator.href.removeFragment()) }
        ?.passagePageAnchor()

@OptIn(ExperimentalReadiumApi::class)
internal suspend fun EpubNavigatorFragment.passageGlyphPositions(
    resource: AbsoluteUrl,
    anchors: List<PassagePageAnchor>,
    cssViewportWidth: Double,
): List<Double?>? {
    val payload = JSONArray()
    for (anchor in anchors) {
        payload.put(JSONObject().apply {
            put("locations", JSONObject().put("domRange", anchor.range?.toJSON()))
            put("text", anchor.quote.toJSON())
        })
    }
    val result = evaluateJavascript(
        "$ProbePassages(${JSONObject.quote(resource.toString())}, $payload, false, false, $cssViewportWidth)",
    )
    val positions = result?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return null
    if (positions.length() != anchors.size) return null
    return anchors.indices.map { positions.optDouble(it).takeIf(Double::isFinite) }
}

@OptIn(ExperimentalReadiumApi::class)
internal suspend fun EpubNavigatorFragment.visibleBookmarks(
    locator: Locator,
    bookmarks: List<ResolvedBookmark>,
    publicationBase: AbsoluteUrl? = null,
): List<ResolvedBookmark> {
    val href = locator.href.removeFragment()
    val candidates = bookmarks.filter { it.location.locator.href.removeFragment().isEquivalent(href) }
    val anchors = candidates.map { it.location.reflowAnchor?.takeIf(Locator::hasPassageAnchor) }
    val visibility = if (anchors.any { it != null }) {
        withTimeoutOrNull(600) { probePassages((publicationBase ?: PackageBase).resolve(href), anchors, move = false) }
    } else null
    return candidates.filterIndexed { index, bookmark ->
        if (anchors[index] != null) visibility?.optInt(index) == 1
        else locator.matchesBookmarkFallback(bookmark.location.locator)
    }
}

/**
 * Let Readium load the resource and perform its native jump. For text-backed locators,
 * verify the same character that the bookmark indicator checks, correcting the position
 * in the loaded WebView when Readium's quote jump lands elsewhere.
 */
@OptIn(ExperimentalReadiumApi::class)
internal suspend fun EpubNavigatorFragment.goToPassage(
    target: Locator,
    anchor: Locator?,
    publicationBase: AbsoluteUrl? = null,
): PassageArrival {
    val href = target.href.removeFragment()
    val resource = (publicationBase ?: PackageBase).resolve(href)
    val textAnchor = anchor?.takeIf { it.href.removeFragment().isEquivalent(href) && it.hasPassageAnchor() }
    val native = target.copy(text = Locator.Text())
    if (!go(textAnchor ?: native, animated = false)) return PassageArrival.Unavailable
    val resolved = withTimeoutOrNull(2_200) {
        // Readium schedules loadLocator and debounces currentLocator, even within one resource.
        delay(200)
        while (true) {
            val current = currentLocator.value
            if (current.href.removeFragment().isEquivalent(href)) {
                if (textAnchor == null && current.matchesBookmarkFallback(target)) {
                    return@withTimeoutOrNull true
                }
                if (textAnchor != null) {
                    val position = probePassages(resource, listOf(textAnchor), move = true)?.optInt(0, -1)
                    // A second, read-only measurement confirms the jump after the renderer settles.
                    if (position == 1 || position == 2) {
                        delay(120)
                        if (currentLocator.value.href.removeFragment().isEquivalent(href) &&
                            probePassages(resource, listOf(textAnchor), move = false)?.optInt(0) == 1
                        ) return@withTimeoutOrNull true
                    } else if (position == -1) return@withTimeoutOrNull false
                }
            }
            delay(90)
        }
        @Suppress("UNREACHABLE_CODE")
        false
    }
    if (resolved == true) return PassageArrival.Verified

    // Readium's initial quote jump may have landed on another occurrence. Restore
    // the native location before reporting an approximate arrival.
    if (textAnchor != null && !go(native, animated = false)) return PassageArrival.Unavailable
    return withTimeoutOrNull(800) {
        delay(200)
        currentLocator.first { it.href.removeFragment().isEquivalent(href) }
        PassageArrival.Approximate
    } ?: PassageArrival.Unavailable
}

@OptIn(ExperimentalReadiumApi::class)
private suspend fun EpubNavigatorFragment.probePassages(
    resource: Url,
    anchors: List<Locator?>,
    move: Boolean,
): JSONArray? {
    val payload = JSONArray()
    for (anchor in anchors) payload.put(anchor?.toJSON() ?: JSONObject.NULL)
    val result = evaluateJavascript(
        "$ProbePassages(${JSONObject.quote(resource.toString())}, $payload, $move, ${settings.value.scroll})",
    )
    return result?.let { runCatching { JSONArray(it) }.getOrNull() }
}

// The paths used by saved bookmarks count text nodes separately from element children.
internal val PassageDomPoint = """
    ((node, offset) => {
        if (node.nodeType !== Node.TEXT_NODE) return null;
        const path = [];
        let parent = node.parentElement;
        let textNodeIndex = 0;
        for (let sibling = node.previousSibling; sibling; sibling = sibling.previousSibling) {
            if (sibling.nodeType === Node.TEXT_NODE) textNodeIndex++;
        }
        while (parent && parent !== document.body && path.length < 48) {
            let index = 1;
            for (let sibling = parent.previousElementSibling; sibling; sibling = sibling.previousElementSibling) index++;
            path.unshift(':nth-child(' + index + ')');
            parent = parent.parentElement;
        }
        if (parent !== document.body) return null;
        return { cssSelector: ['body', ...path].join(' > '), textNodeIndex, charOffset: offset };
    })
""".trimIndent()

private val ProbePassages = """
    ((href, anchors, move, scrolling, pageWidth) => {
        const expected = new URL(href);
        const actual = new URL(document.URL);
        if (!document.body || actual.origin !== expected.origin ||
            decodeURI(actual.pathname) !== decodeURI(expected.pathname) || actual.search !== expected.search) return null;
        const measuring = pageWidth !== undefined;
        if ((move || measuring) && document.fonts?.status === 'loading') return null;
        if (measuring && (Math.abs(innerWidth - pageWidth) > 1 ||
            visualViewport?.scale !== 1 || getComputedStyle(document.body).writingMode !== 'horizontal-tb')) return null;
        const normalize = text => (text || '').replace(/\s+/g, ' ').trim();
        // Do not scan the resource for modern locators that resolve at their saved point.
        let rawText, normalizedText;
        function prepareText() {
            if (rawText !== undefined) return;
            rawText = document.body.textContent;
            if (rawText.length <= 2000000) normalizedText = rawText.replace(/\s+/g, ' ');
        }
        function textPoint(point) {
            if (!point) return null;
            let element;
            try { element = document.querySelector(point.cssSelector); } catch (_) { return null; }
            if (!element) return null;
            const nodes = Array.from(element.childNodes).filter(node => node.nodeType === Node.TEXT_NODE);
            const node = nodes[point.textNodeIndex];
            const offset = point.charOffset || 0;
            return node && offset >= 0 && offset <= node.length ? {node, offset} : null;
        }
        function rangeAt(start, end) {
            if (start.offset >= start.node.length) return null;
            const range = document.createRange();
            range.setStart(start.node, start.offset);
            if (end) range.setEnd(end.node, end.offset);
            else range.setEnd(start.node, start.offset + (start.node.data.codePointAt(start.offset) > 0xFFFF ? 2 : 1));
            return range;
        }
        function fromPoint(anchor, quote) {
            const dom = anchor.locations.domRange;
            const start = textPoint(dom?.start);
            if (!start) return null;
            const end = textPoint(dom.end);
            if (dom.end && !end) return null;
            if (end) {
                const selected = normalize(rangeAt(start, end)?.toString());
                if (selected === quote || (start.node !== end.node &&
                    selected.replace(/ /g, '') === quote.replace(/ /g, ''))) return rangeAt(start, null);
            }
            if (!dom.end && anchor.text?.highlight &&
                start.node.data.startsWith(anchor.text.highlight, start.offset)) return rangeAt(start, null);
            return null;
        }
        function fromQuote(anchor, quote) {
            if (!quote) return null;
            prepareText();
            if (!normalizedText) return null;
            const before = normalize(anchor.text.before);
            const after = normalize(anchor.text.after);
            let best = -1, bestScore = -1, tied = false;
            for (let index = normalizedText.indexOf(quote), checked = 0; index !== -1;
                    index = normalizedText.indexOf(quote, index + 1)) {
                if (++checked > 512) return null;
                const prefix = normalizedText.slice(Math.max(0, index - before.length - 1), index).trimEnd();
                const end = index + quote.length;
                const suffix = normalizedText.slice(end, end + after.length + 1).trimStart();
                const score = (before && prefix.endsWith(before) ? 1 : 0) + (after && suffix.startsWith(after) ? 1 : 0);
                if (score > bestScore) {
                    best = index;
                    bestScore = score;
                    tied = false;
                } else if (score === bestScore) tied = true;
            }
            if (best < 0 || tied) return null;
            let offset = best;
            for (const whitespace of rawText.matchAll(/\s{2,}/g)) {
                if (whitespace.index >= offset) break;
                offset += whitespace[0].length - 1;
            }
            const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
            for (let node; (node = walker.nextNode());) {
                if (offset < node.length) return rangeAt({node, offset}, null);
                offset -= node.length;
            }
            return null;
        }
        return anchors.map(anchor => {
            if (!anchor) return measuring ? null : -1;
            try {
                const quote = normalize(anchor.text?.highlight);
                const range = fromPoint(anchor, quote) || fromQuote(anchor, quote);
                const rect = range && Array.from(range.getClientRects()).find(rect => rect.width > 0 && rect.height > 0);
                if (measuring) {
                    return rect && rect.bottom > 0 && rect.top < innerHeight &&
                        getComputedStyle(range.startContainer.parentElement).visibility === 'visible'
                        ? (rect.left + rect.right) / 2 : null;
                }
                if (!rect) return -1;
                if (rect.right > 0 && rect.left < innerWidth && rect.bottom > 0 && rect.top < innerHeight) return 1;
                if (!move) return 0;
                const root = document.scrollingElement;
                if (scrolling) {
                    root.scrollBy({left: rect.left - innerWidth / 3, top: rect.top - innerHeight / 3, behavior: 'instant'});
                } else {
                    const rtl = getComputedStyle(root).direction === 'rtl';
                    const width = Android.getViewportWidth() / devicePixelRatio;
                    const center = root.scrollLeft + (rect.left + rect.right) / 2;
                    const distance = rtl ? width - center : center;
                    root.scrollTo({left: (rtl ? -1 : 1) * Math.floor(distance / width) * width, behavior: 'instant'});
                }
                return 2;
            } catch (_) {
                return measuring ? null : -1;
            }
        });
    })
""".trimIndent()
