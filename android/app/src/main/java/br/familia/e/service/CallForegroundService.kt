package br.familia.e.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import br.familia.e.HeSessionCoordinator
import br.familia.e.MainActivity

class CallForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                HeSessionCoordinator.stopCallFromUser(applicationContext)
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val includeCamera = intent.getBooleanExtra(EXTRA_INCLUDE_CAMERA, false)
                ensureChannel()
                val notification = buildNotification(includeCamera)
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (includeCamera) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                } else {
                    0
                }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed starting CallForegroundService (camera=$includeCamera)", e)
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }
                isRunning = true
                return START_NOT_STICKY
            }
            else -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    private fun stopSelfCleanly() {
        isRunning = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Chamada ativa (H & E)",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Exibida enquanto microfone ou câmera estiverem em uso."
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(includeCamera: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, CallForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            102,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (includeCamera) {
            "Câmera e microfone ativos com H"
        } else {
            "Microfone ativo com H"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText("Toque em Encerrar para interromper a transmissão imediatamente.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Encerrar", stopPending)
            .build()
    }

    companion object {
        private const val TAG = "HeCallFgs"
        private const val CHANNEL_ID = "he_active_call_channel"
        private const val NOTIFICATION_ID = 4101
        const val ACTION_START = "br.familia.e.action.START_CALL_FGS"
        const val ACTION_STOP = "br.familia.e.action.STOP_CALL_FGS"
        const val EXTRA_INCLUDE_CAMERA = "include_camera"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context, includeCamera: Boolean) {
            val intent = Intent(context, CallForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_INCLUDE_CAMERA, includeCamera)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            if (!isRunning) {
                runCatching { context.stopService(Intent(context, CallForegroundService::class.java)) }
                return
            }
            val intent = Intent(context, CallForegroundService::class.java)
            context.stopService(intent)
        }
    }
}
