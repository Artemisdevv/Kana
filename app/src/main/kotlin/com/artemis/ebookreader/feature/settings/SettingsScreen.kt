package com.artemis.ebookreader.feature.settings

import com.artemis.ebookreader.pdf.PdfCapability
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.animation.animateColorAsState
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffold
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldDefaults
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.ThreePaneScaffoldDestinationItem
import androidx.compose.material3.adaptive.layout.calculateThreePaneScaffoldValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.dictionary.WORDNET_LICENSE_ASSET
import com.artemis.ebookreader.data.dictionary.OEWN_LICENSE_ASSET
import com.artemis.ebookreader.data.preferences.ApplicationThemeSettings
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.preferences.LibraryLayout
import com.artemis.ebookreader.data.preferences.ReaderAppearanceSettings
import com.artemis.ebookreader.data.preferences.ReaderFont
import com.artemis.ebookreader.feature.library.LibraryLayoutOptions
import com.artemis.ebookreader.feature.library.LibraryDisplayNameOptions
import com.artemis.ebookreader.feature.library.LibrarySortingOptions
import com.artemis.ebookreader.feature.library.LibrarySortOptions
import com.artemis.ebookreader.feature.library.LibraryViewModel
import com.artemis.ebookreader.ui.Motion
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal enum class SettingsPage(
    @param:StringRes @get:StringRes val title: Int,
    @param:StringRes @get:StringRes val summary: Int,
    @param:DrawableRes @get:DrawableRes val icon: Int,
) {
    Appearance(R.string.appearance, R.string.settings_appearance_summary, R.drawable.ic_contrast),
    Reading(R.string.settings_epub_preferences, R.string.settings_reading_summary, R.drawable.ic_book),
    Pdf(R.string.settings_pdf_preferences, R.string.settings_pdf_summary, R.drawable.ic_settings_document),
    Library(R.string.settings_library_preferences, R.string.settings_library_summary, R.drawable.ic_grid),
    Dictionary(R.string.dictionary_title, R.string.dictionary_settings_summary, R.drawable.ic_search),
    Backup(R.string.settings_backup, R.string.backup_summary, R.drawable.ic_settings_backup),
    CreateBackup(R.string.backup_config, R.string.backup_summary, R.drawable.ic_settings_backup),
    RestoreBackup(R.string.restore_config, R.string.backup_summary, R.drawable.ic_settings_backup),
    Storage(R.string.settings_storage, R.string.settings_storage_summary, R.drawable.ic_settings_storage),
    Updates(R.string.settings_updates_page, R.string.settings_updates_page_summary, R.drawable.ic_settings_updates),
    About(R.string.settings_about, R.string.settings_about_summary, R.drawable.ic_settings_info),
    WhatsNew(R.string.update_whats_new, R.string.update_installed_label, R.drawable.ic_settings_updates),
    Licenses(R.string.settings_licenses, R.string.settings_licenses_summary, R.drawable.ic_settings_license),
    ReaderAppearance(R.string.appearance, R.string.ebook_appearance_summary, R.drawable.ic_ebook_palette),
    Typography(R.string.ebook_typography, R.string.ebook_typography_summary, R.drawable.ic_ebook_typography),
    Spacing(R.string.ebook_spacing, R.string.ebook_spacing_summary, R.drawable.ic_ebook_align),
    Behavior(R.string.reader_behavior, R.string.ebook_behavior_summary, R.drawable.ic_book),
    FontFamily(R.string.reader_font_family, R.string.reader_font_family_summary, R.drawable.ic_book);

    val parent: SettingsPage? get() = when (this) {
        CreateBackup, RestoreBackup -> Backup
        WhatsNew, Licenses -> About
        FontFamily -> Typography
        ReaderAppearance, Typography, Spacing, Behavior -> Reading
        else -> null
    }
}

