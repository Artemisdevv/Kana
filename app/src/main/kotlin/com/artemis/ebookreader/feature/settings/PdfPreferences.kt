package com.artemis.ebookreader.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.pdf.R as PdfR
import com.artemis.ebookreader.pdf.reader.PdfReaderPreferences
import com.artemis.ebookreader.pdf.reader.PdfReadingMode
import com.artemis.ebookreader.pdf.reader.PdfReadingModeDialog

private data class PdfPreferenceValues(
    val mode: PdfReadingMode,
    val fullscreen: Boolean,
    val snapToFitWidth: Boolean,
    val keepAwake: Boolean,
    val externalHistory: Boolean,
)

private fun PdfReaderPreferences.values() = PdfPreferenceValues(
    mode = if (paginated) PdfReadingMode.PAGINATED else PdfReadingMode.CONTINUOUS,
    fullscreen = fullscreen,
    snapToFitWidth = snapToFitWidth,
    keepAwake = keepAwake,
    externalHistory = externalHistory,
)

@Composable
internal fun PdfPreferences() {
    val context = LocalContext.current.applicationContext
    val preferences = remember(context) { PdfReaderPreferences(context) }
    val changes = remember(preferences) { preferences.observe { values() } }
    val current by changes.collectAsStateWithLifecycle(initialValue = preferences.values())
    var showModeDialog by rememberSaveable { mutableStateOf(false) }

    SettingsPageGroup(
        R.string.reading_preferences,
        listOf(
            SettingsEntry(
                PdfR.string.pdf_reading_mode,
                if (current.mode == PdfReadingMode.PAGINATED) PdfR.string.pdf_mode_paginated
                else PdfR.string.pdf_mode_continuous,
                PdfR.drawable.ic_pdf_menu_mode,
                action = { showModeDialog = true },
            ),
            SettingsEntry(
                R.string.settings_pdf_fullscreen, null, PdfR.drawable.ic_pdf_menu_fullscreen,
                checked = current.fullscreen, action = { preferences.fullscreen = !preferences.fullscreen },
            ),
            SettingsEntry(
                PdfR.string.pdf_snap_to_fit_width, null, PdfR.drawable.ic_pdf_menu_fit_width,
                checked = current.snapToFitWidth, action = { preferences.snapToFitWidth = !preferences.snapToFitWidth },
            ),
            SettingsEntry(
                PdfR.string.pdf_keep_screen_awake, null, PdfR.drawable.ic_pdf_menu_awake,
                checked = current.keepAwake, action = { preferences.keepAwake = !preferences.keepAwake },
            ),
        ),
    )
    SettingsPageGroup(
        R.string.history,
        listOf(
            SettingsEntry(
                R.string.reader_external_pdf_history, R.string.reader_external_pdf_history_summary, R.drawable.ic_history,
                checked = current.externalHistory, action = { preferences.externalHistory = !preferences.externalHistory },
            ),
        ),
    )
    if (showModeDialog) {
        PdfReadingModeDialog(
            currentMode = current.mode,
            onDismiss = { showModeDialog = false },
            onConfirm = {
                preferences.paginated = it == PdfReadingMode.PAGINATED
                showModeDialog = false
            },
        )
    }
}
