package br.familia.e.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import br.familia.e.HeSessionCoordinator
import br.familia.e.MainActivity
import br.familia.e.data.DeviceStateStore

/**
 * Serviço leve e silencioso que mantém a sinalização H <-> E conectada em segundo plano,
 * observa mudanças de tela/bloqueio, rede validada, Wi-Fi e recupera após remoção dos recentes.
 */
class HeConnectionService : Service() {
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false
    private var wifiCallbackRegistered = false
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
            val caps = connectivityManager?.getNetworkCapabilities(network)
            val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            if (hasInternet && isValidated) {
                Log.i(TAG, "Validated network available; restoring H <-> E connectivity")
                HeSessionCoordinator.onNetworkCapabilitiesChanged(
                    context = applicationContext,
                    hasInternet = true,
                    isValidated = true
                )
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            HeSessionCoordinator.onNetworkCapabilitiesChanged(
                context = applicationContext,
                hasInternet = hasInternet,
                isValidated = isValidated
            )
        }

        override fun onLost(network: Network) {
            val cm = connectivityManager
            val activeCaps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val stillValidated = activeCaps != null &&
                activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (!stillValidated) {
                Log.i(TAG, "Network lost; marking offline until validated internet returns")
                HeSessionCoordinator.onNetworkLost()
            }
        }
    }

    private val wifiCallback: ConnectivityManager.NetworkCallback? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    val ssid = (networkCapabilities.transportInfo as? WifiInfo)?.ssid
                    HeSessionCoordinator.onWifiSsidChanged(applicationContext, ssid)
                }

                override fun onLost(network: Network) {
                    HeSessionCoordinator.onWifiSsidChanged(applicationContext, null)
                }
            }
        } else {
            null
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
                if (!startForegroundSafely(notification)) {
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }
                activeInstance = this
                isRunning = true
                registerNetworkCallback()
                registerWifiCallback()
                registerScreenStateReceiver()
                TelemetryWakeReceiver.cancelTaskRecoveryAlarm(applicationContext)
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

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val isPaired = runCatching {
            DeviceStateStore(applicationContext).getRoomId().isNotBlank()
        }.getOrDefault(false)
        if (isPaired) {
            Log.i(TAG, "Task removed from recents while paired; scheduling safe session recovery")
            TelemetryWakeReceiver.scheduleTaskRecoveryAlarm(applicationContext, delayMs = 2_000L)
        }
    }

    override fun onDestroy() {
        unregisterScreenStateReceiver()
        unregisterWifiCallback()
        unregisterNetworkCallback()
        if (activeInstance === this) {
            activeInstance = null
        }
        callMediaPromoted = false
        isRunning = false
        super.onDestroy()
    }

    private fun startForegroundSafely(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
                true
            }.onFailure { e ->
                Log.w(TAG, "Unable to start HeConnectionService in foreground: ${e.message}")
            }.getOrDefault(false)
        }

        val includeLocation = canUseLocationForegroundService()
        val preferredType = if (includeLocation) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        }

        val startedPreferred = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, preferredType)
            true
        }.getOrElse { e ->
            Log.w(TAG, "Preferred FGS start failed (includeLocation=$includeLocation): ${e.message}")
            false
        }
        if (startedPreferred) return true

        if (includeLocation) {
            // Fallback seguro para remoteMessaging se o sistema bloquear tipo location em background
            return runCatching {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                )
                true
            }.onFailure { e ->
                Log.w(TAG, "Fallback remoteMessaging FGS start failed: ${e.message}")
            }.getOrDefault(false)
        }
        return false
    }

    private fun canUseLocationForegroundService(): Boolean {
        val hasAnyLoc = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        if (!hasAnyLoc) return false

        val hasBgLoc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return hasBgLoc || HeSessionCoordinator.isAppInForeground()
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        runCatching {
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }.onFailure { e ->
            Log.w(TAG, "Failed registering default network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        networkCallbackRegistered = false
    }

    private fun registerWifiCallback() {
        if (wifiCallbackRegistered || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val cb = wifiCallback ?: return
        val cm = connectivityManager
            ?: (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.also {
                connectivityManager = it
            }
            ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, cb)
            wifiCallbackRegistered = true
        }.onFailure { e ->
            Log.w(TAG, "Failed registering Wi-Fi info callback: ${e.message}")
        }
    }

    private fun unregisterWifiCallback() {
        if (!wifiCallbackRegistered) return
        val cb = wifiCallback ?: return
        runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        wifiCallbackRegistered = false
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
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
        unregisterWifiCallback()
        unregisterNetworkCallback()
        if (activeInstance === this) {
            activeInstance = null
        }
        callMediaPromoted = false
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

    private fun promoteForCallMediaInternal(includeCamera: Boolean): Boolean {
        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val camGranted = !includeCamera || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted || !camGranted) return false

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
                callMediaPromoted = true
                true
            }.getOrDefault(false)
        }

        val baseFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        val candidates = mutableListOf<Int>()
        if (includeCamera) {
            candidates.add(baseFlag or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        }
        candidates.add(baseFlag or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        for (candidateType in candidates) {
            val ok = runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, candidateType)
                callMediaPromoted = true
                true
            }.onFailure { e ->
                Log.w(TAG, "HeConnectionService call-media promotion attempt failed (type=$candidateType): ${e.message}")
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun demoteFromCallMediaInternal() {
        if (!callMediaPromoted) return
        callMediaPromoted = false
        startForegroundSafely(buildNotification())
    }

    companion object {
        private const val TAG = "HeConnFgs"
        private const val CHANNEL_ID = "he_background_connection_channel"
        private const val NOTIFICATION_ID = 4100
        const val ACTION_START = "br.familia.e.action.START_CONN_FGS"
        const val ACTION_STOP = "br.familia.e.action.STOP_CONN_FGS"

        @Volatile
        private var activeInstance: HeConnectionService? = null

        @Volatile
        private var callMediaPromoted: Boolean = false

        @Volatile
        var isRunning: Boolean = false
            private set

        fun promoteCallMedia(includeCamera: Boolean): Boolean {
            return activeInstance?.promoteForCallMediaInternal(includeCamera) ?: false
        }

        fun demoteCallMedia() {
            activeInstance?.demoteFromCallMediaInternal()
        }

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
