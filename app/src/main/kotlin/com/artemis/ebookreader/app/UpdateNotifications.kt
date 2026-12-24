package com.artemis.ebookreader.app

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.artemis.ebookreader.BuildConfig
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.update.KanaRelease
import com.artemis.ebookreader.feature.settings.UpdateStatus
import com.artemis.ebookreader.feature.settings.fullLabel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

private const val channel = "kana_updates"
private const val progressChannel = "kana_update_progress"
private const val noticeId = 430
private const val progressId = 431
private const val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

internal enum class AlertKind { Offer, Progress, Ready, Failure }
internal data class UpdateAlert(val kind: AlertKind, val release: KanaRelease, val bytes: Long = 0) {
    val percent get() = if (release.size > 0) (bytes.toDouble() / release.size * 100).toInt().coerceIn(0, 100) else null
}

internal fun UpdateStatus.alert(announce: Boolean, lastOffer: Long): UpdateAlert? = when (this) {
    is UpdateStatus.Available -> if (announce && lastOffer != release.code)
        UpdateAlert(AlertKind.Offer, release) else null
    is UpdateStatus.Downloading -> if (cancelling) null else UpdateAlert(AlertKind.Progress, release, bytes)
    is UpdateStatus.Ready -> UpdateAlert(AlertKind.Ready, release)
    is UpdateStatus.Failed -> release?.let { UpdateAlert(AlertKind.Failure, it) }
    else -> null
}

// A deduplicated offer can stay posted, but a cached installer for an older
// version must not override the result of discovery.
internal fun UpdateStatus.keepOffer(postedCode: Long): Boolean = postedCode > 0 && when (this) {
    UpdateStatus.Idle -> true
    is UpdateStatus.Available -> release.code == postedCode
    else -> false
}

internal class UpdateTap(val code: Long, val install: Boolean)

// Only immutable pending intents can reach this private activity. The exported
// launcher never interprets external extras as permission to launch an installer.
internal class OpenUpdate : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val code = intent.getLongExtra("release", 0)
        if (code > BuildConfig.VERSION_CODE && intent.getIntExtra("build", -1) == BuildConfig.VERSION_CODE) {
            (application as EBookReaderApplication).updateAlerts.tap.value = UpdateTap(code, intent.getBooleanExtra("install", false))
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }
}

internal class CancelUpdate : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as EBookReaderApplication
        val token = intent.getStringExtra("transfer") ?: return
        if (app.updateAlerts.transfer == token) app.updates.cancelDownload()
    }
}

internal class UpdateReplaced : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(noticeId)
        manager.cancel(progressId)
    }
}

internal class UpdateNotifications(private val app: EBookReaderApplication) {
    val tap = MutableStateFlow<UpdateTap?>(null)
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val prefs by lazy { app.getSharedPreferences("update_notifications", 0) }
    var transfer: String? = null
        private set
    var foreground: UpdateDownloadService? = null
    private var lastProgress = 0L

    fun observe() {
        app.scope.launch {
            app.updates.status.collect { state ->
                // Recovery can briefly expose an older verified APK before discovery finishes.
                if (state is UpdateStatus.Ready) {
                    app.updates.awaitAutomaticCheckSettled()
                    if (state != app.updates.status.value) return@collect
                }
                refresh()
            }
        }
    }

    fun refresh() {
        try {
            render(app.updates.status.value)
        } catch (error: RuntimeException) {
            Log.w("KanaUpdater", "Update notification unavailable", error)
        }
    }

