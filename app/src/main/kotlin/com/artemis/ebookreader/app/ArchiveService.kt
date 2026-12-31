package com.artemis.ebookreader.app

import android.app.*
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.backup.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal data class Request(val task: Task, val uri: Uri, val export: ExportChoice? = null,
    val preview: Panel.Preview? = null)

internal const val PdfChecking = "Checking PDF fingerprint..."

internal class Archives(private val app: EBookReaderApplication) {
    val pdfStatus = MutableStateFlow<String?>(null)

    fun linkPdf(key: String, uri: Uri) {
        if (panel.value != Panel.Home || pdfStatus.value == PdfChecking) return
        pdfStatus.value = PdfChecking
        app.scope.launch {
            pdfStatus.value = try {
                app.relinkExternalPdf(key, uri)
            } catch (cancelled: CancellationException) {
                pdfStatus.value = null
                throw cancelled
            } catch (_: Exception) {
                com.artemis.ebookreader.data.library.PdfLinkResult.Failed.message
            }
        }
    }

    val open = MutableStateFlow(false)
    val panel = MutableStateFlow<Panel>(Panel.Home)
    val last = MutableStateFlow(0L)
    private val prefs by lazy { app.getSharedPreferences("archive_operations", 0) }
    val onboarding by lazy { OnboardingState(prefs) }
    private var source: Uri? = null
    var token = 0
        private set
    private var queued: Request? = null
    @Volatile private var cancelAction: (() -> Unit)? = null
    private val running get() = panel.value as? Panel.Running

    suspend fun startup() = withContext(Dispatchers.IO) {
        onboarding.initialize(app)
        val recovered = app.library.restoreOperation(onboarding::recordApplied).recover()
        if (onboarding.recover(recovered)) {
            open.value = false
            return@withContext
        }
        last.value = prefs.getLong("last", 0)
        val pending = prefs.getString("active", null)
        val result = startupOutcome(recovered, pending)
        if (result != null) {
            prefs.edit().remove("active").commit()
            panel.value = result
            open.value = true
        }
    }

    fun discardPreview() {
        if (panel.value is Panel.Preview) dismiss()
    }

    fun dismiss() {
        if (running == null) {
            source = null
            panel.value = Panel.Home
        }
    }

    fun select(current: Panel.Preview, next: Selection) {
        panel.compareAndSet(current, current.copy(selection = next, reviewed = null))
    }

    fun review(current: Panel.Preview) {
        if (panel.value !== current) return
        val options = current.selection.options(current.info)
        if (current.reviewed != null && current.reviewed != options) return
        start(Request(if (current.needsConfirmation) Task.Review else Task.Restore, source ?: return, preview = current))
    }

    fun picked(cancelled: Boolean, uri: Uri?, export: ExportChoice? = null) {
        if (cancelled || panel.value != Panel.Home) return
        if (uri == null || uri.scheme != "content" || uri.authority.isNullOrBlank()) {
            panel.value = Panel.Result("Document unavailable", if (export == null)
                "Choose a different document provider." else "Check the destination for an empty file and try another provider.")
            return
        }
        start(Request(if (export == null) Task.Inspect else Task.Export, uri, export))
    }

    fun start(request: Request) {
        if (app.ready.value != true || running != null) return
        if (request.preview != null && request.preview !== panel.value) return
        if (request.preview == null && panel.value != Panel.Home) return
        if (request.uri.scheme != "content") {
            panel.value = Panel.Result("Document unavailable", "Choose a different document provider.")
            return
        }
        if (request.task == Task.Inspect) source = request.uri
        token++
        queued = request
        panel.value = Panel.Running(request.task)
        try {
            val grant = if (request.task == Task.Export) Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                else Intent.FLAG_GRANT_READ_URI_PERMISSION
            ContextCompat.startForegroundService(app, Intent(app, ArchiveService::class.java)
                .setData(request.uri).addFlags(grant))
        } catch (_: Exception) {
            reject()
        }
    }

    fun reject() {
        val request = queued ?: return
        queued = null
        app.scope.launch {
            panel.value = withContext(Dispatchers.IO) {
                if (request.task == Task.Export) exportIssue(false, runCatching {
                    NewBackupDocument(app.contentResolver, request.uri).remove()
                }.getOrDefault(false)) else Panel.Result("Could not start", "Keep Kana visible and try again.")
            }
        }
    }

