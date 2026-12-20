package com.artemis.ebookreader.feature.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.data.library.Book
import kotlinx.coroutines.launch

@Composable
internal fun LocateBook(book: Book) {
    val app = LocalContext.current.applicationContext as EBookReaderApplication
    var message by remember(book.bookId) { mutableStateOf("Unavailable · Choose the original book file to reconnect reading data.") }
    var working by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            working = true
            message = "Checking book identity..."
            app.scope.launch {
                try {
                    app.library.importDocument(uri, matching = book)
                    message = "File imported"
                } catch (_: Exception) {
                    message = "Could not match or read this file. Choose the original copy."
                } finally {
                    working = false
                }
            }
        }
    }
    Text(message, style = MaterialTheme.typography.bodyMedium)
    Button(enabled = !working, onClick = {
        runCatching { picker.launch(arrayOf("*/*")) }.onFailure { message = "No document picker available." }
    }) { Text("Locate original file") }
}
