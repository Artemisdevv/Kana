package com.artemis.ebookreader.feature.settings

import android.graphics.Typeface
import android.content.res.AssetManager
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.preferences.ReaderAlignment
import com.artemis.ebookreader.data.preferences.ReaderAppearanceSettings
import com.artemis.ebookreader.data.preferences.ReaderFont
import com.artemis.ebookreader.data.preferences.ReaderLayout
import com.artemis.ebookreader.data.preferences.ReaderPalette
import com.artemis.ebookreader.data.preferences.ReaderScale
import com.artemis.ebookreader.data.preferences.ReaderTheme
import com.artemis.ebookreader.data.preferences.ReaderWeight
import com.artemis.ebookreader.feature.reader.ReaderModalSheet
import com.artemis.ebookreader.ui.Motion
import com.artemis.ebookreader.ui.transitionInput
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class ReadingPreferenceTab(@param:StringRes @get:StringRes val label: Int) {
    Appearance(R.string.appearance), Text(R.string.reader_text), Layout(R.string.reader_layout),
}

@Composable
internal fun FontFamilySettingsPage(settings: ReaderAppearanceSettings, scope: CoroutineScope, bottomPadding: Dp) {
    val preferences by settings.appearance.collectAsStateWithLifecycle()
    val current = preferences ?: return
    var saveFailed by remember { mutableStateOf(false) }
    SettingsColumn(bottomPadding) {
        Text(stringResource(R.string.reader_font_family_summary),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp))
        FontFamilyOptions(current.layout.font) { font ->
            scope.launch {
                try {
                    settings.updateLayout { it.copy(font = font) }
                    saveFailed = false
                } catch (_: IOException) {
                    saveFailed = true
                }
            }
        }
        if (saveFailed) Text(stringResource(R.string.reader_preference_save_error), color = MaterialTheme.colorScheme.error)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReadingPreferencesSheet(
    settings: ReaderAppearanceSettings,
    scope: CoroutineScope,
    initialTab: ReadingPreferenceTab,
    fullscreen: Boolean,
    dark: Boolean,
    reflowable: Boolean,
    verticalText: Boolean,
    onDismiss: () -> Unit,
) {
    ReaderModalSheet(
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false),
        fullscreen = fullscreen,
        dark = dark,
        onDismiss = onDismiss,
    ) { bodyModifier ->
        ReadingPreferences(
            settings, scope, bodyModifier, initialTab, reflowable = reflowable,
            verticalText = verticalText, inReader = true,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReadingPreferences(
    settings: ReaderAppearanceSettings,
    scope: CoroutineScope,
    modifier: Modifier = Modifier,
    initialTab: ReadingPreferenceTab = ReadingPreferenceTab.Appearance,
    bottomPadding: Dp = 0.dp,
    reflowable: Boolean = true,
    verticalText: Boolean = false,
    inReader: Boolean = false,
    page: SettingsPage = SettingsPage.Reading,
    onOpenPage: (SettingsPage) -> Unit = {},
) {
    val preferences by settings.appearance.collectAsStateWithLifecycle()
    var tab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    var saveFailed by remember { mutableStateOf(false) }
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var fontSubpage by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = inReader && fontSubpage) { fontSubpage = false }
    fun save(change: suspend () -> Unit) {
        scope.launch {
            try {
                change()
                saveFailed = false
            } catch (_: IOException) {
                saveFailed = true
            }
        }
    }

    val current = preferences ?: return
    val systemDark = isSystemInDarkTheme()
    val palette = current.theme.resolve(systemDark)
    fun edit(change: (ReaderLayout) -> ReaderLayout) = save { settings.updateLayout(change) }
    fun setTheme(theme: ReaderTheme) = save { settings.setTheme(theme) }
    fun setFullscreen(enabled: Boolean) = save { settings.setFullscreen(enabled) }
    fun setPageNumbers(enabled: Boolean) = save { settings.setShowPageNumbers(enabled) }
    fun setBatteryIndicator(enabled: Boolean) = save { settings.setShowBattery(enabled) }
    fun setKeepScreenAwake(enabled: Boolean) = save { settings.setKeepScreenAwake(enabled) }

    if (inReader) {
        val tabState = rememberSaveableStateHolder()
        val tabOffset = with(LocalDensity.current) { 12.dp.roundToPx() }
        val pageOffset = with(LocalDensity.current) { 24.dp.roundToPx() }
        val tabsRunLeftToRight = LocalLayoutDirection.current == LayoutDirection.Ltr
        AnimatedContent(
            targetState = fontSubpage,
            modifier = modifier.fillMaxWidth().clipToBounds(),
            transitionSpec = { Motion.sharedAxis(targetState, pageOffset, Motion.Panel).using(null) },
            label = "Reader preference page",
        ) { showingFonts ->
            Column(Modifier.fillMaxSize().transitionInput(showingFonts == fontSubpage)) {
                if (showingFonts) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { fontSubpage = false }) { Text("‹  ${stringResource(R.string.reader_text)}") }
                        Text(stringResource(R.string.reader_font_family), style = MaterialTheme.typography.titleMedium)
                    }
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        FontFamilyOptions(current.layout.font) { font -> edit { it.copy(font = font) } }
                    }
                } else {
                    PrimaryTabRow(selectedTabIndex = tab.ordinal, containerColor = Color.Transparent) {
                        for (choice in ReadingPreferenceTab.entries) {
                            Tab(selected = choice == tab, onClick = { tab = choice }, text = { Text(stringResource(choice.label)) })
                        }
                    }
                    AnimatedContent(
                        targetState = tab,
                        modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                        transitionSpec = {
                            val towardLaterTab = targetState.ordinal > initialState.ordinal
                            Motion.sharedAxis(towardLaterTab == tabsRunLeftToRight, tabOffset, duration = 160).using(null)
                        },
                        label = "Reader preference tab",
                    ) { displayedTab ->
                        tabState.SaveableStateProvider(displayedTab) {
                            Column(
                                Modifier.fillMaxSize().transitionInput(displayedTab == tab).verticalScroll(rememberScrollState())
                                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottomPadding + 16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                when (displayedTab) {
                                    ReadingPreferenceTab.Appearance -> AppearanceOptions(
                                        current.theme, current.fullscreen, current.showPageNumbers, current.showBattery, inReader,
                                        onTheme = ::setTheme,
                                        onFullscreen = ::setFullscreen,
                                        onPageNumbers = ::setPageNumbers,
                                        onBatteryIndicator = ::setBatteryIndicator,
                                    )
                                    ReadingPreferenceTab.Text -> if (reflowable) TextOptions(
                                        current.layout, ::edit, palette = palette, onOpenFontFamily = { fontSubpage = true },
                                    ) else FixedLayoutNote()
                                    ReadingPreferenceTab.Layout -> {
                                        if (reflowable) LayoutOptions(current.layout, verticalText, ::edit, palette = palette) else FixedLayoutNote()
                                        ReadingBehaviorOptions(current.keepScreenAwake, ::setKeepScreenAwake, inReader = true)
                                    }
                                }
                                if (saveFailed) {
                                    Text(stringResource(R.string.reader_preference_save_error), color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    } else SettingsColumn(bottomPadding, modifier) {
        when (page) {
            SettingsPage.Reading -> {
                PreferenceGroup(null,
                    { Category(SettingsPage.ReaderAppearance, onOpenPage) },
                    { Category(SettingsPage.Typography, onOpenPage) },
                    { Category(SettingsPage.Spacing, onOpenPage) },
                    { Category(SettingsPage.Behavior, onOpenPage) },
                )
                PreferenceGroup(R.string.settings_reset_group,
                    {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.reader_restore_publisher_formatting)) },
                            supportingContent = { Text(stringResource(R.string.reader_restore_publisher_formatting_hint)) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable(role = Role.Button) { save { settings.restorePublisherFormatting() } },
                        )
                    },
                    {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.reader_reset)) },
                            supportingContent = { Text(stringResource(R.string.settings_reset_summary)) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable(role = Role.Button) { confirmReset = true },
                        )
                    },
                )
            }
            SettingsPage.ReaderAppearance -> {
                AppearanceOptions(
                    current.theme, current.fullscreen, current.showPageNumbers, current.showBattery, inReader = false,
                    onTheme = ::setTheme, onFullscreen = ::setFullscreen, onPageNumbers = ::setPageNumbers,
                    onBatteryIndicator = ::setBatteryIndicator,
                )
            }
            SettingsPage.Typography -> TextOptions(current.layout, ::edit, grouped = true,
                onOpenFontFamily = { onOpenPage(SettingsPage.FontFamily) })
            SettingsPage.Spacing -> {
                LayoutOptions(current.layout, verticalText = false, edit = ::edit, grouped = true)
                SpacingOptions(current.layout, ::edit, grouped = true)
            }
            SettingsPage.Behavior -> PreferenceGroup(null,
                { ReadingBehaviorOptions(current.keepScreenAwake, ::setKeepScreenAwake, grouped = true) },
                { PageNumbersOption(current.showPageNumbers, ::setPageNumbers, grouped = true) },
                { BatteryIndicatorOption(current.showBattery, ::setBatteryIndicator, grouped = true) },
            )
            else -> Unit
        }
        if (saveFailed) Text(stringResource(R.string.reader_preference_save_error), color = MaterialTheme.colorScheme.error)
    }
    if (confirmReset) {
        val actionColors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface)
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.reader_reset)) },
            text = { Text(stringResource(R.string.reader_reset_message)) },
            confirmButton = {
                TextButton(onClick = { confirmReset = false; save { settings.reset() } }, colors = actionColors) {
                    Text(stringResource(R.string.reader_reset_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }, colors = actionColors) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun Category(page: SettingsPage, open: (SettingsPage) -> Unit) {
    ListItem(
        modifier = Modifier.clickable(role = Role.Button) { open(page) },
        headlineContent = { Text(stringResource(page.title)) },
        supportingContent = { Text(stringResource(page.summary)) },
        leadingContent = { Icon(painterResource(page.icon), null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = { Icon(painterResource(R.drawable.ic_settings_chevron), null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun SectionLabel(@StringRes label: Int) {
    Text(stringResource(label), Modifier.padding(horizontal = 12.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun PreferenceGroup(@StringRes title: Int?, vararg rows: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (title != null) Box(Modifier.padding(bottom = 5.dp)) { SectionLabel(title) }
        rows.forEachIndexed { index, row ->
            val top = if (index == 0) 24.dp else 6.dp
            val bottom = if (index == rows.lastIndex) 24.dp else 6.dp
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(top, top, bottom, bottom),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) { row() }
        }
    }
}

@Composable
private fun Adjustable(content: @Composable () -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@Composable
private fun AppearanceOptions(
    theme: ReaderTheme,
    fullscreen: Boolean,
    showPageNumbers: Boolean,
    showBattery: Boolean,
    inReader: Boolean,
    onTheme: (ReaderTheme) -> Unit,
    onFullscreen: (Boolean) -> Unit,
    onPageNumbers: (Boolean) -> Unit,
    onBatteryIndicator: (Boolean) -> Unit,
) {
    if (inReader) Text(stringResource(R.string.reader_theme), style = MaterialTheme.typography.titleSmall)
    else SectionLabel(R.string.reader_theme)
    val systemDark = isSystemInDarkTheme()
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(if (inReader) 6.dp else 10.dp)) {
        val followsSystem = theme == ReaderTheme.FollowSystem
        Row(
            Modifier.fillMaxWidth().heightIn(min = if (inReader) 48.dp else 60.dp)
                .then(if (inReader) Modifier else Modifier.clip(MaterialTheme.shapes.large)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow))
                .selectable(followsSystem, role = Role.RadioButton) { onTheme(ReaderTheme.FollowSystem) }
                .then(if (inReader) Modifier else Modifier.padding(horizontal = 16.dp, vertical = 8.dp)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(selected = followsSystem, onClick = null)
            Text(stringResource(R.string.reader_follow_system))
        }
        for (pair in ReaderTheme.entries.drop(1).chunked(2)) {
            Row(Modifier.fillMaxWidth().then(if (inReader) Modifier else Modifier.height(IntrinsicSize.Min)),
                horizontalArrangement = Arrangement.spacedBy(if (inReader) 8.dp else 10.dp)) {
                for (choice in pair) {
                    val selected = choice == theme
                    val palette = choice.resolve(systemDark)
                    Surface(
                        modifier = Modifier.weight(1f)
                            .then(if (inReader) Modifier.heightIn(min = 60.dp) else Modifier.fillMaxHeight().heightIn(min = 96.dp))
                            .selectable(selected, role = Role.RadioButton) { onTheme(choice) },
                        shape = if (inReader) MaterialTheme.shapes.medium else MaterialTheme.shapes.extraLarge,
                        color = Color(palette.background),
                        contentColor = Color(palette.text),
                        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(Modifier.padding(horizontal = if (inReader) 10.dp else 16.dp,
                            vertical = if (inReader) 6.dp else 14.dp),
                            verticalArrangement = Arrangement.spacedBy(if (inReader) 0.dp else 10.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(stringResource(R.string.reader_theme_sample),
                                    style = if (inReader) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall)
                                if (!inReader && selected) Icon(painterResource(R.drawable.ic_theme_selected), null)
                            }
                            Text(stringResource(choice.label),
                                style = if (inReader) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
    if (inReader) {
        ReaderPreferenceSwitch(
            R.string.reader_fullscreen, R.string.reader_fullscreen_hint, fullscreen, onFullscreen,
        )
    } else {
        PreferenceGroup(R.string.ebook_display, {
            ListItem(
                headlineContent = { Text(stringResource(R.string.reader_fullscreen)) },
                trailingContent = { Switch(checked = fullscreen, onCheckedChange = null) },
                modifier = Modifier.toggleable(fullscreen, role = Role.Switch, onValueChange = onFullscreen),
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )
        })
    }
    if (inReader) {
        ReaderPreferenceSwitch(
            R.string.reader_show_page_numbers, R.string.reader_page_numbers_hint, showPageNumbers, onPageNumbers,
        )
        ReaderPreferenceSwitch(
            R.string.reader_show_battery_indicator, R.string.reader_battery_indicator_hint, showBattery, onBatteryIndicator,
        )
    }
}

@Composable
private fun ReaderPreferenceSwitch(
    @StringRes label: Int,
    @StringRes supportingText: Int,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        // These cards always show a label, a description and a switch. A single row can
        // measure them directly without ListItem's intrinsic line-count measurement.
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                .heightIn(min = 72.dp)
                .toggleable(checked, role = Role.Switch, onValueChange = onCheckedChange)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(supportingText),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = checked, onCheckedChange = null)
        }
    }
}

@Composable
private fun PageNumbersOption(showPageNumbers: Boolean, onPageNumbers: (Boolean) -> Unit, grouped: Boolean = false) {
    ListItem(
        headlineContent = { Text(stringResource(R.string.reader_show_page_numbers)) },
        supportingContent = { Text(stringResource(R.string.reader_page_numbers_hint)) },
        trailingContent = { Switch(checked = showPageNumbers, onCheckedChange = null) },
        modifier = Modifier.toggleable(showPageNumbers, role = Role.Switch, onValueChange = onPageNumbers),
        colors = if (grouped) ListItemDefaults.colors(containerColor = Color.Transparent) else ListItemDefaults.colors(),
    )
}

@Composable
private fun BatteryIndicatorOption(showBattery: Boolean, onBatteryIndicator: (Boolean) -> Unit, grouped: Boolean = false) {
    ListItem(
        headlineContent = { Text(stringResource(R.string.reader_show_battery_indicator)) },
        supportingContent = { Text(stringResource(R.string.reader_battery_indicator_hint)) },
        trailingContent = { Switch(checked = showBattery, onCheckedChange = null) },
        modifier = Modifier.toggleable(showBattery, role = Role.Switch, onValueChange = onBatteryIndicator),
        colors = if (grouped) ListItemDefaults.colors(containerColor = Color.Transparent) else ListItemDefaults.colors(),
    )
}

@Composable
private fun ReadingBehaviorOptions(
    keepScreenAwake: Boolean,
    onKeepScreenAwakeChange: (Boolean) -> Unit,
    grouped: Boolean = false,
    inReader: Boolean = false,
) {
    if (!grouped) Text(stringResource(R.string.reader_behavior), style = MaterialTheme.typography.titleSmall)
    if (inReader) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.reader_keep_screen_awake)) },
                    supportingContent = { Text(stringResource(R.string.reader_keep_screen_awake_hint)) },
                    trailingContent = { Switch(checked = keepScreenAwake, onCheckedChange = null) },
                    modifier = Modifier.toggleable(keepScreenAwake, role = Role.Switch) { value ->
                        onKeepScreenAwakeChange(value)
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }
    } else {
        ListItem(
            headlineContent = { Text(stringResource(R.string.reader_keep_screen_awake)) },
            supportingContent = { Text(stringResource(R.string.reader_keep_screen_awake_hint)) },
            trailingContent = { Switch(checked = keepScreenAwake, onCheckedChange = null) },
            modifier = Modifier.toggleable(keepScreenAwake, role = Role.Switch) { value ->
                onKeepScreenAwakeChange(value)
            },
            colors = if (grouped) ListItemDefaults.colors(containerColor = Color.Transparent) else ListItemDefaults.colors(),
        )
    }
}

@Composable
private fun TextOptions(layout: ReaderLayout, edit: ((ReaderLayout) -> ReaderLayout) -> Unit, grouped: Boolean = false, palette: ReaderPalette? = null,
    onOpenFontFamily: () -> Unit = {}) {
    @Composable fun Family() {
        ListItem(
            headlineContent = { Text(stringResource(R.string.reader_font_family)) },
            supportingContent = { Text(stringResource(layout.font.label), fontFamily = layout.font.preview()) },
            trailingContent = { Icon(painterResource(R.drawable.ic_settings_chevron), contentDescription = null) },
            modifier = Modifier.clickable(role = Role.Button, onClick = onOpenFontFamily),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
    @Composable fun Size() {
        ScaleControl(R.string.reader_font_size, ReaderScale.FontSize, layout.fontSize, R.string.reader_percent,
            incrementButtons = true, palette = palette) { value -> edit { it.copy(fontSize = requireNotNull(value)) } }
    }
    @Composable fun Weight() {
        ChoiceMenu(R.string.reader_font_weight, layout.fontWeight, ReaderWeight.entries,
            label = { stringResource(it.label()) }) { value -> edit { it.copy(fontWeight = value) } }
    }
    if (grouped) {
        PreferenceGroup(null, { Family() }, { Adjustable { Size() } }, { Adjustable { Weight() } })
    } else {
        Family()
        Size()
        Weight()
        SpacingOptions(layout, edit, grouped = false, palette = palette)
    }
}

@Composable
private fun SpacingOptions(layout: ReaderLayout, edit: ((ReaderLayout) -> ReaderLayout) -> Unit,
    grouped: Boolean, palette: ReaderPalette? = null) {
    @Composable fun Line() {
        ScaleControl(R.string.reader_line_spacing, ReaderScale.LineHeight, layout.lineHeight, R.string.reader_multiplier,
            retainedValue = layout.customLineHeight, spacingMode = true, collapseDefault = grouped, palette = palette) { value ->
            edit { it.copy(lineHeight = value, customLineHeight = value ?: it.customLineHeight) }
        }
    }
    @Composable fun Paragraph() {
        ScaleControl(R.string.reader_paragraph_spacing, ReaderScale.ParagraphSpacing, layout.paragraphSpacing, R.string.reader_em,
            retainedValue = layout.customParagraphSpacing, spacingMode = true, collapseDefault = grouped, palette = palette) { value ->
            edit { it.copy(paragraphSpacing = value, customParagraphSpacing = value ?: it.customParagraphSpacing) }
        }
    }
    if (grouped) {
        PreferenceGroup(R.string.ebook_text_spacing, { Adjustable { Line() } }, { Adjustable { Paragraph() } })
    } else {
        Line()
        Paragraph()
    }
}

@Composable
private fun LayoutOptions(layout: ReaderLayout, verticalText: Boolean, edit: ((ReaderLayout) -> ReaderLayout) -> Unit,
    grouped: Boolean = false, palette: ReaderPalette? = null) {
    @Composable fun Mode() {
        ChoiceMenu(R.string.reader_reading_mode, layout.scroll || verticalText, listOf(false, true),
            label = { stringResource(if (it) R.string.reader_continuous else R.string.reader_paginated) },
            enabled = !verticalText) { value ->
            edit { it.copy(scroll = value) }
        }
        if (verticalText) Text(stringResource(R.string.reader_vertical_text_note), style = MaterialTheme.typography.bodySmall)
    }
    @Composable fun Horizontal() {
        ScaleControl(R.string.reader_horizontal_margin, ReaderScale.HorizontalMargins, layout.horizontalMargins, R.string.reader_percent, palette = palette) { value ->
            edit { it.copy(horizontalMargins = requireNotNull(value)) }
        }
    }
    @Composable fun Vertical() {
        ScaleControl(R.string.reader_vertical_margin, ReaderScale.VerticalMargins, layout.verticalMargins, R.string.reader_dp, palette = palette) { value ->
            edit { it.copy(verticalMargins = requireNotNull(value)) }
        }
    }
    @Composable fun AlignmentChoice() {
        ChoiceMenu(R.string.reader_text_alignment, layout.alignment, ReaderAlignment.entries,
            label = { stringResource(it.label()) }, enabled = !layout.publisherStyles && !verticalText) { value ->
            edit { it.copy(alignment = value) }
        }
    }
    if (grouped) {
        PreferenceGroup(R.string.ebook_page_layout,
            { Adjustable { Mode() } },
            { Adjustable { Horizontal() } },
            { Adjustable { Vertical() } },
            { Adjustable { AlignmentChoice() } },
        )
    } else {
        Mode()
        Horizontal()
        Vertical()
        AlignmentChoice()
    }
}

@Composable
private fun <T> ChoiceMenu(
    @StringRes title: Int,
    current: T,
    choices: List<T>,
    label: @Composable (T) -> String,
    preview: @Composable (T) -> FontFamily? = { null },
    enabled: Boolean = true,
    markSelection: Boolean = false,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled) {
            Text(label(current), fontFamily = preview(current))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (choice in choices) {
                val isSelected = markSelection && choice == current
                DropdownMenuItem(
                    text = { Text(label(choice), fontFamily = preview(choice)) },
                    onClick = { expanded = false; onSelect(choice) },
                    modifier = if (isSelected) Modifier.semantics { selected = true } else Modifier,
                    trailingIcon = if (isSelected) {
                        { RadioButton(selected = true, onClick = null) }
                    } else null,
                )
            }
        }
    }
}

@Composable
private fun ScaleControl(
    @StringRes title: Int,
    scale: ReaderScale,
    value: Int?,
    @StringRes format: Int,
    enabled: Boolean = true,
    canUseDefault: Boolean = false,
    retainedValue: Int? = null,
    spacingMode: Boolean = false,
    collapseDefault: Boolean = false,
    incrementButtons: Boolean = false,
    palette: ReaderPalette? = null,
    onChange: (Int?) -> Unit,
) {
    var preview by remember { mutableStateOf<Int?>(null) }
    val change by rememberUpdatedState(onChange)
    LaunchedEffect(preview) {
        val next = preview ?: return@LaunchedEffect
        delay(140)
        change(next)
    }
    val shown = preview ?: value
    val position = shown ?: retainedValue ?: scale.default
    val label = stringResource(title)
    val formatted = when {
        shown == null && spacingMode -> stringResource(R.string.reader_default_mode)
        shown == null -> stringResource(R.string.reader_publisher_default)
        format == R.string.reader_multiplier || format == R.string.reader_em -> stringResource(format, shown / 100.0)
        else -> stringResource(format, shown)
    }
    Column {
        @Composable fun SpacingMode() {
            DefaultCustomControl(isCustom = value != null, expanded = collapseDefault) { custom ->
                onChange(if (custom) (retainedValue ?: scale.default) else null)
            }
        }
        if (collapseDefault && LocalDensity.current.fontScale > 1.15f) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            SpacingMode()
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                if (spacingMode) SpacingMode()
                else Text(formatted, style = MaterialTheme.typography.bodySmall)
            }
        }
        @Composable fun Adjustment() {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (spacingMode) Text(formatted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(end = 8.dp))
                if (incrementButtons) {
                    TextButton(onClick = { onChange((position - scale.step).coerceAtLeast(scale.min)) },
                        modifier = Modifier.heightIn(min = 48.dp), enabled = position > scale.min) { Text("A−") }
                }
                Slider(
                    value = position.toFloat(),
                    onValueChange = { preview = it.roundToInt() },
                    onValueChangeFinished = { preview?.let(onChange); preview = null },
                    enabled = enabled && (if (spacingMode) value != null else true),
                    colors = readerSliderColors(palette),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = label },
                    valueRange = scale.min.toFloat()..scale.max.toFloat(),
                    steps = (scale.max - scale.min) / scale.step - 1
                )
                if (incrementButtons) {
                    TextButton(onClick = { onChange((position + scale.step).coerceAtMost(scale.max)) },
                        modifier = Modifier.heightIn(min = 48.dp), enabled = position < scale.max) { Text("A+") }
                }
            }
        }
        if (collapseDefault) {
            AnimatedVisibility(
                visible = value != null,
                enter = expandVertically(Motion.standard(Motion.Panel), expandFrom = Alignment.Top),
                exit = shrinkVertically(Motion.standard(Motion.Panel), shrinkTowards = Alignment.Top),
            ) { Adjustment() }
        } else Adjustment()
        if (canUseDefault && enabled && shown != null) {
            TextButton(onClick = { preview = null; onChange(null) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.reader_use_publisher_default))
            }
        }
    }
}

@Composable
private fun DefaultCustomControl(isCustom: Boolean, expanded: Boolean, onSelect: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val height = if (expanded) maxOf(48.dp, 28.dp * LocalDensity.current.fontScale) else 34.dp
    val widthModifier = when {
        !expanded -> Modifier.padding(horizontal = 6.dp).width(132.dp)
        LocalDensity.current.fontScale > 1.15f -> Modifier.fillMaxWidth()
        else -> Modifier.width(156.dp)
    }
    BoxWithConstraints(
        widthModifier.heightIn(min = height)
            .background(colors.surfaceContainerHighest, androidx.compose.foundation.shape.RoundedCornerShape(50)),
    ) {
        val width = maxWidth / 2
        val x by animateDpAsState(if (isCustom) width else 0.dp, Motion.standard(Motion.Feedback), label = "Spacing mode")
        Box(
            Modifier.offset(x = x).padding(3.dp).size(width = width - 6.dp, height = height - 6.dp)
                .background(colors.secondaryContainer, androidx.compose.foundation.shape.RoundedCornerShape(50)),
        )
        Row(Modifier.fillMaxSize().selectableGroup()) {
            listOf(false to R.string.reader_default_mode, true to R.string.reader_custom_mode).forEach { (custom, label) ->
                Box(Modifier.weight(1f).heightIn(min = height).selectable(isCustom == custom, role = Role.RadioButton) { onSelect(custom) }, contentAlignment = Alignment.Center) {
                    Text(stringResource(label), style = MaterialTheme.typography.labelSmall,
                        color = if (isCustom == custom) colors.onSecondaryContainer else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun FontFamilyOptions(current: ReaderFont, onSelect: (ReaderFont) -> Unit) {
    val groups = listOf(
        R.string.reader_font_publisher_group to listOf(ReaderFont.Publisher),
        R.string.reader_font_serif_group to listOf(ReaderFont.Literata, ReaderFont.Lora, ReaderFont.EBGaramond, ReaderFont.SourceSerif4, ReaderFont.Bitter),
        R.string.reader_font_sans_group to listOf(ReaderFont.Inter, ReaderFont.SourceSans3, ReaderFont.IBMPlexSans),
        R.string.reader_font_monospace_group to listOf(ReaderFont.JetBrainsMono, ReaderFont.Duospace),
        R.string.reader_font_accessibility_group to listOf(ReaderFont.AtkinsonHyperlegible, ReaderFont.AccessibleDfA, ReaderFont.OpenDyslexic),
    )
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val previewText = stringResource(R.string.reader_font_preview_sentence)
        groups.forEach { (heading, fonts) ->
            Text(stringResource(heading), style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 12.dp, top = 8.dp).semantics { heading() },
                color = MaterialTheme.colorScheme.primary)
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    fonts.forEachIndexed { index, font ->
                        if (index > 0) SettingsDivider()
                        ListItem(
                            headlineContent = { Text(stringResource(font.label)) },
                            supportingContent = { if (font != ReaderFont.Publisher) Text(previewText, fontFamily = font.preview()) },
                            trailingContent = { if (font == current) RadioButton(selected = true, onClick = null) },
                            modifier = Modifier.selectable(font == current, role = Role.RadioButton) { onSelect(font) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FixedLayoutNote() {
    Text(stringResource(R.string.reader_fixed_layout), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun readerSliderColors(palette: ReaderPalette? = null) = SliderDefaults.colors(
    activeTrackColor = palette?.let { Color(it.sliderThumb) } ?: MaterialTheme.colorScheme.primary,
    inactiveTrackColor = palette?.let { Color(it.sliderInactiveTrack) } ?: MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
    thumbColor = palette?.let { Color(it.sliderThumb) } ?: MaterialTheme.colorScheme.primary,
    disabledActiveTrackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f),
    disabledInactiveTrackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f),
    disabledThumbColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f),
)

@Composable
private fun ReaderFont.preview(): FontFamily? {
    val assets = LocalContext.current.assets
    return remember(assets, this) { previewTypeface(assets)?.let { FontFamily(it) } }
}

internal fun ReaderFont.previewTypeface(assets: AssetManager): Typeface? {
    val path = when (this) {
        ReaderFont.Publisher -> return null
        ReaderFont.AccessibleDfA -> "readium/readium-css/fonts/AccessibleDfA.otf"
        ReaderFont.Duospace -> "readium/readium-css/fonts/iAWriterDuospace-Regular.ttf"
        ReaderFont.OpenDyslexic -> "readium/fonts/OpenDyslexic-Regular.otf"
        else -> "${checkNotNull(bundled).assetPath}/regular.ttf"
    }
    return if (Build.VERSION.SDK_INT >= 26 && bundled?.weightRange != null) {
        Typeface.Builder(assets, path)
            .setFontVariationSettings("'wght' 400")
            .build() ?: Typeface.createFromAsset(assets, path)
    } else {
        Typeface.createFromAsset(assets, path)
    }
}

private fun ReaderWeight.label(): Int = when (this) {
    ReaderWeight.Publisher -> R.string.reader_publisher_default
    ReaderWeight.Regular -> R.string.reader_weight_regular
    ReaderWeight.Medium -> R.string.reader_weight_medium
    ReaderWeight.Semibold -> R.string.reader_weight_semibold
}

private fun ReaderAlignment.label(): Int = when (this) {
    ReaderAlignment.Publisher -> R.string.reader_publisher_default
    ReaderAlignment.Left -> R.string.reader_left_aligned
    ReaderAlignment.Justified -> R.string.reader_justified
}