    fun cancel() {
        panel.update { if (it is Panel.Running) it.stop() else it }
        if (running?.stopping == true) cancelAction?.invoke()
    }

    fun execute(done: () -> Unit) {
        val request = queued ?: return
        queued = null
        app.scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    if (!prefs.edit().putString("active", request.task.name).commit()) {
                        if (request.task == Task.Export) return@withContext exportIssue(false, runCatching {
                            NewBackupDocument(app.contentResolver, request.uri).remove()
                        }.getOrDefault(false))
                        error("Storage unavailable")
                    }
                    if (request.task == Task.Export) export(request) else read(request)
                } catch (_: Exception) {
                    if (app.library.mutations.blocked) {
                        app.ready.value = false
                        Panel.Result("Recovery required", "Restart Kana to finish restoration.")
                    } else if (request.task == Task.Export) exportIssue(false, false)
                    else if (running?.stopping == true) Panel.Result("Check cancelled", "No changes were made.")
                    else Panel.Result("Could not verify backup", "Choose the original Kana backup again. Check storage, read access and version compatibility.")
                } finally {
                    if (app.library.mutations.blocked) app.ready.value = false
                    prefs.edit().remove("active").commit()
                }
            }
            cancelAction = null
            done()
            panel.value = result
        }
    }

    private fun attach(cancel: () -> Unit) {
        cancelAction = cancel
        if (running?.stopping == true) cancel()
    }

    private suspend fun export(r: Request): Panel.Result {
        val choice = requireNotNull(r.export)
        val op = app.library.backupOperation()
        attach(op::cancel)
        val dest = NewBackupDocument(app.contentResolver, r.uri)
        val result = op.run(dest, choice.categories, choice.compression) { p ->
            panel.update { (it as Panel.Running).copy(stage = when (p.stage) {
                Stage.PREPARING -> "Preparing library"
                Stage.EXTERNAL_PDFS -> "Hashing external PDF ${p.externalIndex} of ${p.externalTotal}"
                Stage.FILES -> "Copying book files"
                Stage.METADATA -> "Saving reading data"
                Stage.FINALIZING -> "Finalizing archive"
            }, bytes = p.bytes, total = p.totalBytes, books = p.books) }
        }
        return when (result) {
            is BackupResult.Cancelled -> exportIssue(true, result.destinationRemoved)
            is BackupResult.Failure -> exportIssue(false, result.destinationRemoved,
                limit = result.cause is BackupLimitExceeded, invalidCheckpoint = result.cause is InvalidExternalCheckpoint)
            is BackupResult.Success -> {
                val now = checkNotNull(result.completionTime())
                val recorded = prefs.edit().putLong("last", now).remove("active").commit()
                last.value = now
                var name = "Selected document"
                var size = ""
                runCatching {
                    app.contentResolver.query(r.uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null, null, null)?.use {
                        if (it.moveToFirst()) {
                            name = it.getString(0)?.substringAfterLast('/')?.take(180) ?: name
                            if (!it.isNull(1) && it.getLong(1) > 0) size = " · " + sizeText(it.getLong(1))
                        }
                    }
                }
                val notes = buildList {
                    if (result.missingFiles > 0) add("${result.missingFiles} missing files omitted.")
                    if (result.externalReferences > 0) add("${result.externalReferences} external PDF references only.")
                    if (result.unavailableExternal > 0)
                        add("${result.unavailableExternal} external PDFs could not be verified. Their reading data was kept.")
                    if (!recorded) add("Could not save the completion time.")
                    if (!name.endsWith(".kanabk", true)) add("Check the provider filename and use the .kanabk extension.")
                }
                Panel.Result(if (notes.isEmpty()) "Backup complete" else "Backed up with warnings",
                    "$name$size\n${stamp(now)} · ${running?.books ?: 0} books\n${choice.categories.labels()}\n" + notes.joinToString("\n"))
            }
        }
    }

    private suspend fun read(r: Request): Panel {
        val input = BackupDocument(app.contentResolver, r.uri)
        val op = app.library.restoreOperation(onboarding::recordApplied)
        attach(op::cancel)
        val old = r.preview
        val options = old?.selection?.options(old.info)
        val progress: (RestoreProgress) -> Unit = { p ->
            panel.update { (it as Panel.Running).copy(stage = p.stage.name.lowercase().replaceFirstChar { it.uppercase() },
                bytes = p.bytes, total = old?.info?.archiveBytes, records = p.records, books = p.books,
                cancellable = p.cancellable, stopping = it.stopping && p.cancellable) }
        }
        if (r.task != Task.Restore) {
            val verified = op.inspect(input, options?.categories, options?.replace ?: false,
                preliminary = { panel.update { (it as Panel.Running).copy(stage = "Preliminary check · verifying directory") } },
                progress = progress)
            require(verified.verified && (options == null || options.confirmedManifest == verified.manifestHash))
            val filename = old?.filename ?: runCatching {
                app.contentResolver.query(r.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0)?.substringAfterLast('/')?.take(180) else null
                }
            }.getOrNull()
            return Panel.Preview(verified, old?.selection ?: Selection(verified.categories),
                old?.selection?.options(verified), filename)
        }
        require(options != null && (!options.replace || options == old.reviewed))
        return when (val result = op.restore(input, options, progress)) {
            RestoreResult.Cancelled -> Panel.Result("Restore cancelled", "Your data is unchanged.")
            is RestoreResult.Success -> if (onboarding.step.value == SetupStep.Done) restored(result) else {
                source = null
                open.value = false
                onboarding.finish()
                Panel.Home
            }
            is RestoreResult.Failure -> when (result.recovery) {
                Recovery.REQUIRED -> {
                    app.ready.value = false
                    Panel.Result("Recovery required", "Restart Kana to finish restoration.")
                }
                Recovery.CLEANUP_REQUIRED -> Panel.Result("Cleanup required", "Restart Kana to remove temporary files.")
                else -> Panel.Result("Restore failed", "The library or backup may have changed. Check storage and file access, then inspect the original backup again.")
            }
        }
    }
}

