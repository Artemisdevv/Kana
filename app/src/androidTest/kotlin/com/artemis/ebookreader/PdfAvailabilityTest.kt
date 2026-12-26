package com.artemis.ebookreader

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.pdf.PdfCapability
import org.junit.Assert.assertEquals
import org.junit.Test

class PdfAvailabilityTest {
    @Test fun unsupportedDeviceRejectsDirectOpenBeforeNativeInitialization() {
        org.junit.Assume.assumeFalse(PdfCapability.available)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val mappings = PdfClientMappings()
        val error = org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            com.artemis.ebookreader.pdf.PdfiumDocumentOpener().open(context, Uri.parse("file:///missing.pdf"))
        }
        org.junit.Assert.assertTrue(error.message.orEmpty().contains("Android 8.0"))
        mappings.verify()
    }

    @Test fun pdfChooserMatchesDeviceSupport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val supported = Build.VERSION.SDK_INT >= 26
        assertEquals(supported, PdfCapability.available)
        assertEquals(supported, context.resources.getBoolean(com.artemis.ebookreader.pdf.R.bool.pdf_available))
        for (uri in listOf("content://example/document.pdf", "file:///document.pdf")) {
            val intent = Intent(Intent.ACTION_VIEW).setPackage(context.packageName)
                .setDataAndType(Uri.parse(uri), "application/pdf")
            val handlers = context.packageManager.queryIntentActivities(intent, 0)
            assertEquals(if (supported) 1 else 0, handlers.size)
            if (supported) assertEquals("com.artemis.ebookreader.OpenPdf", handlers.single().activityInfo.name)
        }
    }
}
