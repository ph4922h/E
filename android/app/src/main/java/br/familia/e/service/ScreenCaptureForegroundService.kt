package br.familia.e.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import br.familia.e.HeSessionCoordinator
import br.familia.e.MainActivity
import br.familia.e.R

class ScreenCaptureForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                HeSessionCoordinator.stopScreenFromUser(applicationContext)
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                ensureChannel()
                val notification = buildNotification()
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    0
                }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed starting ScreenCaptureForegroundService", e)
                    notifyReady(false)
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }
                acquireLocks()
                isRunning = true
                notifyReady(true)
                return START_NOT_STICKY
            }
            else -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        releaseLocks()
        isRunning = false
        super.onDestroy()
    }

    private fun stopSelfCleanly() {
        releaseLocks()
        isRunning = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null && pm != null) {
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "br.familia.e:ScreenShareWakeLock"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiLock == null && wm != null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "br.familia.e:ScreenShareWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        }
        wifiLock = null
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "\u3164\u3164",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = ""
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            201,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenCaptureForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            202,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_custom)
            .setContentTitle("\u3164\u3164")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(R.drawable.ic_notif_custom, "\u3164\u3164", stopPending)
            .build()
    }

    companion object {
        private const val TAG = "HeScreenFgs"
        private const val CHANNEL_ID = "he_active_screen_channel"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_START = "br.familia.e.action.START_SCREEN_FGS"
        const val ACTION_STOP = "br.familia.e.action.STOP_SCREEN_FGS"

        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile
        private var readyCallback: ((Boolean) -> Unit)? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        private fun notifyReady(success: Boolean) {
            val cb = readyCallback
            readyCallback = null
            if (cb != null) {
                mainHandler.post { cb(success) }
            }
        }

        /**
         * Inicia o ForegroundService mediaProjection e aguarda confirmação antes de chamar
         * MediaProjectionManager.getMediaProjection() (obrigatório no Android 14/15).
         */
        fun startAndAwait(context: Context, onReady: (Boolean) -> Unit) {
            readyCallback = onReady
            val intent = Intent(context, ScreenCaptureForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            readyCallback = null
            runCatching { context.stopService(Intent(context, ScreenCaptureForegroundService::class.java)) }
            isRunning = false
        }
    }
}