@Composable
internal fun SettingsScreen(
    page: SettingsPage?,
    readerAppearance: ReaderAppearanceSettings,
    appAppearance: ApplicationThemeSettings,
    updates: UpdateController,
    library: LibraryViewModel,
    libraryLayout: LibraryLayout,
    scope: CoroutineScope,
    bottomPadding: Dp,
    onOpenPage: (SettingsPage) -> Unit,
    onShowUpdate: () -> Unit,
    importing: Boolean,
    onImportBook: () -> Unit,
    onScan: () -> Unit,
    onBackground: () -> Unit = {},
    selectedPage: SettingsPage? = null,
    wide: Boolean = false,
) {
    val updaterStatus by updates.status.collectAsStateWithLifecycle()
    val updateIndicator = updaterStatus is UpdateStatus.Available || updaterStatus is UpdateStatus.Ready
    if (page == SettingsPage.Reading || page?.parent == SettingsPage.Reading) {
        ReadingPreferences(readerAppearance, scope, Modifier.fillMaxSize(), bottomPadding = bottomPadding,
            page = requireNotNull(page), onOpenPage = onOpenPage)
        return
    }
    if (page == SettingsPage.FontFamily) {
        FontFamilySettingsPage(readerAppearance, scope, bottomPadding)
        return
    }
    if (page == SettingsPage.CreateBackup || page == SettingsPage.RestoreBackup) {
        ArchiveSettings(page, onOpenPage, onBackground, Modifier.navigationBarsPadding())
        return
    }
    SettingsColumn(bottomPadding) {
        when (page) {
            null -> SettingsLanding(selectedPage, onOpenPage, updates.installedVersion, updateIndicator, if (importing) null else onScan)
            SettingsPage.Appearance -> ApplicationAppearance(appAppearance, scope)
            SettingsPage.Pdf -> if (PdfCapability.available) PdfPreferences() else Text(stringResource(com.artemis.ebookreader.pdf.R.string.pdf_unavailable))
            SettingsPage.Library -> {
                SettingsGroup(R.string.library_layout) {
                    LibraryLayoutOptions(libraryLayout, library::setViewMode, library::setGridColumns, showDividers = true, wide = wide)
                }
                SettingsGroup(R.string.library_display_name) { LibraryDisplayNameOptions(library) }
                SettingsGroup(R.string.library_sorting) { LibrarySortingOptions(library) }
            }
            SettingsPage.Dictionary -> DictionarySettingsPage()
            SettingsPage.Backup -> ArchiveOverview(onOpenPage, onBackground)
            SettingsPage.CreateBackup, SettingsPage.RestoreBackup -> Unit
            SettingsPage.Storage -> StorageSettings(importing, onImportBook)
            SettingsPage.Updates -> UpdateSettingsPage(updates, onShowUpdate)
            SettingsPage.About -> ApplicationInfo(updates.installedVersion, onOpenPage)
            SettingsPage.WhatsNew -> {
                SettingsBrand(updates.installedVersion)
                InstalledNotes(updates.installedVersion)
            }
            SettingsPage.Licenses -> OpenSourceLicenses()
            SettingsPage.Reading, SettingsPage.ReaderAppearance, SettingsPage.Typography,
            SettingsPage.Spacing, SettingsPage.Behavior -> Unit
        }
    }
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
internal fun SettingsSplitPane(
    page: SettingsPage?,
    directive: PaneScaffoldDirective,
    list: @Composable () -> Unit,
    detail: @Composable () -> Unit,
) {
    val value = calculateThreePaneScaffoldValue(
        maxHorizontalPartitions = 2,
        adaptStrategies = ListDetailPaneScaffoldDefaults.adaptStrategies(),
        currentDestination = ThreePaneScaffoldDestinationItem(
            if (page == null) ListDetailPaneScaffoldRole.List else ListDetailPaneScaffoldRole.Detail,
            page,
        ),
    )
    ListDetailPaneScaffold(
        directive = directive.copy(maxHorizontalPartitions = 2, horizontalPartitionSpacerSize = 12.dp),
        value = value,
        modifier = Modifier.widthIn(max = 1112.dp).fillMaxSize(),
        listPane = { Column(Modifier.preferredWidth(352.dp).fillMaxSize()) { list() } },
        detailPane = { detail() },
    )
}

@Composable
internal fun SettingsColumn(bottomPadding: Dp, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottomPadding + 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

@Composable
internal fun SettingsGroup(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(title),
            modifier = Modifier.padding(horizontal = 12.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(content = content)
        }
    }
}

@Composable
internal fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
}

