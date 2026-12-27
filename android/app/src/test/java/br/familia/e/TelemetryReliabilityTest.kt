package br.familia.e

import br.familia.e.data.RoomRepository
import br.familia.e.data.TelemetrySnapshot
import br.familia.e.telemetry.LocationReadingTracker
import br.familia.e.telemetry.NetworkReconnectTracker
import br.familia.e.telemetry.NetworkTransition
import br.familia.e.telemetry.TelemetryReporter
import br.familia.e.telemetry.WakeLockLease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryReliabilityTest {

    @Test
    fun `NetworkReconnectTracker ignores unvalidated network and never throttles reconnect after onLost`() {
        val tracker = NetworkReconnectTracker(throttleMs = 5_000L)

        // Unvalidated onAvailable does not trigger and does not consume throttle
        assertEquals(
            NetworkTransition.NOT_READY,
            tracker.onNetworkCapabilities(hasInternet = true, isValidated = false, nowMs = 1_000L)
        )
        assertFalse(tracker.isValidatedOnline)

        // First validated check 100ms later reconnects immediately
        assertEquals(
            NetworkTransition.RECONNECTED,
            tracker.onNetworkCapabilities(hasInternet = true, isValidated = true, nowMs = 1_100L)
        )
        assertTrue(tracker.isValidatedOnline)

        // Subsequent capability jitter within 5s is throttled
        assertEquals(
            NetworkTransition.THROTTLED,
            tracker.onNetworkCapabilities(hasInternet = true, isValidated = true, nowMs = 2_000L)
        )

        // Network loss resets throttle so rapid recovery 500ms later is never dropped
        tracker.onNetworkLost()
        assertFalse(tracker.isValidatedOnline)
        assertEquals(
            NetworkTransition.RECONNECTED,
            tracker.onNetworkCapabilities(hasInternet = true, isValidated = true, nowMs = 2_500L)
        )
    }

    @Test
    fun `LocationReadingTracker never renews timestamp for unchanged or stale cached coordinates`() {
        val tracker = LocationReadingTracker(maxInitialCacheAgeMs = 5 * 60 * 1000L)
        val now = 1_000_000L

        // 10-minute-old cached fix on cold start is rejected
        assertFalse(
            tracker.evaluate(
                locationTimeMs = now - 600_000L,
                lat = -23.5505,
                lng = -46.6333,
                fromLiveListener = false,
                nowMs = now
            )
        )

        // Fresh 1-minute-old fix is accepted once
        val fixTime = now - 60_000L
        assertTrue(
            tracker.evaluate(
                locationTimeMs = fixTime,
                lat = -23.5505,
                lng = -46.6333,
                fromLiveListener = false,
                nowMs = now
            )
        )
        tracker.markPublished(fixTime, -23.5505, -46.6333)
        assertTrue(tracker.hasPublished())

        // Subsequent 45s heartbeat with the exact same fix must NOT renew locationUpdatedAt
        assertFalse(
            tracker.evaluate(
                locationTimeMs = fixTime,
                lat = -23.5505,
                lng = -46.6333,
                fromLiveListener = false,
                nowMs = now + 45_000L
            )
        )

        // A newer live fix IS accepted
        assertTrue(
            tracker.evaluate(
                locationTimeMs = fixTime + 90_000L,
                lat = -23.5510,
                lng = -46.6340,
                fromLiveListener = true,
                nowMs = now + 90_000L
            )
        )
    }

    @Test
    fun `buildTelemetryPayload omits locationUpdatedAt on merge when coordinate is unchanged`() {
        val repo = RoomRepository()
        val sentinel = "SERVER_TS"

        // 1. Heartbeat with existing valid location, but no new GPS fix
        val unchangedSnapshot = TelemetrySnapshot(
            ownerUid = "uid-e",
            batteryPercent = 80,
            batteryCharging = true,
            hasBatteryUpdate = true,
            wifiName = "Casa",
            lat = -23.55,
            lng = -46.63,
            accuracyMeters = 15.0,
            locationSharing = true,
            hasLocationUpdate = false,
            deviceLocked = true,
            screenOn = false,
            hasLockStateUpdate = true
        )
        val mergePayload = repo.buildTelemetryPayload(
            snapshot = unchangedSnapshot,
            includeLockStateFields = true,
            serverTimestampValue = sentinel
        )
        assertFalse(mergePayload.containsKey("locationUpdatedAt"))
        assertEquals(true, mergePayload["locationSharing"])
        assertEquals(-23.55, mergePayload["lat"])
        assertEquals(sentinel, mergePayload["lockStateUpdatedAt"])

        // 2. Permission revoked / no location clears locationUpdatedAt to null
        val revokedSnapshot = unchangedSnapshot.copy(
            lat = null,
            lng = null,
            accuracyMeters = null,
            locationSharing = false,
            hasLocationUpdate = false
        )
        val revokedPayload = repo.buildTelemetryPayload(
            snapshot = revokedSnapshot,
            includeLockStateFields = true,
            serverTimestampValue = sentinel
        )
        assertTrue(revokedPayload.containsKey("locationUpdatedAt"))
        assertNull(revokedPayload["locationUpdatedAt"])
        assertEquals(false, revokedPayload["locationSharing"])

        // 3. Unknown lock state explicitly sets null instead of pretending unlocked
        val unknownLockPayload = repo.buildTelemetryPayload(
            snapshot = unchangedSnapshot.copy(deviceLocked = null, screenOn = null, hasLockStateUpdate = false),
            includeLockStateFields = true,
            serverTimestampValue = sentinel
        )
        assertTrue(unknownLockPayload.containsKey("deviceLocked"))
        assertNull(unknownLockPayload["deviceLocked"])
        assertNull(unknownLockPayload["screenOn"])
        assertNull(unknownLockPayload["lockStateUpdatedAt"])
    }

    @Test
    fun `sanitizeSsid strips quotes and rejects unknown placeholders`() {
        assertEquals("MinhaRede", TelemetryReporter.sanitizeSsid("\"MinhaRede\""))
        assertEquals("Escritorio_5G", TelemetryReporter.sanitizeSsid(" Escritorio_5G "))
        assertNull(TelemetryReporter.sanitizeSsid("<unknown ssid>"))
        assertNull(TelemetryReporter.sanitizeSsid("\"<unknown ssid>\""))
        assertNull(TelemetryReporter.sanitizeSsid("   "))
        assertNull(TelemetryReporter.sanitizeSsid(null))
    }

    @Test
    fun `WakeLockLease releaseOnce is idempotent even without wakeLock`() {
        val lease = WakeLockLease(null)
        lease.releaseOnce()
        lease.releaseOnce()
    }
}
