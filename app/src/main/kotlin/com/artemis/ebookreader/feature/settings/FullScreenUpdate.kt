package com.artemis.ebookreader.feature.settings

import android.widget.Toast
import com.artemis.ebookreader.data.update.KanaRelease
import android.text.format.Formatter
import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.update.UpdateProblem
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FullScreenUpdate(
    updates: UpdateController,
    install: () -> Unit,
    openPermission: () -> Unit,
    download: (KanaRelease) -> Unit,
    active: Boolean = true,
) {
    val status by updates.status.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val dismiss: () -> Unit = {
        coroutineScope.launch {
            if (!updates.dismiss()) Toast.makeText(context, R.string.update_dismissal_save_error, Toast.LENGTH_LONG).show()
        }
    }
    val state = status
    var showDownloadExit by remember { mutableStateOf(false) }
    val requestDismiss = { if (state is UpdateStatus.Downloading) showDownloadExit = true else dismiss() }
    BackHandler(enabled = active) { requestDismiss() }
    val title = when (state) {
        UpdateStatus.Idle, UpdateStatus.Checking -> R.string.update_checking
        UpdateStatus.Current -> R.string.update_current
        is UpdateStatus.Available -> R.string.update_full_available
        is UpdateStatus.Downloading -> R.string.update_downloading
        is UpdateStatus.Ready -> R.string.update_full_ready
        is UpdateStatus.PreparingInstall -> R.string.update_verifying
        is UpdateStatus.Installing -> R.string.update_installing
        is UpdateStatus.Failed -> R.string.update_failed
    }
    val release = when (state) {
        is UpdateStatus.Available -> state.release
        is UpdateStatus.Downloading -> state.release
        is UpdateStatus.Ready -> state.release
        is UpdateStatus.PreparingInstall -> state.release
        is UpdateStatus.Installing -> state.release
        is UpdateStatus.Failed -> state.release
        else -> null
    }
    val primaryLabel = when (state) {
        UpdateStatus.Current -> R.string.close
        is UpdateStatus.Available -> R.string.update_download
        is UpdateStatus.Downloading -> R.string.update_cancel_download
        is UpdateStatus.Ready -> if (state.notice == InstallNotice.PermissionRequired || state.notice == InstallNotice.PermissionDenied) R.string.update_open_settings else R.string.update_install_now
        is UpdateStatus.Failed -> R.string.update_retry
        else -> null
    }
    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.update_screen_title)) }, navigationIcon = {
            IconButton(onClick = requestDismiss) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.navigate_back)) }
        }) },
        bottomBar = {
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (primaryLabel != null) Button(onClick = {
                    when (state) {
                        UpdateStatus.Current -> dismiss()
                        is UpdateStatus.Available -> download(state.release)
                        is UpdateStatus.Downloading -> updates.cancelDownload()
                        is UpdateStatus.Ready -> if (state.notice == InstallNotice.PermissionRequired || state.notice == InstallNotice.PermissionDenied) openPermission() else install()
                        is UpdateStatus.Failed -> state.release?.let(download) ?: updates.manualCheck()
                        else -> Unit
                    }
                }, modifier = Modifier.fillMaxWidth().height(56.dp), shape = CircleShape) { Text(stringResource(primaryLabel)) }
                val secondary = when (state) {
                    is UpdateStatus.Available -> R.string.update_maybe_later
                    is UpdateStatus.Downloading -> R.string.update_continue_background
                    is UpdateStatus.Ready -> R.string.update_install_later
                    is UpdateStatus.Failed -> R.string.close
                    else -> null
                }
                if (secondary != null) TextButton(onClick = {
                    if (state is UpdateStatus.Downloading) updates.continueDownloadInBackground() else dismiss()
                }) { Text(stringResource(secondary)) }
            }
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Spacer(Modifier.height(8.dp))
            AnimatedContent(targetState = state::class, label = "Updater status") { target ->
                if (target == UpdateStatus.Failed::class) {
                    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.size(96.dp)) {
                        Icon(painterResource(R.drawable.ic_settings_issue), contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.padding(24.dp))
                    }
                } else {
                    KanaLauncherIcon()
                }
            }
            Text(stringResource(title), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            if (release != null) Text(stringResource(R.string.update_version, release.version), style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (state == UpdateStatus.Checking || state is UpdateStatus.PreparingInstall) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state is UpdateStatus.Downloading) {
                val fraction = (state.bytes.toDouble() / state.release.size).toFloat().coerceIn(0f, 1f)
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.update_progress, (fraction * 100).toInt()))
                Text("${Formatter.formatFileSize(androidx.compose.ui.platform.LocalContext.current, state.bytes)} / ${Formatter.formatFileSize(androidx.compose.ui.platform.LocalContext.current, state.release.size)}",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (release != null && state !is UpdateStatus.Downloading) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.update_whats_new), style = MaterialTheme.typography.titleMedium)
                        Text(release.notes.ifBlank { stringResource(R.string.update_no_notes) }, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        InfoRow(stringResource(R.string.update_installed_label), updates.installedVersion)
                        InfoRow(stringResource(R.string.update_size_label), Formatter.formatFileSize(androidx.compose.ui.platform.LocalContext.current, release.size))
                    }
                }
            } else if (state == UpdateStatus.Current) {
                InfoRow(stringResource(R.string.update_installed_label), updates.installedVersion)
            }
            when (state) {
                is UpdateStatus.Ready -> {
                    state.notice?.let { Text(stringResource(when (it) {
                        InstallNotice.PermissionRequired -> R.string.update_permission_required
                        InstallNotice.PermissionDenied -> R.string.update_permission_denied
                        InstallNotice.Cancelled -> R.string.update_install_cancelled
                        InstallNotice.Failed -> R.string.update_install_error
                    }), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    state.checkProblem?.let {
                        Text(stringResource(it.fullLabel), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = updates::manualCheck) { Text(stringResource(R.string.update_retry)) }
                    }
                }
                is UpdateStatus.Failed -> Text(stringResource(state.problem.fullLabel), color = MaterialTheme.colorScheme.error)
                is UpdateStatus.Installing -> Text(stringResource(R.string.update_installer_handling), color = MaterialTheme.colorScheme.onSurfaceVariant)
                UpdateStatus.Current -> Text(stringResource(R.string.update_status_current_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> Unit
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (active && showDownloadExit) AlertDialog(
        onDismissRequest = { showDownloadExit = false },
        title = { Text(stringResource(R.string.update_downloading)) },
        text = { Text(stringResource(R.string.update_back_download_choice)) },
        confirmButton = { TextButton(onClick = { showDownloadExit = false; updates.continueDownloadInBackground() }) { Text(stringResource(R.string.update_continue_background)) } },
        dismissButton = { TextButton(onClick = { showDownloadExit = false; updates.cancelDownload(); updates.continueDownloadInBackground() }) { Text(stringResource(R.string.update_cancel_download)) } },
    )
}

@Composable
internal fun KanaLauncherIcon() {
    val context = LocalContext.current
    val size = 96.dp
    val pixels = with(LocalDensity.current) { size.roundToPx() }.coerceAtLeast(1)
    val icon = remember(context, pixels) {
        // Use Android's drawable renderer for both adaptive icons and legacy bitmaps.
        try {
            ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.toBitmap(pixels, pixels)?.asImageBitmap()
        } catch (_: Resources.NotFoundException) {
            null
        }
    }
    if (icon != null) Image(icon, contentDescription = null, modifier = Modifier.size(size))
    else Image(painterResource(R.drawable.kana_brand_foreground), contentDescription = null, modifier = Modifier.size(size))
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelLarge)
    }
}

internal val UpdateProblem.fullLabel: Int get() = when (this) {
    UpdateProblem.Network -> R.string.update_network_error
    UpdateProblem.RateLimited -> R.string.update_rate_limit
    UpdateProblem.ReleaseMetadata -> R.string.update_metadata_error
    UpdateProblem.Storage -> R.string.update_storage_error
    UpdateProblem.Incomplete -> R.string.update_incomplete
    UpdateProblem.InvalidApk -> R.string.update_invalid_apk
    UpdateProblem.Signing -> R.string.update_signing_error
    UpdateProblem.Digest -> R.string.update_digest_error
}