@Composable
private fun SettingsLanding(selectedPage: SettingsPage?, onOpenPage: (SettingsPage) -> Unit, version: String, updateIndicator: Boolean, onScan: (() -> Unit)?) {
    SettingsBrand(version)
    SettingsPageGroup(R.string.settings_preferences_group,
        listOf(SettingsPage.Appearance, SettingsPage.Reading, SettingsPage.Pdf, SettingsPage.Library)
            .filter { it != SettingsPage.Pdf || PdfCapability.available }
            .map { it.entry(onOpenPage) }, selectedPage)
    SettingsPageGroup(R.string.settings_data_group, listOf(
        SettingsPage.Storage.entry(onOpenPage),
        SettingsPage.Backup.entry(onOpenPage),
        SettingsEntry(R.string.folder_title, R.string.folder_summary, R.drawable.ic_scan_folder, action = onScan),
    ), selectedPage)
    SettingsPageGroup(R.string.settings_general_group, listOf(
        SettingsPage.Dictionary.entry(onOpenPage), SettingsPage.Updates.entry(onOpenPage).copy(indicator = updateIndicator), SettingsPage.About.entry(onOpenPage),
    ), selectedPage)
}

@Composable
private fun DictionarySettingsPage() {
    val context = LocalContext.current
    val app = context.applicationContext as EBookReaderApplication
    val automatic by app.dictionarySettings.automatic.collectAsStateWithLifecycle()
    SettingsPageGroup(R.string.dictionary_title, listOf(
        SettingsEntry(R.string.dictionary_automatic, R.string.dictionary_automatic_summary, R.drawable.ic_search,
            checked = automatic ?: true, action = automatic?.let { enabled ->
                { app.scope.launch {
                    try { app.dictionarySettings.setAutomatic(!enabled) }
                    catch (_: IOException) { Toast.makeText(context, R.string.reader_preference_save_error, Toast.LENGTH_SHORT).show() }
                } }
            }),
    ))
}

