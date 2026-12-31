package com.artemis.ebookreader.app

import com.artemis.ebookreader.pdf.PdfCapability
import android.widget.Toast
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.preferences.AppAppearanceMode
import com.artemis.ebookreader.data.preferences.ReaderTheme
import com.artemis.ebookreader.feature.library.FolderScan
import com.artemis.ebookreader.feature.library.FolderSession
import com.artemis.ebookreader.feature.settings.*
import com.artemis.ebookreader.ui.Motion
import com.artemis.ebookreader.ui.transitionInput
import kotlinx.coroutines.*

@Composable
internal fun Onboarding(app: EBookReaderApplication, folders: FolderSession, step: SetupStep) {
    val archives = app.archives
    val setup = archives.onboarding
    val panel by archives.panel.collectAsStateWithLifecycle()
    val open by archives.open.collectAsStateWithLifecycle()
    var archive by rememberSaveable { mutableStateOf(false) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    val folderRequest by folders.open.collectAsStateWithLifecycle()
    LaunchedEffect(folderRequest) {
        folderRequest?.let {
            if (folders.open.compareAndSet(it, null) && it == folders.token) scanning = true
        }
    }
    val folderEntry by folders.entry.collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(open) {
        if (open) {
            archives.open.value = false
            setup.move(SetupStep.Restore)
            archive = true
        }
    }

    // A null destination hosts only the existing restore page, outside normal Settings.
    val destination = if (archive) null else step
    val motion = remember { SeekableTransitionState(destination) }
    val transition = rememberTransition(motion, label = "Onboarding")
    LaunchedEffect(destination) { motion.animateTo(destination) }
    val previous = if (archive) SetupStep.Restore else step.previous
    fun back() {
        if (archive) {
            archives.discardPreview()
            archive = false
        }
        else if (previous != null) setup.move(previous)
    }
    PredictiveBackHandler(enabled = previous != null && !scanning) { events ->
        try {
            events.collect { motion.seekTo(it.progress, previous) }
            back()
        } catch (_: CancellationException) {
            withContext(NonCancellable) { motion.animateTo(destination) }
        }
    }
    val offset = with(LocalDensity.current) { 96.dp.roundToPx() }
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            transition.AnimatedContent(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxSize(),
                transitionSpec = {
                    val forward = targetState == null ||
                        (targetState?.ordinal ?: 0) > (initialState?.ordinal ?: Int.MAX_VALUE)
                    Motion.sharedAxis(forward == ltr, offset).using(null)
                },
            ) { page ->
                Column(Modifier.fillMaxSize().transitionInput(page == destination)) {
                    if (page != SetupStep.Welcome) {
                        Row(Modifier.padding(start = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(::back) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.navigate_back))
                            }
                            if (page != null && folderEntry != null) TextButton(onClick = { scanning = true }) {
                                Text(folderEntry.orEmpty(), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                            if (page == null) Text(stringResource(R.string.restore_config),
                                style = MaterialTheme.typography.titleLarge)
                        }
                    }
                    if (page == null) {
                        ArchiveSettings(SettingsPage.RestoreBackup, {}, {
                            if (step.afterRestoreInBackground() == SetupStep.Done) setup.finish()
                            archive = false
                        })
                    } else {
                        SetupPage(app, page, panel is Panel.Running, onNext = {
                            if (page == step && !archive) when (page) {
                                SetupStep.Restore -> archive = true
                                SetupStep.Books -> scanning = true
                                SetupStep.Ready -> app.scope.launch(Dispatchers.IO) { setup.finish() }
                                else -> setup.move(page.next)
                            }
                        }, onSkip = {
                            if (archives.panel.value !is Panel.Running) {
                                if (page == SetupStep.Restore) archives.dismiss()
                                setup.move(page.next)
                            }
                        })
                    }
                }
            }
        }
    }
    if (scanning) FolderScan(folders, pickImmediately = true) { result ->
        scanning = false
        if (setup.step.value == SetupStep.Books) setup.move(SetupStep.Books.afterFolder(result))
    }
}

