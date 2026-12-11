package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.example.MainActivity
import com.example.R
import com.example.media.RecorderState
import com.example.session.DashcamSessionController
import com.example.session.DashcamSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Serviço em primeiro plano (`camera|microphone`) que mantém o buffer de 30s e a escuta
 * contínua ativos mesmo com a tela bloqueada, oferecendo controle imediato de parada
 * direta na notificação fixa ou ao fechar o aplicativo nos recentes.
 */
class DashcamForegroundService : Service(), LifecycleOwner {

    companion object {
        const val ACTION_START = "com.example.action.START_BACKGROUND_DASHCAM"
        const val ACTION_STOP_BACKGROUND = "com.example.action.STOP_BACKGROUND_DASHCAM"
        const val ACTION_TOGGLE_RECORD = "com.example.action.TOGGLE_RECORD_BACKGROUND"

        private const val CHANNEL_ID = "okcam_background_channel"
        private const val NOTIFICATION_ID = 401
    }

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var notificationObserverJob: Job? = null
    private lateinit var sessionController: DashcamSessionController

    override fun onCreate() {
        super.onCreate()
        sessionController = DashcamSessionController.getInstance(applicationContext)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_BACKGROUND -> {
                sessionController.disableBackgroundModeFromService()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_RECORD -> {
                when (sessionController.recorderEngine.telemetry.value.state) {
                    RecorderState.BUFFERING -> sessionController.onStartRecordingClicked()
                    RecorderState.RECORDING -> sessionController.onStopRecordingClicked()
                    else -> Unit
                }
                return START_STICKY
            }
        }

        if (!sessionController.hasCameraAndAudioPermissions()) {
            stopSelf()
            return START_NOT_STICKY
        }

        val startedForeground = runCatching {
            val fgsTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(sessionController.uiState.value),
                fgsTypes
            )
            true
        }.getOrDefault(false)

        if (!startedForeground) {
            sessionController.disableBackgroundModeFromService()
            stopSelf()
            return START_NOT_STICKY
        }

        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        sessionController.attachServiceLifecycle(this)
        observeStateForNotification()
        return START_STICKY
    }

    private fun observeStateForNotification() {
        notificationObserverJob?.cancel()
        notificationObserverJob = serviceScope.launch {
            sessionController.uiState.collect { state ->
                val manager = getSystemService(NotificationManager::class.java)
                manager?.notify(NOTIFICATION_ID, buildNotification(state))
            }
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.notif_channel_desc)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(state: DashcamSessionState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopBgIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, DashcamForegroundService::class.java).apply {
                action = ACTION_STOP_BACKGROUND
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleRecordIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, DashcamForegroundService::class.java).apply {
                action = ACTION_TOGGLE_RECORD
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val telemetry = state.telemetry
        val isRecording = telemetry.state == RecorderState.RECORDING
        val isSaving = telemetry.state == RecorderState.SAVING

        val title = if (isRecording) {
            getString(R.string.notif_title_recording)
        } else {
            getString(R.string.notif_title_buffering)
        }

        val body = when {
            isSaving -> getString(R.string.notif_body_saving)
            isRecording -> getString(R.string.notif_body_recording)
            else -> getString(
                R.string.notif_body_buffering,
                telemetry.bufferedSeconds.toInt().coerceIn(0, 30)
            )
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_okcam)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent)

        if (telemetry.state == RecorderState.BUFFERING || telemetry.state == RecorderState.RECORDING) {
            val toggleLabel = if (isRecording) {
                getString(R.string.action_stop)
            } else {
                getString(R.string.action_record)
            }
            builder.addAction(0, toggleLabel, toggleRecordIntent)
        }

        builder.addAction(
            0,
            getString(R.string.notif_action_disable),
            stopBgIntent
        )

        return builder.build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        sessionController.onTaskRemovedFromRecents()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        notificationObserverJob?.cancel()
        serviceScope.cancel()
        if (lifecycleRegistry.currentState != Lifecycle.State.DESTROYED) {
            lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        }
        sessionController.detachServiceLifecycle(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
