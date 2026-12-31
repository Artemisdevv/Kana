package com.artemis.ebookreader.pdf

import android.os.Build
import java.io.IOException

object PdfCapability {
    fun supports(api: Int): Boolean = api >= 26
    val available: Boolean get() = supports(Build.VERSION.SDK_INT)

    internal fun requireAvailable() {
        if (!available) throw IOException("PDF reading requires Android 8.0 or later.")
    }
}
