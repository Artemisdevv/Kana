package com.artemis.ebookreader.pdf

import android.net.Uri
import android.os.CancellationSignal
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class PdfDescriptorIdentityTest {
    @Test fun replacementAtSameUriUsesOpenedDescriptorAndPreservesOffset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("identity", ".pdf", context.cacheDir)
        val other = File.createTempFile("replacement", ".pdf", context.cacheDir)
        try {
            val uri = Uri.fromFile(file)
            val signal = CancellationSignal()
            fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            val original = "%PDF-1.7 original".toByteArray()
            val replacement = "%PDF-1.7 modified".toByteArray()
            file.writeBytes(original)
            other.writeBytes(replacement)
            val (first, measured) = PdfInput.observeDigest(signal) {
                PdfInput.open(context, uri, false, signal)
            }
            first.use {
                check(other.renameTo(file))
                assertEquals(digest(original), measured)
                assertEquals(0L, Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_CUR))
            }
            val (second, changed) = PdfInput.observeDigest(signal) {
                PdfInput.open(context, uri, false, signal)
            }
            second.use {
                assertNotEquals(measured, changed)
                assertEquals(digest(replacement), changed)
            }
        } finally {
            file.delete()
            other.delete()
        }
    }
}
