package com.artemis.ebookreader.formats

import android.os.Bundle
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

class ConversionCorrectnessTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val cache = instrumentation.targetContext.cacheDir
    private val digest = "a".repeat(64)
    private val svg = "http://www.w3.org/2000/svg"
    private val xlink = "http://www.w3.org/1999/xlink"
    private val math = "http://www.w3.org/1998/Math/MathML"
    private val png = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
        Base64.DEFAULT,
    )

    private fun convert(name: String, generate: (File) -> Unit, verify: (ZipFile) -> Unit) {
        val file = File.createTempFile("correctness", ".epub", cache)
        try {
            generate(file)
            ZipFile(file).use { zip ->
                for (entry in zip.entries().asSequence()) {
                    if (entry.name.substringAfterLast('.') in setOf("xml", "opf", "xhtml", "svg")) zip.xml(entry.name)
                }
                verify(zip)
            }
            if (InstrumentationRegistry.getArguments().getString("checkEpub") == "true") {
                val data = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\nKanaFixture $name $data\n") })
            }
        } finally {
            file.delete()
        }
    }

    private fun ZipFile.xml(name: String) = getInputStream(requireNotNull(getEntry(name))).use {
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(it)
    }

    private fun Document.elements(tag: String, ns: String = "*"): List<Element> {
        val nodes = getElementsByTagNameNS(ns, tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun ZipFile.item(href: String) = xml("book.opf").elements("item").single { it.getAttribute("href") == href }

    @Test fun legacyWrappersPreserveBlocksAndInlineText() {
        mobi(
            "legacy-wrappers",
            """<legacy-group id="group"><legacy-section><hr><h1>Heading</h1><p>Keep <legacy-inline>this</legacy-inline> text.</p></legacy-section></legacy-group>""",
            variant = 0,
        ) { zip ->
            val chapter = zip.xml("chapter-1.xhtml")
            val heading = chapter.elements("h1").single()
            val section = heading.parentNode as Element
            val group = section.parentNode as Element
            assertEquals("div", section.localName)
            assertEquals("div", group.localName)
            assertTrue(group.getAttribute("id").isNotBlank())
            assertEquals("Keep this text.", chapter.elements("p").single().textContent)
            assertEquals("this", chapter.elements("span").single().textContent)
            assertEquals(section, chapter.elements("hr").single().parentNode)
        }
    }

    private fun fb2(name: String, body: String, verify: (ZipFile) -> Unit) = convert(name, { output ->
        val input = File.createTempFile("source", ".fb2", cache)
        try {
            input.writeText("<FictionBook><body><section>$body</section></body></FictionBook>")
            Fb2Converter(XmlSource(input, false)).convert(output, digest) {}
        } finally {
            input.delete()
        }
    }, verify)

    private fun mobi(
        name: String, body: String, parts: List<MobiPart> = emptyList(), variant: Int = 2, verify: (ZipFile) -> Unit,
    ) = convert(name, { file ->
        val html = MobiPart("html", 0, "<html><body>$body</body></html>".toByteArray())
        val data = MobiData(mapOf("title" to listOf("Sample")), listOf(html) + parts, variant, 123, 0)
        EpubPackage(file).use {
            if (variant == 2) normalizeKf8(data, it, digest) {} else normalizeMobi(data, it, digest) {}
        }
    }, verify)

    @Test fun quotedInlineFamiliesRoundTripThroughXml() {
        val families = listOf("'First Face'", "\"Second Face\"", "\"Face A\", 'Face B', serif")
        val body = families.joinToString("") { """<p style="font-family:${it.replace("\"", "&quot;")}">Text</p>""" }
        fun verify(zip: ZipFile) {
            val styles = zip.xml("chapter-1.xhtml").elements("p").map { it.getAttribute("style") }
            assertEquals(families.map { "font-family:$it" }, styles)
        }
        fb2("fb2-fonts", body, ::verify)
        mobi("mobi-fonts", body, variant = 0, verify = ::verify)
        mobi("kf8-fonts", body, verify = ::verify)
    }

    @Test fun complexInlineAndStandaloneDrawingsPreserveStructureAndResolveLocalResources() {
        val drawing = """<svg xmlns="$svg" xmlns:xlink="$xlink" viewBox="0 0 60 30" preserveAspectRatio="xMidYMid meet">
            <defs><linearGradient id="sky"><stop offset="0" stop-color="blue"/></linearGradient>
            <radialGradient id="sun"><stop offset="1" stop-color="red"/></radialGradient></defs>
            <rect width="60" height="30" fill="url(#sky)"/><circle r="4" fill="url(#sun)"/>
            <image width="5" height="5" xlink:href="resource00001.png"/>
            <image x="8" width="5" height="5" href="resource00002.png"/>
            <image href="resource00099.png"/>
            <text>Before <tspan>middle</tspan> after &amp; end</text></svg>"""
        val parts = listOf(MobiPart("svg", 8, drawing.toByteArray()), MobiPart("png", 1, png), MobiPart("png", 2, png))
        mobi("drawings", """$drawing<h1>Plate</h1><img src="resource00008.svg" alt="Plate"/>""", parts) { zip ->
            for (doc in listOf(zip.xml("chapter-1.xhtml"), zip.xml("image-8.svg"))) {
                val root = doc.elements("svg", svg).single()
                assertEquals("0 0 60 30", root.getAttribute("viewBox"))
                assertEquals("xMidYMid meet", root.getAttribute("preserveAspectRatio"))
                for ((gradient, shape) in listOf("linearGradient" to "rect", "radialGradient" to "circle")) {
                    val id = doc.elements(gradient, svg).single().getAttribute("id")
                    assertTrue(id.isNotEmpty())
                    assertEquals("url(#$id)", doc.elements(shape, svg).single().getAttribute("fill"))
                }
                assertEquals("Before middle after & end", doc.elements("text", svg).single().textContent)
                assertEquals("middle", doc.elements("tspan", svg).single().textContent)
                val refs = doc.elements("image", svg).map { it.getAttributeNS(xlink, "href") }
                assertEquals(listOf("image-1.png", "image-2.png"), refs)
                refs.forEach { assertNotNull(zip.getEntry(it)) }
            }
            assertEquals("image-8.svg", zip.xml("chapter-2.xhtml").elements("img").single().getAttribute("src"))
            assertEquals("svg", zip.item("chapter-1.xhtml").getAttribute("properties"))
            assertFalse(zip.item("chapter-2.xhtml").hasAttribute("properties"))
            assertEquals("image/svg+xml", zip.item("image-8.svg").getAttribute("media-type"))
            assertFalse(zip.item("image-8.svg").hasAttribute("properties"))
        }
    }

    @Test fun unsafeDrawingInputCannotIntroduceActiveMarkupOrResourceUrls() {
        val unsafe = """<svg xmlns="$svg" xmlns:xlink="$xlink" onload="bad()">
            <image href="//host/remote"/><image href="../outside.png"/><image href="data:image/png,abc"/>
            <image xlink:href="file:///private"/><image href="https://host/image"/>
            <rect width="8" height="4" fill="url(//host/paint)" style="stroke:url(//host/style)" onclick="bad()"/>
            <image xlink:href="resource00003.png" width="2" height="2"/>
            </svg>"""
        val active = listOf("<script>bad()</script>", "<foreignObject>bad</foreignObject>",
            "<animate attributeName=\"href\"/>", "<style>@import 'bad'; .leak {font-weight:bold}</style>")
        val parts = listOf(MobiPart("svg", 7, unsafe.toByteArray()), MobiPart("svg", 8,
            "<svg xmlns=\"$svg\"><script>bad()</script><circle r=\"1\"/></svg>".toByteArray()), MobiPart("png", 3, png))
        val rejected = active.joinToString("") { """<svg aria-hidden="true">$it<circle r="4"/></svg>""" }
        mobi("safe-svg", """$rejected<img src="resource00007.svg"/><img src="resource00008.svg" alt="Fallback"/>""", parts) { zip ->
            val chapter = zip.xml("chapter-1.xhtml")
            assertTrue(chapter.elements("svg", svg).isEmpty())
            val css = zip.getInputStream(zip.getEntry("style.css")).bufferedReader().use { it.readText() }
            assertFalse(".leak" in css || "@import" in css)
            assertTrue("Fallback" in chapter.documentElement.textContent)
            assertTrue(zip.getEntry("image-8.svg") == null)
            val doc = zip.xml("image-7.svg")
            assertEquals("image-3.png", doc.elements("image", svg).single().getAttributeNS(xlink, "href"))
            assertNotNull(zip.getEntry("image-3.png"))
            assertFalse(doc.documentElement.hasAttribute("onload"))
            val rect = doc.elements("rect", svg).single()
            for (key in listOf("onclick", "style", "fill")) assertFalse(rect.hasAttribute(key))
        }
    }

    @Test fun missingImagesCannotProduceEmptyBooksOrHideSubstantialLoss() {
        val broken = """<image href="#absent"/>"""
        val failure = assertThrows(ConversionFailure::class.java) { fb2("empty", broken) {} }
        assertEquals(ConversionProblem.ContentLoss, failure.problem)
        fb2("alt", """<image href="#absent" alt="Diagram &amp; caption"/>""") {
            assertEquals("Diagram & caption", it.xml("chapter-1.xhtml").elements("body").single().textContent)
        }
        val repeated = assertThrows(ConversionFailure::class.java) {
            mobi("missing", "<p>Heading</p>" + """<img src="resource00009.png"/>""".repeat(3)) {}
        }
        assertEquals(ConversionProblem.ContentLoss, repeated.problem)
        assertEquals(ConversionDetail.RepeatedMissingResources, repeated.detail)
        val figure = assertThrows(ConversionFailure::class.java) {
            mobi("figure", """<figure><img src="resource00009.png"/><figcaption>Map</figcaption></figure>""") {}
        }
        assertEquals(ConversionProblem.ContentLoss, figure.problem)
        assertEquals(ConversionDetail.EssentialResource, figure.detail)
        mobi("decorative", "<p>Body</p>" + """<img alt="" src="resource00009.png"/>""".repeat(4)) {
            assertEquals("Body", it.xml("chapter-1.xhtml").elements("p").single().textContent)
        }
    }

    @Test fun denseMarkupRetainsItsProcessingLimits() {
        val cases = listOf(
            "<p id='a' class='b'>A</p>".repeat(32769) to ConversionDetail.MarkupAttributes,
            "<br/>".repeat(100001) to ConversionDetail.MarkupTags,
            "<p " + "x='y' ".repeat(65) + ">A</p>" to ConversionDetail.AttributesPerTag,
        )
        for ((body, expected) in cases) {
            val failure = assertThrows(ConversionFailure::class.java) {
                mobi("dense", body, variant = 0) {}
            }
            assertEquals(ConversionProblem.Limit, failure.problem)
            assertEquals(expected, failure.detail)
        }
    }

    @Test fun fallbackTextAndMathSurviveWithoutActiveAttributes() {
        val body = """<object data="https://host"><strong>Transcript</strong><script>bad()</script></object>
            <video src="file:///bad">Explanation</video><canvas>Diagram label</canvas>
            <math xmlns="$math" display="block" onclick="bad()"><mfrac><mi>x</mi><mn>2</mn></mfrac></math>
            <svg><circle r="3"/></svg>
            <h1>Next</h1><math alttext="a plus b"><apply><plus/></apply></math>"""
        mobi("math", body) { zip ->
            val chapter = zip.xml("chapter-1.xhtml")
            for (text in listOf("Transcript", "Explanation", "Diagram label")) {
                assertTrue(text in chapter.documentElement.textContent)
            }
            assertFalse("bad()" in chapter.documentElement.textContent)
            for (tag in listOf("object", "video", "canvas", "script")) assertTrue(chapter.elements(tag).isEmpty())
            val root = chapter.elements("math", math).single()
            assertFalse(root.hasAttribute("onclick"))
            assertEquals("block", root.getAttribute("display"))
            assertEquals("x2", chapter.elements("mfrac", math).single().textContent)
            assertEquals(setOf("mathml", "svg"), zip.item("chapter-1.xhtml").getAttribute("properties").split(" ").toSet())
            assertTrue("a plus b" in zip.xml("chapter-2.xhtml").documentElement.textContent)
            assertFalse(zip.item("chapter-2.xhtml").hasAttribute("properties"))
        }
        val lost = assertThrows(ConversionFailure::class.java) {
            mobi("unsupported", "<p>Heading</p><math><apply><plus/></apply></math>") {}
        }
        assertEquals(ConversionProblem.ContentLoss, lost.problem)
    }

    @Test fun splitRestoresValidatedFormattingWithoutDuplicatingAnchors() {
        val body = """<div id="start" lang="ar" dir="rtl" class="body" style="font-family:&quot;Arabic Face&quot;;color:red">
            <p>First</p><h1>Second</h1><p><a href="#start">Back</a></p></div>"""
        mobi("split", body) { zip ->
            val chapters = (1..2).map { zip.xml("chapter-$it.xhtml") }
            val containers = chapters.map { doc -> doc.elements("div").single { it.getAttribute("class") == "body" } }
            for (el in containers) {
                assertEquals("rtl", el.getAttribute("dir"))
                assertEquals("ar", el.getAttributeNS("http://www.w3.org/XML/1998/namespace", "lang"))
                assertEquals("font-family:\"Arabic Face\"", el.getAttribute("style"))
            }
            val id = containers.first().getAttribute("id")
            assertTrue(id.isNotEmpty())
            assertFalse(containers.last().hasAttribute("id"))
            assertEquals("chapter-1.xhtml#$id", chapters.last().elements("a").single().getAttribute("href"))
        }
    }
}
