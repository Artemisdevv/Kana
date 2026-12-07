package com.artemis.ebookreader.pdf.debug

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.artemis.ebookreader.pdf.reader.PdfReaderActivity

/** Debug-only document picker; all reading UI and behavior live in PdfReaderActivity. */
class PdfDebugLauncherActivity : ComponentActivity() {
    private val selectPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            finish()
        } else {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(
                Intent(this, PdfReaderActivity::class.java)
                    .setData(uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) selectPdf.launch(arrayOf("application/pdf"))
    }

}
