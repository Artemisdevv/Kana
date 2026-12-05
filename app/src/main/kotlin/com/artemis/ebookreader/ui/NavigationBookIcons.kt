package com.artemis.ebookreader.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private val IconSize = 24.dp
private const val StrokeWidth = 1.7f
private val BookStroke = Stroke(width = StrokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
private const val ClosedBookWidth = 13f
private const val OpenLeafWidth = 9.9f

@Composable
internal fun HomeBookIcon(selected: Boolean) {
    val color = LocalContentColor.current
    val book = updateTransition(selected, label = "Home book")
    val openness by book.fold(0f, 1f, 535, label = "Book shape")
    val backCover by book.fold(-12f, 0f, 520, label = "Back cover")
    val frontCover by book.fold(0f, 180f, 600, label = "Front cover")
    val firstPage by book.fold(0f, 180f, 610, delay = 55, label = "First page")
    val secondPage by book.fold(0f, 128f, 630, delay = 110, label = "Second page")

    Spacer(
        Modifier.size(IconSize)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                val leaf = Path()
                onDrawBehind {
                    val spread = openness.coerceIn(0f, 1f)
                    val spineX = lerp(5.5f, 12f, spread)
                    scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
                        drawBookLeaf(leaf, color, spineX, spread, backCover, lift = 1.1f)
                        drawBookLeaf(leaf, color, spineX, spread, frontCover, lift = 1.1f)
                        // The first page rides flush against the cover once their angles meet.
                        val pageLift = 1.1f + 2f * (abs(frontCover - firstPage) / 36f).coerceAtMost(1f)
                        drawBookLeaf(leaf, color, spineX, spread, firstPage, lift = pageLift)
                        drawBookLeaf(leaf, color, spineX, spread, secondPage, lift = 3.9f)

                        val closedDetail = ((60f - frontCover) / 35f).coerceIn(0f, 1f)
                        if (closedDetail > 0f) {
                            drawClosedBookDetails(leaf, color, spineX, spread, frontCover, closedDetail)
                        }
                    }
                }
            },
    )
}

@Composable
private fun Transition<Boolean>.fold(
    closed: Float,
    open: Float,
    duration: Int,
    delay: Int = 0,
    label: String,
) = animateFloat(
    transitionSpec = {
        if (targetState) tween(duration, delayMillis = delay, easing = FastOutSlowInEasing)
        else tween(300, easing = FastOutSlowInEasing)
    },
    label = label,
) { selected -> if (selected) open else closed }

private fun DrawScope.drawBookLeaf(
    path: Path,
    color: Color,
    spineX: Float,
    openness: Float,
    angle: Float,
    lift: Float,
) {
    val radians = angle.coerceIn(-12f, 180f) * PI / 180
    val projection = cos(radians).toFloat()
    val rise = sin(radians).toFloat() * lift * openness
    val width = homeLeafWidth(openness)
    val spineTop = lerp(5.8f, 8f, openness)
    val edgeTop = lerp(3.5f, 5.15f, openness) - rise
    val spineBottom = homeSpineBottom(openness)
    val edgeBottom = homeLeafBottom(openness) - rise * 0.46f
    val shoulder = lerp(2.25f, 8.9f, openness)
    fun x(fromSpine: Float) = spineX + projection * fromSpine

    path.reset()
    path.moveTo(spineX, spineTop)
    path.cubicTo(
        x(2.8f * openness), spineTop - lerp(1.35f, 1.5f, openness),
        x(lerp(1f, 6.4f, openness)), edgeTop, x(shoulder), edgeTop,
    )
    path.lineTo(x(width - 1f), edgeTop)
    path.quadraticTo(x(width), edgeTop, x(width), edgeTop + 1f)
    path.lineTo(x(width), edgeBottom - 1f)
    path.quadraticTo(x(width), edgeBottom, x(width - 1f), edgeBottom)
    path.lineTo(x(shoulder), edgeBottom)
    path.cubicTo(
        x(lerp(1f, 6.1f, openness)), edgeBottom + 0.15f * openness,
        x(2.7f * openness), spineBottom - lerp(1.15f, 1.55f, openness), spineX, spineBottom,
    )
    path.close()
    // The page masks the layer behind it while keeping its interior transparent to the bar.
    drawPath(path, color = Color.Black, blendMode = BlendMode.Clear)
    drawPath(path, color = color, style = BookStroke)
}

