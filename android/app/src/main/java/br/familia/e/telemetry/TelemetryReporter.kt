package br.familia.e.telemetry

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import br.familia.e.data.RoomRepository
import br.familia.e.data.TelemetrySnapshot

/**
 * Envia telemetria real de bateria, rede Wi-Fi, localização (se autorizada)
 * e flags de mídia (câmera/microfone/tela) para rooms/{roomCode}/state/telemetry.
 */
class TelemetryReporter(
    private val appContext: Context,
    private val roomRepository: RoomRepository
) {
    private val handler = Handler(Looper.getMainLooper())
    private var activeRoomCode: String? = null
    private var activeOwnerUid: String? = null
    private var cameraSharing = false
    private var micSharing = false
    private var screenSharing = false
    private var lastLocation: Location? = null
    private var listeningLocation = false

    @Volatile
    var latestLockState: DeviceLockSnapshot = DeviceLockSnapshot.UNKNOWN
        private set

    /** Callback acionado sempre que uma leitura conhecida de bloqueio é atualizada em sessão ativa. */
    var onLockStateRefreshed: ((DeviceLockSnapshot) -> Unit)? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastLocation = location
            publishNow()
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (activeRoomCode != null && activeOwnerUid != null) {
                refreshLastKnownLocation()
                publishNow()
                handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    fun start(roomCode: String, ownerUid: String) {
        if (activeRoomCode == roomCode && activeOwnerUid == ownerUid) {
            ensureLocationUpdates()
            publishNow()
            return
        }
        stop()
        activeRoomCode = roomCode
        activeOwnerUid = ownerUid
        latestLockState = DeviceLockStateReader.read(appContext)
        ensureLocationUpdates()
        refreshLastKnownLocation()
        publishNow()
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
    }

    fun stop() {
        handler.removeCallbacks(heartbeatRunnable)
        stopLocationUpdates()
        activeRoomCode = null
        activeOwnerUid = null
        cameraSharing = false
        micSharing = false
        screenSharing = false
        latestLockState = DeviceLockSnapshot.UNKNOWN
    }

    fun updateMediaFlags(camera: Boolean, mic: Boolean, screen: Boolean) {
        val changed = camera != cameraSharing || mic != micSharing || screen != screenSharing
        cameraSharing = camera
        micSharing = mic
        screenSharing = screen
        if (changed) {
            publishNow()
        }
    }

    fun onPermissionsChanged() {
        if (activeRoomCode == null) return
        ensureLocationUpdates()
        refreshLastKnownLocation()
        publishNow()
    }

    /**
     * Atualiza o estado centralizado de bloqueio/tela após eventos do sistema
     * (ACTION_SCREEN_ON, ACTION_SCREEN_OFF, ACTION_USER_PRESENT) ou início do serviço.
     * Só publica telemetria quando há sessão ativa pareada.
     */
    fun onDeviceLockStateChanged(action: String? = null): DeviceLockSnapshot {
        val lockState = DeviceLockStateReader.read(appContext, actionOverride = action)
        latestLockState = lockState
        if (activeRoomCode != null && activeOwnerUid != null) {
            publishNow(lockStateOverride = lockState)
        }
        return lockState
    }

    fun publishNow(lockStateOverride: DeviceLockSnapshot? = null) {
        val roomCode = activeRoomCode ?: return
        val ownerUid = activeOwnerUid ?: return

        val (batteryPercent, batteryCharging) = readBattery()
        val wifiName = readWifiName()
        val hasLocPerm = hasAnyLocationPermission()
        val loc = if (hasLocPerm) lastLocation else null
        val lockState = lockStateOverride ?: DeviceLockStateReader.read(appContext)
        latestLockState = lockState

        val snapshot = TelemetrySnapshot(
            ownerUid = ownerUid,
            batteryPercent = batteryPercent,
            batteryCharging = batteryCharging,
            hasBatteryUpdate = batteryPercent != null,
            wifiName = wifiName,
            lat = loc?.latitude,
            lng = loc?.longitude,
            accuracyMeters = loc?.takeIf { it.hasAccuracy() }?.accuracy?.toDouble(),
            locationSharing = hasLocPerm && loc != null,
            hasLocationUpdate = hasLocPerm && loc != null,
            cameraSharing = cameraSharing,
            micSharing = micSharing,
            screenSharing = screenSharing,
            deviceLocked = lockState.deviceLocked,
            screenOn = lockState.screenOn,
            hasLockStateUpdate = lockState.isKnown,
            lockStateUpdatedAtMs = lockState.updatedAtMs
        )

        roomRepository.writeTelemetry(roomCode, snapshot)
        if (lockState.isKnown) {
            onLockStateRefreshed?.invoke(lockState)
        }
    }

    private fun hasAnyLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    @SuppressLint("MissingPermission")
    private fun ensureLocationUpdates() {
        if (!hasAnyLocationPermission()) {
            stopLocationUpdates()
            lastLocation = null
            return
        }
        if (listeningLocation) return
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val providers = buildList {
            if (runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.GPS_PROVIDER)
            }
            if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
        }
        if (providers.isEmpty()) return
        try {
            providers.forEach { provider ->
                lm.requestLocationUpdates(
                    provider,
                    LOCATION_MIN_TIME_MS,
                    LOCATION_MIN_DISTANCE_M,
                    locationListener,
                    Looper.getMainLooper()
                )
            }
            listeningLocation = true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register location updates: ${e.message}")
        }
    }

    private fun stopLocationUpdates() {
        if (!listeningLocation) return
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        runCatching { lm?.removeUpdates(locationListener) }
        listeningLocation = false
    }

    @SuppressLint("MissingPermission")
    private fun refreshLastKnownLocation() {
        if (!hasAnyLocationPermission()) {
            lastLocation = null
            return
        }
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val candidates = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        ).mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }
        val best = candidates.maxByOrNull { it.time }
        if (best != null) {
            lastLocation = best
        }
    }

    private fun readBattery(): Pair<Int?, Boolean?> {
        return runCatching {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return Pair(null, null)
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val percent = if (level >= 0 && scale > 0) {
                ((level * 100f) / scale).toInt().coerceIn(0, 100)
            } else {
                null
            }
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            Pair(percent, charging)
        }.getOrDefault(Pair(null, null))
    }

    private fun readWifiName(): String? {
        return runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val activeNetwork = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null

            val wm = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null
            @Suppress("DEPRECATION")
            val rawSsid = wm.connectionInfo?.ssid?.trim()?.removeSurrounding("\"") ?: return null
            if (rawSsid.isEmpty() || rawSsid.equals("<unknown ssid>", ignoreCase = true)) {
                null
            } else {
                rawSsid
            }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "HeTelemetry"
        private const val HEARTBEAT_INTERVAL_MS = 45_000L
        private const val LOCATION_MIN_TIME_MS = 60_000L
        private const val LOCATION_MIN_DISTANCE_M = 20f
    }
}
