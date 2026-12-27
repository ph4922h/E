package br.familia.e

import android.content.Intent
import br.familia.e.data.HeProtocol
import br.familia.e.data.RoomRepository
import br.familia.e.data.TelemetrySnapshot
import br.familia.e.telemetry.DeviceLockSnapshot
import br.familia.e.telemetry.DeviceLockStatus
import br.familia.e.telemetry.resolveDeviceLockSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceLockStateTest {

    @Test
    fun `four device states are resolved accurately`() {
        val unlocked = resolveDeviceLockSnapshot(
            isKeyguardLocked = false,
            isInteractive = true,
            nowMs = 1_000L
        )
        assertEquals(DeviceLockStatus.UNLOCKED, unlocked.status)
        assertTrue(unlocked.isKnown)

        val lockedScreenOn = resolveDeviceLockSnapshot(
            isKeyguardLocked = true,
            isInteractive = true,
            nowMs = 2_000L
        )
        assertEquals(DeviceLockStatus.LOCKED_SCREEN_ON, lockedScreenOn.status)
        assertTrue(lockedScreenOn.isKnown)

        val screenOffUnlockedKeyguard = resolveDeviceLockSnapshot(
            isKeyguardLocked = false,
            isInteractive = false,
            nowMs = 3_000L
        )
        assertEquals(DeviceLockStatus.SCREEN_OFF, screenOffUnlockedKeyguard.status)
        assertTrue(screenOffUnlockedKeyguard.isKnown)

        val unknown = resolveDeviceLockSnapshot(
            isKeyguardLocked = null,
            isInteractive = true,
            nowMs = 4_000L
        )
        assertEquals(DeviceLockStatus.UNKNOWN, unknown.status)
        assertFalse(unknown.isKnown)
        assertNull(unknown.updatedAtMs)
    }

    @Test
    fun `ACTION_SCREEN_ON never assumes unlocked`() {
        val onButLocked = resolveDeviceLockSnapshot(
            isKeyguardLocked = true,
            isInteractive = true,
            actionOverride = Intent.ACTION_SCREEN_ON,
            nowMs = 10_000L
        )
        assertEquals(true, onButLocked.deviceLocked)
        assertEquals(true, onButLocked.screenOn)
        assertEquals(DeviceLockStatus.LOCKED_SCREEN_ON, onButLocked.status)
    }

    @Test
    fun `ACTION_SCREEN_OFF forces screenOn false even if power manager lagged`() {
        val off = resolveDeviceLockSnapshot(
            isKeyguardLocked = false,
            isInteractive = true,
            actionOverride = Intent.ACTION_SCREEN_OFF,
            nowMs = 20_000L
        )
        assertEquals(false, off.screenOn)
        assertEquals(DeviceLockStatus.SCREEN_OFF, off.status)
    }

    @Test
    fun `ACTION_USER_PRESENT still verifies keyguard and interactive state`() {
        val stillLocked = resolveDeviceLockSnapshot(
            isKeyguardLocked = true,
            isInteractive = true,
            actionOverride = Intent.ACTION_USER_PRESENT,
            nowMs = 30_000L
        )
        assertEquals(DeviceLockStatus.LOCKED_SCREEN_ON, stillLocked.status)

        val trulyUnlocked = resolveDeviceLockSnapshot(
            isKeyguardLocked = false,
            isInteractive = true,
            actionOverride = Intent.ACTION_USER_PRESENT,
            nowMs = 31_000L
        )
        assertEquals(DeviceLockStatus.UNLOCKED, trulyUnlocked.status)
    }

    @Test
    fun `staleness follows H two minute freshness window`() {
        val snap = DeviceLockSnapshot(deviceLocked = false, screenOn = true, updatedAtMs = 100_000L)
        assertFalse(snap.isStale(nowMs = 100_000L + 120_000L))
        assertTrue(snap.isStale(nowMs = 100_000L + 120_001L))
        assertTrue(DeviceLockSnapshot.UNKNOWN.isStale(nowMs = 100_000L))
    }

    @Test
    fun `device_lock_state DataChannel payload matches H contract`() {
        val snap = DeviceLockSnapshot(
            deviceLocked = true,
            screenOn = false,
            updatedAtMs = 1700000000000L
        )
        val raw = snap.toControlPayloadJson()
        assertNotNull(raw)
        val json = JSONObject(raw!!)
        assertEquals("device_lock_state", json.getString("type"))
        assertEquals(true, json.getBoolean("locked"))
        assertEquals(false, json.getBoolean("screenOn"))
        assertEquals(1700000000000L, json.getLong("updatedAtMs"))

        assertNull(DeviceLockSnapshot.UNKNOWN.toControlPayloadJson())
    }

    @Test
    fun `matchesState deduplicates unchanged readings across timestamps`() {
        val a = DeviceLockSnapshot(deviceLocked = false, screenOn = true, updatedAtMs = 1_000L)
        val b = DeviceLockSnapshot(deviceLocked = false, screenOn = true, updatedAtMs = 50_000L)
        val c = DeviceLockSnapshot(deviceLocked = true, screenOn = true, updatedAtMs = 51_000L)
        assertTrue(a.matchesState(b))
        assertFalse(a.matchesState(c))
        assertFalse(a.matchesState(null))
    }

    @Test
    fun `telemetry lock fields are enabled by default after firestore rules deployment`() {
        assertTrue(HeProtocol.ENABLE_LOCK_STATE_TELEMETRY)

        val repo = RoomRepository()
        val sentinel = "SERVER_TS"
        val knownSnapshot = TelemetrySnapshot(
            ownerUid = "uid-e",
            batteryPercent = 90,
            batteryCharging = false,
            hasBatteryUpdate = true,
            wifiName = "RedeCasa",
            lat = -23.55,
            lng = -46.63,
            accuracyMeters = 10.0,
            locationSharing = true,
            hasLocationUpdate = true,
            cameraSharing = false,
            micSharing = false,
            screenSharing = false,
            deviceLocked = true,
            screenOn = true,
            hasLockStateUpdate = true,
            lockStateUpdatedAtMs = 1700000000000L
        )
        // Call with default includeLockStateFields (= HeProtocol.ENABLE_LOCK_STATE_TELEMETRY)
        val payload = repo.buildTelemetryPayload(
            snapshot = knownSnapshot,
            serverTimestampValue = sentinel
        )
        assertEquals(true, payload["deviceLocked"])
        assertEquals(true, payload["screenOn"])
        assertEquals(sentinel, payload["lockStateUpdatedAt"])
        assertEquals(90, payload["batteryPercent"])
        assertEquals("RedeCasa", payload["wifiName"])
        assertEquals(sentinel, payload["updatedAt"])

        // Unknown lock state must NOT emit lock fields or pretend device is unlocked
        val unknownDefaultPayload = repo.buildTelemetryPayload(
            snapshot = knownSnapshot.copy(deviceLocked = null, screenOn = null, hasLockStateUpdate = false),
            serverTimestampValue = sentinel
        )
        assertFalse(unknownDefaultPayload.containsKey("deviceLocked"))
        assertFalse(unknownDefaultPayload.containsKey("screenOn"))
        assertFalse(unknownDefaultPayload.containsKey("lockStateUpdatedAt"))
    }

    @Test
    fun `buildTelemetryPayload preserves existing fields and gates new lock fields`() {
        val repo = RoomRepository()
        val sentinel = "SERVER_TS"
        val snapshot = TelemetrySnapshot(
            ownerUid = "uid-e",
            batteryPercent = 85,
            batteryCharging = true,
            hasBatteryUpdate = true,
            wifiName = "Casa",
            lat = -23.55,
            lng = -46.63,
            accuracyMeters = 12.0,
            locationSharing = true,
            hasLocationUpdate = true,
            cameraSharing = false,
            micSharing = true,
            screenSharing = false,
            deviceLocked = false,
            screenOn = true,
            hasLockStateUpdate = true,
            lockStateUpdatedAtMs = 1700000000000L
        )

        val defaultPayload = repo.buildTelemetryPayload(
            snapshot = snapshot,
            includeLockStateFields = false,
            serverTimestampValue = sentinel
        )
        val expectedLegacyKeys = setOf(
            "ownerUid", "batteryPercent", "batteryCharging", "batteryUpdatedAt",
            "wifiName", "lat", "lng", "accuracyMeters", "locationSharing",
            "locationUpdatedAt", "cameraSharing", "micSharing", "screenSharing", "updatedAt"
        )
        assertEquals(expectedLegacyKeys, defaultPayload.keys)
        assertFalse(defaultPayload.containsKey("deviceLocked"))
        assertFalse(defaultPayload.containsKey("screenOn"))
        assertFalse(defaultPayload.containsKey("lockStateUpdatedAt"))
        assertEquals(85, defaultPayload["batteryPercent"])
        assertEquals("Casa", defaultPayload["wifiName"])
        assertEquals(sentinel, defaultPayload["batteryUpdatedAt"])
        assertEquals(sentinel, defaultPayload["locationUpdatedAt"])
        assertEquals(sentinel, defaultPayload["updatedAt"])

        val enabledPayload = repo.buildTelemetryPayload(
            snapshot = snapshot,
            includeLockStateFields = true,
            serverTimestampValue = sentinel
        )
        assertEquals(false, enabledPayload["deviceLocked"])
        assertEquals(true, enabledPayload["screenOn"])
        assertEquals(sentinel, enabledPayload["lockStateUpdatedAt"])
        assertTrue(enabledPayload.keys.containsAll(expectedLegacyKeys))

        val unknownLockPayload = repo.buildTelemetryPayload(
            snapshot = snapshot.copy(deviceLocked = null, screenOn = null, hasLockStateUpdate = false),
            includeLockStateFields = true,
            serverTimestampValue = sentinel
        )
        assertFalse(unknownLockPayload.containsKey("deviceLocked"))
        assertFalse(unknownLockPayload.containsKey("screenOn"))
        assertFalse(unknownLockPayload.containsKey("lockStateUpdatedAt"))
    }

    @Test
    fun `device_lock_state omits non-positive updatedAtMs for H 1_2_1 strict parser`() {
        val zeroTs = DeviceLockSnapshot(deviceLocked = false, screenOn = true, updatedAtMs = 0L)
        val rawZero = JSONObject(zeroTs.toControlPayloadJson()!!)
        assertFalse(rawZero.has("updatedAtMs"))

        val negTs = DeviceLockSnapshot(deviceLocked = true, screenOn = true, updatedAtMs = -500L)
        val rawNeg = JSONObject(negTs.toControlPayloadJson()!!)
        assertFalse(rawNeg.has("updatedAtMs"))

        val resolvedInvalidNow = resolveDeviceLockSnapshot(
            isKeyguardLocked = false,
            isInteractive = true,
            nowMs = 0L
        )
        assertNull(resolvedInvalidNow.updatedAtMs)
    }

    @Test
    fun `shouldSendControlUpdate sends transitions immediately and allows periodic keepalive`() {
        val base = DeviceLockSnapshot(deviceLocked = false, screenOn = true, updatedAtMs = 1_000L)
        // Initial send
        assertTrue(base.shouldSendControlUpdate(previous = null, previousSentAtMs = 0L, nowMs = 1_000L))
        // Rapid duplicate suppressed (5s later < 30s keepalive)
        val sameSoon = DeviceLockSnapshot(deviceLocked = false, screenOn = true, updatedAtMs = 6_000L)
        assertFalse(sameSoon.shouldSendControlUpdate(previous = base, previousSentAtMs = 1_000L, nowMs = 6_000L))
        // Transition sent immediately even 1s later
        val lockedNow = DeviceLockSnapshot(deviceLocked = true, screenOn = true, updatedAtMs = 2_000L)
        assertTrue(lockedNow.shouldSendControlUpdate(previous = base, previousSentAtMs = 1_000L, nowMs = 2_000L))
        // Heartbeat keepalive after 45s passes 30s interval
        val sameLater = DeviceLockSnapshot(deviceLocked = false, screenOn = true, updatedAtMs = 46_000L)
        assertTrue(sameLater.shouldSendControlUpdate(previous = base, previousSentAtMs = 1_000L, nowMs = 46_000L))
        // Unknown state never sent
        assertFalse(DeviceLockSnapshot.UNKNOWN.shouldSendControlUpdate(previous = null, previousSentAtMs = 0L, nowMs = 50_000L))
    }

    @Test
    fun `buildTelemetryPayload clamps invalid values and never sends numeric timestamp for lockStateUpdatedAt`() {
        val repo = RoomRepository()
        val sentinel = "SERVER_TS"
        val badSnapshot = TelemetrySnapshot(
            ownerUid = "uid-e",
            batteryPercent = 150,
            batteryCharging = false,
            hasBatteryUpdate = true,
            wifiName = "A".repeat(100),
            lat = 123.0,
            lng = -200.0,
            accuracyMeters = 99999.0,
            locationSharing = false,
            hasLocationUpdate = false,
            deviceLocked = true,
            screenOn = false,
            hasLockStateUpdate = true,
            lockStateUpdatedAtMs = 1700000000000L
        )
        val payload = repo.buildTelemetryPayload(
            snapshot = badSnapshot,
            includeLockStateFields = true,
            serverTimestampValue = sentinel
        )
        assertEquals(100, payload["batteryPercent"])
        assertEquals(64, (payload["wifiName"] as String).length)
        assertNull(payload["lat"])
        assertNull(payload["lng"])
        assertNull(payload["accuracyMeters"])
        assertEquals(true, payload["deviceLocked"])
        assertEquals(false, payload["screenOn"])
        assertEquals(sentinel, payload["lockStateUpdatedAt"])
    }
}
