package com.artemis.ebookreader.feature.reader

import android.content.res.Configuration
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.epub.EpubSettings
import org.readium.r2.navigator.preferences.Theme
import org.readium.r2.shared.ExperimentalReadiumApi

// Readium's light/night rules change paint. Preserve other theme values because
// their CSS need not have the same geometry (e.g. sepia sets max line length).
private fun Theme?.paginationTheme() = if (this == Theme.DARK) Theme.LIGHT else this

@OptIn(ExperimentalReadiumApi::class)
internal fun EpubPreferences.paginationInputs() =
    copy(theme = theme.paginationTheme(), backgroundColor = null, textColor = null)

@OptIn(ExperimentalReadiumApi::class)
internal fun EpubSettings.paginationInputs() =
    copy(theme = checkNotNull(theme.paginationTheme()), backgroundColor = null, textColor = null)

internal fun Int.paginationUiMode() = this and Configuration.UI_MODE_NIGHT_MASK.inv()
