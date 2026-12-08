package com.artemis.ebookreader.pdf.reader

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** A viewport-centred point in page coordinates, independent of screen size. */
data class PdfReadingPosition(val page: Int, val x: Float, val y: Float, val zoom: Float) {
    fun progression(pageCount: Int): Double =
        if (pageCount <= 0) 0.0 else ((page.toDouble() + y) / pageCount).coerceIn(0.0, 1.0)
}

interface PdfReadingSession {
    val position: PdfReadingPosition?

    /** The host owns the lifetime of queued writes, including the final write on stop. */
    fun save(position: PdfReadingPosition, pageCount: Int, title: String)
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
    suspend fun addPdfToLibrary(uri: Uri, position: PdfReadingPosition, pageCount: Int): PdfLibraryAddition
    suspend fun pdfShareUri(uri: Uri, title: String): Uri
}

/** Keep the Phase 5 snap key and use the same PDF-only store for the other controls. */
class PdfReaderPreferences(context: Context) {
    private val store = context.getSharedPreferences("pdf_reader", Context.MODE_PRIVATE)

    var paginated: Boolean
        get() = store.getBoolean("paginated", false)
        set(value) { store.edit().putBoolean("paginated", value).apply() }
    var fullscreen: Boolean
        get() = store.getBoolean("fullscreen", false)
        set(value) { store.edit().putBoolean("fullscreen", value).apply() }
    var keepAwake: Boolean
        get() = store.getBoolean("keep_awake", false)
        set(value) { store.edit().putBoolean("keep_awake", value).apply() }
    var snapToFitWidth: Boolean
        get() = store.getBoolean("snap_to_fit_width", true)
        set(value) { store.edit().putBoolean("snap_to_fit_width", value).apply() }
    var externalHistory: Boolean
        get() = store.getBoolean(EXTERNAL_HISTORY, false)
        set(value) { store.edit().putBoolean(EXTERNAL_HISTORY, value).apply() }

    val externalHistoryChanges = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == EXTERNAL_HISTORY || key == null) trySend(externalHistory)
        }
        store.registerOnSharedPreferenceChangeListener(listener)
        trySend(externalHistory)
        awaitClose { store.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    private companion object {
        const val EXTERNAL_HISTORY = "external_history"
    }
}
