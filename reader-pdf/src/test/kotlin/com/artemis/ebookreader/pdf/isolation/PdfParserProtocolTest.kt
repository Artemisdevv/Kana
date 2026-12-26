package com.artemis.ebookreader.pdf.isolation

import com.artemis.ebookreader.pdf.*
import java.io.*
import org.junit.Assert.*
import org.junit.Test

class PdfParserProtocolTest {
    private fun frame(vararg words: Int): DataInputStream {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out -> words.forEach(out::writeInt) }
        return DataInputStream(bytes.toByteArray().inputStream())
    }

    private fun invalid(block: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { block() }
    }

    @Test fun slotRequiresOfferAndBoundedFrame() {
        assertFalse(Wire.shared(0, false, 4))
        assertFalse(Wire.shared(0, true, Wire.SLOT_BYTES + 4))
        assertTrue(Wire.shared(1, true, Wire.SLOT_BYTES))
        invalid { Wire.shared(1, false, 4) }
        invalid { Wire.shared(1, true, Wire.SLOT_BYTES + 4) }
        invalid { Wire.shared(2, true, 4) }
    }

    @Test fun versionOperationStatusAndGeneration() {
        val good = intArrayOf(Wire.VERSION, Wire.PAGE, 0, 9, Wire.OK)
        assertEquals(0, Wire.header(frame(*good), Wire.PAGE, 9L))
        for (i in good.indices) {
            val bad = good.clone()
            bad[i] = 99
            invalid { Wire.header(frame(*bad), Wire.PAGE, 9L) }
        }
    }

    @Test fun incompleteInspectionAndTrailingDataCannotSucceed() {
        Wire.finish(frame(Wire.END))
        assertThrows(EOFException::class.java) { Wire.finish(frame()) }
        invalid { Wire.finish(frame(Wire.END, 0)) }
        invalid { Wire.finish(frame(0)) }
    }

    @Test fun hostileGeometry() {
        invalid { Wire.count(-1) }
        invalid { Wire.count(Int.MAX_VALUE) }
        invalid { Wire.size(Float.NaN, 612f) }
        invalid { Wire.size(1f, Float.POSITIVE_INFINITY) }
        invalid { Wire.size(-2f, 1f) }
        assertEquals(1001, Wire.count(1001))
    }

    @Test fun pixelsAndTileOverflow() {
        assertEquals(4 * 512 * 512, Wire.bytes(512, 512))
        invalid { Wire.bytes(Int.MAX_VALUE, Int.MAX_VALUE) }
        invalid { Wire.bytes(0, 10) }
        invalid { Wire.bytes(8192, 8192) }
        invalid { Wire.tile(512, Int.MAX_VALUE, 0, 1, 1) }
        invalid { Wire.tile(512, 0, Int.MAX_VALUE, 1, 1) }
        invalid { Wire.tile(512, 256, 0, 257, 1) }
    }

    @Test fun pageDimensionsAreBoundToTheRequestedGeometry() {
        val size = Wire.size(612f, 792f)
        val height = size.heightAt(306)
        assertEquals(396, height)
        for (h in 395..397) Wire.pixelHeader(frame(306, h, 306 * h * 4), 306, height, 1)
        invalid { Wire.pixelHeader(frame(306, 398, 306 * 398 * 4), 306, height, 1) }
        invalid { Wire.pixelHeader(frame(306, 32768, 306 * 32768 * 4), 306, height, 1) }
        invalid { Wire.pixelHeader(frame(307, 396, 307 * 396 * 4), 306, height, 1) }
        invalid { Wire.pixelHeader(frame(306, 397, 306 * 397 * 4), 306, height) }
        assertEquals(396 to 512, size.thumbnail())
        invalid { Wire.size(1f, 1024f).heightAt(Int.MAX_VALUE) }
        val narrow = Wire.size(1f, 1024f)
        assertEquals(0x00ffffff, narrow.layoutHeight(Int.MAX_VALUE))
        val width = narrow.fitWidth(1080, 8 * 1024 * 1024)
        assertTrue(Wire.bytes(width, narrow.heightAt(width)) <= 8 * 1024 * 1024)
    }

    @Test fun malformedPixelStream() {
        invalid { Wire.pixelHeader(frame(2, 2, 15), 2, 2) }
        invalid { Wire.pixelHeader(frame(2, 2, 16), 2, 3) }
        invalid { Wire.pixelHeader(frame(2, 2, 16), 0, 0) }
        val input = frame(2, 2, 16, 1)
        Wire.pixelHeader(input, 2, 2)
        assertThrows(EOFException::class.java) { input.readFully(ByteArray(16)) }
    }

    @Test fun metadataIsBounded() {
        invalid { Wire.string(frame(16385)) }
        invalid { Wire.string(frame(-2)) }
        assertNull(Wire.string(frame(-1)))
        assertThrows(EOFException::class.java) { Wire.string(frame(2)) }
    }

    @Test fun searchLimits() {
        Wire.matches(25000, 20000)
        invalid { Wire.matches(1, 2) }
        invalid { Wire.matches(30000, 20001) }
        invalid { Wire.rectangles(39999, 2) }
        invalid { Wire.rectangles(4, Int.MAX_VALUE) }
        invalid { Wire.coordinate(Float.NaN) }
    }

    @Test fun readOnlyRegularFilesOnly() {
        Wire.checkDescriptor(2048, 3, 0, true)
        invalid { Wire.checkDescriptor(1, 3, 0, true) }
        invalid { Wire.checkDescriptor(2, 3, 0, true) }
        invalid { Wire.checkDescriptor(0, 3, 0, false) }
    }

    @Test fun failedConnectionAndLateObservation() {
        val lifetime = Lifetime()
        lifetime.end(true)
        var calls = 0
        lifetime.watch { calls++ }
        assertEquals(1, calls)
        assertTrue(lifetime.stopped())
    }

    @Test fun closeIsIdempotentAndSessionsIndependent() {
        val first = Lifetime()
        val other = Lifetime()
        var deaths = 0
        first.watch { fail() }
        other.watch { deaths++ }
        first.end(false)
        first.end(true)
        assertFalse(other.stopped())
        other.end(true)
        other.end(true)
        assertEquals(1, deaths)
    }

    @Test fun cancelledOrStalledProducerAndConsumer() {
        assertEquals(100, Wire.pollTime(120, false))
        assertEquals(2, Wire.pollTime(2, false))
        assertThrows(ParserLost::class.java) { Wire.pollTime(0, false) }
        assertThrows(ParserLost::class.java) { Wire.pollTime(10, true) }
    }

    @Test fun importAndRestoreCannotConsumePartialInspection() {
        for (step in 0..2) {
            var closes = 0
            val session = object : PdfInspection {
                override val pageCount get() = if (step == 0) throw ParserLost() else 1
                override fun metadata(count: Int, language: String?): PdfImportMetadata {
                    if (step == 1) throw ParserLost()
                    return PdfImportMetadata("title", null, count, language)
                }
                override fun firstPageThumbnail(): android.graphics.Bitmap = throw ParserLost()
                override fun close() { closes++ }
            }
            assertThrows(ParserLost::class.java) { inspectSession(session, { null }) { fail() } }
            assertEquals(1, closes)
        }
    }

    @Test fun noAppUidEngineFallback() {
        val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        assertEquals(setOf("NativePdfSession.kt", "PdfParsingService.kt"),
            sources.filter { "io.legere.pdfiumandroid" in it.readText() }.map { it.name }.toSet())
        assertEquals("PdfParsingService.kt", sources.single { ".newDocument(" in it.readText() }.name)
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue("android:isolatedProcess=\"true\"" in manifest)
        assertTrue("android:exported=\"false\"" in manifest)
    }
}
