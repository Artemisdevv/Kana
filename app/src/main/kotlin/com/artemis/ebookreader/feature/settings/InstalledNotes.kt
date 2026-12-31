package com.artemis.ebookreader.feature.settings

import com.artemis.ebookreader.pdf.PdfCapability
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.update.InstalledRelease
import com.artemis.ebookreader.data.update.InstalledReleases
import com.artemis.ebookreader.app.EBookReaderApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// Bundled summaries of CHANGELOG.md. Never show a newer download offer here.
internal fun releaseNotes(version: String, pdfAvailable: Boolean = true): List<Pair<String, String>> = when (version) {
    "2.0.0" -> listOfNotNull(
        "New formats" to "Read DRM-free FB2, FB2.ZIP, MOBI and AZW3 books alongside EPUBs${if (pdfAvailable) " and PDFs" else ""}.",
        "Backup and restore" to "Back up books, reading progress, bookmarks, highlights and preferences. Choose what to restore${if (pdfAvailable) " or reconnect missing external PDFs" else ""}.",
        if (pdfAvailable) "PDF reader" to "Isolated PDF processing improves crash recovery, scrolling, zooming and reading position preservation." else null,
        "Performance and reliability" to "A smaller download retains bundled fonts and dictionaries. Imports and conversion are more reliable.",
    )
    // Development fixture. Replace with approved summaries at release time.
    "2.1.0" -> listOf(
        "Library" to "Discover books in a folder, review your selection and import multiple books together.",
        "Reading" to "Find ebook preferences by category.${if (pdfAvailable) " Short single-page PDFs are centered vertically." else ""}",
    )
    else -> emptyList()
}

internal fun installedNotesContent(version: String, remote: String?, pdfAvailable: Boolean = true): List<Pair<String, String>> =
    remote?.takeIf(String::isNotBlank)?.let { listOf("" to it) } ?: releaseNotes(version, pdfAvailable)

@Composable
internal fun InstalledNotes(version: String) {
    val context = LocalContext.current
    var remoteNotes by remember(version) { mutableStateOf<String?>(null) }
    LaunchedEffect(version) {
        try {
            remoteNotes = (context.applicationContext as EBookReaderApplication).installedNotes.get(version)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Bundled notes remain available when GitHub cannot be reached.
        }
    }
    val notes = installedNotesContent(version, remoteNotes, PdfCapability.available)
    if (notes.isEmpty()) Text(stringResource(R.string.update_no_notes))
    for ((section, text) in notes) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (section.isNotBlank()) Text(section, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun UpdateComplete(release: InstalledRelease, releases: InstalledReleases) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    fun continueToKana() {
        if (saving) return
        saving = true
        scope.launch {
            if (!releases.acknowledge(release)) {
                saving = false
                Toast.makeText(context, R.string.update_storage_error, Toast.LENGTH_LONG).show()
            }
        }
    }
    BackHandler { continueToKana() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 640.dp).weight(1f).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Spacer(Modifier.height(16.dp))
                KanaLauncherIcon()
                Text("Update complete", Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                Text("Kana has been successfully updated.", textAlign = TextAlign.Center)
                Text(release.previous?.let { "$it  →  ${release.name}" } ?: "Kana ${release.name}",
                    style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
                Text("What's new", Modifier.fillMaxWidth().padding(top = 12.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge)
                InstalledNotes(release.name)
                Spacer(Modifier.height(8.dp))
            }
            Button(::continueToKana, Modifier.padding(vertical = 16.dp).widthIn(max = 640.dp).fillMaxWidth()
                .heightIn(min = 56.dp), shape = CircleShape, enabled = !saving) {
                Text("Continue to Kana", textAlign = TextAlign.Center)
            }
        }
    }
}