    private fun render(state: UpdateStatus) {
        val alert = state.alert(app.updates.announceOffer, prefs.getLong("offered", 0))
        if (alert?.kind == AlertKind.Progress) {
            val now = SystemClock.elapsedRealtime()
            if (transfer == null) {
                transfer = UUID.randomUUID().toString()
                manager.cancel(noticeId)
                lastProgress = now
                try {
                    ContextCompat.startForegroundService(app, Intent(app, UpdateDownloadService::class.java))
                    return
                } catch (error: RuntimeException) {
                    Log.w("KanaUpdater", "Foreground execution unavailable", error)
                }
            } else if (now - lastProgress < 600) return
            lastProgress = now
            post(progressId, progress(alert))
            return
        }
        if (transfer != null || state == UpdateStatus.Idle) {
            transfer = null
            foreground?.finishTransfer()
            manager.cancel(progressId)
        }
        if (alert == null) {
            // Only a deduplicated offer may survive a cold start. A previously
            // verified file must pass recovery again before we advertise it.
            if (state is UpdateStatus.Available || state == UpdateStatus.Idle) {
                val posted = manager.activeNotifications.firstOrNull { it.id == noticeId }
                if (posted != null && !state.keepOffer(posted.notification.extras.getLong("offerCode"))) {
                    manager.cancel(noticeId)
                }
            } else manager.cancel(noticeId)
            return
        }
        val version = alert.release.version
        val install = alert.kind == AlertKind.Ready
        val view = open(alert.release, install)
        val builder = builder(channel, view)
        when (alert.kind) {
            AlertKind.Offer -> builder.addExtras(Bundle().apply { putLong("offerCode", alert.release.code) })
                .setContentTitle("Kana $version is available")
                .setContentText("A new version of Kana is ready to download.").addAction(0, "View update", view)
            AlertKind.Ready -> builder.setContentTitle("Kana $version is ready to install")
                .setContentText("Download complete.").addAction(0, "Install update", view)
            AlertKind.Failure -> builder.setContentTitle("Kana $version update failed")
                .setContentText(app.getString((state as UpdateStatus.Failed).problem.fullLabel))
            AlertKind.Progress -> return
        }
        if (post(noticeId, builder.build()) && alert.kind == AlertKind.Offer) {
            prefs.edit().putLong("offered", alert.release.code).apply()
        }
    }

    private fun open(release: KanaRelease, install: Boolean = false): PendingIntent {
        val intent = Intent(app, OpenUpdate::class.java)
            .setAction("kana.update.${BuildConfig.VERSION_CODE}.${release.code}.$install")
            .putExtra("build", BuildConfig.VERSION_CODE).putExtra("release", release.code).putExtra("install", install)
        return PendingIntent.getActivity(app, 0, intent, flags)
    }

    private fun builder(id: String, view: PendingIntent): NotificationCompat.Builder {
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(id) == null) {
            manager.createNotificationChannel(if (id == channel)
                NotificationChannel(id, "Kana updates", NotificationManager.IMPORTANCE_DEFAULT)
            else NotificationChannel(id, "Update downloads", NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(app, id).setSmallIcon(R.drawable.kana_foreground)
            .setContentIntent(view).setOnlyAlertOnce(true).setShowWhen(false)
    }

    fun progress(alert: UpdateAlert): Notification {
        val cancel = Intent(app, CancelUpdate::class.java).setAction(transfer).putExtra("transfer", transfer)
        val bytes = Formatter.formatFileSize(app, alert.bytes)
        val percent = alert.percent
        val detail = if (percent == null) bytes else
            "$percent% · $bytes / ${Formatter.formatFileSize(app, alert.release.size)}"
        return builder(progressChannel, open(alert.release)).setContentTitle("Downloading Kana ${alert.release.version}")
            .setContentText(detail).setProgress(100, percent ?: 0, percent == null).setOngoing(true)
            .setSilent(true).addAction(0, "Cancel", PendingIntent.getBroadcast(app, 0, cancel, flags)).build()
    }

    private fun post(id: Int, notification: Notification): Boolean {
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 26 &&
            manager.getNotificationChannel(notification.channelId)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        manager.notify(id, notification)
        return true
    }
}

// The existing application controller still owns the only transfer and verification job.
internal class UpdateDownloadService : Service() {
    private val app get() = application as EBookReaderApplication
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val alerts = app.updateAlerts
        val progress = app.updates.status.value.alert(false, 0)
        if (progress?.kind != AlertKind.Progress || alerts.transfer == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            startForeground(progressId, alerts.progress(progress))
            alerts.foreground = this
        } catch (error: RuntimeException) {
            Log.w("KanaUpdater", "Could not promote update download", error)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    fun finishTransfer() {
        app.updateAlerts.foreground = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.updates.cancelDownload()
        finishTransfer()
    }

    override fun onDestroy() {
        if (app.updateAlerts.foreground === this) app.updateAlerts.foreground = null
        super.onDestroy()
    }
}
