package de.tenkayro.usbcam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal enum class CaptureBadge {
    PREVIEW,
    REC,
    SAVING,
    STREAM_CONNECTING,
    STREAM_RECONNECTING,
    STREAM_LIVE,
}

internal fun SessionState.isCaptureActive(): Boolean =
    recordingSince != null || savingVideo || streamStatus != StreamStatus.OFF

internal fun SessionState.captureBadge(): CaptureBadge = when {
    recordingSince != null -> CaptureBadge.REC
    savingVideo -> CaptureBadge.SAVING
    streamStatus == StreamStatus.CONNECTING -> CaptureBadge.STREAM_CONNECTING
    streamStatus == StreamStatus.RECONNECTING -> CaptureBadge.STREAM_RECONNECTING
    streamStatus == StreamStatus.LIVE -> CaptureBadge.STREAM_LIVE
    else -> CaptureBadge.PREVIEW
}

internal fun SessionState.usesActiveMicrophone(): Boolean =
    (recordingSince != null && recordingHasAudio) || (streamStatus != StreamStatus.OFF && streamHasAudio)

internal fun localizedAppContext(app: Context): Context {
    val locale = AppCompatDelegate.getApplicationLocales()[0] ?: return app
    val config = Configuration(app.resources.configuration).apply { setLocale(locale) }
    return app.createConfigurationContext(config)
}

internal object SessionHost {
    @Volatile private var session: UsbSession? = null

    fun get(context: Context): UsbSession =
        session ?: synchronized(this) {
            session ?: UsbSession(context.applicationContext).also { session = it }
        }
}

class CaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false
    private var activeFgsTypes = 0
    private var lastDisplayKey: NotificationKey? = null

    private data class NotificationKey(
        val badge: CaptureBadge,
        val recAudio: Boolean,
        val streamAudio: Boolean,
        val kbps: Int,
        val startElapsed: Long?,
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val session = SessionHost.get(applicationContext)
        if (intent?.action == ACTION_STOP) {
            session.stopActiveCapture()
        }
        val state = session.state.value
        promoteForeground(state)
        if (!state.isCaptureActive()) {
            shutdownService()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        if (collectJob == null) {
            collectJob = scope.launch {
                session.state.collect { emitted ->
                    if (!emitted.isCaptureActive()) {
                        shutdownService()
                    } else {
                        updateNotification(emitted)
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!SessionHost.get(applicationContext).state.value.isCaptureActive()) {
            shutdownService()
        }
    }

    override fun onDestroy() {
        collectJob?.cancel()
        collectJob = null
        releaseWakeLock()
        scope.cancel()
        foregroundStarted = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val strings = localizedAppContext(applicationContext)
        val channel = NotificationChannel(
            CHANNEL_ID,
            strings.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = strings.getString(R.string.notification_channel_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun promoteForeground(state: SessionState) {
        val types = foregroundServiceTypes(state.usesActiveMicrophone())
        val notification = buildNotification(state)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
        foregroundStarted = true
        activeFgsTypes = types
        lastDisplayKey = displayKey(state)
    }

    private fun updateNotification(state: SessionState) {
        val types = foregroundServiceTypes(state.usesActiveMicrophone())
        val key = displayKey(state)
        if (foregroundStarted && types == activeFgsTypes && key == lastDisplayKey) return
        val notification = buildNotification(state)
        if (!foregroundStarted || types != activeFgsTypes) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
            foregroundStarted = true
            activeFgsTypes = types
        } else if (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        } else {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
        }
        lastDisplayKey = key
    }

    private fun displayKey(state: SessionState) = NotificationKey(
        badge = state.captureBadge(),
        recAudio = state.recordingHasAudio,
        streamAudio = state.streamHasAudio,
        kbps = (state.streamBitrateBps / 1000L).toInt(),
        startElapsed = state.recordingSince ?: state.streamSince,
    )

    private fun foregroundServiceTypes(usesMic: Boolean): Int {
        if (Build.VERSION.SDK_INT < 30) return 0
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (usesMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }

    private fun buildNotification(state: SessionState): Notification {
        val strings = localizedAppContext(applicationContext)
        val badge = state.captureBadge()
        val title = when (badge) {
            CaptureBadge.REC -> strings.getString(R.string.notification_rec_title)
            CaptureBadge.SAVING -> strings.getString(R.string.notification_saving_title)
            CaptureBadge.STREAM_LIVE -> strings.getString(R.string.notification_live_title)
            CaptureBadge.STREAM_CONNECTING -> strings.getString(R.string.notification_connecting_title)
            CaptureBadge.STREAM_RECONNECTING -> strings.getString(R.string.notification_reconnecting_title)
            CaptureBadge.PREVIEW -> strings.getString(R.string.app_name)
        }
        val openHint = strings.getString(R.string.notification_open_hint)
        val text = when (badge) {
            CaptureBadge.REC -> {
                val audio = strings.getString(
                    if (state.recordingHasAudio) R.string.stream_confirm_audio_on else R.string.stream_confirm_audio_off
                )
                strings.getString(R.string.status_with_detail, audio, openHint)
            }
            CaptureBadge.STREAM_LIVE -> {
                val audio = strings.getString(
                    if (state.streamHasAudio) R.string.stream_confirm_audio_on else R.string.stream_confirm_audio_off
                )
                val kbps = (state.streamBitrateBps / 1000L).toInt()
                if (kbps > 0) {
                    strings.getString(R.string.status_with_detail, strings.getString(R.string.stream_kbps_value, kbps), audio)
                } else {
                    strings.getString(R.string.status_with_detail, audio, openHint)
                }
            }
            else -> openHint
        }

        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            piFlags,
        )
        val repostIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CaptureService::class.java).setAction(ACTION_REPOST),
            piFlags,
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            piFlags,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setDeleteIntent(repostIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        val startElapsed = when (badge) {
            CaptureBadge.REC -> state.recordingSince
            CaptureBadge.STREAM_LIVE -> state.streamSince
            else -> null
        }
        if (startElapsed != null) {
            val elapsedMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
            builder.setWhen(System.currentTimeMillis() - elapsedMs)
                .setShowWhen(true)
                .setUsesChronometer(true)
        } else {
            builder.setShowWhen(false)
        }

        if (state.isCaptureActive() && badge != CaptureBadge.SAVING) {
            builder.addAction(0, strings.getString(R.string.notification_stop), stopIntent)
        }

        return builder.build().apply {
            flags = flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:Capture")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        if (!lock.isHeld) {
            lock.acquire(12L * 60L * 60L * 1000L)
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        if (lock.isHeld) runCatching { lock.release() }
        wakeLock = null
    }

    private fun shutdownService() {
        collectJob?.cancel()
        collectJob = null
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        stopSelf()
    }

    companion object {
        private const val CHANNEL_ID = "capture_status"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_SYNC = "de.tenkayro.usbcam.action.SYNC_CAPTURE"
        private const val ACTION_STOP = "de.tenkayro.usbcam.action.STOP_CAPTURE"
        private const val ACTION_REPOST = "de.tenkayro.usbcam.action.REPOST_CAPTURE"

        fun sync(context: Context, active: Boolean) {
            if (!active) return
            val intent = Intent(context, CaptureService::class.java).setAction(ACTION_SYNC)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { error -> Log.w(TAG, "CaptureService start failed", error) }
        }
    }
}
