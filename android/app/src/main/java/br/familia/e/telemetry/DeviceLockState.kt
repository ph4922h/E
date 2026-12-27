package br.familia.e.telemetry

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import br.familia.e.data.HeProtocol
import org.json.JSONObject

/**
 * Classificação explícita do estado físico de tela/bloqueio do dispositivo E.
 * Nunca assume que tela ligada significa dispositivo desbloqueado.
 */
enum class DeviceLockStatus {
    UNLOCKED,
    LOCKED_SCREEN_ON,
    SCREEN_OFF,
    UNKNOWN
}

/**
 * Leitura consolidada de bloqueio e tela, compartilhada entre telemetria,
 * BroadcastReceiver, overlay e RTCDataChannel ("controls").
 */
data class DeviceLockSnapshot(
    val deviceLocked: Boolean?,
    val screenOn: Boolean?,
    val updatedAtMs: Long?
) {
    val isKnown: Boolean
        get() = deviceLocked != null && screenOn != null

    val status: DeviceLockStatus
        get() = when {
            deviceLocked == null || screenOn == null -> DeviceLockStatus.UNKNOWN
            !screenOn -> DeviceLockStatus.SCREEN_OFF
            deviceLocked -> DeviceLockStatus.LOCKED_SCREEN_ON
            else -> DeviceLockStatus.UNLOCKED
        }

    fun isStale(
        nowMs: Long,
        freshWindowMs: Long = HeProtocol.LOCK_STATE_FRESH_WINDOW_MS
    ): Boolean {
        val ts = updatedAtMs ?: return true
        return (nowMs - ts).coerceAtLeast(0L) > freshWindowMs
    }

    /**
     * Compara apenas os flags de estado (ignora timestamp) para evitar envio
     * duplicado no RTCDataChannel quando não houve transição real.
     */
    fun matchesState(other: DeviceLockSnapshot?): Boolean {
        if (other == null) return false
        return deviceLocked == other.deviceLocked && screenOn == other.screenOn
    }

    /**
     * Decide se deve enviar atualização via RTCDataChannel "controls":
     * - Nunca envia estado desconhecido.
     * - Envia imediatamente na primeira leitura ou quando há transição de estado.
     * - Evita rajadas duplicadas, mas permite keepalive periódico (ex.: heartbeat de 45s)
     *   para manter o estado recente dentro da janela de 2 min do H 1.2.1.
     */
    fun shouldSendControlUpdate(
        previous: DeviceLockSnapshot?,
        previousSentAtMs: Long,
        minKeepaliveIntervalMs: Long = HeProtocol.CONTROL_LOCK_KEEPALIVE_INTERVAL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!isKnown) return false
        if (previous == null || !matchesState(previous)) return true
        if (previousSentAtMs <= 0L || nowMs <= 0L) return true
        return (nowMs - previousSentAtMs) >= minKeepaliveIntervalMs
    }

    /**
     * Monta o payload JSON esperado por H 1.2.1 no RTCDataChannel "controls":
     * { "type": "device_lock_state", "locked": bool, "screenOn": bool, "updatedAtMs": long > 0 }
     * Retorna null caso o estado seja desconhecido.
     */
    fun toControlPayloadJson(): String? {
        val locked = deviceLocked ?: return null
        val interactive = screenOn ?: return null
        val json = JSONObject()
            .put("type", HeProtocol.CONTROL_TYPE_DEVICE_LOCK_STATE)
            .put("locked", locked)
            .put("screenOn", interactive)
        if (updatedAtMs != null && updatedAtMs > 0L) {
            json.put("updatedAtMs", updatedAtMs)
        }
        return json.toString()
    }

    companion object {
        val UNKNOWN = DeviceLockSnapshot(
            deviceLocked = null,
            screenOn = null,
            updatedAtMs = null
        )
    }
}

/**
 * Resolve de forma determinística o estado a partir de KeyguardManager e PowerManager.
 * - ACTION_SCREEN_OFF força screenOn = false para evitar corrida em alguns OEMs.
 * - ACTION_SCREEN_ON nunca presume desbloqueado: respeita isKeyguardLocked.
 * - ACTION_USER_PRESENT continua validando isKeyguardLocked e isInteractive.
 */
fun resolveDeviceLockSnapshot(
    isKeyguardLocked: Boolean?,
    isInteractive: Boolean?,
    actionOverride: String? = null,
    nowMs: Long = System.currentTimeMillis()
): DeviceLockSnapshot {
    val resolvedScreenOn: Boolean? = when (actionOverride) {
        Intent.ACTION_SCREEN_OFF -> false
        Intent.ACTION_SCREEN_ON -> isInteractive ?: true
        else -> isInteractive
    }

    val resolvedLocked: Boolean? = isKeyguardLocked

    if (resolvedLocked == null || resolvedScreenOn == null) {
        return DeviceLockSnapshot(
            deviceLocked = resolvedLocked,
            screenOn = resolvedScreenOn,
            updatedAtMs = null
        )
    }

    return DeviceLockSnapshot(
        deviceLocked = resolvedLocked,
        screenOn = resolvedScreenOn,
        updatedAtMs = nowMs.takeIf { it > 0L }
    )
}

/**
 * Ponto único de leitura do estado real de bloqueio/tela no Android.
 * Não requer nenhuma permissão adicional no AndroidManifest.xml.
 */
object DeviceLockStateReader {
    fun read(
        context: Context,
        actionOverride: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): DeviceLockSnapshot {
        val appContext = context.applicationContext ?: context
        val isKeyguardLocked = runCatching {
            val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isKeyguardLocked
        }.getOrNull()

        val isInteractive = runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive
        }.getOrNull()

        return resolveDeviceLockSnapshot(
            isKeyguardLocked = isKeyguardLocked,
            isInteractive = isInteractive,
            actionOverride = actionOverride,
            nowMs = nowMs
        )
    }

    fun canPresentOverlay(context: Context): Boolean {
        val snapshot = read(context)
        return snapshot.screenOn == true && snapshot.deviceLocked == false
    }
}
