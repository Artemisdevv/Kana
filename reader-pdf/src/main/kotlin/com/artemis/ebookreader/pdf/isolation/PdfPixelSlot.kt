package com.artemis.ebookreader.pdf.isolation

import android.graphics.Bitmap
import android.os.Build
import android.os.Parcel
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.OsConstants
import java.io.Closeable
import java.nio.ByteBuffer

// One slot per document. Only opaque pixel bytes cross this mapping. Headers,
// sequence and completion travel on a fresh pipe, never in writable shared memory.
internal interface PdfPixelSlot : Closeable {
    fun send(parcel: Parcel)
    fun store(bitmap: Bitmap): Boolean
    fun copyInto(bitmap: Bitmap)

    companion object {
        fun create(): PdfPixelSlot? {
            if (Build.VERSION.SDK_INT < 27) return null
            val reservation = HostPixels.reserve(Wire.SLOT_BYTES, optional = true) ?: return null
            try {
                val pixels = SharedPixels.create()
                if (pixels != null) return object : PdfPixelSlot by pixels {
                    override fun close() {
                        try { pixels.close() } finally { reservation.close() }
                    }
                }
            } catch (error: Throwable) {
                reservation.close()
                throw error
            }
            reservation.close()
            return null
        }

        fun receive(parcel: Parcel): PdfPixelSlot {
            require(Build.VERSION.SDK_INT >= 27)
            return SharedPixels.receive(parcel)
        }
    }
}

@android.annotation.TargetApi(27)
private class SharedPixels(
    private val memory: SharedMemory,
    private val buffer: ByteBuffer,
) : PdfPixelSlot {
    companion object {
        fun create(): SharedPixels? = try {
            val region = SharedMemory.create("pdf-pixels", Wire.SLOT_BYTES)
            try {
                check(region.setProtect(OsConstants.PROT_READ or OsConstants.PROT_WRITE))
                SharedPixels(region, region.mapReadOnly())
            } catch (error: Throwable) {
                region.close()
                throw error
            }
        } catch (_: ErrnoException) {
            null // The bounded pipe works without a mapping.
        }

        fun receive(parcel: Parcel): SharedPixels {
            val region = SharedMemory.CREATOR.createFromParcel(parcel)
            try {
                require(region.size == Wire.SLOT_BYTES)
                return SharedPixels(region, region.mapReadWrite())
            } catch (error: Throwable) {
                region.close()
                throw error
            }
        }
    }

    override fun send(parcel: Parcel) = memory.writeToParcel(parcel, 0)

    private fun packed(bitmap: Bitmap) = bitmap.config == Bitmap.Config.ARGB_8888 &&
        bitmap.rowBytes == bitmap.width * 4 && bitmap.byteCount <= Wire.SLOT_BYTES

    override fun store(bitmap: Bitmap): Boolean {
        if (!packed(bitmap)) return false
        buffer.clear()
        bitmap.copyPixelsToBuffer(buffer)
        return true
    }

    override fun copyInto(bitmap: Bitmap) {
        require(packed(bitmap))
        buffer.clear()
        buffer.limit(bitmap.byteCount)
        bitmap.copyPixelsFromBuffer(buffer)
    }

    override fun close() {
        try { SharedMemory.unmap(buffer) } finally { memory.close() }
    }
}
