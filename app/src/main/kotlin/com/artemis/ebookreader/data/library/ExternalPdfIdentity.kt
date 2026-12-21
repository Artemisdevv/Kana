package com.artemis.ebookreader.data.library

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.artemis.ebookreader.data.storage.Sha256Pattern
import com.artemis.ebookreader.pdf.PdfiumDocumentOpener
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

// v9 uses the external history primary key for local references. Only a local picker
// result may relink a detached row. New reads use the same digest-bound key.
internal fun externalReadingKey(location: String, digest: String): String {
    require(Sha256Pattern.matches(digest))
    return "$LinkedPrefix$digest:$location"
}

internal const val DetachedPrefix = "kana-detached:"
internal const val LinkedPrefix = "kana-linked:"

internal val ExternalPdfReading.contentIdentity: String?
    get() = when {
        uri.startsWith(DetachedPrefix) -> uri.removePrefix(DetachedPrefix).substringAfter(':', "")
        uri.startsWith(LinkedPrefix) -> uri.removePrefix(LinkedPrefix).substringBefore(':')
        else -> null
    }?.takeIf(Sha256Pattern::matches)

internal val ExternalPdfReading.localDocument: String?
    get() = when {
        uri.startsWith(DetachedPrefix) -> null
        uri.startsWith(LinkedPrefix) -> uri.removePrefix(LinkedPrefix).substringAfter(':', "")
            .takeIf { contentIdentity != null && (it.startsWith("content://") || it.startsWith("file:")) }
        else -> uri
    }

internal fun Context.openExternalSource(location: String): InputStream {
    val uri = Uri.parse(location)
    return when (uri.scheme) {
        "content" -> contentResolver.openInputStream(uri) ?: throw IOException("Provider unavailable")
        "file" -> ParcelFileDescriptor.AutoCloseInputStream(PdfiumDocumentOpener().openPublicPdf(this, uri))
        else -> throw IOException("Unavailable source")
    }
}

// Catch only provider failures. Cancellation and progress observers must propagate even
// when a provider also throws while closing its stream.
internal fun externalDigest(open: () -> InputStream, check: () -> Unit, progress: (Int) -> Unit = {}): String? {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var readAny = false
    check()
    val stream = try { open() } catch (e: CancellationException) { throw e } catch (_: Exception) { return null }
    var closed = false
    try {
        while (true) {
            check()
            val n = try { stream.read(buffer) } catch (e: CancellationException) { throw e } catch (_: Exception) { return null }
            if (n < 0) break
            if (n == 0) return null
            readAny = true
            digest.update(buffer, 0, n)
            progress(n)
        }
    } finally {
        try {
            stream.close()
            closed = true
        } catch (e: CancellationException) { throw e } catch (_: Exception) { /* no reliable identity */ }
    }
    check()
    return if (readAny && closed) digest.digest().toHexString() else null
}

internal fun ExternalPdfReading.acceptsSession(verifiedIdentity: String?): Boolean =
    if (uri.startsWith(LinkedPrefix)) verifiedIdentity != null && verifiedIdentity == contentIdentity
    else !uri.startsWith(DetachedPrefix) && verifiedIdentity == null

internal fun ExternalPdfReading.matchesDocument(open: () -> InputStream, check: () -> Unit): Boolean {
    val expected = contentIdentity ?: return false
    return expected == externalDigest(open, check)
}
