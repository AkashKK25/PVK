package com.parakeet.voicekeyboard.model

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.parakeet.voicekeyboard.R
import com.parakeet.voicekeyboard.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Foreground service that downloads / imports one model at a time, so the work keeps running
 * when the app is closed or the screen is off. Progress is published to [DownloadStateHolder]
 * and to a notification with a Cancel action. Cancelling keeps the partial download so it can
 * be resumed.
 */
class ModelDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var installer: ModelInstaller? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifyAt = 0L

    private val notificationManager: NotificationManager
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Model downloads",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Progress while a speech model downloads or unpacks"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            if (job?.isActive != true) finishService()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START_MODEL -> {
                val spec = ParakeetModelSpec.fromId(intent.getStringExtra(EXTRA_MODEL_ID))
                goForeground(buildNotification(spec.displayName, "Starting...", 0, true))
                if (job?.isActive != true) startInstall(spec)
            }
            ACTION_START_IMPORT -> {
                goForeground(buildNotification("Importing model", "Starting...", 0, true))
                val uri = intent.data
                if (job?.isActive != true) {
                    if (uri == null) {
                        DownloadStateHolder.set(
                            DownloadState(null, Phase.ERROR, 0L, 0L, "No file was selected."),
                        )
                        finishService()
                    } else {
                        startImport(uri)
                    }
                }
            }
            ACTION_CANCEL -> {
                installer?.abort()
                job?.cancel()
                if (job?.isActive != true) finishService()
            }
            else -> {
                if (job?.isActive != true) finishService()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        installer?.abort()
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------

    private fun startInstall(spec: ParakeetModelSpec) {
        val inst = ModelInstaller(applicationContext)
        installer = inst
        DownloadStateHolder.set(
            DownloadState(spec.id, Phase.STARTING, 0L, spec.archiveBytes, "Starting..."),
        )
        job = scope.launch {
            acquireWakeLock()
            try {
                inst.install(spec) { phase, done, total, message ->
                    publish(spec.displayName, spec.id, phase, done, total, message)
                }
                DownloadStateHolder.set(
                    DownloadState(spec.id, Phase.DONE, spec.installedBytes, spec.installedBytes, "Installed"),
                )
                notifyResult("Model ready", spec.displayName, success = true)
            } catch (e: CancellationException) {
                val kept = ModelManager(applicationContext).partialBytes(spec)
                DownloadStateHolder.set(
                    DownloadState(spec.id, Phase.CANCELLED, kept, spec.archiveBytes, "Paused"),
                )
            } catch (t: Throwable) {
                val text = friendlyError(t)
                DownloadStateHolder.set(
                    DownloadState(
                        spec.id, Phase.ERROR,
                        ModelManager(applicationContext).partialBytes(spec), spec.archiveBytes, text,
                    ),
                )
                notifyResult("Download failed", text, success = false)
            } finally {
                releaseWakeLock()
                finishService()
            }
        }
    }

    private fun startImport(uri: Uri) {
        val inst = ModelInstaller(applicationContext)
        installer = inst
        DownloadStateHolder.set(DownloadState(null, Phase.STARTING, 0L, 0L, "Opening file..."))
        job = scope.launch {
            acquireWakeLock()
            try {
                val stream = contentResolver.openInputStream(uri)
                    ?: throw IOException("Could not open the selected file.")
                val installed = stream.use { input ->
                    inst.importArchive(input) { phase, done, total, message ->
                        publish("Importing model", null, phase, done, total, message)
                    }
                }
                DownloadStateHolder.set(
                    DownloadState(
                        installed.firstOrNull()?.id, Phase.DONE, 0L, 0L,
                        "Imported ${installed.joinToString { it.displayName }}",
                    ),
                )
                notifyResult("Model imported", installed.joinToString { it.displayName }, success = true)
            } catch (e: CancellationException) {
                DownloadStateHolder.set(DownloadState(null, Phase.CANCELLED, 0L, 0L, "Import cancelled"))
            } catch (t: Throwable) {
                val text = friendlyError(t)
                DownloadStateHolder.set(DownloadState(null, Phase.ERROR, 0L, 0L, text))
                notifyResult("Import failed", text, success = false)
            } finally {
                releaseWakeLock()
                finishService()
            }
        }
    }

    private fun publish(
        title: String,
        modelId: String?,
        phase: Phase,
        done: Long,
        total: Long,
        message: String,
    ) {
        DownloadStateHolder.set(DownloadState(modelId, phase, done, total, message))
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotifyAt < 800L) return
        lastNotifyAt = now
        val percent = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
        val text = when (phase) {
            Phase.DOWNLOADING ->
                if (total > 0L) {
                    "${ParakeetModelSpec.formatMb(done)} of ${ParakeetModelSpec.formatMb(total)} · $percent%"
                } else {
                    message
                }
            else -> message
        }
        notificationManager.notify(NOTIFICATION_ID, buildNotification(title, text, percent, total <= 0L))
    }

    private fun finishService() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun goForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        percent: Int,
        indeterminate: Boolean,
    ): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getService(
            this,
            1,
            Intent(this, ModelDownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp)
            .setProgress(100, percent, indeterminate)
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun notifyResult(title: String, text: String, success: Boolean) {
        val openApp = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setCategory(if (success) NotificationCompat.CATEGORY_STATUS else NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(openApp)
            .build()
        notificationManager.notify(RESULT_NOTIFICATION_ID, notification)
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ParakeetVoiceKeyboard:model")
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_START_MODEL = "com.parakeet.voicekeyboard.action.START_MODEL"
        const val ACTION_START_IMPORT = "com.parakeet.voicekeyboard.action.START_IMPORT"
        const val ACTION_CANCEL = "com.parakeet.voicekeyboard.action.CANCEL"
        const val EXTRA_MODEL_ID = "model_id"

        private const val CHANNEL_ID = "model_downloads"
        private const val NOTIFICATION_ID = 4101
        private const val RESULT_NOTIFICATION_ID = 4102
        private const val WAKE_LOCK_TIMEOUT_MS = 3L * 60L * 60L * 1000L

        fun startDownload(context: Context, spec: ParakeetModelSpec) {
            val intent = Intent(context, ModelDownloadService::class.java)
                .setAction(ACTION_START_MODEL)
                .putExtra(EXTRA_MODEL_ID, spec.id)
            ContextCompat.startForegroundService(context, intent)
        }

        fun startImport(context: Context, uri: Uri) {
            val intent = Intent(context, ModelDownloadService::class.java)
                .setAction(ACTION_START_IMPORT)
                .setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            context.startService(
                Intent(context, ModelDownloadService::class.java).setAction(ACTION_CANCEL),
            )
        }

        fun friendlyError(t: Throwable): String {
            val msg = t.message.orEmpty()
            return when {
                t is InsufficientSpaceException -> msg
                msg.contains("ENOSPC", ignoreCase = true) ||
                    msg.contains("No space left", ignoreCase = true) ->
                    "Not enough free storage on this device. Free some space and tap Resume."
                t is UnknownHostException || t is ConnectException || t is SocketTimeoutException ||
                    t is SocketException ->
                    "Could not reach GitHub. Check your internet connection, then tap Resume."
                t is OutOfMemoryError -> "The phone ran out of memory while unpacking the model."
                msg.isNotEmpty() -> msg
                else -> t.javaClass.simpleName
            }
        }
    }
}
