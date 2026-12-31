package com.artemis.ebookreader.feature.library

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.artemis.ebookreader.R
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.app.MainActivity

private const val channel = "kana_books"
private const val progressId = 440
private const val resultId = 441
private const val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

internal val FolderStep.entryLabel get() = when (this) {
    FolderStep.Choose -> null
    is FolderStep.Scanning -> "Finding your books"
    is FolderStep.Importing -> "Importing your books"
    is FolderStep.Review -> "Review discovered books"
    is FolderStep.Finished -> result.heading
    FolderStep.Unavailable -> "Folder unavailable"
    FolderStep.Interrupted -> "Book operation interrupted"
}

internal const val interruption = "Kana could not finish. Already imported books are safe. Choose the source again to retry."

internal fun FolderStep.description(): String = when (this) {
    is FolderStep.Scanning -> "${counts.found} books found"
    is FolderStep.Review -> "${counts.found} books found. Choose what to import."
    is FolderStep.Importing -> "${summary.processed} of $total" +
        (filename?.let { " - ${if (converting) "Converting" else "Importing"} ${it.take(120)}" } ?: "")
    is FolderStep.Finished -> with(result.summary) {
        "$added added, $duplicate duplicates, $failed failed" +
            (if (relinked > 0) ", $relinked relinked" else "") +
            (if (result.skipped > 0) ", ${result.skipped} not processed" else "")
    }
    FolderStep.Interrupted -> interruption
    FolderStep.Unavailable -> "Check folder access and try again."
    FolderStep.Choose -> ""
}

internal class OpenFolder : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        (application as EBookReaderApplication).folders.open.value = intent.action
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}

internal class CancelFolder : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = (context.applicationContext as EBookReaderApplication).folders
        if (session.token == intent.action) session.stop()
    }
}

internal class FolderNotifications(private val app: EBookReaderApplication) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private var last: Pair<FolderStep, Boolean>? = null

    fun build(token: String, step: FolderStep, stopping: Boolean = false): Notification {
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(channel) == null) {
            manager.createNotificationChannel(NotificationChannel(channel, "Book discovery and imports",
                NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(app, 0, Intent(app, OpenFolder::class.java).setAction(token), flags)
        val text = if (stopping) "Stopping..." else step.description()
        val builder = NotificationCompat.Builder(app, channel).setSmallIcon(R.drawable.kana_foreground)
            .setContentTitle(step.entryLabel).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setOnlyAlertOnce(true).setSilent(true).setOngoing(step.busy)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setAutoCancel(!step.busy)
        if (step.busy) {
            builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            if (step is FolderStep.Importing) builder.setProgress(step.total, step.summary.processed, false)
            else builder.setProgress(0, 0, true)
            builder.addAction(0, "View progress", open)
            if (!stopping) builder.addAction(0, "Cancel", PendingIntent.getBroadcast(app, 0,
                Intent(app, CancelFolder::class.java).setAction(token), flags))
        } else builder.addAction(0, if (step is FolderStep.Review) "Review books" else "View results", open)
        return builder.build()
    }

    fun progress(token: String, step: FolderStep, stopping: Boolean) {
        if (!step.busy || last == (step to stopping)) return
        post(progressId, token, step, stopping)
        last = step to stopping
    }

    fun complete(token: String, step: FolderStep) {
        if (step != FolderStep.Choose) post(resultId, token, step, false)
    }

    private fun post(id: Int, token: String, step: FolderStep, stopping: Boolean) {
        runCatching {
            if (NotificationManagerCompat.from(app).areNotificationsEnabled())
                manager.notify(id, build(token, step, stopping))
        }
    }

    fun clear() {
        last = null
        manager.cancel(resultId)
    }
}

internal class FolderService : Service() {
    private val session get() = (application as EBookReaderApplication).folders
    private var active: String? = null
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (active != null) return START_NOT_STICKY
        val step = session.step.value
        if (!step.busy || intent?.action != session.token) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            startForeground(progressId, FolderNotifications(application as EBookReaderApplication).build(session.token, step))
        } catch (_: RuntimeException) {
            session.failedStart()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        active = session.token
        session.execute(this)
        return START_NOT_STICKY
    }

    fun finishWork() {
        active = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        session.stop(system = true)
        finishWork()
    }

    override fun onDestroy() {
        if (active == session.token) session.stop(system = true)
        super.onDestroy()
    }
}
