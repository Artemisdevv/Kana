package com.artemis.ebookreader.app

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.R
import com.artemis.ebookreader.ui.AnimatedNavigationIcon
import com.artemis.ebookreader.ui.Motion
import kotlin.math.floor

internal enum class PrimaryDestination(
    @param:StringRes @get:StringRes val title: Int,
    @param:DrawableRes @get:DrawableRes val icon: Int,
) {
    Home(R.string.home, R.drawable.ic_home),
    Library(R.string.library, R.drawable.ic_book),
    History(R.string.history, R.drawable.ic_history),
    Settings(R.string.settings, R.drawable.ic_settings),
}

// Material 3 1.4.0 NavigationBarItem's active indicator dimensions.
private val IndicatorWidth = 56.dp
private val IndicatorHeight = 32.dp

@Composable
internal fun PrimaryNavigationBar(
    selected: PrimaryDestination,
    onSelect: (PrimaryDestination) -> Unit,
) {
    val colors = NavigationBarItemDefaults.colors()
    val itemColors = colors.copy(selectedIndicatorColor = Color.Transparent)
    val position by animateFloatAsState(
        targetValue = selected.ordinal.toFloat(),
        animationSpec = Motion.standard(Motion.Navigation),
        label = "Primary navigation indicator",
    )
    var barOrigin by remember { mutableStateOf<Offset?>(null) }
    val iconCenters = remember {
        mutableStateListOf<Offset?>().apply { repeat(PrimaryDestination.entries.size) { add(null) } }
    }
    NavigationBar(
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .shadow(3.dp, CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f))
            .onGloballyPositioned { barOrigin = it.positionInRoot() }
            .drawBehind {
                val origin = barOrigin ?: return@drawBehind
                // Use the laid-out icon centers so the pill follows the native items in RTL,
                // with system insets, and when the available width changes.
                val index = position.toInt()
                val start = iconCenters[index] ?: return@drawBehind
                val end = iconCenters[(index + 1).coerceAtMost(iconCenters.lastIndex)] ?: start
                val width = IndicatorWidth.roundToPx().toFloat()
                val height = IndicatorHeight.roundToPx().toFloat()
                val margin = origin + Offset(width / 2f, height / 2f)
                val from = start - margin
                val to = end - margin
                // Align each stop to whole pixels as Material's item layout does.
                drawRoundRect(
                    color = colors.selectedIndicatorColor,
                    topLeft = lerp(
                        Offset(floor(from.x), floor(from.y)),
                        Offset(floor(to.x), floor(to.y)),
                        position - index,
                    ),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(height / 2f),
                )
            },
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
        windowInsets = WindowInsets(0, 0, 0, 0),
    ) {
        PrimaryDestination.entries.forEach { destination ->
            val interactionSource = remember { MutableInteractionSource() }
            val isSelected = destination == selected
            NavigationBarItem(
                selected = isSelected,
                onClick = { onSelect(destination) },
                colors = itemColors,
                interactionSource = interactionSource,
                icon = {
                    AnimatedNavigationIcon(
                        icon = destination.icon,
                        selected = isSelected,
                        interactionSource = interactionSource,
                        modifier = Modifier.onGloballyPositioned { coordinates ->
                            iconCenters[destination.ordinal] = coordinates.positionInRoot() +
                                Offset(coordinates.size.width / 2f, coordinates.size.height / 2f)
                        },
                    )
                },
                label = { Text(stringResource(destination.title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}
