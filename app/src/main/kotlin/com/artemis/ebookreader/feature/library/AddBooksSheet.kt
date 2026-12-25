package com.artemis.ebookreader.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.R
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddBooksSheet(
    onDismiss: () -> Unit, onFiles: () -> Unit, onScan: () -> Unit,
    onResults: (() -> Unit)? = null, blocked: String? = null, resumeLabel: String? = null,
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    fun choose(action: () -> Unit) {
        if (closing) return
        closing = true
        scope.launch {
            try {
                state.hide()
                if (!state.isVisible) {
                    onDismiss()
                    action()
                }
            } finally {
                closing = false
            }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(
                stringResource(R.string.add_books_title),
                Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            if (blocked != null) Text(blocked, Modifier.padding(24.dp, 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val colors = ListItemDefaults.colors(containerColor = Color.Transparent,
                leadingIconColor = MaterialTheme.colorScheme.onSecondaryContainer)
            ListItem(
                modifier = Modifier.clickable(enabled = blocked == null) { choose(onFiles) },
                headlineContent = { Text(stringResource(R.string.folder_files)) },
                supportingContent = { Text(stringResource(R.string.add_books_files_summary)) },
                leadingContent = { AddIcon(R.drawable.ic_file_add) },
                colors = colors,
            )
            ListItem(
                modifier = Modifier.clickable(enabled = blocked == null || resumeLabel != null) { choose(onScan) },
                headlineContent = { Text(resumeLabel ?: stringResource(R.string.folder_scan)) },
                supportingContent = if (resumeLabel == null) ({ Text(stringResource(R.string.add_books_scan_summary)) }) else null,
                leadingContent = { AddIcon(R.drawable.ic_scan_folder) },
                colors = colors,
            )
            if (onResults != null) ListItem(
                modifier = Modifier.clickable { choose(onResults) },
                headlineContent = { Text("Import results") },
                leadingContent = { AddIcon(R.drawable.ic_history) },
                colors = colors,
            )
        }
    }
}

@Composable
private fun AddIcon(icon: Int) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(24.dp))
        }
    }
}
