package com.artemis.ebookreader.formats

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

class MobiConversionTest {
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun <T> withAsset(name: String, block: (File) -> T): T {
        assumeTrue("Stage tools/mobi-fixtures samples first", name in testAssets.list("").orEmpty())
        val source = File.createTempFile("mobi-src-", ".mobi", context.cacheDir)
        try {
            testAssets.open(name).use { input -> source.outputStream().use { input.copyTo(it) } }
            return block(source)
        } finally {
            source.delete()
        }
    }

    private fun convertAsset(name: String, block: (File, ZipFile) -> Unit) = withAsset(name) { source ->
        val output = File.createTempFile("mobi-out-", ".epub", context.cacheDir)
        try {
            val converter = BookFormats.identify(context, source) {}
            assertNotNull("Expected BookConverter for $name", converter)
            converter!!.convert(output, "0".repeat(64)) {}
            ZipFile(output).use { archive -> block(output, archive) }
        } finally {
            output.delete()
        }
    }

    @Test
    fun rejectsProtectedMobiWithProtectedProblem() = withAsset("sample-drm-v1.mobi") { source ->
        val output = File.createTempFile("mobi-out-", ".epub", context.cacheDir)
        try {
            val converter = checkNotNull(BookFormats.identify(context, source) {})
            val failure = assertThrows(ConversionFailure::class.java) {
                converter.convert(output, "0".repeat(64)) {}
            }
            assertEquals(ConversionProblem.Protected, failure.problem)
        } finally {
            output.delete()
        }
    }

    @Test
    fun standaloneKf8ConvertsToValidNormalizedEpub() = convertAsset("alice.azw3") { _, archive ->
        val first = archive.entries().nextElement()
        assertEquals("mimetype", first.name)
        assertEquals(ZipEntry.STORED, first.method)
        assertNotNull(archive.getEntry("book.opf"))
        assertNotNull(archive.getEntry("nav.xhtml"))
    }

    @Test
    fun hybridMobisConvertUsingLegacyRendition() {
        for (name in listOf("sample-ncx.mobi", "sample-unicode-huffdic.mobi", "sample-unicode-uncompressed.mobi")) {
            withAsset(name) { source ->
                assertEquals(1, extractMobi(context, source) {}.variant)
            }
            convertAsset(name) { _, archive ->
                val mimetype = archive.getEntry("mimetype")
                assertNotNull("Missing mimetype entry in $name", mimetype)
                assertEquals(ZipEntry.STORED, mimetype!!.method)
                val xhtmlEntries = archive.entries().asSequence().filter { it.name.endsWith(".xhtml") }.toList()
                assertTrue("Expected XHTML chapters for $name", xhtmlEntries.isNotEmpty())
                val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                for (entry in archive.entries().asSequence()) {
                    if (entry.name.substringAfterLast('.') in setOf("opf", "xml", "xhtml")) {
                        archive.getInputStream(entry).use { factory.newDocumentBuilder().parse(it) }
                    }
                }
            }
        }
    }

    @Test
    fun frankensteinAndPeterRabbitProduceValidNormalizedEpub() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        convertAsset("frankenstein.mobi") { _, archive ->
            assertValidEpubStructure(archive, factory)
            val opf = readEntry(archive, "book.opf")
            assertTrue(opf, "Frankenstein" in opf)
            val nav = readEntry(archive, "nav.xhtml")
            assertTrue(nav, "<ol>" in nav && "chapter-" in nav)
            val chapters = archive.entries().asSequence().filter { it.name.startsWith("chapter-") && it.name.endsWith(".xhtml") }.toList()
            assertTrue("Expected multiple chapters in Frankenstein", chapters.size > 5)
            val allText = chapters.joinToString("\n") { readEntry(archive, it.name) }
            assertTrue("Walton" in allText || "Frankenstein" in allText)
        }

        convertAsset("peter.mobi") { _, archive ->
            assertValidEpubStructure(archive, factory)
            val opf = readEntry(archive, "book.opf")
            assertTrue(opf, "Peter Rabbit" in opf)
            val images = archive.entries().asSequence().filter { it.name.startsWith("image-") }.toList()
            assertTrue("Expected >= 20 images in Peter Rabbit, got ${images.size}", images.size >= 20)
            val chapters = archive.entries().asSequence().filter { it.name.startsWith("chapter-") && it.name.endsWith(".xhtml") }.toList()
            assertTrue(chapters.isNotEmpty())
            val allText = chapters.joinToString("\n") { readEntry(archive, it.name) }
            assertTrue("Peter" in allText)
        }
    }

    @Test
    fun palmDocAndCp1252MobisConvertToValidEpub() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        for (name in listOf("sample-textread.mobi", "sample-cp1252.mobi")) {
            convertAsset(name) { _, archive ->
                assertValidEpubStructure(archive, factory)
                val chapters = archive.entries().asSequence().filter { it.name.startsWith("chapter-") && it.name.endsWith(".xhtml") }.toList()
                assertTrue("Expected chapters for $name", chapters.isNotEmpty())
                assertTrue(chapters.any { readEntry(archive, it.name).length > 100 })
            }
        }
    }

    private fun readEntry(archive: ZipFile, name: String): String =
        archive.getInputStream(archive.getEntry(name)).bufferedReader().use { it.readText() }

    private fun assertValidEpubStructure(archive: ZipFile, factory: DocumentBuilderFactory) {
        val mimetype = archive.getEntry("mimetype")
        assertNotNull("Missing mimetype entry", mimetype)
        assertEquals(ZipEntry.STORED, mimetype!!.method)
        assertEquals("application/epub+zip", readEntry(archive, "mimetype"))
        for (required in listOf("META-INF/container.xml", "book.opf", "nav.xhtml", "style.css")) {
            assertNotNull("Missing $required", archive.getEntry(required))
        }
        for (entry in archive.entries().asSequence()) {
            if (entry.name.substringAfterLast('.') in setOf("opf", "xml", "xhtml")) {
                archive.getInputStream(entry).use { factory.newDocumentBuilder().parse(it) }
            }
        }
    }
}
