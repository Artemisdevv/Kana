package com.artemis.ebookreader.pdf.isolation

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import java.io.Closeable
import java.io.IOException
import java.lang.ref.WeakReference

internal class PixelPressure : IOException("Insufficient memory for this PDF page. Close other documents and retry.")

internal class PixelBudget(private val limit: Long) {
    private var used = 0L
    @Synchronized fun reserve(bytes: Long, optional: Boolean = false): Closeable? {
        require(bytes > 0)
        val ceiling = if (optional) limit - limit / 4 else limit
        if (bytes > ceiling - used) return null
        used += bytes
        var released = false
        return Closeable {
            synchronized(this) {
                if (!released) {
                    used -= bytes
                    released = true
                }
            }
        }
    }
}

// A single reservation follows a bitmap from allocation through cache eviction
// and the last view pin. Direct callers may recycle their own returned bitmaps.
internal object HostPixels {
    private val bitmaps = mutableMapOf<WeakReference<Bitmap>, Closeable>()
    private var budget: PixelBudget? = null

    @Synchronized fun initialize(context: Context) {
        if (budget != null) return
        val memory = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val heap = minOf(memory.memoryClass * 1024L * 1024, Runtime.getRuntime().maxMemory())
        budget = PixelBudget(minOf(heap / 3, 160L * 1024 * 1024))
    }

    @Synchronized fun reserve(bytes: Int, optional: Boolean = false): Closeable? {
        val entries = bitmaps.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (entry.key.get()?.isRecycled != false) {
                entry.value.close()
                entries.remove()
            }
        }
        return checkNotNull(budget).reserve(bytes.toLong(), optional)
    }

    @Synchronized fun track(bitmap: Bitmap, reservation: Closeable) {
        bitmaps[WeakReference(bitmap)] = reservation
    }

    @Synchronized fun recycle(bitmap: Bitmap) {
        bitmap.recycle()
        val key = bitmaps.keys.firstOrNull { it.get() === bitmap }
        bitmaps.remove(key)?.close()
    }
}