private fun homeLeafWidth(openness: Float) = lerp(ClosedBookWidth, OpenLeafWidth, openness)

private fun homeSpineBottom(openness: Float) = lerp(18.5f, 20.4f, openness)

private fun homeLeafBottom(openness: Float) = lerp(16.35f, 17.85f, openness)

private fun DrawScope.drawClosedBookDetails(
    path: Path,
    color: Color,
    spineX: Float,
    openness: Float,
    frontAngle: Float,
    alpha: Float,
) {
    val radians = frontAngle.coerceIn(0f, 60f) * PI / 180
    val width = homeLeafWidth(openness) * cos(radians).toFloat()
    val spineBottom = homeSpineBottom(openness)
    val edgeBottom = homeLeafBottom(openness) - sin(radians).toFloat() * 1.1f * openness * 0.46f
    val pageBlock = 2.15f * (1f - openness)
    val detailColor = color.copy(alpha = color.alpha * alpha)
    val backEdge = spineX + width - 0.2f
    val pageEdge = spineX + width - 1.65f

    path.reset()
    path.moveTo(spineX, spineBottom)
    path.cubicTo(
        spineX, spineBottom + pageBlock * 0.6f,
        spineX + 1f, spineBottom + pageBlock, spineX + 2.15f, spineBottom + pageBlock,
    )
    path.lineTo(backEdge, spineBottom + pageBlock)
    path.moveTo(pageEdge, spineBottom + pageBlock)
    path.lineTo(pageEdge, edgeBottom)
    drawPath(path, color = detailColor, style = BookStroke)
    val titleY = lerp(8.3f, 9.5f, openness)
    drawLine(
        detailColor, Offset(spineX + width * 0.32f, titleY), Offset(spineX + width * 0.64f, titleY),
        StrokeWidth, StrokeCap.Round,
    )
}

@Composable
internal fun LibraryBooksIcon(selected: Boolean) {
    val color = LocalContentColor.current
    val lifts = remember { List(3) { Animatable(0f) } }
    var wasSelected by remember { mutableStateOf(selected) }
    LaunchedEffect(selected) {
        if (wasSelected == selected) return@LaunchedEffect
        wasSelected = selected
        coroutineScope {
            lifts.forEachIndexed { index, lift ->
                launch {
                    if (selected) {
                        lift.animateTo(0f, keyframes {
                            durationMillis = 310
                            delayMillis = index * 66
                            lift.value at 0 using FastOutSlowInEasing
                            2.6f at 112 using FastOutSlowInEasing
                            0f at 310
                        })
                    } else if (lift.value != 0f) {
                        lift.animateTo(0f, Motion.standard(Motion.Feedback))
                    }
                }
            }
        }
    }
    Canvas(Modifier.size(IconSize)) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            drawLibraryBook(color, left = 2.2f, width = 4.5f, top = 6.1f, lift = lifts[0].value)
            drawLibraryBook(color, left = 9.55f, width = 4.9f, top = 4f, lift = lifts[1].value)
            drawLibraryBook(color, left = 17.3f, width = 4.5f, top = 8.1f, lift = lifts[2].value)
        }
    }
}

private fun DrawScope.drawLibraryBook(color: Color, left: Float, width: Float, top: Float, lift: Float) {
    val y = top - lift
    drawRoundRect(
        color, topLeft = Offset(left, y), size = Size(width, 20.9f - top),
        cornerRadius = CornerRadius(0.9f), style = BookStroke,
    )
    drawLine(color, Offset(left + 1.8f, y + 4.15f), Offset(left + width - 1.8f, y + 4.15f), StrokeWidth, StrokeCap.Round)
}
