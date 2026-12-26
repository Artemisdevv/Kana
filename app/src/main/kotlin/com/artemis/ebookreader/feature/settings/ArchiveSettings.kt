package com.artemis.ebookreader.feature.settings

import com.artemis.ebookreader.pdf.PdfCapability
import android.Manifest
import android.content.Intent
import android.app.Activity
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.res.painterResource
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
internal fun ArchiveOverview(navigate: (SettingsPage) -> Unit, onBackground: () -> Unit) {
    val app = LocalContext.current.applicationContext as EBookReaderApplication
    val controller = app.archives
    val panel by controller.panel.collectAsStateWithLifecycle()
    val last by controller.last.collectAsStateWithLifecycle()
    when (val current = panel) {
        Panel.Home -> {
            SettingsGroup(R.string.backup_group) {
                Item("Create backup", "Save books and reading data") { navigate(SettingsPage.CreateBackup) }
                SettingsDivider()
                Item("Restore backup", "Choose a Kana backup") { navigate(SettingsPage.RestoreBackup) }
            }
            if (PdfCapability.available) DetachedPdfs(app)
            SettingsGroup(R.string.backup_info) {
                Item("Last successful backup", if (last == 0L) "Never" else stamp(last))
                Item("Local and offline", "Kana saves to the destination you choose. Your storage provider may sync files.")
                Item("Unencrypted", "Backups contain personal reading data. Keep them private and only restore trusted files.")
            }
            NotificationAccess()
        }
        is Panel.Preview -> Item("Resume restoration") { navigate(SettingsPage.RestoreBackup) }
        is Panel.Running -> {
            Running(controller, current)
            Button(onClick = onBackground) { Text("Run in background") }
        }
        is Panel.Result -> {
            SettingsGroup(R.string.settings_backup) { Item(current.title, current.detail) }
            Button(onClick = controller::dismiss) { Text("Done") }
        }
    }
}

@Composable
private fun ArchivePage(label: String, enabled: Boolean, action: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(20.dp, 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
        if (scroll.canScrollForward) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Button(onClick = action, enabled = enabled,
            modifier = Modifier.padding(20.dp, 12.dp).fillMaxWidth().heightIn(min = 52.dp)) { Text(label) }
    }
}

@Composable
private fun Intro(title: String, subtitle: String, icon: Int = R.drawable.ic_settings_backup) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer) {
        Icon(painterResource(icon), null, Modifier.padding(16.dp).size(32.dp))
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium)
        Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ArchiveSettings(page: SettingsPage, navigate: (SettingsPage) -> Unit, onBackground: () -> Unit,
    modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext as EBookReaderApplication
    val controller = app.archives
    val panel by controller.panel.collectAsStateWithLifecycle()
    Box(modifier.fillMaxSize()) {
        when (val current = panel) {
            Panel.Home -> if (page == SettingsPage.CreateBackup) ExportSettings(app) else ChooseBackup(controller)
            is Panel.Preview -> RestoreSettings(controller, current)
            is Panel.Running -> ArchivePage("Run in background", true, onBackground) {
                Running(controller, current)
            }
            is Panel.Result -> ArchivePage("Done", true, {
                controller.dismiss()
                navigate(SettingsPage.Backup)
            }) {
                SettingsGroup(R.string.settings_backup) { Item(current.title, current.detail) }
            }
        }
    }
}

@Composable
private fun Running(controller: Archives, current: Panel.Running) {
    SettingsGroup(R.string.settings_backup) {
        Item(current.task.title, current.description)
        val bar = Modifier.fillMaxWidth().padding(16.dp)
        val fraction = current.fraction
        if (fraction == null || fraction >= 1f) LinearProgressIndicator(bar)
        else LinearProgressIndicator(progress = { fraction }, modifier = bar)
        if (current.cancellable) TextButton(onClick = controller::cancel, enabled = !current.stopping) { Text("Cancel") }
    }
    NotificationAccess()
}

