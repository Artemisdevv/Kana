package com.artemis.ebookreader.data.backup

import android.content.Context
import androidx.datastore.preferences.core.*
import com.artemis.ebookreader.data.preferences.*
import com.artemis.ebookreader.data.library.BookFormat
import kotlinx.serialization.json.*

private val strings = setOf("reader_theme", "reader_font", "reader_font_weight", "reader_alignment", "app_theme",
    "app_color_theme", "library_view_mode", "library_book_display_name", "library_sort_by", "library_sort_order")
private val integers = setOf("reader_font_size_percent", "reader_line_height_percent", "reader_custom_line_height_percent",
    "reader_paragraph_spacing_percent", "reader_custom_paragraph_spacing_percent", "reader_horizontal_margin_percent",
    "reader_vertical_margin_dp", "library_grid_columns", "library_file_filter_version")
internal val optIns = setOf("automatic_update_checks", "automatic_online_definitions", "external_history")

internal fun VerifiedBackup.validatePreferences() {
    validatePreferenceFields(reader, settings, pdf)
}

internal fun validatePreferenceFields(reader: JsonObject, settings: JsonObject, pdf: JsonObject) {
    for ((values, allowed) in listOf(reader to readerKeys, settings to appKeys, pdf to pdfKeys)) {
        for ((name, value) in values) {
            if (name !in allowed) continue
            when (name) {
                "library_file_types" -> require(value.jsonArray.size <= 32 &&
                    value.jsonArray.all { it.jsonPrimitive.isString && it.jsonPrimitive.content.length <= 32 })
                in strings -> require(value.jsonPrimitive.isString && value.jsonPrimitive.content.length <= 128)
                in integers -> require(!value.jsonPrimitive.isString && value.jsonPrimitive.int in 0..10000)
                else -> require(!value.jsonPrimitive.isString && value.jsonPrimitive.booleanOrNull != null)
            }
        }
    }
}

private fun supported(name: String, value: JsonElement): Boolean = when (name) {
    "reader_theme" -> ReaderTheme.entries.any { it.key == value.jsonPrimitive.content }
    "reader_font" -> ReaderFont.entries.any { it.name == value.jsonPrimitive.content }
    "reader_font_weight" -> ReaderWeight.entries.any { it.name == value.jsonPrimitive.content }
    "reader_alignment" -> ReaderAlignment.entries.any { it.name == value.jsonPrimitive.content }
    "app_theme" -> AppAppearanceMode.entries.any { it.key == value.jsonPrimitive.content }
    "app_color_theme" -> AppColorTheme.entries.any { it.key == value.jsonPrimitive.content }
    "library_view_mode" -> LibraryViewMode.entries.any { it.key == value.jsonPrimitive.content }
    "library_book_display_name" -> BookDisplayName.entries.any { it.key == value.jsonPrimitive.content }
    "library_sort_by" -> LibrarySortBy.entries.any { it.key == value.jsonPrimitive.content }
    "library_sort_order" -> LibrarySortOrder.entries.any { it.key == value.jsonPrimitive.content }
    "library_file_filter_version" -> value.jsonPrimitive.int in 1..4
    "library_file_types" -> value.jsonArray.isNotEmpty() && value.jsonArray.all {
        BookFormat.fromStorage(it.jsonPrimitive.content) != null
    }
    "library_grid_columns" -> value.jsonPrimitive.int in LibraryLayout.ColumnCounts
    "reader_font_size_percent" -> ReaderScale.FontSize.accepts(value.jsonPrimitive.int)
    "reader_line_height_percent", "reader_custom_line_height_percent" -> ReaderScale.LineHeight.accepts(value.jsonPrimitive.int)
    "reader_paragraph_spacing_percent", "reader_custom_paragraph_spacing_percent" ->
        ReaderScale.ParagraphSpacing.accepts(value.jsonPrimitive.int)
    "reader_horizontal_margin_percent" -> ReaderScale.HorizontalMargins.accepts(value.jsonPrimitive.int)
    "reader_vertical_margin_dp" -> ReaderScale.VerticalMargins.accepts(value.jsonPrimitive.int)
    else -> true
}

internal fun VerifiedBackup.unsupportedKeys() =
    listOf(reader to readerKeys, settings to appKeys, pdf to pdfKeys).flatMap { (values, allowed) ->
        values.keys.filter { it !in allowed || !supported(it, values.getValue(it)) }
    }.toSet()

internal data class PreferenceChanges(val store: Map<String, JsonElement?>, val pdf: Map<String, JsonElement?>)

internal fun VerifiedBackup.preferences(options: RestoreOptions): PreferenceChanges {
    val unsupported = unsupportedKeys()
    val filters = setOf("library_file_types", "library_file_filter_version")
    fun patch(category: Category, allowed: Set<String>, data: JsonObject): Map<String, JsonElement?> {
        if (category !in options.categories) return emptyMap()
        return allowed.filter { key ->
            key !in unsupported && (key !in filters || filters.none { it in unsupported }) &&
                (options.preferenceKeys == null || key in options.preferenceKeys) &&
                (options.replace || key in data) && (key !in optIns || key in data && key in options.preferenceKeys.orEmpty())
        }.associateWith { data[it] }
    }
    return PreferenceChanges(patch(Category.READER, readerKeys, reader) + patch(Category.SETTINGS, appKeys, settings),
        patch(Category.READER, pdfKeys, pdf))
}

internal suspend fun Context.applyRestoredPreferences(changes: PreferenceChanges) {
    if (changes.store.isNotEmpty()) readerAppearanceStore.edit { target ->
        for ((name, value) in changes.store) {
            when {
                value == null -> target.remove(stringPreferencesKey(name))
                name == "library_file_types" -> target[stringSetPreferencesKey(name)] =
                    value.jsonArray.map { it.jsonPrimitive.content }.toSet()
                name in strings -> target[stringPreferencesKey(name)] = value.jsonPrimitive.content
                name in integers -> target[intPreferencesKey(name)] = value.jsonPrimitive.int
                else -> target[booleanPreferencesKey(name)] = value.jsonPrimitive.boolean
            }
        }
    }
    if (changes.pdf.isNotEmpty()) {
        if (changes.store.isNotEmpty()) if (com.artemis.ebookreader.BuildConfig.DEBUG) ProcessDeathInjector.hit(ProcessDeathInjector.Point.BETWEEN_PREFERENCES)
        val editor = getSharedPreferences("pdf_reader", Context.MODE_PRIVATE).edit()
        for ((name, value) in changes.pdf) {
            if (value == null) editor.remove(name) else editor.putBoolean(name, value.jsonPrimitive.boolean)
        }
        check(editor.commit()) { "PDF preferences require recovery" }
    }
}
