package br.familia.e.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import br.familia.e.HeSessionCoordinator
import br.familia.e.MainActivity

/**
 * Serviço leve e silencioso que mantém a sinalização H <-> E conectada em segundo plano
 * e dispara reconexão automática quando a rede oscila (Wi-Fi / 4G / 5G).
 *
 * Usa foregroundServiceType="remoteMessaging" (compatível com Android 14/15 sem limite de 6h).
 */
class HeConnectionService : Service() {
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false
    private var screenStateReceiverRegistered = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            if (action != Intent.ACTION_SCREEN_ON &&
                action != Intent.ACTION_SCREEN_OFF &&
                action != Intent.ACTION_USER_PRESENT
            ) {
                return
            }
            Log.i(TAG, "System screen/lock event received: $action")
            HeSessionCoordinator.onDeviceLockStateChanged(
                context = applicationContext,
                action = action,
                reason = action
            )
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.i(TAG, "Network available; ensuring H <-> E listeners are active")
            HeSessionCoordinator.onNetworkAvailable(applicationContext)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                HeSessionCoordinator.onNetworkAvailable(applicationContext)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            else -> {
                ensureChannel()
                val notification = buildNotification()
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                } else {
                    0
                }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to start HeConnectionService in foreground: ${e.message}")
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }
                isRunning = true
                registerNetworkCallback()
                registerScreenStateReceiver()
                HeSessionCoordinator.restoreSessionIfPaired(applicationContext, startService = false)
                HeSessionCoordinator.onDeviceLockStateChanged(
                    context = applicationContext,
                    action = null,
                    reason = "service_start"
                )
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        unregisterScreenStateReceiver()
        unregisterNetworkCallback()
        isRunning = false
        super.onDestroy()
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        }.onFailure { e ->
            Log.w(TAG, "Failed registering network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        networkCallbackRegistered = false
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            // RECEIVER_NOT_EXPORTED atende Android 13/14/15 e recebe broadcasts protegidos do sistema
            // bloqueando intents forjados por outros apps.
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenStateReceiverRegistered = true
        }.onFailure { e ->
            Log.w(TAG, "Failed registering screen state receiver: ${e.message}")
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!screenStateReceiverRegistered) return
        runCatching { unregisterReceiver(screenStateReceiver) }
        screenStateReceiverRegistered = false
    }

    private fun stopSelfCleanly() {
        unregisterScreenStateReceiver()
        unregisterNetworkCallback()
        isRunning = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Conexão em segundo plano (H & E)",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Mantém a conexão silenciosa com H em segundo plano."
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
            310,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("H & E")
            .setContentText("Conexão ativa em segundo plano")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(openPending)
            .build()
    }

    companion object {
        private const val TAG = "HeConnFgs"
        private const val CHANNEL_ID = "he_background_connection_channel"
        private const val NOTIFICATION_ID = 4100
        const val ACTION_START = "br.familia.e.action.START_CONN_FGS"
        const val ACTION_STOP = "br.familia.e.action.STOP_CONN_FGS"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, HeConnectionService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { e ->
                Log.w(TAG, "Deferred starting HeConnectionService: ${e.message}")
            }
        }

        fun stop(context: Context) {
            if (!isRunning) {
                runCatching { context.stopService(Intent(context, HeConnectionService::class.java)) }
                return
            }
            runCatching { context.stopService(Intent(context, HeConnectionService::class.java)) }
            isRunning = false
        }
    }
}