@Composable
private fun ChooseBackup(controller: Archives) {
    var picking by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        picking = false
        controller.picked(uri == null, uri)
    }
    ArchivePage("Choose backup", !picking, {
        picking = true
        runCatching { picker.launch(arrayOf("*/*")) }.onFailure {
            picking = false
            controller.panel.value = Panel.Result("Picker unavailable", "Enable a document provider and try again.")
        }
    }) {
        Intro("Restore your library.", "Choose a trusted .kanabk file. Kana will verify it before making any changes.")
    }
}

@Composable
private fun Included(icon: Int, label: String, included: Boolean = true) {
    Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, Modifier.weight(1f))
        Icon(painterResource(if (included) R.drawable.ic_archive_check else R.drawable.ic_archive_minus),
            if (included) "Included" else "Excluded",
            tint = if (included) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun ExportSettings(app: EBookReaderApplication) {
    var full by rememberSaveable { mutableStateOf(true) }
    var compression by rememberSaveable { mutableStateOf(Compression.BALANCED) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val estimate by produceState<Long?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { app.library.estimatedFileBytes() }.getOrNull() }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        picking = false
        app.archives.picked(result.resultCode == Activity.RESULT_CANCELED,
            result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK }, ExportChoice(full, compression))
    }
    ArchivePage("Create backup", !picking, {
        picking = true
        runCatching { picker.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, backupFilename())) }.onFailure {
            picking = false
            app.archives.panel.value = Panel.Result("Picker unavailable", "Enable a document provider and try again.")
        }
    }) {
        Intro("Keep your books safe.", "Save your library and reading data in a portable backup.", R.drawable.ic_archive_box)
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (preset in listOf(true, false)) {
                val selected = full == preset
                val colors = MaterialTheme.colorScheme
                Surface(shape = MaterialTheme.shapes.large,
                    color = if (selected) colors.secondaryContainer else colors.surfaceContainerLow,
                    border = if (selected) BorderStroke(2.dp, colors.primary) else null) {
                    Item(if (preset) "Full backup" else "Reading data only",
                        if (preset) "Includes your original book files." else "A smaller backup without book files.",
                        selected, radio = true) { full = preset }
                }
            }
        }
        SettingsGroup(R.string.backup_categories) {
            Included(R.drawable.ic_book, "Original book files", full)
            Included(R.drawable.ic_settings_document, if (full) "Library information" else "Book details for saved reading data")
            Included(R.drawable.ic_history, "Reading progress and history")
            Included(R.drawable.ic_bookmarks, "Bookmarks and highlights")
            Included(R.drawable.ic_settings, "App and reader preferences")
        }
        if (full) estimate?.let { Text("Book files before compression \u00b7 ${sizeText(it)}", style = MaterialTheme.typography.bodySmall) }
        Text("External PDFs include reading data only. Backups are unencrypted. Keep them private.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    }
}

private fun <T> Set<T>.toggle(value: T) = if (value in this) this - value else this + value

private fun countLabel(count: Int, singular: String, plural: String = singular + "s") =
    "$count ${if (count == 1) singular else plural}"

private val optional = mapOf("automatic_online_definitions" to "Automatic online definitions",
    "automatic_update_checks" to "Automatic update checks", "external_history" to "External PDF history")

