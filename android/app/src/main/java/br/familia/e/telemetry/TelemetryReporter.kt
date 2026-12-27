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
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import br.familia.e.data.RoomRepository
import br.familia.e.data.TelemetrySnapshot
import br.familia.e.service.TelemetryWakeReceiver

/**
 * Envia telemetria real de bateria, rede Wi-Fi, localização (se autorizada),
 * estado de bloqueio/tela e flags de mídia (câmera/microfone/tela) para rooms/{roomCode}/state/telemetry.
 *
 * Mantém heartbeat híbrido (Handler + AlarmManager.setAndAllowWhileIdle) para operar
 * durante deep sleep e evita acúmulo de gravações na fila offline do Firestore.
 */
class TelemetryReporter(
    private val appContext: Context,
    private val roomRepository: RoomRepository,
    private val isNetworkOnline: () -> Boolean = { TelemetryReporter.defaultHasValidatedNetwork(appContext) },
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val handler = Handler(Looper.getMainLooper())
    private var activeRoomCode: String? = null
    private var activeOwnerUid: String? = null
    private var cameraSharing = false
    private var micSharing = false
    private var screenSharing = false

    private var lastLocation: Location? = null
    private var lastLocationFromLiveListener = false
    private var lastSingleFixRequestMs = 0L
    private val registeredProviders = HashSet<String>()
    private val locationTracker = LocationReadingTracker()

    @Volatile
    private var modernWifiSsid: String? = null

    @Volatile
    private var pendingOfflinePublish = false

    @Volatile
    var latestLockState: DeviceLockSnapshot = DeviceLockSnapshot.UNKNOWN
        private set

    /** Callback acionado sempre que uma leitura conhecida de bloqueio é atualizada em sessão ativa. */
    var onLockStateRefreshed: ((DeviceLockSnapshot) -> Unit)? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastLocation = location
            lastLocationFromLiveListener = true
            publishNow()
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

        override fun onProviderEnabled(provider: String) {
            if (activeRoomCode == null) return
            ensureLocationUpdates()
            refreshLastKnownLocation()
            publishNow()
        }

        override fun onProviderDisabled(provider: String) {
            registeredProviders.remove(provider)
        }
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (activeRoomCode != null && activeOwnerUid != null) {
                ensureLocationUpdates()
                refreshLastKnownLocation()
                TelemetryWakeReceiver.scheduleHeartbeatAlarm(appContext, HEARTBEAT_INTERVAL_MS)
                publishNow()
                handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    fun start(roomCode: String, ownerUid: String) {
        if (activeRoomCode == roomCode && activeOwnerUid == ownerUid) {
            ensureLocationUpdates()
            TelemetryWakeReceiver.scheduleHeartbeatAlarm(appContext, HEARTBEAT_INTERVAL_MS)
            publishNow()
            return
        }
        stop()
        activeRoomCode = roomCode
        activeOwnerUid = ownerUid
        latestLockState = DeviceLockStateReader.read(appContext, nowMs = nowProvider())
        ensureLocationUpdates()
        refreshLastKnownLocation()
        publishNow()
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
        TelemetryWakeReceiver.scheduleHeartbeatAlarm(appContext, HEARTBEAT_INTERVAL_MS)
    }

    fun stop() {
        handler.removeCallbacks(heartbeatRunnable)
        TelemetryWakeReceiver.cancelHeartbeatAlarm(appContext)
        stopLocationUpdates()
        activeRoomCode = null
        activeOwnerUid = null
        cameraSharing = false
        micSharing = false
        screenSharing = false
        lastLocation = null
        lastLocationFromLiveListener = false
        lastSingleFixRequestMs = 0L
        pendingOfflinePublish = false
        locationTracker.reset()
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

    fun updateModernWifiSsid(ssid: String?) {
        modernWifiSsid = sanitizeSsid(ssid)
    }

    fun onPermissionsChanged() {
        if (activeRoomCode == null) return
        ensureLocationUpdates()
        refreshLastKnownLocation()
        publishNow()
    }

    fun onNetworkRestored() {
        if (activeRoomCode == null || activeOwnerUid == null) return
        pendingOfflinePublish = false
        ensureLocationUpdates()
        refreshLastKnownLocation()
        publishNow(forceEvenIfOffline = true)
    }

    fun onHeartbeatAlarm(onComplete: () -> Unit) {
        if (activeRoomCode == null || activeOwnerUid == null) {
            onComplete()
            return
        }
        handler.removeCallbacks(heartbeatRunnable)
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
        TelemetryWakeReceiver.scheduleHeartbeatAlarm(appContext, HEARTBEAT_INTERVAL_MS)
        ensureLocationUpdates()
        refreshLastKnownLocation()
        publishNow(onComplete = onComplete)
    }

    /**
     * Atualiza o estado centralizado de bloqueio/tela após eventos do sistema
     * (ACTION_SCREEN_ON, ACTION_SCREEN_OFF, ACTION_USER_PRESENT) ou início do serviço.
     * Só publica telemetria quando há sessão ativa pareada.
     */
    fun onDeviceLockStateChanged(action: String? = null): DeviceLockSnapshot {
        val lockState = DeviceLockStateReader.read(
            context = appContext,
            actionOverride = action,
            nowMs = nowProvider()
        )
        latestLockState = lockState
        if (activeRoomCode != null && activeOwnerUid != null) {
            publishNow(lockStateOverride = lockState)
        }
        return lockState
    }

    fun publishNow(
        lockStateOverride: DeviceLockSnapshot? = null,
        forceEvenIfOffline: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        val roomCode = activeRoomCode ?: run {
            onComplete?.invoke()
            return
        }
        val ownerUid = activeOwnerUid ?: run {
            onComplete?.invoke()
            return
        }

        val nowMs = nowProvider()
        val lockState = lockStateOverride ?: DeviceLockStateReader.read(appContext, nowMs = nowMs)
        latestLockState = lockState
        if (lockState.isKnown) {
            onLockStateRefreshed?.invoke(lockState)
        }

        if (!forceEvenIfOffline && !isNetworkOnline()) {
            pendingOfflinePublish = true
            onComplete?.invoke()
            return
        }
        pendingOfflinePublish = false

        val (batteryPercent, batteryCharging) = readBattery()
        val wifiName = readWifiName()
        val hasLocPerm = hasAnyLocationPermission()
        if (!hasLocPerm) {
            lastLocation = null
            lastLocationFromLiveListener = false
            locationTracker.reset()
        }

        val candidateLoc = if (hasLocPerm) lastLocation else null
        var hasNewLocation = false
        var publishLoc: Location? = null

        if (candidateLoc != null) {
            val isNew = locationTracker.evaluate(
                locationTimeMs = candidateLoc.time,
                lat = candidateLoc.latitude,
                lng = candidateLoc.longitude,
                fromLiveListener = lastLocationFromLiveListener,
                nowMs = nowMs
            )
            if (isNew) {
                hasNewLocation = true
                publishLoc = candidateLoc
                locationTracker.markPublished(
                    locationTimeMs = candidateLoc.time,
                    lat = candidateLoc.latitude,
                    lng = candidateLoc.longitude
                )
                lastLocationFromLiveListener = false
            } else if (locationTracker.hasPublished() && candidateLoc.time > 0L) {
                // Mantém a coordenada atual sem renovar locationUpdatedAt
                publishLoc = candidateLoc
                hasNewLocation = false
            }
        }

        val snapshot = TelemetrySnapshot(
            ownerUid = ownerUid,
            batteryPercent = batteryPercent,
            batteryCharging = batteryCharging,
            hasBatteryUpdate = batteryPercent != null,
            wifiName = wifiName,
            lat = publishLoc?.latitude,
            lng = publishLoc?.longitude,
            accuracyMeters = publishLoc?.takeIf { it.hasAccuracy() }?.accuracy?.toDouble(),
            locationSharing = hasLocPerm && publishLoc != null,
            hasLocationUpdate = hasLocPerm && publishLoc != null && hasNewLocation,
            cameraSharing = cameraSharing,
            micSharing = micSharing,
            screenSharing = screenSharing,
            deviceLocked = lockState.deviceLocked,
            screenOn = lockState.screenOn,
            hasLockStateUpdate = lockState.isKnown,
            lockStateUpdatedAtMs = lockState.updatedAtMs
        )

        val wakeLease = ShortWakeLockRunner.acquire(
            context = appContext,
            tag = "br.familia.e:TelemetryPublish",
            timeoutMs = 8_000L
        )
        roomRepository.writeTelemetry(roomCode, snapshot) {
            wakeLease.releaseOnce()
            onComplete?.invoke()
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
            lastLocationFromLiveListener = false
            locationTracker.reset()
            return
        }
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val candidates = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        for (provider in candidates) {
            if (registeredProviders.contains(provider)) continue
            val enabled = runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)
            if (!enabled) continue
            try {
                lm.requestLocationUpdates(
                    provider,
                    LOCATION_MIN_TIME_MS,
                    LOCATION_MIN_DISTANCE_M,
                    locationListener,
                    Looper.getMainLooper()
                )
                registeredProviders.add(provider)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to register location updates for $provider: ${e.message}")
            }
        }
    }

    private fun stopLocationUpdates() {
        if (registeredProviders.isEmpty()) return
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        runCatching { lm?.removeUpdates(locationListener) }
        registeredProviders.clear()
    }

    @SuppressLint("MissingPermission")
    private fun refreshLastKnownLocation() {
        if (!hasAnyLocationPermission()) {
            lastLocation = null
            lastLocationFromLiveListener = false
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
        val current = lastLocation
        if (best != null && (current == null || best.time > current.time)) {
            lastLocation = best
            lastLocationFromLiveListener = false
        }

        val nowMs = nowProvider()
        val activeLoc = lastLocation
        val needsFreshFix = activeLoc == null || (nowMs - activeLoc.time) > STALE_FIX_REFRESH_MS
        if (needsFreshFix && (nowMs - lastSingleFixRequestMs) >= HEARTBEAT_INTERVAL_MS) {
            lastSingleFixRequestMs = nowMs
            requestSingleCurrentLocation(lm)
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestSingleCurrentLocation(lm: LocationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val provider = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false) ->
                LocationManager.FUSED_PROVIDER
            runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false) ->
                LocationManager.GPS_PROVIDER
            runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false) ->
                LocationManager.NETWORK_PROVIDER
            else -> return
        }
        runCatching {
            lm.getCurrentLocation(provider, null, appContext.mainExecutor) { loc ->
                if (loc != null) {
                    val prev = lastLocation
                    if (prev == null || loc.time >= prev.time) {
                        lastLocation = loc
                        lastLocationFromLiveListener = true
                        publishNow()
                    }
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "getCurrentLocation($provider) failed: ${e.message}")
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

            if (!hasAnyLocationPermission()) {
                return null
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callbackSsid = modernWifiSsid
                if (!callbackSsid.isNullOrBlank()) {
                    return callbackSsid
                }
                val transportWifi = (caps.transportInfo as? WifiInfo)?.ssid
                val sanitizedTransport = sanitizeSsid(transportWifi)
                if (sanitizedTransport != null) {
                    return sanitizedTransport
                }
            }

            val wm = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null
            @Suppress("DEPRECATION")
            sanitizeSsid(wm.connectionInfo?.ssid)
        }.getOrNull()
    }

    companion object {
        private const val TAG = "HeTelemetry"
        private const val HEARTBEAT_INTERVAL_MS = 45_000L
        private const val LOCATION_MIN_TIME_MS = 60_000L
        private const val LOCATION_MIN_DISTANCE_M = 20f
        private const val STALE_FIX_REFRESH_MS = 2 * 60 * 1000L

        internal fun sanitizeSsid(raw: String?): String? {
            val trimmed = raw?.trim()?.removeSurrounding("\"") ?: return null
            if (trimmed.isEmpty() || trimmed.equals("<unknown ssid>", ignoreCase = true)) {
                return null
            }
            return trimmed
        }

        fun defaultHasValidatedNetwork(context: Context): Boolean {
            return runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return true
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }.getOrDefault(false)
        }
    }
}
