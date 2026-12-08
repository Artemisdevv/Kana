package com.artemis.ebookreader.pdf.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.artemis.ebookreader.pdf.R

/** Supplies the app's appearance when the reader is embedded in Kana. */
interface PdfReaderThemeHost {
    @Composable
    fun PdfReaderTheme(content: @Composable (dark: Boolean) -> Unit)
}

private const val SearchToolbarTransitionMillis = 190

@Composable
internal fun PdfToolbarTransition(
    transition: Transition<Boolean>,
    modifier: Modifier,
    search: @Composable () -> Unit,
    reader: @Composable () -> Unit,
    document: @Composable () -> Unit,
) {
    val readerHeight = remember { mutableIntStateOf(0) }
    val readerAlpha = transition.animateFloat(
        transitionSpec = { tween(SearchToolbarTransitionMillis) },
        label = "PDF reader toolbar opacity",
    ) { searching -> if (searching) 0f else 1f }

    Layout(
        modifier = modifier,
        content = {
            val semantics = if (transition.targetState) Modifier.clearAndSetSemantics {} else Modifier
            Box(Modifier.onSizeChanged { readerHeight.intValue = it.height }.then(semantics)) { reader() }
            Box {
                transition.AnimatedVisibility(
                    visible = { it },
                    enter = fadeIn(tween(SearchToolbarTransitionMillis)) + expandVertically(
                        animationSpec = tween(SearchToolbarTransitionMillis),
                        expandFrom = Alignment.Top,
                        initialHeight = { readerHeight.intValue.coerceAtMost(it) },
                    ),
                    exit = fadeOut(tween(SearchToolbarTransitionMillis)) + shrinkVertically(
                        animationSpec = tween(SearchToolbarTransitionMillis),
                        shrinkTowards = Alignment.Top,
                        targetHeight = { readerHeight.intValue.coerceAtMost(it) },
                    ),
                ) { search() }
            }
            document()
        },
    ) { (readerToolbar, searchToolbar, documentContent), constraints ->
        val toolbarConstraints = constraints.copy(minHeight = 0)
        val readerPlaceable = readerToolbar.measure(toolbarConstraints)
        val searchPlaceable = searchToolbar.measure(toolbarConstraints)
        val documentPlaceable = documentContent.measure(
            Constraints.fixed(constraints.maxWidth, constraints.maxHeight - readerPlaceable.height),
        )
        // Keep the PDF measured below the normal toolbar while search expands over it.
        layout(constraints.maxWidth, constraints.maxHeight) {
            documentPlaceable.placeRelative(0, readerPlaceable.height)
            if (readerAlpha.value > 0f) {
                readerPlaceable.placeRelativeWithLayer(0, 0, zIndex = 1f) { alpha = readerAlpha.value }
            }
            searchPlaceable.placeRelative(0, 0, zIndex = 2f)
        }
    }
}

@Composable
internal fun PdfToolbarIcon(drawable: Int, description: Int, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
        Icon(painterResource(drawable), stringResource(description))
    }
}

@Composable
internal fun PdfToolbarTitle(
    title: String,
    pageCounter: String,
    canNavigate: Boolean,
    onPageCounter: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Layout(modifier = modifier, content = {
        Text(
            title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium.copy(lineHeight = 20.sp),
            fontWeight = FontWeight(450),
        )
        Row(
            Modifier
                .widthIn(min = 48.dp)
                .clearAndSetSemantics {},
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                pageCounter,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (canNavigate) {
                Icon(
                    painterResource(R.drawable.ic_pdf_chevron_down),
                    contentDescription = null,
                    modifier = Modifier.padding(start = 2.dp).size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Box(
            Modifier
                .clickable(
                    enabled = canNavigate,
                    onClickLabel = stringResource(R.string.pdf_go_to_page),
                    role = Role.Button,
                    onClick = onPageCounter,
                )
                .semantics { text = AnnotatedString(pageCounter) },
        )
    }) { (titleContent, counterContent, counterAction), constraints ->
        val contentConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val titleLine = titleContent.measure(contentConstraints)
        val counterLine = counterContent.measure(contentConstraints)

        // Keep the previous toolbar height and line gap while centering only the visible content.
        val counterPadding = 22.dp.roundToPx()
        val targetHeight = maxOf(48.dp.roundToPx(), counterLine.height + counterPadding)
        val lineGap = Alignment.CenterVertically.align(counterLine.height, targetHeight - counterPadding)
        val visibleHeight = titleLine.height + lineGap + counterLine.height
        val height = constraints.constrainHeight(2.dp.roundToPx() + titleLine.height + targetHeight)
        val width = constraints.constrainWidth(maxOf(titleLine.width, counterLine.width))
        val action = counterAction.measure(Constraints.fixed(counterLine.width, minOf(targetHeight, height)))

        layout(width, height) {
            val top = Alignment.CenterVertically.align(visibleHeight, height)
            titleLine.placeRelative(0, top)
            counterLine.placeRelative(0, top + titleLine.height + lineGap)
            action.placeRelative(0, height - action.height)
        }
    }
}

@Composable
internal fun PdfGoToTopButton(visible: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(120)),
    ) {
        val description = stringResource(R.string.pdf_go_to_top)
        val touchTarget = if (visible) {
            Modifier.clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = description }
        } else Modifier
        Box(Modifier.size(48.dp).clip(CircleShape).then(touchTarget), contentAlignment = Alignment.Center) {
            Box(
                modifier = Modifier.size(38.dp)
                    .shadow(3.dp, CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.ic_pdf_go_to_top),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
