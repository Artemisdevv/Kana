package com.artemis.ebookreader.pdf

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import com.artemis.ebookreader.pdf.isolation.RemotePdfSession
import java.io.File
import java.io.IOException

data class PdfImportMetadata(
    val title: String?,
    val author: String?,
    val pageCount: Int,
    val language: String?,
)

class PasswordRequiredPdf(cause: Throwable) : IOException("This PDF requires a password", cause)

/** Worker-only facade. Native document ownership never leaves the isolated service. */
class PdfiumDocumentOpener : PdfDocumentOpener {
    internal var onTimeout: () -> Unit = {}
    override fun open(context: Context, uri: Uri): PdfDocumentSession =
        open(context, uri, external = false, CancellationSignal())

    /** Observe the exact descriptor transferred to the isolated parser, including staged inputs. */
    fun openWithDigest(context: Context, uri: Uri, external: Boolean, signal: CancellationSignal) =
        PdfInput.observeDigest(signal) { open(context, uri, external, signal) }

    /** Used only for explicit sharing of legacy public-file intents. */
    fun openPublicPdf(context: Context, uri: Uri): ParcelFileDescriptor {
        require(uri.scheme == "file")
        return PdfInput.open(context, uri, external = true, CancellationSignal())
    }

    internal fun open(context: Context, uri: Uri, external: Boolean, signal: CancellationSignal): PdfDocumentSession {
        val descriptor = PdfInput.open(context, uri, external, signal)
        return RemotePdfSession.open(context, descriptor, signal, onTimeout)
    }

    /** Both library import and restore validation require a complete inspection. */
    fun inspect(context: Context, file: File, cover: (Bitmap) -> Unit): PdfImportMetadata {
        val descriptor = PdfInput.open(context, Uri.fromFile(file), external = false, CancellationSignal())
        return inspectSession(
            RemotePdfSession.open(context, descriptor, CancellationSignal()), { PdfCatalogLanguage.read(file) }, cover,
        )
    }
}

internal interface PdfInspection : AutoCloseable {
    val pageCount: Int
    fun metadata(count: Int, language: String?): PdfImportMetadata
    fun firstPageThumbnail(): Bitmap
}

internal fun inspectSession(
    session: PdfInspection, language: () -> String?, cover: (Bitmap) -> Unit,
): PdfImportMetadata = session.use {
    val count = it.pageCount
    if (count <= 0) throw IOException("PDF has no pages")
    val metadata = it.metadata(count, language())
    val thumbnail = it.firstPageThumbnail()
    try {
        cover(thumbnail)
    } finally {
        com.artemis.ebookreader.pdf.isolation.HostPixels.recycle(thumbnail)
    }
    metadata
}
