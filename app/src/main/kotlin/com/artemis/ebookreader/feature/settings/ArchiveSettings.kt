package com.artemis.ebookreader.feature.settings

import android.Manifest
import android.content.Intent
import android.app.Activity
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.artemis.ebookreader.R
import com.artemis.ebookreader.app.*
import com.artemis.ebookreader.data.backup.*
import com.artemis.ebookreader.data.library.contentIdentity
import com.artemis.ebookreader.data.library.decodePdfPosition
import com.artemis.ebookreader.data.library.PdfLinkResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
private fun Item(title: String, detail: String = "", selected: Boolean? = null,
    radio: Boolean = false, action: (() -> Unit)? = null) {
    val behavior = when {
        action == null -> Modifier
        selected == null -> Modifier.clickable(role = Role.Button, onClick = action)
        radio -> Modifier.selectable(selected, role = Role.RadioButton, onClick = action)
        else -> Modifier.toggleable(selected, role = Role.Checkbox) { action() }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).then(behavior).padding(16.dp, 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected != null) {
            if (radio) RadioButton(selected, null) else Checkbox(selected, null)
        }
    }
}

@Composable
private fun NotificationAccess() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { enabled = it }
    if (!enabled) {
        Text("Notifications are off. Return here to check progress.")
        if (Build.VERSION.SDK_INT >= 33) TextButton(onClick = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
            Text("Allow progress notifications")
        }
    }
}

@Composable
internal fun ArchiveSettings(
    page: SettingsPage,
    navigate: (SettingsPage) -> Unit,
    onBackground: () -> Unit,
    restoreOnly: Boolean = false,
) {
    val app = LocalContext.current.applicationContext as EBookReaderApplication
    val controller = app.archives
    val panel by controller.panel.collectAsStateWithLifecycle()
    val last by controller.last.collectAsStateWithLifecycle()
    val home = { navigate(SettingsPage.Backup) }
    when (val current = panel) {
        Panel.Home -> if (page != SettingsPage.Backup) ExportSettings(app, page == SettingsPage.FullBackup, home)
        else {
            var picking by rememberSaveable { mutableStateOf(false) }
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                picking = false
                controller.picked(result.resultCode == Activity.RESULT_CANCELED,
                    result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK })

            }
            if (!restoreOnly) SettingsGroup(R.string.backup_group) {
                Item("Full backup", "Books, reading data and settings") { navigate(SettingsPage.FullBackup) }
                SettingsDivider()
                Item("Reading data backup", "Everything except book files") { navigate(SettingsPage.DataBackup) }
            }
            SettingsGroup(R.string.restore_group) {
                Item("Restore from backup", "Choose a .kanabk file to verify and review") {
                    if (!picking) {
                        picking = true
                        runCatching { picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")) }.onFailure {
                            picking = false
                            controller.panel.value = Panel.Result("Picker unavailable", "Enable a document provider and try again.")
                        }
                    }
                }
            }
            if (!restoreOnly) DetachedPdfs(app)
            SettingsGroup(R.string.backup_info) {
                Item("Last successful backup", if (last == 0L) "Never" else stamp(last))
                Item("Local and offline", "Kana saves to the destination you choose. Your storage provider may sync files.")
                Item("Unencrypted", "Backups contain personal reading data. Keep them private and only restore trusted files.")
            }
            NotificationAccess()
        }
        is Panel.Running -> {
            SettingsGroup(R.string.settings_backup) {
                Item(current.task.title, current.description)
                val bar = Modifier.fillMaxWidth().padding(16.dp)
                val fraction = current.fraction
                if (fraction == null || fraction >= 1f) LinearProgressIndicator(bar)
                else LinearProgressIndicator(progress = { fraction }, modifier = bar)
                if (current.cancellable) TextButton(onClick = controller::cancel, enabled = !current.stopping) { Text("Cancel") }
            }
            Button(onClick = onBackground) { Text("Run in background") }
            NotificationAccess()
        }
        is Panel.Preview -> RestoreSettings(controller, current)
        is Panel.Result -> {
            SettingsGroup(R.string.settings_backup) { Item(current.title, current.detail) }
            Button(onClick = { controller.dismiss(); home() }) { Text("Done") }
        }
    }
}

private fun <T> Set<T>.toggle(value: T) = if (value in this) this - value else this + value

