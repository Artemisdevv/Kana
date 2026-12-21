package com.artemis.ebookreader.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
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
internal fun AddBooksSheet(onDismiss: () -> Unit, onFiles: () -> Unit, onScan: () -> Unit) {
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
            val colors = ListItemDefaults.colors(containerColor = Color.Transparent,
                leadingIconColor = MaterialTheme.colorScheme.primary)
            ListItem(
                modifier = Modifier.clickable { choose(onFiles) },
                headlineContent = { Text(stringResource(R.string.folder_files)) },
                supportingContent = { Text(stringResource(R.string.add_books_files_summary)) },
                leadingContent = { Icon(painterResource(R.drawable.ic_settings_document), null) },
                colors = colors,
            )
            ListItem(
                modifier = Modifier.clickable { choose(onScan) },
                headlineContent = { Text(stringResource(R.string.folder_scan)) },
                supportingContent = { Text(stringResource(R.string.add_books_scan_summary)) },
                leadingContent = { Icon(painterResource(R.drawable.ic_scan_folder), null) },
                colors = colors,
            )
        }
    }
}
