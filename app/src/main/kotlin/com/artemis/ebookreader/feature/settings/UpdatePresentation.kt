package com.artemis.ebookreader.feature.settings

import android.Manifest
import android.os.Build
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.update.KanaRelease
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.ui.Motion
import com.artemis.ebookreader.ui.transitionInput
import kotlin.math.roundToInt

@Composable
internal fun UpdatePresentation(
    updates: UpdateController,
    foreground: Boolean,
    install: () -> Unit,
    openPermission: () -> Unit,
    content: @Composable (onShowUpdate: () -> Unit) -> Unit,
) {
    // The full-screen content leaves composition while Android owns the permission dialog.
    val context = LocalContext.current
    var asked by rememberSaveable { mutableStateOf(false) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) (context.applicationContext as EBookReaderApplication).updateAlerts.refresh()
    }
    fun download(release: KanaRelease) {
        // Start while the activity is visible. Permission never gates the transfer.
        updates.download(release)
        if (!asked && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            asked = true
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val visible by updates.visible.collectAsStateWithLifecycle()
    var fromSettings by rememberSaveable { mutableStateOf(false) }
    val showSettingsUpdate = visible && fromSettings
    val transition = updateTransition(showSettingsUpdate, label = "Settings update navigation")
    val shellOffset by transition.animateFloat(
        transitionSpec = { Motion.standard(Motion.Hierarchy) },
        label = "Settings update source offset",
    ) { showing -> if (showing) 1f else 0f }
    val shellAlpha by transition.animateFloat(
        transitionSpec = { if (targetState) Motion.sharedAxisExitFade() else Motion.sharedAxisEnterFade() },
        label = "Settings update source alpha",
    ) { showing -> if (showing) 0f else 1f }
    val leftToRight = LocalLayoutDirection.current == LayoutDirection.Ltr
    val maxOffsetPx = with(LocalDensity.current) { 96.dp.roundToPx() }

    LaunchedEffect(visible, transition.currentState, transition.isRunning) {
        if (!updates.visible.value && !transition.currentState && !transition.targetState && !transition.isRunning) {
            fromSettings = false
        }
    }

    Box(Modifier.fillMaxSize().clipToBounds().background(MaterialTheme.colorScheme.background)) {
        // Keep the shell composed throughout the full-screen update so Settings retains its state.
        val shellModifier = if (fromSettings && foreground) {
            Modifier.graphicsLayer {
                val direction = if (leftToRight) -1 else 1
                translationX = direction * Motion.sharedAxisOffset(size.width.roundToInt(), maxOffsetPx) * shellOffset
                alpha = shellAlpha
            }.transitionInput(!showSettingsUpdate)
        } else Modifier
        Box(Modifier.fillMaxSize().then(shellModifier)) {
            content {
                fromSettings = true
                updates.manualCheck()
            }
        }

        if (foreground) {
            if (fromSettings) {
                transition.AnimatedVisibility(
                    visible = { it },
                    enter = Motion.sharedAxis(leftToRight, maxOffsetPx).targetContentEnter,
                    exit = Motion.sharedAxis(!leftToRight, maxOffsetPx).initialContentExit,
                ) {
                    Box(Modifier.transitionInput(showSettingsUpdate)) {
                        FullScreenUpdate(updates, install, openPermission, ::download, active = showSettingsUpdate)
                    }
                }
            } else if (visible) {
                FullScreenUpdate(updates, install, openPermission, ::download)
            }
        }
    }
}
