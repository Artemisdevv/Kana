package com.artemis.ebookreader.pdf.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.pdf.R

/** The PDF presentation mode shared by the reader and its settings surface. */
enum class PdfReadingMode { CONTINUOUS, PAGINATED }

/** Reusable, confirmation-based PDF reading mode chooser. */
@Composable
fun PdfReadingModeDialog(
    currentMode: PdfReadingMode,
    onDismiss: () -> Unit,
    onConfirm: (PdfReadingMode) -> Unit,
) {
    var selectedMode by remember(currentMode) { mutableStateOf(currentMode) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text(stringResource(R.string.pdf_reading_mode)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PdfReadingModeOption(
                        mode = PdfReadingMode.CONTINUOUS,
                        selected = selectedMode == PdfReadingMode.CONTINUOUS,
                        onSelect = { selectedMode = PdfReadingMode.CONTINUOUS },
                    )
                    PdfReadingModeOption(
                        mode = PdfReadingMode.PAGINATED,
                        selected = selectedMode == PdfReadingMode.PAGINATED,
                        onSelect = { selectedMode = PdfReadingMode.PAGINATED },
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.pdf_cancel)) }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selectedMode) }) { Text(stringResource(R.string.pdf_done)) }
        },
    )
}

@Composable
private fun PdfReadingModeOption(
    mode: PdfReadingMode,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val colors = MaterialTheme.colorScheme
    val container = if (selected) colors.primaryContainer else colors.surfaceContainerLow
    val border = if (selected) colors.primary else colors.outlineVariant
    val title = stringResource(
        if (mode == PdfReadingMode.CONTINUOUS) R.string.pdf_mode_continuous else R.string.pdf_mode_paginated,
    )
    val description = stringResource(
        if (mode == PdfReadingMode.CONTINUOUS) R.string.pdf_mode_continuous_description
        else R.string.pdf_mode_paginated_description,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 96.dp)
            .clip(shape)
            .background(container)
            .border(1.dp, border, shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PdfReadingModeIllustration(mode, Modifier.size(width = 56.dp, height = 48.dp).clearAndSetSemantics {})
        Column(
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            Spacer(Modifier.height(3.dp))
            Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        RadioButton(selected = selected, onClick = null)
    }
}

@Composable
private fun PdfReadingModeIllustration(mode: PdfReadingMode, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.tertiary
    Canvas(modifier) {
        val stroke = Stroke(width = 2.dp.toPx())
        fun page(left: Float, top: Float, width: Float, height: Float, color: Color) {
            drawRoundRect(
                color = color,
                topLeft = androidx.compose.ui.geometry.Offset(left, top),
                size = androidx.compose.ui.geometry.Size(width, height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()),
                style = stroke,
            )
        }
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Color) {
            drawLine(color, androidx.compose.ui.geometry.Offset(x1, y1), androidx.compose.ui.geometry.Offset(x2, y2), stroke.width)
        }
        when (mode) {
            PdfReadingMode.CONTINUOUS -> {
                page(size.width * .22f, size.height * .04f, size.width * .57f, size.height * .48f, secondary)
                page(size.width * .22f, size.height * .40f, size.width * .57f, size.height * .48f, primary)
                val x = size.width * .88f
                val top = size.height * .34f
                val bottom = size.height * .70f
                line(x, top, x, bottom, primary)
                val arrow = Path().apply {
                    moveTo(x - 4.dp.toPx(), bottom - 4.dp.toPx())
                    lineTo(x, bottom)
                    lineTo(x + 4.dp.toPx(), bottom - 4.dp.toPx())
                }
                drawPath(arrow, primary, style = stroke)
            }
            PdfReadingMode.PAGINATED -> {
                page(size.width * .08f, size.height * .18f, size.width * .35f, size.height * .64f, secondary)
                page(size.width * .57f, size.height * .18f, size.width * .35f, size.height * .64f, primary)
                val centerY = size.height * .50f
                line(size.width * .47f, centerY, size.width * .53f, centerY, primary)
                val leftArrow = Path().apply {
                    moveTo(size.width * .48f, centerY - 3.dp.toPx())
                    lineTo(size.width * .45f, centerY)
                    lineTo(size.width * .48f, centerY + 3.dp.toPx())
                }
                val rightArrow = Path().apply {
                    moveTo(size.width * .52f, centerY - 3.dp.toPx())
                    lineTo(size.width * .55f, centerY)
                    lineTo(size.width * .52f, centerY + 3.dp.toPx())
                }
                drawPath(leftArrow, primary, style = stroke)
                drawPath(rightArrow, primary, style = stroke)
            }
        }
    }
}