@Composable
private fun RestoreSettings(controller: Archives, current: Panel.Preview) {
    val info = current.info
    val selection = current.selection
    val categories = selection.categories
    val confirmed = selection.replace && current.reviewed != null
    var details by rememberSaveable(info.manifestHash, confirmed) { mutableStateOf(false) }
    var customize by rememberSaveable(info.manifestHash) { mutableStateOf(false) }
    ArchivePage(current.actionLabel, categories.isNotEmpty() && info.verified, { controller.review(current) }) {
        if (confirmed) {
            Intro("Replace selected data?", "Existing records in these categories can be removed even where no replacement is present.")
        } else {
            Intro("Ready to restore.", "Your backup has been verified successfully.")
        }
        SettingsGroup(if (confirmed) R.string.restore_confirm else R.string.restore_verified) {
            Item(current.filename?.takeIf { it.isNotBlank() } ?: "Kana ${info.kanaVersion.take(40)}", stamp(info.createdAt))
            if (info.books > 0) Item("Books", info.books.toString())
            if (info.originals > 0) Item("Original book files", info.originals.toString())
            if (info.positions > 0) Item("Reading progress", countLabel(info.positions, "saved position"))
            if (info.history > 0) Item("Reading history", countLabel(info.history, "entry", "entries"))
            if (info.bookmarks > 0) Item("Bookmarks", info.bookmarks.toString())
            if (info.highlights > 0) Item("Highlights", info.highlights.toString())
            if (info.hasReaderPreferences || info.hasAppPreferences) {
                Item("Preferences", listOfNotNull("App".takeIf { info.hasAppPreferences },
                    "Reader".takeIf { info.hasReaderPreferences }).joinToString(", "))
            }
            if (info.missingOriginals + info.missingPublications > 0 || info.awaiting > 0)
                Item("${info.missingOriginals} missing originals · ${info.missingPublications} missing conversions",
                    "${info.awaiting} unavailable books need their original files.")
            if (info.books > 0 && Category.FILES !in categories) Item("No book files selected", "Reading data for unavailable books waits for a matching import.")
            if (info.conflicts.isNotEmpty() || info.warnings.isNotEmpty()) {
                val notices = buildList {
                    if (info.conflicts.isNotEmpty()) add(countLabel(info.conflicts.size, "conflict"))
                    if (info.warnings.isNotEmpty()) add(countLabel(info.warnings.size, "notice"))
                }
                Item(notices.joinToString(" \u00b7 "),
                    if (details) "Hide details" else "Show details") { details = !details }
                if (details) {
                    info.warnings.forEach { Item(it) }
                    info.conflictCounts.forEach { (kind, count) -> Item("$kind · $count") }
                }
            }
        }
        if (!confirmed) {
            TextButton(onClick = { customize = !customize }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (customize) "Hide restoration options" else "Customize restoration")
            }
            if (customize) RestorationOptions(controller, current)
            else if (categories != info.categories || selection.replace)
                Item(if (selection.replace) "Replace selected data" else "Selected data", categories.labels())
        } else {
            SettingsGroup(R.string.restore_categories) {
                Item(if (selection.replace) "Replace selected data" else "Merge", categories.labels())
                if (Category.READER in categories || Category.SETTINGS in categories)
                    Item("Selected preferences use backup values.")
                if (selection.opt.isNotEmpty()) Item("Apply saved choices", selection.opt.joinToString {
                    optional.getValue(it) + if (it in info.enabledChoices) " (on)" else " (off)"
                })
                if (selection.replace) {
                    Item("Unrelated books and unselected categories stay unchanged.")
                    if (info.targets.isNotEmpty()) AffectedBooks(info)
                    if (Category.FILES in categories) Item("Compatible book metadata is replaced. Healthy local files are retained.")
                    if (Category.HISTORY in categories) Item("Detached PDF history is replaced. Linked local PDFs are kept.")
                    if (Category.READER in categories || Category.SETTINGS in categories)
                        Item("Missing supported preferences reset to defaults. Unchecked optional choices stay local.")
                }
            }
            TextButton(onClick = { controller.select(current, selection) }) { Text("Change selection") }
        }
    }
}

@Composable
private fun RestorationOptions(controller: Archives, current: Panel.Preview) {
    val info = current.info
    val selection = current.selection
    val categories = selection.categories
    SettingsGroup(R.string.restore_categories) {
        for (category in info.categories) Item(category.label, selected = category in categories) {
            controller.select(current, selection.copy(categories = categories.toggle(category), opt = emptySet()))
        }
        for ((key, label) in optional) {
            val group = if (key == "external_history") Category.READER else Category.SETTINGS
            if (key == "external_history" && !PdfCapability.available) continue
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