@Composable
private fun ExportSettings(app: EBookReaderApplication, initial: Boolean, home: () -> Unit) {
    var full by rememberSaveable { mutableStateOf(initial) }
    var selected by rememberSaveable { mutableStateOf(ExportChoice(initial).categories.toList()) }
    var compression by rememberSaveable { mutableStateOf(Compression.BALANCED) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val estimate by produceState<Long?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { app.library.estimatedFileBytes() }.getOrNull() }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        picking = false
        app.archives.picked(result.resultCode == Activity.RESULT_CANCELED,
            result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK }, ExportChoice(full, selected.toSet(), compression))
        if (result.resultCode != Activity.RESULT_CANCELED) home()
    }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        listOf(true, false).forEachIndexed { i, preset ->
            SegmentedButton(selected = full == preset, onClick = {
                full = preset
                selected = ExportChoice(preset).categories.toList()
            }, shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(if (preset) "Full" else "Data only") }
        }
    }
    SettingsGroup(R.string.backup_categories) {
        for (category in Category.entries) Item(category.label,
            when (category) {
                Category.FILES -> "Original sources and converted EPUBs where applicable"
                Category.HISTORY -> "Kana reads accessible external PDFs to fingerprint them. Only their reading data and fingerprints are saved."
                else -> ""
            },
            category in selected) { selected = selected.toSet().toggle(category).toList() }
        Item("Required book identities are included automatically.",
            if (Category.FILES in selected && estimate != null)
                "Estimated book files before compression · ${sizeText(estimate!!)}. Final size also includes metadata."
            else "Final size depends on the selected data and compression.")
    }
    SettingsGroup(R.string.backup_advanced) {
        Item(if (advanced) "Hide compression options" else "Show compression options", compression.name.lowercase().replaceFirstChar { it.uppercase() }) {
            advanced = !advanced
        }
        if (advanced) Column(Modifier.selectableGroup()) {
            for (level in Compression.entries) Item(level.name.lowercase().replaceFirstChar { it.uppercase() },
                when (level) {
                    Compression.FAST -> "Quicker, potentially larger files"
                    Compression.BALANCED -> "Default balance of time and size"
                    Compression.MAXIMUM -> "Slower. Already compressed EPUBs and PDFs may shrink very little."
                }, level == compression, true) { compression = level }
        }
    }
    Button(enabled = selected.isNotEmpty() && !picking, onClick = {
        picking = true
        runCatching { picker.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, backupFilename())) }.onFailure {
            picking = false
            app.archives.panel.value = Panel.Result("Picker unavailable", "Enable a document provider and try again.")
        }
    }) { Text("Create backup") }
}

private val optional = mapOf("automatic_online_definitions" to "Automatic online definitions",
    "automatic_update_checks" to "Automatic update checks", "external_history" to "External PDF history")

@Composable
private fun RestoreSettings(controller: Archives, current: Panel.Preview) {
    val info = current.info
    val selection = current.selection
    val categories = selection.categories
    val confirmed = current.reviewed != null
    var details by rememberSaveable(info.manifestHash, confirmed) { mutableStateOf(false) }
    SettingsGroup(if (confirmed) R.string.restore_confirm else R.string.restore_verified) {
        Item("Kana ${info.kanaVersion.take(40)}", stamp(info.createdAt))
        Item("${info.books} books in backup", "${info.existingBooks} existing · ${info.newBooks} new in this selection")
        Item("${info.bookmarks} bookmarks · ${info.highlights} highlights", "${info.history} history entries")
        Item("Estimated space needed", sizeText(info.storageEstimate))
        if (info.missingOriginals + info.missingPublications > 0 || info.awaiting > 0)
            Item("${info.missingOriginals} missing originals · ${info.missingPublications} missing conversions",
                "${info.awaiting} unavailable books need their original files.")
        if (Category.FILES !in categories) Item("No book files selected", "Reading data for unavailable books waits for a matching import.")
        if (info.conflicts.isNotEmpty() || info.warnings.isNotEmpty()) {
            Item("${info.conflicts.size} conflicts · ${info.warnings.size} notices",
                if (details) "Hide details" else "Show details") { details = !details }
            if (details) {
                info.warnings.forEach { Item(it) }
                info.conflictCounts.forEach { (kind, count) -> Item("$kind · $count") }
            }
        }
    }
    if (!confirmed) {
        SettingsGroup(R.string.restore_categories) {
            for (category in info.categories) Item(category.label, selected = category in categories) {
                controller.select(current, selection.copy(categories = categories.toggle(category), opt = emptySet()))
            }
            for (group in listOf(Category.READER, Category.SETTINGS).filter { it in info.categories }) {
                SettingsDivider()
                Item(group.label + " conflicts")
                Column(Modifier.selectableGroup()) {
                    Item("Keep local values", selected = group !in categories, radio = true) {
                        controller.select(current, selection.copy(categories = categories - group, opt = emptySet()))
                    }
                    Item("Use backup values", selected = group in categories, radio = true) {
                        controller.select(current, selection.copy(categories = categories + group))
                    }
                }
            }
            for ((key, label) in optional) {
                val group = if (key == "external_history") Category.READER else Category.SETTINGS
                if (group in categories && key in info.choices) Item(label,
                    if (key in info.enabledChoices) "Allow the backup to turn this on" else "Allow the backup to turn this off",
                    key in selection.opt) {
                    controller.select(current, selection.copy(opt = selection.opt.toggle(key)))
                }
            }
        }
        SettingsGroup(R.string.restore_mode) {
            Column(Modifier.selectableGroup()) {
                Item("Merge (recommended)", "Add missing books, keep newer positions and combine compatible records without identical duplicates.",
                    !selection.replace, true) { controller.select(current, selection.copy(replace = false)) }
                Item("Replace selected data", "Replace selected records for books represented in this backup.", selection.replace, true) {
                    controller.select(current, selection.copy(replace = true))
                }
            }
        }
    } else {
        SettingsGroup(R.string.restore_categories) {
            Item(if (selection.replace) "Replace selected data" else "Merge", categories.labels())
            if (Category.READER in categories || Category.SETTINGS in categories)
                Item("Selected preferences use backup values.")
            if (selection.opt.isNotEmpty()) Item("Apply saved choices", selection.opt.joinToString {
                optional.getValue(it) + if (it in info.enabledChoices) " (on)" else " (off)"
            })
            if (selection.replace) {
                Item("Existing records in these categories can be removed even where no replacement is present.",
                    "Unrelated books and unselected categories stay unchanged.")
                if (info.targets.isNotEmpty()) AffectedBooks(info)
                if (Category.FILES in categories) Item("Compatible book metadata is replaced. Healthy local files are retained.")
                if (Category.HISTORY in categories) Item("Detached PDF history is replaced. Linked local PDFs are kept.")
                if (Category.READER in categories || Category.SETTINGS in categories)
                    Item("Missing supported preferences reset to defaults. Unchecked optional choices stay local.")
            }
        }
        TextButton(onClick = { controller.select(current, selection) }) { Text("Change selection") }
    }
    Button(enabled = categories.isNotEmpty() && info.verified, onClick = { controller.review(current) }) {
        Text(if (!confirmed) "Review selection" else if (selection.replace) "Replace selected data" else "Confirm merge")
    }
    TextButton(onClick = controller::dismiss) { Text("Cancel") }
}

