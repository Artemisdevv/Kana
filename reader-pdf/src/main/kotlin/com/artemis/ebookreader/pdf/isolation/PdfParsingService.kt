package com.artemis.ebookreader.pdf.isolation

import com.artemis.ebookreader.pdf.PdfCapability
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import com.artemis.ebookreader.pdf.PdfPageSize
import io.legere.pdfiumandroid.PdfiumCore
import io.legere.pdfiumandroid.api.PdfPasswordException
import java.io.DataOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

class LegacyParser2 : PdfParsingService()
class LegacyParser3 : PdfParsingService()
class LegacyParser4 : PdfParsingService()

open class PdfParsingService : Service() {
    private val opened = java.util.concurrent.atomic.AtomicBoolean()
    // PDFium serializes native access. Only this worker touches documents.
    private val worker = Executors.newSingleThreadExecutor()
    private val slots = Semaphore(16)
    private val sessions = ConcurrentHashMap<IBinder, Owner>()

    private inner class Owner(val token: IBinder) : IBinder.DeathRecipient {
        var document: NativePdfSession? = null
        var pixels: PdfPixelSlot? = null
        var last = 0L
        override fun binderDied() {
            if (sessions.remove(token, this)) {
                worker.execute {
                    runCatching { token.unlinkToDeath(this, 0) }
                    runCatching { document?.close() }
                    pixels?.close()
                }
            }
        }
    }

    override fun onBind(intent: Intent): IBinder {
        check(PdfCapability.available)
        check(Process.myUid() != applicationInfo.uid)
        return endpoint
    }

    override fun onDestroy() {
        sessions.values.forEach { it.binderDied() }
        worker.shutdown()
        super.onDestroy()
    }

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code !in Wire.OPEN..Wire.CLOSE) return super.onTransact(code, data, reply, flags)
            if (Binder.getCallingUid() != applicationInfo.uid || data.readInt() != Wire.VERSION) return false
            val token = data.readStrongBinder() ?: return false
            if (code == Wire.CLOSE) {
                sessions[token]?.binderDied()
                return true
            }
            val sequence = data.readLong()
            val args = IntArray(6) { data.readInt() }
            val query = data.readString().orEmpty()
            if (query.length > Wire.MAX_QUERY || !slots.tryAcquire()) return false
            var sink: ParcelFileDescriptor? = null
            var source: ParcelFileDescriptor? = null
            var slot: PdfPixelSlot? = null
            var accepted = false
            try {
                val pipe = data.readFileDescriptor() ?: return false
                sink = pipe
                if (code == Wire.PAGE || code == Wire.TILE) {
                    when (data.readInt()) {
                        0 -> Unit
                        1 -> slot = PdfPixelSlot.receive(data)
                        else -> return false
                    }
                }
                val owner = if (code == Wire.OPEN) {
                    source = data.readFileDescriptor() ?: return false
                    if (!opened.compareAndSet(false, true)) return false
                    Owner(token).also {
                        if (sessions.putIfAbsent(token, it) != null) return false
                        try {
                            token.linkToDeath(it, 0)
                        } catch (failure: Exception) {
                            it.binderDied()
                            return false
                        }
                    }
                } else sessions[token] ?: return false
                worker.execute {
                    try {
                        pipe.use {
                            val out = Pipe(it, true) { sessions[token] !== owner }.output()
                            out.writeInt(Wire.VERSION)
                            out.writeInt(code)
                            out.writeLong(sequence)
                            require(sequence == owner.last + 1 && sessions[token] === owner)
                            owner.last = sequence
                            if (slot != null) {
                                require(owner.pixels == null)
                                owner.pixels = slot
                                slot = null
                            }
                            if (source != null) {
                                val input = requireNotNull(source)
                                try {
                                    input.verifyDocument()
                                    owner.document = NativePdfSession(PdfiumCore(applicationContext).newDocument(input))
                                    source = null // native binding now owns the descriptor
                                } catch (failure: Exception) {
                                    out.writeInt(if (failure is PdfPasswordException) Wire.PASSWORD else Wire.FAILED)
                                    out.writeInt(Wire.END)
                                    out.flush()
                                    owner.binderDied()
                                    return@use
                                }
                            }
                            out.writeInt(Wire.OK)
                            respond(requireNotNull(owner.document), code, args, query, out, owner.pixels)
                            out.writeInt(Wire.END)
                            out.flush()
                        }
                    } catch (_: Exception) {
                        // EOF without a complete frame invalidates this session only.
                        owner.binderDied()
                    } finally {
                        slots.release()
                        try { source?.close() } finally { slot?.close() }
                    }
                }
                accepted = true
                return true
            } finally {
                if (!accepted) {
                    slots.release()
                    try {
                        sink?.close()
                    } finally {
                        try { source?.close() } finally { slot?.close() }
                    }
                }
            }
        }
    }

    private fun respond(doc: NativePdfSession, op: Int, a: IntArray, query: String, out: DataOutputStream, slot: PdfPixelSlot?) {
        fun size(value: PdfPageSize) {
            out.writeFloat(value.widthPoints)
            out.writeFloat(value.heightPoints)
        }
        when (op) {
            Wire.OPEN -> {
                out.writeInt(Process.myUid())
                out.writeInt(Wire.count(doc.pageCount))
            }
            Wire.SIZE -> size(doc.pageSize(a[0]))
            Wire.SIZES -> {
                val all = doc.pageSizes()
                out.writeInt(all.size)
                all.forEach(::size)
            }
            Wire.PAGE -> out.pixels(doc.renderPage(a[0], a[1]), slot)
            Wire.TILE -> {
                Wire.tile(a[1], a[2], a[3], a[4], a[5])
                out.pixels(doc.renderPageTile(a[0], a[1], a[2], a[3], a[4], a[5]), slot)
            }
            Wire.COVER -> out.pixels(doc.firstPageThumbnail(), null)
            Wire.META -> {
                val meta = doc.metadata(doc.pageCount, null)
                Wire.string(out, meta.title)
                Wire.string(out, meta.author)
            }
            Wire.SEARCH -> {
                val result = doc.searchPage(query, a[0])
                out.writeInt(result.matchCount)
                out.writeInt(result.matches.size)
                for (match in result.matches) {
                    out.writeInt(match.size)
                    for (rect in match) {
                        out.writeFloat(rect.left)
                        out.writeFloat(rect.top)
                        out.writeFloat(rect.right)
                        out.writeFloat(rect.bottom)
                    }
                }
            }
        }
    }
}
