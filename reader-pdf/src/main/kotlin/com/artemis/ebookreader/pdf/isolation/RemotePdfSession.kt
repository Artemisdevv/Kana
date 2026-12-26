package com.artemis.ebookreader.pdf.isolation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import com.artemis.ebookreader.pdf.*
import java.io.DataInputStream
import java.io.IOException

internal class RemotePdfSession private constructor(private val connection: PdfParserConnection) : PdfDocumentSession, PdfInspection {
    // Requests are serialized. Close can race a blocked request, so the
    // active request takes ownership until its bitmap copy and EOF check finish.
    private val idleSlot = java.util.concurrent.atomic.AtomicReference<PdfPixelSlot?>()

    private var sequence = 0L
    private var count = 0
    private var geometry: List<PdfPageSize>? = null
    private val sizes = mutableMapOf<Int, PdfPageSize>()
    override val pageCount get() = count.also { check(!connection.stopped) }
    internal var parserUid = -1
        private set

    fun watch(action: () -> Unit) {
        connection.lifetime.watch {
            idleSlot.getAndSet(null)?.close()
            action()
        }
    }

    companion object {
        fun open(
            context: Context, descriptor: ParcelFileDescriptor, signal: CancellationSignal,
            onTimeout: () -> Unit = {},
        ): RemotePdfSession =
            descriptor.use { source ->
                source.verifyDocument()
                val connection = PdfParserConnection(context.applicationContext, signal, onTimeout)
                val session = RemotePdfSession(connection)
                try {
                    connection.connect()
                    session.request(Wire.OPEN, source = source) {
                        session.parserUid = readInt()
                        require(session.parserUid > 0 && session.parserUid != Process.myUid())
                        session.count = Wire.count(readInt())
                    }
                    session
                } catch (failure: Throwable) {
                    connection.close()
                    throw failure
                }
            }
    }

    @Synchronized
    private fun <T> request(
        op: Int, vararg args: Int, query: String? = null, source: ParcelFileDescriptor? = null,
        offer: PdfPixelSlot? = null, decode: DataInputStream.() -> T,
    ): T {
        try {
            return connection.deadline { exchange(op, args, query, source, offer, decode) }
        } catch (failure: Throwable) {
            connection.fail()
            if (failure is PasswordRequiredPdf || failure !is Exception) throw failure
            throw ParserLost().apply { initCause(failure) }
        }
    }

    private fun <T> exchange(
        op: Int, args: IntArray, query: String?, source: ParcelFileDescriptor?,
        offer: PdfPixelSlot?, decode: DataInputStream.() -> T,
    ): T {
        val id = ++sequence
        val ends = ParcelFileDescriptor.createPipe()
        ends[0].use { reader ->
            ends[1].use { writer ->
                connection.send(op) {
                    writeLong(id)
                    repeat(6) { writeInt(args.getOrNull(it) ?: 0) }
                    writeString(query)
                    writeFileDescriptor(writer.fileDescriptor)
                    if (op == Wire.PAGE || op == Wire.TILE) {
                        writeInt(if (offer == null) 0 else 1)
                        offer?.send(this)
                    }
                    if (source != null) writeFileDescriptor(source.fileDescriptor)
                }
            }
            val input = Pipe(reader, false) { connection.stopped }.input()
            val status = Wire.header(input, op, id)
            if (status != Wire.OK) {
                Wire.finish(input)
                if (op == Wire.OPEN && status == Wire.PASSWORD) throw PasswordRequiredPdf(IOException())
                throw ParserLost()
            }
            val result = input.decode()
            try {
                Wire.finish(input)
                if (connection.stopped) throw ParserLost()
                return result
            } catch (error: Throwable) {
                (result as? Bitmap)?.let(HostPixels::recycle)
                throw error
            }
        }
    }

    private fun index(page: Int) = page.also { require(it in 0 until pageCount) }
    private fun DataInputStream.sizeValue() = Wire.size(readFloat(), readFloat())

