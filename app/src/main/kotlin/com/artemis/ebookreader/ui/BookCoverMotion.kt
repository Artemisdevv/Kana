package com.artemis.ebookreader.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier

private val BookCoverBounds = BoundsTransform { _, _ -> Motion.standard(Motion.BookDetails) }

internal class BookCoverMotion(
    private val scope: SharedTransitionScope,
    private val visibility: AnimatedVisibilityScope,
    private val key: Any,
    private val inViewport: () -> Boolean = { true },
) {
    @Composable
    fun applyTo(modifier: Modifier, hasImage: Boolean): Modifier = with(scope) {
        val ready = rememberUpdatedState(hasImage)
        val viewportCheck = rememberUpdatedState(inViewport)
        val config = remember {
            object : SharedTransitionScope.SharedContentConfig {
                override val SharedTransitionScope.SharedContentState.isEnabled: Boolean
                    get() = ready.value && viewportCheck.value()
            }
        }
        Modifier.sharedElement(
            sharedContentState = rememberSharedContentState(key, config),
            animatedVisibilityScope = visibility,
            boundsTransform = BookCoverBounds,
        ).then(modifier)
    }
}
