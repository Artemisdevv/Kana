package com.artemis.ebookreader.pdf.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp

@Composable
internal fun PdfOverflowItem(
    label: Int,
    icon: Int,
    enabled: Boolean = true,
    supportingText: String? = null,
    checked: Boolean? = null,
    onClick: () -> Unit,
) {
    val rowSurface = Modifier
        .padding(horizontal = 6.dp, vertical = 2.dp)
        .clip(RoundedCornerShape(20.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
    DropdownMenuItem(
        text = {
            if (supportingText == null) {
                Text(stringResource(label))
            } else {
                Column(Modifier.padding(vertical = 6.dp)) {
                    Text(stringResource(label))
                    Text(
                        supportingText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
        trailingIcon = if (checked == null) null else { { Checkbox(checked = checked, onCheckedChange = null) } },
        modifier = if (checked == null) rowSurface else rowSurface.semantics {
            role = Role.Checkbox
            toggleableState = ToggleableState(checked)
        },
        enabled = enabled,
        onClick = onClick,
    )
}