    @Synchronized
    override fun pageSize(pageIndex: Int): PdfPageSize {
        val page = index(pageIndex)
        return geometry?.get(page) ?: sizes.getOrPut(page) { request(Wire.SIZE, page) { sizeValue() } }
    }

    @Synchronized
    override fun pageSizes() = request(Wire.SIZES) {
        require(readInt() == pageCount)
        List(pageCount) { sizeValue() }.also { geometry = it; sizes.clear() }
    }

    override fun metadata(count: Int, language: String?) = request(Wire.META) {
        PdfImportMetadata(Wire.string(this), Wire.string(this), count, language)
    }

    override fun firstPageThumbnail(): Bitmap {
        val (width, height) = pageSize(0).thumbnail()
        return render(Wire.COVER, width = width, height = height)
    }

    @Synchronized
    private fun render(
        op: Int, vararg args: Int, width: Int, height: Int, optional: Boolean = false,
    ): Bitmap {
        if (connection.stopped) throw ParserLost()
        val tolerance = if (op == Wire.PAGE) 1 else 0
        val bytes = Wire.bytes(width, height)
        val maximum = minOf(bytes.toLong() + width * 4L * tolerance, 64L * 1024 * 1024)
        val reservation = HostPixels.reserve(maximum.toInt(), optional) ?: throw PixelPressure()
        var slot: PdfPixelSlot? = null
        try {
            val existing = if (op == Wire.COVER) null else idleSlot.getAndSet(null)
            slot = existing ?: if (op != Wire.COVER) PdfPixelSlot.create() else null
            val bitmap = request(op, *args, offer = if (existing == null) slot else null) {
                pixels(width, height, slot, tolerance)
            }
            HostPixels.track(bitmap, reservation)
            return bitmap
        } catch (failure: Throwable) {
            reservation.close()
            throw failure
        } finally {
            if (slot != null) idleSlot.set(slot)
            if (connection.stopped) idleSlot.getAndSet(null)?.close()
        }
    }

    override fun renderPage(pageIndex: Int, widthPixels: Int): Bitmap = renderPage(pageIndex, widthPixels, false)

    internal fun renderPage(pageIndex: Int, widthPixels: Int, optional: Boolean): Bitmap {
        val height = pageSize(pageIndex).heightAt(widthPixels)
        return render(Wire.PAGE, pageIndex, widthPixels, width = widthPixels, height = height, optional = optional)
    }

    override fun renderPageTile(
        pageIndex: Int, fullWidthPixels: Int, tileLeft: Int, tileTop: Int, tileWidth: Int, tileHeight: Int,
    ): Bitmap {
        Wire.tile(fullWidthPixels, tileLeft, tileTop, tileWidth, tileHeight)
        require(tileTop.toLong() + tileHeight <= pageSize(pageIndex).heightAt(fullWidthPixels))
        return render(Wire.TILE, index(pageIndex), fullWidthPixels, tileLeft, tileTop, tileWidth, tileHeight,
            width = tileWidth, height = tileHeight)
    }

    override fun searchPage(query: String, pageIndex: Int): PdfSearchPageResult {
        if (query.isBlank() || pageIndex !in 0 until pageCount) return PdfSearchPageResult(0, emptyList())
        require(query.length <= Wire.MAX_QUERY)
        return request(Wire.SEARCH, pageIndex, query = query) {
            val total = readInt()
            val retained = readInt()
            Wire.matches(total, retained)
            var used = 0
            val groups = List(retained) {
                val n = Wire.rectangles(used, readInt())
                used += n
                List(n) {
                    val left = Wire.coordinate(readFloat())
                    val top = Wire.coordinate(readFloat())
                    val right = Wire.coordinate(readFloat())
                    val bottom = Wire.coordinate(readFloat())
                    require(left <= right && top <= bottom)
                    RectF(left, top, right, bottom)
                }
            }
            PdfSearchPageResult(total, groups)
        }
    }

    override fun close() {
        connection.close()
        idleSlot.getAndSet(null)?.close()
    }
}
