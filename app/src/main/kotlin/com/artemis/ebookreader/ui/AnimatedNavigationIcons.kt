package com.artemis.ebookreader.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import com.artemis.ebookreader.R

private val SettingsTurn = keyframes {
    durationMillis = 600
    0f at 0 using FastOutSlowInEasing
    90f at 250 using FastOutSlowInEasing
    0f at 600
}

@Composable
internal fun AnimatedNavigationIcon(
    @DrawableRes icon: Int,
    selected: Boolean,
    interactionSource: MutableInteractionSource,
    modifier: Modifier = Modifier,
) {
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = Motion.standard(Motion.Feedback),
        label = "Navigation icon press",
    )
    // Keep the measured icon position and touch target independent of both transforms.
    Box(modifier) {
        Box(Modifier.graphicsLayer {
            scaleX = pressScale
            scaleY = pressScale
        }) {
            when (icon) {
                R.drawable.ic_home -> HomeBookIcon(selected)
                R.drawable.ic_book -> LibraryBooksIcon(selected)
                R.drawable.ic_history -> {
                    val revolution = rememberSelectionMotion(selected, idle = 0f) {
                        animateTo(360f, tween(750, easing = FastOutSlowInEasing))
                    }
                    val turning by remember {
                        derivedStateOf { revolution.value > 0f && revolution.value < 360f }
                    }
                    if (turning) {
                        NavigationIcon(R.drawable.ic_history_hands)
                        NavigationIcon(R.drawable.ic_history_arrow, Modifier.graphicsLayer {
                            rotationZ = -revolution.value
                            // Center of the circular SVG arc in the 24-unit viewport.
                            transformOrigin = TransformOrigin(11.96f / 24f, 11.84f / 24f)
                        })
                    } else {
                        NavigationIcon(icon)
                    }
                }
                R.drawable.ic_settings -> {
                    val rotation = rememberSelectionMotion(selected, idle = 0f) {
                        animateTo(0f, SettingsTurn)
                    }
                    NavigationIcon(icon, Modifier.graphicsLayer { rotationZ = rotation.value })
                }
                else -> NavigationIcon(icon)
            }
        }
    }
}

@Composable
internal fun rememberSelectionMotion(
    selected: Boolean,
    idle: Float,
    play: suspend Animatable<Float, AnimationVector1D>.() -> Unit,
): Animatable<Float, AnimationVector1D> {
    val motion = remember { Animatable(idle) }
    var wasSelected by remember { mutableStateOf(selected) }
    LaunchedEffect(selected) {
        val justSelected = selected && !wasSelected
        wasSelected = selected
        motion.snapTo(idle)
        if (justSelected) {
            motion.play()
            motion.snapTo(idle)
        }
    }
    return motion
}

@Composable
private fun NavigationIcon(@DrawableRes icon: Int, modifier: Modifier = Modifier) {
    Icon(painterResource(icon), contentDescription = null, modifier = modifier)
}