internal class ArchiveCancel : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: Intent) {
        val controller = (context.applicationContext as EBookReaderApplication).archives
        if (intent.getIntExtra("token", -1) == controller.token) controller.cancel()
    }
}

internal class ArchiveService : Service() {
    companion object {
        const val OPEN = "com.artemis.ebookreader.BACKUP"
        private const val CHANNEL = "archive"
        private const val ID = 429
    }
    private val archives get() = (application as EBookReaderApplication).archives
    private var ticker: Job? = null
    override fun onBind(intent: Intent?) = null
    private fun notification(p: Panel.Running): Notification {
        val cancel = Intent(this, ArchiveCancel::class.java).putExtra("token", archives.token)
        val intent = Intent(this, MainActivity::class.java).setAction(OPEN)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_settings_backup)
            .setContentTitle(p.task.title).setContentText(p.description).setOnlyAlertOnce(true).setOngoing(true)
            .apply {
                if (p.cancellable && !p.stopping) addAction(0, "Cancel", PendingIntent.getBroadcast(
                    this@ArchiveService, archives.token, cancel, PendingIntent.FLAG_IMMUTABLE))
            }
            .setContentIntent(PendingIntent.getActivity(this, ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setProgress(1000, ((p.fraction ?: 0f) * 1000).toInt(), p.fraction == null || p.fraction == 1f).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val p = archives.panel.value as? Panel.Running ?: return START_NOT_STICKY.also { stopSelf() }
        val manager = getSystemService(NotificationManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Backup and restore", NotificationManager.IMPORTANCE_LOW))
            startForeground(ID, notification(p))
        } catch (_: Exception) {
            archives.reject()
            stopSelf()
            return START_NOT_STICKY
        }
        ticker?.cancel()
        ticker = (application as EBookReaderApplication).scope.launch {
            while (true) {
                delay(1000)
                val current = archives.panel.value as? Panel.Running ?: break
                runCatching { manager.notify(ID, notification(current)) }
            }
        }
        archives.execute { finishWork() }
        return START_NOT_STICKY
    }

    private fun finishWork() {
        ticker?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() {
        ticker?.cancel()
        super.onDestroy()
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        archives.cancel()
        finishWork()
    }
}
