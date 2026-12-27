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
    fun `telemetry lock fields stay disabled by default to protect deployed firestore rules`() {
        assertFalse(HeProtocol.ENABLE_LOCK_STATE_TELEMETRY)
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
}
