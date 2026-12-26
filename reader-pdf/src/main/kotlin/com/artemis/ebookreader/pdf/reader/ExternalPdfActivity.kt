package com.artemis.ebookreader.pdf.reader

import com.artemis.ebookreader.pdf.PdfCapability
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import java.io.File

/** The only entry point used for PDF intents from other apps. */
class ExternalPdfActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (!PdfCapability.available) {
                Toast.makeText(this, com.artemis.ebookreader.pdf.R.string.pdf_unavailable, Toast.LENGTH_LONG).show()
                return
            }
            val uri = documentUri(intent)
            if (uri == null) {
                showOpenError()
            } else {
                // Pass on the read grant and its persistence option when the provider offered it.
                startActivity(documentIntent(this, uri).apply {
                    addFlags(intent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
                })
            }
        } catch (_: SecurityException) {
            showOpenError()
        } finally {
            finish()
        }
    }

    private fun documentUri(request: Intent): Uri? {
        if (request.action != Intent.ACTION_VIEW ||
            (request.type != null && !request.type.equals(PDF_MIME_TYPE, ignoreCase = true))
        ) return null
        val uri = request.data ?: return null
        return when (uri.scheme) {
            "content" -> {
                val authority = uri.authority?.takeIf(String::isNotBlank) ?: return null
                // External requests must not use Kana's own private providers.
                uri.takeUnless { packageManager.resolveContentProvider(authority, 0)?.packageName == packageName }
            }
            "file" -> {
                if (!uri.authority.isNullOrEmpty() || uri.query != null || uri.fragment != null) return null
                val path = uri.path?.takeIf { File(it).isAbsolute } ?: return null
                // An app-internal data key keeps document-task identity without emitting a file URI.
                Uri.fromParts(LOCAL_DOCUMENT_SCHEME, path, null)
            }
            else -> null
        }
    }

    private fun showOpenError() {
        Toast.makeText(this, "Kana couldn't open this PDF. Try opening it again from its source.", Toast.LENGTH_LONG).show()
    }

    companion object {
        internal const val PDF_MIME_TYPE = "application/pdf"
        internal const val LOCAL_DOCUMENT_SCHEME = "kana-pdf-local"

        fun historyIntent(context: android.content.Context, uri: Uri): Intent {
            val taskUri = if (uri.scheme == "file") Uri.fromParts(LOCAL_DOCUMENT_SCHEME, uri.path, null) else uri
            return documentIntent(context, taskUri)
        }

        private fun documentIntent(context: android.content.Context, uri: Uri) =
            Intent(context, PdfReaderActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                setDataAndType(uri, PDF_MIME_TYPE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
            }
    }
}