@Composable
private fun AffectedBooks(info: RestorePreview) {
    var showing by rememberSaveable(info.manifestHash, info.revision) { mutableStateOf(false) }
    Item("Affected existing books", "View all ${info.targets.size} books") { showing = true }
    if (showing) Dialog(onDismissRequest = { showing = false }) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                Text("Affected existing books (${info.targets.size})", Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.titleLarge)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    itemsIndexed(info.targets, key = { _, book -> book.bookId }) { index, book ->
                        val detail = listOfNotNull(book.authorLine.takeIf { it.isNotBlank() },
                            book.sourceName ?: book.originalFilename, book.assetSha256.take(12)).joinToString(" · ")
                        Item("${index + 1}. ${book.title}", detail)
                        HorizontalDivider()
                    }
                }
                TextButton(onClick = { showing = false }, modifier = Modifier.align(Alignment.End).padding(end = 8.dp)) {
                    Text("Close list")
                }
            }
        }
    }
}

@Composable
private fun DetachedPdfs(app: EBookReaderApplication) {
    val references by remember { app.library.detachedPdfs() }.collectAsStateWithLifecycle(emptyList())
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    val status by app.archives.pdfStatus.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val key = pending
        pending = null
        if (key != null && uri != null) app.archives.linkPdf(key, uri)
    }
    if (references.isNotEmpty() || status != null) SettingsGroup(R.string.backup_external) {
        status?.let { message ->
            Item(message)
            if (message != PdfChecking) TextButton(onClick = { app.archives.pdfStatus.value = null }) { Text("Dismiss") }
        }
        if (references.isNotEmpty()) {
            Item("Unlinked PDFs", "Choose the original PDF. Kana checks its fingerprint before reconnecting the saved position and keeping read access.")
            val start = offset.coerceAtMost((references.lastIndex / 10) * 10)
            references.drop(start).take(10).forEach { row ->
                val page = decodePdfPosition(row.checkpoint)?.currentPageIndex?.toLong()?.plus(1)
                val detail = "Saved page $page of ${row.pageCount}"
                if (row.contentIdentity == null) {
                    Item(row.title.take(180), "$detail. No fingerprint available. This position stays separate.")
                } else {
                    Item(row.title.take(180), "$detail. Choose matching PDF") {
                        if (pending == null && status != PdfChecking) {
                            pending = row.uri
                            runCatching { picker.launch(arrayOf("application/pdf")) }.onFailure {
                                pending = null
                                app.archives.pdfStatus.value = PdfLinkResult.Failed.message
                            }
                        }
                    }
                }
            }
            if (start > 0) TextButton(onClick = { offset = start - 10 }) { Text("Previous PDFs") }
            if (references.size > start + 10) TextButton(onClick = { offset = start + 10 }) { Text("More PDFs") }
        }
    }
}
