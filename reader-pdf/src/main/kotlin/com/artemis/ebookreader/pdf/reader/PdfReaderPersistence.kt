package com.artemis.ebookreader.pdf.reader

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** A viewport-centred point in page coordinates, independent of screen size. */
data class PdfReadingPosition(
    val page: Int,
    val x: Float,
    val y: Float,
    val zoom: Float,
    val currentPageIndex: Int = page,
)

interface PdfReadingSession {
    val position: PdfReadingPosition?

    /** The host owns the lifetime of queued writes, including the final write on stop. */
    fun save(position: PdfReadingPosition, pageCount: Int, title: String)
}

/** Optional session guard. Existing reader hosts keep the PdfReadingSession contract. */
class GuardedPdfSession(
    private val delegate: PdfReadingSession,
    val generation: Long? = null,
    expectedDigest: String? = null,
    fingerprint: Boolean = false,
    internal val awaitInvalidation: (suspend () -> Unit)? = null,
) : PdfReadingSession {
    internal val fingerprint = fingerprint || expectedDigest != null

    // Pin the first successful external open for the lifetime of this session.
    var expectedDigest: String? = expectedDigest
        private set
    var openedDigest: String? = null
        private set
    internal var verified = !this.fingerprint
        private set
    override val position get() = if (verified) delegate.position else null

    internal fun beginOpen() {
        openedDigest = null
        verified = !fingerprint
    }

    fun opened(digest: String?): Boolean {
        openedDigest = digest
        if (fingerprint && expectedDigest == null) expectedDigest = digest
        verified = !fingerprint || digest != null && expectedDigest == digest
        return verified
    }

    override fun save(position: PdfReadingPosition, pageCount: Int, title: String) {
        if (verified) delegate.save(position, pageCount, title)
    }
}

data class PdfLibraryAddition(
    val bookId: String,
    val uri: Uri,
    val session: PdfReadingSession,
    val alreadyInLibrary: Boolean,
)

interface PdfReaderHost {
    suspend fun pdfReadingSession(bookId: String?, uri: Uri): PdfReadingSession?
    suspend fun isPdfInLibrary(uri: Uri): Boolean
    suspend fun addPdfToLibrary(uri: Uri, position: PdfReadingPosition, pageCount: Int, openedDigest: String? = null): PdfLibraryAddition
    suspend fun pdfShareUri(uri: Uri, title: String): Uri
}

/** Hosts with a durable restore journal can reject writes while recovery is pending. */
interface PdfPreferenceWriteHost {
    fun editPdfPreferences(action: () -> Unit)
}

/** Keep the Phase 5 snap key and use the same PDF-only store for the other controls. */
class PdfReaderPreferences(context: Context) {
    private val host = context.applicationContext as? PdfPreferenceWriteHost
    private fun put(key: String, value: Boolean) {
        val edit = { store.edit().putBoolean(key, value).apply() }
        if (host == null) edit() else host.editPdfPreferences(edit)
    }
    private val store = context.getSharedPreferences("pdf_reader", Context.MODE_PRIVATE)

    var paginated: Boolean
        get() = store.getBoolean("paginated", false)
        set(value) { put("paginated", value) }
    var fullscreen: Boolean
        get() = store.getBoolean("fullscreen", false)
        set(value) { put("fullscreen", value) }
    var keepAwake: Boolean
        get() = store.getBoolean("keep_awake", false)
        set(value) { put("keep_awake", value) }
    var snapToFitWidth: Boolean
        get() = store.getBoolean("snap_to_fit_width", true)
        set(value) { put("snap_to_fit_width", value) }
    var externalHistory: Boolean
        get() = store.getBoolean(EXTERNAL_HISTORY, false)
        set(value) { put(EXTERNAL_HISTORY, value) }

    fun <T> observe(read: PdfReaderPreferences.() -> T) = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(read()) }
        store.registerOnSharedPreferenceChangeListener(listener)
        trySend(read())
        awaitClose { store.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    val externalHistoryChanges = observe { externalHistory }

    private companion object {
        const val EXTERNAL_HISTORY = "external_history"
    }
}
