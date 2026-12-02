package com.artemis.ebookreader

import android.graphics.Paint
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.data.preferences.ReaderAppearance
import com.artemis.ebookreader.data.preferences.ReaderAppearanceSettings
import com.artemis.ebookreader.data.preferences.ReaderTheme
import com.artemis.ebookreader.data.preferences.ReaderLayout
import com.artemis.ebookreader.data.preferences.ReaderFont
import com.artemis.ebookreader.data.preferences.ReaderFontMigration
import com.artemis.ebookreader.data.preferences.ReaderAlignment
import com.artemis.ebookreader.data.preferences.ReaderWeight
import com.artemis.ebookreader.data.preferences.AppAppearanceMode
import com.artemis.ebookreader.data.preferences.ApplicationThemeSettings
import com.artemis.ebookreader.feature.reader.toNavigatorPreferences
import com.artemis.ebookreader.feature.settings.previewTypeface
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.TextAlign
import org.readium.r2.shared.ExperimentalReadiumApi

class ReaderAppearanceSettingsTest {
    @Test
    fun everyNamedPickerPreviewLoadsItsTypeface() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val paint = Paint().apply { textSize = 24f }
        val widths = ReaderFont.entries.filter { it != ReaderFont.Publisher }.map { font ->
            paint.typeface = checkNotNull(font.previewTypeface(assets)) { font.name }
            assertTrue(font.name, paint.hasGlyph("A"))
            paint.measureText("Reading sample 0123")
        }
        assertEquals(13, widths.size)
        assertTrue(widths.distinct().size > 1)
        assertEquals(null, ReaderFont.Publisher.previewTypeface(assets))
    }

    @Test
    fun migratesLegacyFontNamesOnDisk() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fontKey = stringPreferencesKey("reader_font")
        assertEquals(14, ReaderFont.entries.size)
        val values = ReaderFont.entries.associateBy { it.name } + mapOf(
            "Serif" to ReaderFont.Literata,
            "SansSerif" to ReaderFont.Inter,
            "Monospace" to ReaderFont.JetBrainsMono,
        )
        for ((stored, expected) in values) {
            val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
            try {
                withFontStore(file) { store -> store.edit { it[fontKey] = stored } }
                withFontStore(file, migrate = true) { store ->
                    assertEquals(expected.name, store.data.first()[fontKey])
                }
                withFontStore(file) { store -> assertEquals(expected.name, store.data.first()[fontKey]) }
            } finally {
                file.delete()
            }
        }
    }

    private suspend fun withFontStore(
        file: File,
        migrate: Boolean = false,
        block: suspend (DataStore<Preferences>) -> Unit,
    ) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            block(PreferenceDataStoreFactory.create(
                migrations = if (migrate) listOf(ReaderFontMigration) else emptyList(),
                scope = scope,
            ) { file })
        } finally {
            job.cancelAndJoin()
        }
    }

    @OptIn(ExperimentalReadiumApi::class)
    @Test
    fun mapsTypographyAndLayoutToReadiumWithoutEnablingNormalization() {
        val palette = ReaderTheme.WarmPaper.resolve(false)
        val layout = ReaderLayout(
            font = ReaderFont.OpenDyslexic, fontSize = 125, fontWeight = ReaderWeight.Semibold,
            scroll = true, alignment = ReaderAlignment.Justified, horizontalMargins = 130,
            lineHeight = 170, paragraphSpacing = 70, publisherStyles = false,
        )
        val native = layout.toNavigatorPreferences(palette, fontScale = 1.2)
        assertEquals(FontFamily.OPEN_DYSLEXIC, native.fontFamily)
        assertEquals(1.5, requireNotNull(native.fontSize), 0.001)
        assertEquals(null, native.typeScale)
        assertEquals(1.5, requireNotNull(native.fontWeight), 0.001)
        assertEquals(1.3, requireNotNull(native.pageMargins), 0.001)
        assertEquals(true, native.scroll)
        assertEquals(1.7, requireNotNull(native.lineHeight), 0.001)
        assertEquals(0.7, requireNotNull(native.paragraphSpacing), 0.001)
        assertEquals(TextAlign.JUSTIFY, native.textAlign)
        assertEquals(palette.background, native.backgroundColor?.int)
        assertEquals(palette.text, native.textColor?.int)
        assertEquals(null, native.textNormalization)
    }
    @Test
    fun savedReadingLayoutIsGlobalValidatedAndResetLeavesLibraryPreferences() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val expected = ReaderLayout(
            font = ReaderFont.JetBrainsMono, fontSize = 135, fontWeight = ReaderWeight.Medium,
            lineHeight = 170, paragraphSpacing = 80, scroll = true, verticalMargins = 16,
            horizontalMargins = 130, alignment = ReaderAlignment.Left, publisherStyles = false,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fontKey = stringPreferencesKey("reader_font")
        val sizeKey = intPreferencesKey("reader_font_size_percent")
        val libraryKey = intPreferencesKey("library_grid_columns")
        try {
            withSettings(file) { settings ->
                settings.updateLayout { expected }
                settings.setTheme(ReaderTheme.WarmPaper)
            }
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            val reader = ReaderAppearanceSettings(store, scope)
            val app = ApplicationThemeSettings(store, scope)
            withTimeout(5_000) {
                assertEquals(ReaderAppearance(ReaderTheme.WarmPaper, layout = expected.copy(
                    customLineHeight = 170, customParagraphSpacing = 80,
                )), reader.appearance.filterNotNull().first())
                app.setMode(AppAppearanceMode.Light)
                assertEquals(AppAppearanceMode.Light, app.appearance.first { it.mode == AppAppearanceMode.Light }.mode)
                store.edit { it[fontKey] = "retired-font"; it[sizeKey] = -400; it[libraryKey] = 6 }
                assertEquals(expected.copy(font = ReaderFont.Publisher, fontSize = 100,
                    customLineHeight = 170, customParagraphSpacing = 80),
                    reader.appearance.filterNotNull().first { it.layout.fontSize == 100 }.layout)
                reader.reset()
                assertEquals(ReaderAppearance(), reader.appearance.filterNotNull().first { it.theme == ReaderTheme.FollowSystem })
                assertEquals(AppAppearanceMode.Light, app.appearance.value.mode)
                assertEquals(6, store.data.first()[libraryKey])
            }
        } finally {
            checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
            file.delete()
        }
        Unit
    }
    @Test
    fun globalAppearanceAndFooterPreferencesSurviveADataStoreReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        try {
            withSettings(file) { settings ->
                assertEquals(ReaderAppearance(), settings.appearance.filterNotNull().first())
                settings.setTheme(ReaderTheme.WarmPaper)
                settings.setFullscreen(false)
                settings.setShowPageNumbers(false)
                settings.setShowBattery(false)
            }
            withSettings(file) { settings ->
                assertEquals(
                    ReaderAppearance(ReaderTheme.WarmPaper, fullscreen = false, showPageNumbers = false, showBattery = false),
                    settings.appearance.filterNotNull().first(),
                )
                settings.setTheme(ReaderTheme.AmoledBlack)
                assertEquals(
                    ReaderAppearance(ReaderTheme.AmoledBlack, fullscreen = false, showPageNumbers = false, showBattery = false),
                    settings.appearance.filterNotNull().first { it.theme == ReaderTheme.AmoledBlack },
                )
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun spacingDefaultsRetainCustomValuesAndPublisherRestorePreservesOtherPreferences() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val custom = ReaderLayout(
            font = ReaderFont.Literata, fontSize = 135, fontWeight = ReaderWeight.Medium,
            lineHeight = 180, customLineHeight = 180, paragraphSpacing = 90, customParagraphSpacing = 90,
            scroll = true, horizontalMargins = 130, verticalMargins = 12, alignment = ReaderAlignment.Left,
            publisherStyles = false,
        )
        try {
            withSettings(file) { settings ->
                settings.setTheme(ReaderTheme.WarmPaper)
                settings.setFullscreen(false)
                settings.setShowPageNumbers(false)
                settings.setShowBattery(false)
                settings.updateLayout { custom }
                assertEquals(false, settings.appearance.filterNotNull().first { it.layout.lineHeight == 180 }.layout.publisherStyles)
                settings.updateLayout { it.copy(lineHeight = null, paragraphSpacing = null, alignment = ReaderAlignment.Publisher) }
                val defaults = settings.appearance.filterNotNull().first { it.layout.lineHeight == null }
                assertEquals(true, defaults.layout.publisherStyles)
                assertEquals(180, defaults.layout.customLineHeight)
                assertEquals(90, defaults.layout.customParagraphSpacing)
            }
            withSettings(file) { settings ->
                val defaults = settings.appearance.filterNotNull().first { it.layout.lineHeight == null }
                assertEquals(180, defaults.layout.customLineHeight)
                assertEquals(90, defaults.layout.customParagraphSpacing)
                settings.updateLayout { it.copy(
                    lineHeight = it.customLineHeight, paragraphSpacing = it.customParagraphSpacing, alignment = ReaderAlignment.Left,
                ) }
                val restoredSpacing = settings.appearance.filterNotNull().first { it.layout.lineHeight == 180 }
                assertEquals(90, restoredSpacing.layout.paragraphSpacing)
                settings.restorePublisherFormatting()
                val restored = settings.appearance.filterNotNull().first { it.layout.font == ReaderFont.Publisher }
                assertEquals(ReaderTheme.WarmPaper, restored.theme)
                assertEquals(false, restored.fullscreen)
                assertEquals(false, restored.showPageNumbers)
                assertEquals(false, restored.showBattery)
                assertEquals(ReaderLayout(
                    scroll = true, horizontalMargins = 130, verticalMargins = 12,
                ), restored.layout)
            }
        } finally {
            file.delete()
        }
    }

    private suspend fun withSettings(file: File, block: suspend (ReaderAppearanceSettings) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            withTimeout(5000) { block(ReaderAppearanceSettings(store, scope)) }
        } finally {
            checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
        }
    }
}