@Composable
private fun SetupPage(
    app: EBookReaderApplication, page: SetupStep, running: Boolean,
    onNext: () -> Unit, onSkip: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val title = when (page) {
        SetupStep.Welcome -> "Made for reading."
        SetupStep.Restore -> "Pick up where you left off."
        SetupStep.Books -> "From folder to library."
        SetupStep.Personalize -> "Make it yours."
        SetupStep.Ready -> "Your next chapter awaits."
        SetupStep.Done -> return
    }
    val description = when (page) {
        SetupStep.Welcome -> "A thoughtfully designed offline ebook reader."
        SetupStep.Restore -> "Already used Kana? Restore your library and preferences from a backup."
        SetupStep.Books -> "Let Kana discover your books. Choose what to import and make yourself at home."
        SetupStep.Personalize -> "A little personalization for a more comfortable reading experience."
        else -> "You're all set. Find a comfortable spot and enjoy your books."
    }
    val action = when (page) {
        SetupStep.Welcome -> "Get started"
        SetupStep.Restore -> "Choose backup"
        SetupStep.Books -> "Choose folder"
        SetupStep.Personalize -> "Continue"
        else -> "Start reading"
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            when (page) {
                SetupStep.Welcome -> {
                    Spacer(Modifier.height(72.dp))
                    KanaLauncherIcon()
                    Text("Kana", Modifier.padding(top = 12.dp), style = type.displaySmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(64.dp))
                }
                SetupStep.Books -> FolderIllustration()
                SetupStep.Personalize -> Spacer(Modifier.height(8.dp))
                else -> {
                    Spacer(Modifier.height(64.dp))
                    Box(Modifier.size(104.dp).background(colors.secondaryContainer, RoundedCornerShape(32.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(painterResource(if (page == SetupStep.Restore) R.drawable.ic_settings_backup else R.drawable.ic_book),
                            null, Modifier.size(48.dp), tint = colors.onSecondaryContainer)
                    }
                    Spacer(Modifier.height(48.dp))
                }
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, Modifier.semantics { heading() }, style = type.headlineLarge, fontWeight = FontWeight.SemiBold)
                Text(description, style = type.bodyLarge, color = colors.onSurfaceVariant)
                if (page == SetupStep.Welcome) {
                    Text(if (PdfCapability.available) "EPUB, PDF, MOBI, AZW3 and FB2." else "EPUB, MOBI, AZW3 and FB2.", style = type.bodyLarge, color = colors.onSurfaceVariant)
                    Text("No accounts. No ads. Just reading.", Modifier.padding(top = 8.dp),
                        style = type.bodyLarge, fontWeight = FontWeight.Medium)
                }
                if (page == SetupStep.Personalize) Preferences(app)
            }
        }
        Column(Modifier.padding(top = 32.dp, bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Button(onNext, Modifier.fillMaxWidth().heightIn(min = 56.dp), shape = CircleShape) {
                Text(action, style = type.titleMedium, textAlign = TextAlign.Center)
            }
            if (page == SetupStep.Restore || page == SetupStep.Books) {
                TextButton(onSkip, enabled = !running) { Text("Skip for now") }
            }
            if (page == SetupStep.Personalize) Text("You can change these anytime.",
                Modifier.padding(top = 10.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
            Row(Modifier.padding(top = 20.dp).semantics { contentDescription = "Step ${page.ordinal + 1} of 5" },
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(5) { index ->
                    val active = index == page.ordinal
                    Spacer(Modifier.size(if (active) 24.dp else 7.dp, 7.dp)
                        .background(if (active) colors.primary else colors.outlineVariant, CircleShape))
                }
            }
        }
    }
}

@Composable
private fun FolderIllustration() {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(vertical = 44.dp).widthIn(max = 320.dp)) {
        Canvas(Modifier.fillMaxWidth().height(104.dp)) {
            val unit = minOf(size.width / 320, size.height / 104)
            val left = size.width / 4
            val right = left * 3
            val radius = CornerRadius(7 * unit)
            drawRoundRect(colors.primary, Offset(left - 42 * unit, 22 * unit), Size(37 * unit, 32 * unit), radius)
            drawRoundRect(colors.primary, Offset(left - 42 * unit, 30 * unit), Size(84 * unit, 54 * unit), radius)
            drawRoundRect(colors.primaryContainer, Offset(left - 42 * unit, 40 * unit), Size(84 * unit, 44 * unit), radius)
            fun point(x: Int, y: Int) = Offset(center.x + x * unit, y * unit)
            for (end in listOf(point(-16, 54), point(6, 44), point(6, 64))) {
                drawLine(colors.outline, point(16, 54), end, 3 * unit, StrokeCap.Round)
            }
            listOf(colors.primary, colors.secondary, colors.tertiary).forEachIndexed { i, color ->
                val x = right + (i - 1) * 25 * unit
                val top = listOf(21, 13, 28)[i] * unit
                drawRoundRect(color, Offset(x - 10 * unit, top), Size(20 * unit, 84 * unit - top), CornerRadius(4 * unit))
                drawLine(colors.surface, Offset(x - 5 * unit, top + 10 * unit),
                    Offset(x + 5 * unit, top + 10 * unit), 2 * unit, StrokeCap.Round)
            }
        }
        Row {
            for (label in listOf("Your folder", "Your library")) Text(label, Modifier.weight(1f),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun Preferences(app: EBookReaderApplication) {
    val appearance by app.appAppearance.appearance.collectAsStateWithLifecycle()
    val reader by app.readerAppearance.appearance.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    fun save(error: Int, update: suspend () -> Unit) {
        app.scope.launch {
            try {
                update()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Toast.makeText(app, error, Toast.LENGTH_SHORT).show()
            }
        }
    }
    Text("App appearance", Modifier.padding(top = 10.dp).semantics { heading() }, style = type.titleMedium)
    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (mode in listOf(AppAppearanceMode.Light, AppAppearanceMode.Dark, AppAppearanceMode.System)) {
            val selected = appearance.mode == mode
            val tint = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
            Column(
                Modifier.weight(1f).clip(MaterialTheme.shapes.large)
                    .background(if (selected) colors.primaryContainer else colors.surfaceContainer)
                    .then(if (selected) Modifier.border(2.dp, colors.primary, MaterialTheme.shapes.large) else Modifier)
                    .selectable(selected, role = Role.RadioButton) {
                        save(R.string.settings_app_theme_save_error) { app.appAppearance.setMode(mode) }
                    }.padding(vertical = 12.dp, horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ModeIcon(mode, tint)
                Text(if (mode == AppAppearanceMode.System) "System" else stringResource(mode.label),
                    style = type.labelLarge, color = tint, textAlign = TextAlign.Center)
            }
        }
    }
    Text("Reading theme", Modifier.padding(top = 8.dp).semantics { heading() }, style = type.titleMedium)
    val systemDark = isSystemInDarkTheme()
    val selected = reader?.theme?.resolve(systemDark)
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val themes = listOf(ReaderTheme.ClassicLight, ReaderTheme.WarmPaper, ReaderTheme.SoftDark, ReaderTheme.AmoledBlack)
        for (pair in themes.chunked(2)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (theme in pair) {
                    val palette = theme.resolve(systemDark)
                    val ink = Color(palette.text)
                    val active = selected == palette
                    val shape = MaterialTheme.shapes.large
                    Column(Modifier.weight(1f).clip(shape)
                        .selectable(active, role = Role.RadioButton) {
                            save(R.string.reader_preference_save_error) { app.readerAppearance.setTheme(theme) }
                        }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Column(Modifier.fillMaxWidth()
                            .border(if (active) 3.dp else 1.dp, if (active) colors.primary else colors.outlineVariant, shape)
                            .padding(5.dp).background(Color(palette.background), RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 8.dp)) {
                            Text("Aa", Modifier.clearAndSetSemantics {}, style = type.headlineSmall, color = ink)
                            for (width in listOf(1f, .82f, .62f)) {
                                Spacer(Modifier.padding(top = 4.dp).fillMaxWidth(width).height(2.dp)
                                    .background(ink.copy(alpha = .32f), CircleShape))
                            }
                        }
                        Text(if (theme == ReaderTheme.AmoledBlack) "AMOLED" else stringResource(theme.label),
                            Modifier.padding(top = 4.dp), style = type.labelLarge, textAlign = TextAlign.Center,
                            color = if (active) colors.primary else colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeIcon(mode: AppAppearanceMode, tint: Color) {
    Canvas(Modifier.size(24.dp)) {
        val u = size.width / 24
        val stroke = Stroke(1.8f * u, cap = StrokeCap.Round)
        when (mode) {
            AppAppearanceMode.Light -> {
                drawCircle(tint, 4.5f * u, style = stroke)
                repeat(8) {
                    val a = Math.PI * it / 4
                    val direction = Offset(kotlin.math.cos(a).toFloat(), kotlin.math.sin(a).toFloat())
                    drawLine(tint, center + direction * (8 * u), center + direction * (10 * u), stroke.width, stroke.cap)
                }
            }
            AppAppearanceMode.Dark -> drawPath(Path().apply {
                moveTo(10 * u, 3 * u)
                cubicTo(6 * u, 11 * u, 13 * u, 18 * u, 21 * u, 14 * u)
                cubicTo(17 * u, 27 * u, -3 * u, 13 * u, 10 * u, 3 * u)
                close()
            }, tint, style = stroke)
            AppAppearanceMode.System -> {
                drawRoundRect(tint, Offset(5.5f * u, 2 * u), Size(13 * u, 20 * u), CornerRadius(3 * u), style = stroke)
                drawLine(tint, Offset(10 * u, 19 * u), Offset(14 * u, 19 * u), stroke.width, stroke.cap)
            }
        }
    }
}
