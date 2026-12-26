package com.artemis.ebookreader.pdf.isolation

import android.graphics.Bitmap
import android.graphics.Color
import android.os.*
import androidx.test.platform.app.InstrumentationRegistry
import java.io.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PdfPixelSlotTest {
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Test fun packedPixelsAreSnapshotsAndFallbackMatches() {
        assumeTrue(Build.VERSION.SDK_INT >= 27)
        val input = Bitmap.createBitmap(257, 127, Bitmap.Config.ARGB_8888)
        for (x in 0 until input.width) for (y in 0 until input.height) {
            input.setPixel(x, y, Color.argb((x+y)%256, x%256, y, 131))
        }
        HostPixels.initialize(runner.targetContext)
        requireNotNull(PdfPixelSlot.create()).use { client ->
            val parcel = Parcel.obtain()
            try {
                client.send(parcel)
                parcel.setDataPosition(0)
                PdfPixelSlot.receive(parcel).use { parser ->
                    fun roundTrip(shared: Boolean): Bitmap {
                        val stream = ByteArrayOutputStream()
                        DataOutputStream(stream).use {
                            it.pixels(input.copy(Bitmap.Config.ARGB_8888, true), if (shared) parser else null)
                        }
                        assertEquals(shared, stream.size() == 16)
                        return DataInputStream(stream.toByteArray().inputStream()).pixels(257, 127, client)
                    }
                    val first = roundTrip(true)
                    val copied = roundTrip(false)
                    assertTrue(input.sameAs(first))
                    // getPixels/setPixels on the fallback may round premultiplied channels.
                    for (x in 0 until 257) for (y in 0 until 127) {
                        assertEquals(first.getPixel(x, y), copied.getPixel(x, y))
                    }
                    input.eraseColor(Color.MAGENTA)
                    val second = roundTrip(true)
                    assertTrue(input.sameAs(second))
                    assertFalse(first.sameAs(second))
                    listOf(first, second, copied).forEach { it.recycle() }
                }
            } finally { parcel.recycle(); input.recycle() }
        }
    }

    // Force the protocol's pipe mode on this device without changing production settings.
    private fun legacyTile(file: File): Bitmap {
        val connection = PdfParserConnection(runner.targetContext, CancellationSignal())
        try {
            connection.connect()
            fun <T> send(op: Int, seq: Long, args: IntArray, read: DataInputStream.() -> T): T {
                val ends = ParcelFileDescriptor.createPipe()
                return ends[0].use { reader ->
                    ends[1].use { writer ->
                        connection.send(op) {
                            writeLong(seq)
                            args.forEach(::writeInt)
                            writeString(null)
                            writeFileDescriptor(writer.fileDescriptor)
                            if (op == Wire.OPEN) {
                                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                                    writeFileDescriptor(it.fileDescriptor)
                                }
                            } else writeInt(0)
                        }
                    }
                    val input = Pipe(reader, false) { connection.stopped }.input()
                    check(Wire.header(input, op, seq) == Wire.OK)
                    read(input).also { Wire.finish(input) }
                }
            }
            send(Wire.OPEN, 1, IntArray(6)) {
                check(readInt() != android.os.Process.myUid())
                check(readInt() == 2)
            }
            return send(Wire.TILE, 2, intArrayOf(0, 1536, 24, 19, 513, 512)) { pixels(513, 512) }
        } finally { connection.close() }
    }

    @Test fun concurrentDocumentsKeepIndependentPixelsAndCancellation() {
        val pool = Executors.newFixedThreadPool(2)
        val context = runner.targetContext
        fun fixture(name: String) = File.createTempFile("pixel", ".pdf", context.cacheDir).also { file ->
            runner.context.assets.open(name).use { source -> file.outputStream().use(source::copyTo) }
        }
        val text = fixture("text.pdf")
        val scan = fixture("scan-like-image.pdf")
        fun open(file: File, signal: CancellationSignal) = RemotePdfSession.open(context,
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), signal)
        val cancellation = CancellationSignal()
        try {
            open(text, cancellation).use { a ->
                open(scan, CancellationSignal()).use { b ->
                    assertNotEquals(a.parserUid, b.parserUid)
                    val left = a.renderPage(0, 513)
                    val right = b.renderPage(0, 513)
                    assertFalse(left.sameAs(right))
                    val tasks = listOf(a to left, b to right).map { (doc, expected) ->
                        pool.submit {
                            repeat(8) {
                                val tile = doc.renderPageTile(0, 1024, 0, 0, 257, 127)
                                tile.recycle()
                                val next = doc.renderPage(0, 513)
                                assertTrue(expected.sameAs(next))
                                next.recycle()
                            }
                        }
                    }
                    tasks.forEach { it.get(30, TimeUnit.SECONDS) }
                    // A full frame over 8 MiB uses the legacy bounded pipe.
                    val full = a.renderPage(0, 1536)
                    assertTrue(full.byteCount > Wire.SLOT_BYTES)
                    val tile = a.renderPageTile(0, 1536, 24, 19, 513, 512)
                    val cropped = Bitmap.createBitmap(full, 24, 19, 513, 512)
                    val legacy = legacyTile(text)
                    // A clipped native render may rasterize edge glyphs differently from a crop.
                    // Require exact agreement with the original transport at the same geometry.
                    assertTrue("tile bytes differ between transports", legacy.sameAs(tile))
                    fun differences(bitmap: Bitmap): Int {
                        val pixels = IntArray(513 * 512)
                        val reference = IntArray(pixels.size)
                        bitmap.getPixels(pixels, 0, 513, 0, 0, 513, 512)
                        cropped.getPixels(reference, 0, 513, 0, 0, 513, 512)
                        return pixels.indices.count { pixels[it] != reference[it] }
                    }
                    val delta = differences(tile)
                    android.util.Log.i("KanaIsolation", "cropDelta=$delta legacyDelta=${differences(legacy)}")
                    assertTrue("Unexpected tile geometry", delta <= 3)
                    legacy.recycle()
                    cancellation.cancel()
                    // Index validation reads pageCount first and rejects a stopped
                    // session locally. Bulk geometry reaches the IPC lifetime check.
                    assertThrows(IllegalStateException::class.java) { a.renderPage(0, 513) }
                    assertThrows(ParserLost::class.java) { a.pageSizes() }
                    val retained = b.renderPage(0, 513)
                    assertTrue(right.sameAs(retained))
                    listOf(full, tile, cropped, retained, left, right).forEach { it.recycle() }
                }
            }
        } finally {
            pool.shutdownNow()
            text.delete()
            scan.delete()
        }
    }
}
