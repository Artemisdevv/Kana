package com.artemis.ebookreader.formats

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

// No assumptions, staged assets, network, or external tools.
class MandatoryFormatTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val digest = "3".repeat(64)

    private fun files(block: (File, File) -> Unit) {
        val source = File.createTempFile("native", ".bin", context.cacheDir)
        val output = File.createTempFile("result", ".epub", context.cacheDir)
        try {
            block(source, output)
        } finally {
            source.delete()
            output.delete()
        }
    }

    private fun ZipFile.read(name: String) = getInputStream(requireNotNull(getEntry(name))).bufferedReader().use { it.readText() }

    @Test fun nativeMatrixAndRapidRebind() = files { source, output ->
        repeat(2) {
            for ((variant, bytes) in listOf(NativeFixtures.legacy(), NativeFixtures.hybrid(), NativeFixtures.kf8()).withIndex()) {
                source.writeBytes(bytes)
                assertTrue(MobiConverter.matches(source))
                val result = extractMobi(context, source) {}
                assertNotEquals(Process.myUid(), result.isolatedUid)
                assertEquals(variant, result.variant)
                if (variant == 2) {
                    assertTrue(result.parts.any { it.kind == "svg" && it.key == PartKey(CollectionId.Flow, 1) })
                    assertTrue(result.parts.any { it.kind == "png" && it.key == PartKey(CollectionId.Resource, 1) })
                }
                val converter = requireNotNull(BookFormats.identify(context, source) {})
                converter.convert(output, digest) {}
                assertEquals(if (variant == 2) "azw3" else "mobi", converter.extension)
                ZipFile(output).use { zip ->
                    val html = zip.read("chapter-1.xhtml")
                    assertTrue(html, (if (variant == 2) "Standalone rendition" else "Legacy rendition") in html)
                    assertFalse("Alternate rendition" in html)
                    if (variant == 2) {
                        assertTrue(html, "image-flow-1.svg" in html && "image-1.png" in html)
                        assertTrue("<circle" in zip.read("image-flow-1.svg"))
                        assertArrayEquals(NativeFixtures.png, zip.getInputStream(zip.getEntry("image-1.png")).use { it.readBytes() })
                    }
                }
            }
        }
    }

    @Test fun protectedTruncatedAndCancelledRequestsReleaseOwnership() = files { source, output ->
        for ((bytes, problem) in listOf(NativeFixtures.protectedBook() to ConversionProblem.Protected,
            NativeFixtures.legacy().copyOf(100) to ConversionProblem.Invalid)) {
            source.writeBytes(bytes)
            assertEquals(problem, assertThrows(ConversionFailure::class.java) { extractMobi(context, source) {} }.problem)
        }
        source.writeBytes(NativeFixtures.legacy(12000))
        var callbacks = 0
        assertThrows(CancellationException::class.java) {
            MobiConverter(context, source).convert(output, digest) {
                if (++callbacks == 12) throw CancellationException()
            }
        }
        assertTrue(File(context.cacheDir, "kana-parts").list().orEmpty().isEmpty())
        source.writeBytes(NativeFixtures.legacy())
        MobiConverter(context, source).convert(output, digest) {}
        ZipFile(output).use { assertTrue("Legacy rendition" in it.read("chapter-1.xhtml")) }
    }

    @Test fun stagedReplayAndProtocolLimits() = files { _, output ->
        fun packet(type: String, length: Int, count: Int = 1): DataInputStream {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { wire ->
                wire.writeInt(Process.myUid() + 1)
                repeat(count) {
                    wire.writeUTF(type)
                    wire.writeInt(1)
                    wire.writeInt(length)
                    if (length == 1) wire.writeByte(66)
                }
                wire.writeUTF("")
                wire.writeInt(2)
                wire.writeInt(0)
            }
            return DataInputStream(bytes.toByteArray().inputStream())
        }
        PartStore(context) {}.use { store ->
            assertEquals(ConversionProblem.Limit, assertThrows(ConversionFailure::class.java) {
                readExtraction(packet("r:png", 8388609), store)
            }.problem)
            for (type in listOf("x:png", "png", "m:png", "r:png")) {
                assertEquals(ConversionProblem.Invalid, assertThrows(ConversionFailure::class.java) {
                    readExtraction(packet(type, 1, 2), store)
                }.problem)
            }
        }
        val documents = 100
        val loads = IntArray(documents)
        val parts = (0 until documents).map { i ->
            val html = """<html><body><p id="p">Part $i</p><a href="part00099.html#p">Last</a>""" +
                "<p>Repeated text</p>".repeat(200) + """<img src="resource00001.png"/></body></html>"""
            MobiPart("html", i, html.length, CollectionId.Markup) {
                loads[i]++
                html.toByteArray()
            }
        } + MobiPart("png", 1, NativeFixtures.png)
        val data = MobiData(emptyMap(), parts, 2, 1, 0)
        EpubPackage(output).use { normalizeKf8(data, it, digest) {} }
        assertTrue(loads.all { it == 2 })
        ZipFile(output).use { zip ->
            assertTrue("chapter-100.xhtml#a" in zip.read("chapter-1.xhtml"))
            assertTrue("Part 99" in zip.read("chapter-100.xhtml"))
            assertEquals(1, zip.entries().asSequence().count { it.name == "image-1.png" })
        }
        val dense = MobiPart("html", 0, "<p>x</p>".repeat(50001).toByteArray())
        assertEquals(ConversionProblem.Limit, assertThrows(ConversionFailure::class.java) {
            EpubPackage(output).use { normalizeKf8(MobiData(emptyMap(), listOf(dense), 2, 1, 0), it, digest) {} }
        }.problem)
        assertThrows(CancellationException::class.java) {
            EpubPackage(output).use { normalizeKf8(data, it, digest) {
                if (loads[0] >= 4) throw CancellationException()
            } }
        }
    }

    @Test fun flowAndResourceReferencesRemainDistinctInCssAndSvg() = files { _, output ->
        val body = """<html><head><link rel="stylesheet" href="flow00000.css"/></head><body><p class="plate">Overlap</p><svg viewBox="0 0 10 10">
            <image href="flow00001.png" width="1" height="1"/>
            <image href="resource00001.png" width="1" height="1"/></svg></body></html>"""
        val css = """.plate {background-image:url(flow00001.png)}
            .other {background-image:url(resource00001.png)}
            @font-face {font-family:Flow;src:url(flow00002.ttf)}
            @font-face {font-family:Resource;src:url(resource00002.ttf)}"""
        val parts = listOf(
            MobiPart("html", 0, body.toByteArray()), MobiPart("css", 0, css.toByteArray()),
            MobiPart("css", 0, ".wrong {text-align:right}".toByteArray(), CollectionId.Resource),
            MobiPart("png", 1, NativeFixtures.png), MobiPart("png", 1, NativeFixtures.png, CollectionId.Flow),
            MobiPart("ttf", 2, byteArrayOf(1)), MobiPart("ttf", 2, byteArrayOf(2), CollectionId.Flow),
        )
        EpubPackage(output).use { normalizeKf8(MobiData(emptyMap(), parts, 2, 1, 0), it, digest) {} }
        ZipFile(output).use { zip ->
            val html = zip.read("chapter-1.xhtml")
            val style = zip.read("style.css")
            assertFalse(".wrong" in style)
            for (name in listOf("image-flow-1.png", "image-1.png")) {
                assertTrue(name in html && name in style)
                assertNotNull(zip.getEntry(name))
            }
            for ((index, name) in listOf("font-2.ttf", "font-flow-2.ttf").withIndex()) {
                assertTrue(name in style)
                assertEquals(index + 1, zip.getInputStream(zip.getEntry(name)).use { it.read() })
            }
        }
    }

    @Test fun archiveAndFormatPrecedence() = files { file, _ ->
        fun identify(bytes: ByteArray): BookConverter? {
            file.writeBytes(bytes)
            return BookFormats.identify(context, file) {}
        }
        fun archive(name: String, text: String): ByteArray {
            val bytes = ByteArrayOutputStream()
            ZipOutputStream(bytes).use {
                it.putNextEntry(ZipEntry(name))
                it.write(text.toByteArray())
                it.closeEntry()
            }
            return bytes.toByteArray()
        }
        val collision = ByteArray(160).apply { "BOOKMOBI".toByteArray().copyInto(this, 60) }
        assertNull(identify(collision.copyOf().apply { "%PDF-1.7".toByteArray().copyInto(this) }))
        assertEquals(ConversionProblem.Invalid, assertThrows(ConversionFailure::class.java) { identify(collision) }.problem)
        assertNull(identify("""<?xml version="1.0"?><other>FictionBook</other>""".toByteArray()))
        assertTrue(identify("<!--intro--><FictionBook/>".toByteArray()) is Fb2Converter)
        assertEquals(ConversionProblem.Unsafe, assertThrows(ConversionFailure::class.java) {
            identify("<!DOCTYPE FictionBook><FictionBook/>".toByteArray())
        }.problem)
        assertNull(identify(archive("META-INF/container.xml", "<container/>")))
        val good = archive("novel.fb2", "<FictionBook/>")
        assertEquals("fb2.zip", identify(good)?.extension)
        assertEquals(ConversionProblem.Unsafe, assertThrows(ConversionFailure::class.java) {
            identify(archive("../novel.fb2", "<FictionBook/>"))
        }.problem)
        val directory = ByteBuffer.wrap(good).order(ByteOrder.LITTLE_ENDIAN).getInt(good.size - 6)
        val encrypted = good.copyOf()
        encrypted[directory + 8] = 1
        assertEquals(ConversionProblem.Protected, assertThrows(ConversionFailure::class.java) { identify(encrypted) }.problem)
        val bogusCount = good.copyOf()
        ByteBuffer.wrap(bogusCount).order(ByteOrder.LITTLE_ENDIAN).putShort(good.size - 14, 12000).putShort(good.size - 12, 12000)
        assertEquals(ConversionProblem.Limit, assertThrows(ConversionFailure::class.java) { identify(bogusCount) }.problem)
        val bad = good.copyOf()
        ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(bad.size - 10, 17 * 1024 * 1024)
        assertEquals(ConversionProblem.Limit, assertThrows(ConversionFailure::class.java) { identify(bad) }.problem)
        assertThrows(ConversionFailure::class.java) { identify(good.copyOf(good.size - 4)) }
        val end = good.size - 22
        val classic = ByteBuffer.wrap(good).order(ByteOrder.LITTLE_ENDIAN)
        val zip64 = ByteBuffer.allocate(good.size + 76).order(ByteOrder.LITTLE_ENDIAN)
            .put(good, 0, end).putInt(0x06064b50).putLong(44).putShort(45).putShort(45).putLong(0)
            .putLong(1).putLong(1).putLong(classic.getInt(end + 12).toLong()).putLong(classic.getInt(end + 16).toLong())
            .putInt(0x07064b50).putInt(0).putLong(end.toLong()).putInt(1)
            .putInt(0x06054b50).putInt(0).putInt(-1).putLong(-1).putShort(0).array()
        file.writeBytes(zip64)
        assertEquals(1, preflight(file) {})
    }
}
