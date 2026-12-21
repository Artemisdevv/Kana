package com.artemis.ebookreader

import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.pdf.debug.PdfMappingCheck
import java.io.File

/** Capture before the test opens a document, including the platform mappings
 * inherited on this Android image. No app engine or bridge is allowed at either point. */
internal class PdfClientMappings {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val platform = if (Process.is64Bit()) "/system/lib64/libpdfium.so" else "/system/lib/libpdfium.so"
    private fun snapshot(): List<String> {
        val names = PdfMappingCheck.loaded(context)
        check(names.all { it == platform }) { "Unexpected PDF modules in client: $names" }
        return File("/proc/self/maps").readLines().filter { it.endsWith(" $platform") }
    }
    private val before = snapshot()

    fun verify() {
        check(Process.myUid() == context.applicationInfo.uid)
        check(before == snapshot()) { "Platform PDF mappings changed during test" }
        Log.i("KanaIsolation", "client pid=${Process.myPid()} uid=${Process.myUid()} unchangedPlatformRows=${before.size} appEngine=false")
    }
}
