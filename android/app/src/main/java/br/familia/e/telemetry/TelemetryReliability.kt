package br.familia.e.telemetry

import android.content.Context
import android.os.PowerManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

enum class NetworkTransition {
    NOT_READY,
    RECONNECTED,
    REFRESH_ALLOWED,
    THROTTLED
}

/**
 * Controla a máquina de estados de conectividade validada.
 * - onNetworkLost() zera o throttle para que a próxima reconexão validada nunca seja descartada.
 * - Só libera transição quando NET_CAPABILITY_INTERNET e NET_CAPABILITY_VALIDATED estão presentes.
 */
class NetworkReconnectTracker(
    private val throttleMs: Long = 5_000L
) {
    @Volatile
    var isValidatedOnline: Boolean = false
        private set

    private var lastRefreshAtMs: Long = 0L

    @Synchronized
    fun onNetworkLost() {
        isValidatedOnline = false
        lastRefreshAtMs = 0L
    }

    @Synchronized
    fun onNetworkCapabilities(
        hasInternet: Boolean,
        isValidated: Boolean,
        nowMs: Long
    ): NetworkTransition {
        if (!hasInternet || !isValidated) {
            isValidatedOnline = false
            return NetworkTransition.NOT_READY
        }

        if (!isValidatedOnline) {
            isValidatedOnline = true
            lastRefreshAtMs = nowMs
            return NetworkTransition.RECONNECTED
        }

        if (lastRefreshAtMs == 0L || (nowMs - lastRefreshAtMs) >= throttleMs) {
            lastRefreshAtMs = nowMs
            return NetworkTransition.REFRESH_ALLOWED
        }

        return NetworkTransition.THROTTLED
    }

    @Synchronized
    fun reset() {
        isValidatedOnline = false
        lastRefreshAtMs = 0L
    }
}

/**
 * Evita renovar locationUpdatedAt sem uma coordenada realmente nova.
 * - Leituras vindas de getLastKnownLocation() na inicialização só atualizam locationUpdatedAt
 *   se forem recentes (<= 5 min) e ainda não tiverem sido publicadas.
 * - Heartbeats subsequentes preservam o Timestamp anterior no Firestore via merge, sem re-carimbar.
 */
class LocationReadingTracker(
    private val maxInitialCacheAgeMs: Long = 5 * 60 * 1000L
) {
    private var lastPublishedTimeMs: Long? = null
    private var lastPublishedLat: Double? = null
    private var lastPublishedLng: Double? = null

    @Synchronized
    fun evaluate(
        locationTimeMs: Long,
        lat: Double,
        lng: Double,
        fromLiveListener: Boolean,
        nowMs: Long
    ): Boolean {
        val prevTime = lastPublishedTimeMs
        if (prevTime == null) {
            if (fromLiveListener) return true
            if (locationTimeMs <= 0L) return false
            val ageMs = (nowMs - locationTimeMs).coerceAtLeast(0L)
            return ageMs <= maxInitialCacheAgeMs
        }

        if (locationTimeMs > prevTime) {
            return true
        }

        val prevLat = lastPublishedLat
        val prevLng = lastPublishedLng
        if (locationTimeMs == prevTime && prevLat != null && prevLng != null) {
            val moved = abs(lat - prevLat) > COORD_EPSILON || abs(lng - prevLng) > COORD_EPSILON
            if (moved) return true
        }

        return false
    }

    @Synchronized
    fun hasPublished(): Boolean = lastPublishedTimeMs != null

    @Synchronized
    fun markPublished(locationTimeMs: Long, lat: Double, lng: Double) {
        lastPublishedTimeMs = locationTimeMs
        lastPublishedLat = lat
        lastPublishedLng = lng
    }

    @Synchronized
    fun reset() {
        lastPublishedTimeMs = null
        lastPublishedLat = null
        lastPublishedLng = null
    }

    companion object {
        private const val COORD_EPSILON = 1e-6
    }
}

class WakeLockLease(
    private val wakeLock: PowerManager.WakeLock?
) {
    private val released = AtomicBoolean(false)

    fun releaseOnce() {
        if (!released.compareAndSet(false, true)) return
        val wl = wakeLock ?: return
        runCatching {
            if (wl.isHeld) {
                wl.release()
            }
        }
    }
}

object ShortWakeLockRunner {
    private const val DEFAULT_TIMEOUT_MS = 10_000L

    fun acquire(
        context: Context,
        tag: String = "br.familia.e:TelemetryWake",
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): WakeLockLease {
        val wl = runCatching {
            val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)?.apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        }.getOrNull()
        return WakeLockLease(wl)
    }
}