@Composable
private fun SettingsBrand(version: String, @StringRes description: Int? = null) {
    val useArtworkColors = LocalContext.current.resources.getBoolean(R.bool.kana_brand_uses_artwork_colors)
    Column(
        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.height(120.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(96.dp).background(colorResource(R.color.kana_brand_tile), RoundedCornerShape(24.dp)))
            Image(
                painter = painterResource(R.drawable.kana_brand_foreground),
                contentDescription = null,
                modifier = Modifier.size(144.dp),
                colorFilter = if (useArtworkColors) null else ColorFilter.tint(MaterialTheme.colorScheme.onSurface),
            )
        }
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
        Text(
            stringResource(R.string.settings_brand_version, version),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (description != null) {
            Text(
                stringResource(description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun UpdateSettingsPage(updates: UpdateController, onShowUpdate: () -> Unit) {
    val automatic by updates.automatic.collectAsStateWithLifecycle(initialValue = true)
    val status by updates.status.collectAsStateWithLifecycle()
    SettingsGroup(R.string.update_installed_label) {
        ListItem(headlineContent = { Text(stringResource(R.string.update_installed_label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) },
            supportingContent = { Text(updates.installedVersion, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent))
    }
    SettingsGroup(R.string.update_status_card_title) {
        ListItem(headlineContent = { Text(stringResource(when (status) {
            UpdateStatus.Idle -> R.string.update_status_idle
            UpdateStatus.Checking -> R.string.update_checking
            UpdateStatus.Current -> R.string.update_current
            is UpdateStatus.Available -> R.string.update_available
            is UpdateStatus.Downloading -> R.string.update_downloading
            is UpdateStatus.Ready -> R.string.update_status_ready
            is UpdateStatus.PreparingInstall -> R.string.update_verifying
            is UpdateStatus.Installing -> R.string.update_installing
            is UpdateStatus.Failed -> R.string.update_failed
        })) }, supportingContent = { Text(when (val current = status) {
            UpdateStatus.Idle -> stringResource(R.string.update_check_summary)
            UpdateStatus.Checking -> stringResource(R.string.update_status_checking_description)
            UpdateStatus.Current -> stringResource(R.string.update_status_current_description)
            is UpdateStatus.Available -> stringResource(R.string.update_version, current.release.version)
            is UpdateStatus.Downloading -> stringResource(R.string.update_progress, (current.bytes * 100 / current.release.size).toInt())
            is UpdateStatus.Ready -> stringResource(R.string.update_version, current.release.version)
            is UpdateStatus.PreparingInstall -> stringResource(R.string.update_status_preparing_description)
            is UpdateStatus.Installing -> stringResource(R.string.update_status_installing_description)
            is UpdateStatus.Failed -> stringResource(R.string.update_status_failed_description)
        }) },
            leadingContent = { Icon(painterResource(R.drawable.ic_settings_updates), contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            trailingContent = { Icon(painterResource(R.drawable.ic_settings_chevron), contentDescription = null) },
            modifier = Modifier.clickable(role = Role.Button, onClick = onShowUpdate),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent))
    }
    SettingsPageGroup(R.string.settings_update_options, listOf(SettingsEntry(R.string.update_automatic_new, R.string.update_automatic_new_summary, R.drawable.ic_settings_updates,
        checked = automatic, action = { updates.setAutomatic(!automatic) })))
}

internal data class SettingsEntry(
    @param:StringRes val title: Int,
    @param:StringRes val summary: Int?,
    @param:DrawableRes val icon: Int,
    val page: SettingsPage? = null,
    val checked: Boolean? = null,
    val action: (() -> Unit)? = null,
    val indicator: Boolean = false,
)

private fun SettingsPage.entry(onOpenPage: (SettingsPage) -> Unit): SettingsEntry =
    SettingsEntry(title, summary, icon, this, action = { onOpenPage(this) })

@Composable
internal fun SettingsPageGroup(
    @StringRes heading: Int,
    entries: List<SettingsEntry>,
    selectedPage: SettingsPage? = null,
) {
    SettingsGroup(heading) {
        for ((index, entry) in entries.withIndex()) {
            val isSelected = entry.page != null && entry.page == selectedPage
            val colors = MaterialTheme.colorScheme
            val rowColor by animateColorAsState(
                if (isSelected) colors.secondaryContainer else Color.Transparent,
                Motion.standard(Motion.Feedback),
                label = "Settings selection",
            )
            if (index > 0) SettingsDivider()
            ListItem(
                headlineContent = { Text(stringResource(entry.title)) },
                supportingContent = entry.summary?.let { summary -> { Text(stringResource(summary)) } },
                leadingContent = { Icon(painterResource(entry.icon), contentDescription = null) },
                trailingContent = entry.action?.let {
                    {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (entry.indicator) Surface(Modifier.size(8.dp), shape = CircleShape, color = MaterialTheme.colorScheme.primary) {}
                            if (entry.checked != null) Switch(checked = entry.checked, onCheckedChange = null)
                            else Icon(painterResource(R.drawable.ic_settings_chevron), contentDescription = null)
                        }
                    }
                },
                modifier = Modifier.then(entry.action?.let { action ->
                    if (entry.checked != null) Modifier.toggleable(entry.checked, role = Role.Switch) { action() }
                    else Modifier.clickable(role = Role.Button, onClick = action)
                } ?: Modifier)
                    .then(if (isSelected) Modifier.semantics { selected = true } else Modifier),
                colors = ListItemDefaults.colors(
                    containerColor = rowColor,
                    headlineColor = if (isSelected) colors.onSecondaryContainer else if (entry.action == null) colors.onSurfaceVariant else colors.onSurface,
                    supportingColor = if (isSelected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    leadingIconColor = if (isSelected) colors.onSecondaryContainer else if (entry.action == null) colors.onSurfaceVariant else colors.primary,
                    trailingIconColor = if (isSelected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                ),
            )
        }
    }
}

@Composable
private fun SettingsDetail(@StringRes title: Int, detail: String) {
    ListItem(
        headlineContent = { Text(stringResource(title)) },
        supportingContent = { Text(detail) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun ApplicationInfo(version: String, onOpenPage: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    fun externalEntry(@StringRes title: Int, @StringRes summary: Int, @DrawableRes icon: Int, url: String?): SettingsEntry =
        SettingsEntry(title, if (url == null) R.string.settings_feature_unavailable else summary, icon, action = url?.let { destination ->
            {
                try {
                    browser.openUri(destination)
                } catch (_: IllegalArgumentException) {
                    Toast.makeText(context, R.string.settings_link_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
        })

    SettingsBrand(version, R.string.settings_about_description)
    SettingsGroup(R.string.settings_app_information) {
        SettingsDetail(R.string.app_name, stringResource(R.string.settings_app_description))
    }
    SettingsPageGroup(R.string.settings_links_group, listOf(
        externalEntry(R.string.settings_github, R.string.settings_github_summary, R.drawable.ic_settings_code, SettingsLinks.repository),
        externalEntry(R.string.settings_issue, R.string.settings_issue_summary, R.drawable.ic_settings_issue, SettingsLinks.issues),
        externalEntry(R.string.settings_gpl, R.string.settings_copyright, R.drawable.ic_settings_license, SettingsLinks.license),
        SettingsPage.WhatsNew.entry(onOpenPage),
        SettingsPage.Licenses.entry(onOpenPage),
    ))
}

private data class License(val name: String, val identifier: String, val location: String)

private val licenses = listOf(
    License("Readium Kotlin Toolkit", "BSD-3-Clause", "licenses/Readium.txt"),
    License("AndroidX · Jetpack Compose, Room, DataStore", "Apache-2.0", "https://github.com/androidx/androidx/blob/androidx-main/LICENSE.txt"),
    License("Kotlin", "Apache-2.0", "https://github.com/JetBrains/kotlin/blob/master/license/LICENSE.txt"),
    License("Kotlin coroutines", "Apache-2.0", "https://github.com/Kotlin/kotlinx.coroutines/blob/master/LICENSE.txt"),
    License("Android Java API desugaring", "GPL-2.0 with Classpath Exception", "https://github.com/google/desugar_jdk_libs/blob/master/LICENSE"),
)

private val toolkitFonts = listOf(
    License("AccessibleDfA", "OFL-1.1", "readium/readium-css/fonts/LICENSE-AccessibleDfa"),
    License("iA Writer Duospace", "OFL-1.1", "readium/readium-css/fonts/LICENSE-IaWriterDuospace.md"),
    License("OpenDyslexic", "CC BY 3.0 and Bitstream", "licenses/OpenDyslexic.txt"),
)

@Composable
private fun OpenSourceLicenses() {
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    var selectedLicense by remember { mutableStateOf<License?>(null) }
    val onSelect: (License) -> Unit = { license ->
        if (license.location.startsWith("https://")) {
            try {
                browser.openUri(license.location)
            } catch (_: IllegalArgumentException) {
                Toast.makeText(context, R.string.settings_license_unavailable, Toast.LENGTH_SHORT).show()
            }
        } else {
            selectedLicense = license
        }
    }
    SettingsGroup(R.string.settings_libraries) {
        for ((index, license) in licenses.withIndex()) {
            if (index > 0) SettingsDivider()
            LicenseRow(license, onSelect)
        }
    }
    SettingsGroup(R.string.settings_dictionary_sources) {
        LicenseRow(
            License(
                stringResource(R.string.dictionary_wordnet), "CC BY 4.0",
                OEWN_LICENSE_ASSET,
            ),
            onSelect,
        )
        SettingsDivider()
        LicenseRow(License("Princeton WordNet", "WordNet License", WORDNET_LICENSE_ASSET), onSelect)
        SettingsDivider()
        LicenseRow(
            License(stringResource(R.string.dictionary_online_provider), "Wiktionary · CC BY-SA", "https://dictionaryapi.dev/"),
            onSelect,
        )
    }
    SettingsGroup(R.string.settings_bundled_fonts) {
        for ((index, font) in ReaderFont.entries.filter { it.bundled != null }.withIndex()) {
            if (index > 0) SettingsDivider()
            val assetPath = checkNotNull(font.bundled).assetPath
            LicenseRow(License(stringResource(font.label), "OFL-1.1", "$assetPath/OFL.txt"), onSelect)
        }
        for (font in toolkitFonts) {
            SettingsDivider()
            LicenseRow(font, onSelect)
        }
    }
    selectedLicense?.let { license ->
        val unavailable = stringResource(R.string.settings_license_read_failed)
        val licenseText = remember(context, license.location, unavailable) {
            try {
                context.assets.open(license.location).bufferedReader().use { it.readText() }
            } catch (_: IOException) {
                unavailable
            }
        }
        AlertDialog(
            onDismissRequest = { selectedLicense = null },
            title = { Text(license.name) },
            text = { Text(licenseText, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(
                    onClick = { selectedLicense = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                ) { Text(stringResource(R.string.close)) }
            },
        )
    }
}

@Composable
private fun LicenseRow(license: License, onSelect: (License) -> Unit) {
    ListItem(
        headlineContent = { Text(license.name) },
        supportingContent = { Text(license.identifier) },
        trailingContent = { Icon(painterResource(R.drawable.ic_settings_chevron), contentDescription = null) },
        modifier = Modifier.clickable(role = Role.Button) { onSelect(license) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

