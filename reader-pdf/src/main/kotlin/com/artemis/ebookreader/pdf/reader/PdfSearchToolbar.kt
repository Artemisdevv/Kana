package com.artemis.ebookreader.pdf.reader

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.pdf.R

@Composable
internal fun PdfSearchToolbar(
    query: String,
    counter: String,
    canNavigate: Boolean,
    requestFocus: Boolean,
    onFocusHandled: () -> Unit,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.pdf_search_field)
    LaunchedEffect(requestFocus) {
        if (requestFocus) {
            focusRequester.requestFocus()
            keyboard?.show()
            onFocusHandled()
        }
    }

    Surface(color = colors.surface, shadowElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PdfToolbarIcon(R.drawable.ic_kana_back, R.string.pdf_close_search, onBack)
                TextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.weight(1f).focusRequester(focusRequester)
                        .semantics { contentDescription = label },
                    placeholder = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = {
                        Icon(
                            painterResource(R.drawable.ic_kana_search),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            PdfToolbarIcon(R.drawable.ic_kana_clear_search, R.string.pdf_clear_search) {
                                onQueryChange("")
                            }
                        }
                    } else null,
                    shape = CircleShape,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = colors.surfaceContainerHigh,
                        unfocusedContainerColor = colors.surfaceContainerHigh,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        focusManager.clearFocus()
                        keyboard?.hide()
                    }),
                )
            }
            Row(Modifier.fillMaxWidth().padding(start = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    counter,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                PdfMatchButton(previous = true, enabled = canNavigate, onClick = onPrevious)
                PdfMatchButton(previous = false, enabled = canNavigate, onClick = onNext)
            }
        }
    }
}

@Composable
private fun PdfMatchButton(previous: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val label = stringResource(if (previous) R.string.pdf_previous_match else R.string.pdf_next_match)
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
    ) {
        Icon(
            painterResource(R.drawable.ic_pdf_chevron_down),
            contentDescription = null,
            modifier = Modifier.size(20.dp).rotate(if (previous) 180f else 0f),
        )
    }
}
