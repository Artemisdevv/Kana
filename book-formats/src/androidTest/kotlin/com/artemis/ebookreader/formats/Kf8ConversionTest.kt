package com.artemis.ebookreader.formats

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class Kf8ConversionTest {
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun <T> withAsset(name: String, block: (File) -> T): T {
        assumeTrue("Stage tools/mobi-fixtures samples first", name in testAssets.list("").orEmpty())
        val source = File.createTempFile("kf8-src-", ".azw3", context.cacheDir)
        try {
            testAssets.open(name).use { input -> source.outputStream().use { input.copyTo(it) } }
            return block(source)
        } finally {
            source.delete()
        }
    }

    private fun readEntry(archive: ZipFile, name: String): String =
        archive.getInputStream(archive.getEntry(name)).bufferedReader().use { it.readText() }

    private fun assertValidEpub(archive: ZipFile) {
        val first = archive.entries().nextElement()
        assertEquals("mimetype", first.name)
        assertEquals(ZipEntry.STORED, first.method)
        assertEquals("application/epub+zip", readEntry(archive, "mimetype"))
        for (required in listOf("META-INF/container.xml", "book.opf", "nav.xhtml", "style.css")) {
            assertNotNull("Missing $required", archive.getEntry(required))
        }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        for (entry in archive.entries().asSequence()) {
            if (entry.name.substringAfterLast('.') in setOf("opf", "xml", "xhtml")) {
                archive.getInputStream(entry).use { factory.newDocumentBuilder().parse(it) }
            }
        }
    }

    @Test
    fun aliceAzw3ConvertsToValidNormalizedEpub() = withAsset("alice.azw3") { source ->
        val output = File.createTempFile("kf8-out-", ".epub", context.cacheDir)
        try {
            MobiConverter.convertKf8(context, source, output, "1".repeat(64)) {}
            ZipFile(output).use { archive ->
                assertValidEpub(archive)
                val opf = readEntry(archive, "book.opf")
                assertTrue(opf, "Alice" in opf)
                val nav = readEntry(archive, "nav.xhtml")
                assertTrue(nav, "<ol>" in nav && "chapter-" in nav)
                val chapters = archive.entries().asSequence()
                    .filter { it.name.startsWith("chapter-") && it.name.endsWith(".xhtml") }
                    .toList()
                assertTrue("Expected multiple chapters in Alice AZW3", chapters.size > 3)
                val images = archive.entries().asSequence().filter { it.name.startsWith("image-") }.toList()
                assertTrue("Expected preserved images in Alice AZW3", images.isNotEmpty())
                val text = chapters.joinToString("\n") { readEntry(archive, it.name) }
                assertTrue("Alice" in text && "Rabbit" in text)
            }
        } finally {
            output.delete()
        }
    }

    @Test
    fun productionMobiConverterConvertsStandaloneKf8() = withAsset("alice.azw3") { source ->
        val output = File.createTempFile("kf8-prod-", ".epub", context.cacheDir)
        try {
            val converter = checkNotNull(BookFormats.identify(context, source) {})
            converter.convert(output, "2".repeat(64)) {}
            assertEquals("azw3", converter.extension)
            ZipFile(output).use { archive ->
                assertValidEpub(archive)
                assertTrue("Alice" in readEntry(archive, "book.opf"))
            }
        } finally {
            output.delete()
        }
    }

    @Test
    fun convertKf8RejectsProtectedAndLegacyInputs() {
        withAsset("sample-drm-v1.mobi") { source ->
            val output = File.createTempFile("kf8-drm-", ".epub", context.cacheDir)
            try {
                val failure = assertThrows(ConversionFailure::class.java) {
                    MobiConverter.convertKf8(context, source, output, "3".repeat(64)) {}
                }
                assertEquals(ConversionProblem.Protected, failure.problem)
            } finally {
                output.delete()
            }
        }
        withAsset("frankenstein.mobi") { source ->
            val output = File.createTempFile("kf8-leg-", ".epub", context.cacheDir)
            try {
                val failure = assertThrows(ConversionFailure::class.java) {
                    MobiConverter.convertKf8(context, source, output, "4".repeat(64)) {}
                }
                assertEquals(ConversionProblem.UnsupportedMobi, failure.problem)
            } finally {
                output.delete()
            }
        }
    }

    @Test
    fun normalizeKf8PreservesSvgImagesFontsAidLinksAndFootnotes() {
        val png = Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
            Base64.DEFAULT,
        )
        val fakeTtf = byteArrayOf(0, 1, 0, 0, 0, 1, 0, 0)
        val part0 = """<html><body>
            <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink">
            <image xlink:href="resource00000.png"/></svg>
            <h1 id="h1">Chapter One</h1>
            <p class="body">Text with <a aid="ref1" href="part00001.html#fn1">note</a></p>
            <svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="4" fill="black"/></svg>
            <svg viewBox="0 0 10 10"><script>alert(9)</script><rect x="0" y="0" width="5" height="5"/></svg>
            <script>alert(1)</script><a href="javascript:alert(2)">bad</a>
            </body></html>""".toByteArray()
        val part1 = """<html><body>
            <h1 id="h2">Notes</h1>
            <aside id="fn1"><p class="ornament">Footnote <a href="part00000.html#ref1">back</a></p></aside>
            </body></html>""".toByteArray()
        val ncx = """<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/">
            <navMap>
            <navPoint id="n1"><navLabel><text>Chapter One</text></navLabel><content src="part00000.html#h1"/></navPoint>
            <navPoint id="n2"><navLabel><text>Notes</text></navLabel><content src="part00001.html#h2"/></navPoint>
            </navMap></ncx>""".toByteArray()
        val css = """
            @font-face { font-family: "TestSerif"; src: url(resource00001.ttf); font-weight: normal; font-style: italic; }
            .body { font-family: "TestSerif"; text-align: justify; background: url(https://invalid.example/bg.png); }
            .ornament { background-image: url(resource00002.png); }
        """.toByteArray()

        val data = MobiData(
            metadata = mapOf("title" to listOf("KF8 Sample"), "author" to listOf("Ada"), "cover" to listOf("0")),
            parts = listOf(
                MobiPart("html", 0, part0),
                MobiPart("html", 1, part1),
                MobiPart("ncx", 3, ncx),
                MobiPart("css", 0, css),
                MobiPart("png", 0, png),
                MobiPart("ttf", 1, fakeTtf),
                MobiPart("png", 2, png),
            ),
            variant = 2,
            isolatedUid = 10001,
            peakKiB = 1024,
        )

        val output = File.createTempFile("kf8-syn-", ".epub", context.cacheDir)
        try {
            EpubPackage(output).use { normalizeKf8(data, it, "5".repeat(64)) {} }
            ZipFile(output).use { archive ->
                assertValidEpub(archive)
                assertNotNull(archive.getEntry("image-0.png"))
                assertNotNull(archive.getEntry("font-1.ttf"))
                assertNotNull(archive.getEntry("image-2.png"))
                val opf = readEntry(archive, "book.opf")
                assertTrue(opf, "cover-image" in opf && "font-1.ttf" in opf && "font/ttf" in opf)
                val style = readEntry(archive, "style.css")
                assertTrue(style, """@font-face{font-family:"TestSerif";src:url("font-1.ttf");font-weight:normal;font-style:italic}""" in style)
                assertTrue(style, """font-family:"TestSerif"""" in style && "text-align:justify" in style)
                assertTrue(style, """.ornament{background-image:url("image-2.png")}""" in style)
                assertFalse("https://invalid.example" in style)
                val ch1 = readEntry(archive, "chapter-1.xhtml")
                val ch2 = readEntry(archive, "chapter-2.xhtml")
                val ch3 = readEntry(archive, "chapter-3.xhtml")
                assertTrue(ch1, """<img src="image-0.png"""" in ch1)
                assertTrue(ch2, "chapter-3.xhtml#" in ch2)
                assertTrue(ch2, "<svg" in ch2 && "<circle" in ch2)
                assertFalse("<rect" in ch2)
                assertTrue(ch3, "<aside" in ch3 && "chapter-2.xhtml#" in ch3)
                assertFalse("<script" in ch1 || "<script" in ch2 || "javascript:" in ch2)
                val opf2 = readEntry(archive, "book.opf")
                // Chapter-2.xhtml contains inline SVG circle → properties="svg" in manifest
                assertTrue(opf2, """href="chapter-2.xhtml" media-type="application/xhtml+xml" properties="svg"/>""" in opf2)
                // Chapter-1.xhtml has only external SVG reference → no properties="svg"
                assertTrue(opf2, """href="chapter-1.xhtml" media-type="application/xhtml+xml"/>""" in opf2)
                assertFalse(opf2, """href="chapter-1.xhtml" media-type="application/xhtml+xml" properties="svg"/>""" in opf2)
                // Chapter-3.xhtml has no SVG → no properties="svg"
                assertTrue(opf2, """href="chapter-3.xhtml" media-type="application/xhtml+xml"/>""" in opf2)
                assertFalse(opf2, """href="chapter-3.xhtml" media-type="application/xhtml+xml" properties="svg"/>""" in opf2)
            }
        } finally {
            output.delete()
        }
    }

    @Test
    fun epubPackageMarksInlineSvgChaptersInManifest() {
        val output = File.createTempFile("svg-test-", ".epub", context.cacheDir)
        try {
            EpubPackage(output).use { epub ->
                epub.start()
                epub.chapter("chapter-1.xhtml", "With Inline SVG", "en")
                epub.write("""<svg xmlns="http://www.w3.org/2000/svg"><circle cx="5" cy="5" r="4"/></svg>""")
                epub.endChapter()
                epub.markInlineSvgXhtml("chapter-1.xhtml")

                epub.chapter("chapter-2.xhtml", "External SVG Ref Only", "en")
                epub.write("""<img src="image-0.svg" alt=""/>""")
                epub.endChapter()

                epub.chapter("chapter-3.xhtml", "No SVG", "en")
                epub.write("<p>Plain text</p>")
                epub.endChapter()

                val cover = Resource("image-0.png", "image/png")
                epub.image(cover, byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte()))
                epub.finish(
                    Metadata().apply { title = "SVG Test"; language = "en" },
                    listOf(
                        Heading("chapter-1.xhtml", "With Inline SVG"),
                        Heading("chapter-2.xhtml", "External SVG Ref Only"),
                        Heading("chapter-3.xhtml", "No SVG"),
                    ),
                    cover,
                    "p{}",
                    "digest",
                )
            }
            ZipFile(output).use { archive ->
                val opf = readEntry(archive, "book.opf")
                // Inline SVG chapter declares properties="svg"
                assertTrue(opf, """href="chapter-1.xhtml" media-type="application/xhtml+xml" properties="svg"/>""" in opf)
                // External SVG image reference does NOT declare properties="svg"
                assertTrue(opf, """href="chapter-2.xhtml" media-type="application/xhtml+xml"/>""" in opf)
                assertFalse(opf, """href="chapter-2.xhtml" media-type="application/xhtml+xml" properties="svg"/>""" in opf)
                // No SVG chapter does not declare properties="svg"
                assertTrue(opf, """href="chapter-3.xhtml" media-type="application/xhtml+xml"/>""" in opf)
                assertFalse(opf, """href="chapter-3.xhtml" media-type="application/xhtml+xml" properties="svg"/>""" in opf)
                // Cover image keeps cover-image property
                assertTrue(opf, """href="image-0.png" media-type="image/png" properties="cover-image"/>""" in opf)
            }
        } finally {
            output.delete()
        }
    }
}
