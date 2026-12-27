package br.familia.e.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
                if (!hasRequiredPermissions(this, includeCamera)) {
                    Log.w(TAG, "Missing runtime permissions for CallForegroundService (camera=$includeCamera)")
                    notifyStartCallbacks(false)
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }

                ensureChannel()
                val notification = buildNotification(includeCamera)
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    if (includeCamera) {
                        type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    }
                    type
                } else {
                    0
                }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed starting CallForegroundService (camera=$includeCamera)", e)
                    notifyStartCallbacks(false)
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }
                isRunning = true
                notifyStartCallbacks(true)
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
        notifyStartCallbacks(false)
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
            "Câmera e microfone"
        } else {
            "Microfone"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText("Toque em Encerrar para interromper.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Encerrar", stopPending)
            .build()
    }

    companion object {
        private const val TAG = "HeCallFgs"
        private const val CHANNEL_ID = "he_active_call_channel"
        private const val NOTIFICATION_ID = 4101
        private const val START_TIMEOUT_MS = 3_000L
        const val ACTION_START = "br.familia.e.action.START_CALL_FGS"
        const val ACTION_STOP = "br.familia.e.action.STOP_CALL_FGS"
        const val EXTRA_INCLUDE_CAMERA = "include_camera"

        @Volatile
        var isRunning: Boolean = false
            private set

        private val mainHandler = Handler(Looper.getMainLooper())
        private val pendingRequests = mutableListOf<StartRequest>()

        private class StartRequest(private val onResult: (Boolean) -> Unit) {
            private var completed = false
            val timeoutRunnable = Runnable {
                complete(false, timedOut = true)
            }

            fun complete(success: Boolean, timedOut: Boolean = false) {
                val shouldInvoke = synchronized(pendingRequests) {
                    if (completed) {
                        false
                    } else {
                        completed = true
                        pendingRequests.remove(this)
                        true
                    }
                }
                mainHandler.removeCallbacks(timeoutRunnable)
                if (shouldInvoke) {
                    if (timedOut) {
                        Log.w(TAG, "Timed out waiting for CallForegroundService start")
                    }
                    mainHandler.post { onResult(success) }
                }
            }
        }

        fun hasRequiredPermissions(context: Context, includeCamera: Boolean): Boolean {
            val micGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!micGranted) return false
            if (!includeCamera) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun start(
            context: Context,
            includeCamera: Boolean,
            onResult: (Boolean) -> Unit = {}
        ) {
            if (!hasRequiredPermissions(context, includeCamera)) {
                mainHandler.post { onResult(false) }
                return
            }

            val req = StartRequest(onResult)
            synchronized(pendingRequests) {
                pendingRequests.add(req)
            }
            mainHandler.postDelayed(req.timeoutRunnable, START_TIMEOUT_MS)

            val intent = Intent(context, CallForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_INCLUDE_CAMERA, includeCamera)
            }

            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { e ->
                Log.w(TAG, "startForegroundService failed for CallForegroundService: ${e.message}")
                req.complete(false)
            }
        }

        private fun notifyStartCallbacks(success: Boolean) {
            val copy = synchronized(pendingRequests) {
                if (pendingRequests.isEmpty()) return
                pendingRequests.toList()
            }
            copy.forEach { it.complete(success) }
        }

        fun stop(context: Context) {
            notifyStartCallbacks(false)
            if (!isRunning) {
                runCatching { context.stopService(Intent(context, CallForegroundService::class.java)) }
                return
            }
            val intent = Intent(context, CallForegroundService::class.java)
            runCatching { context.stopService(intent) }
            isRunning = false
        }
    }
}
