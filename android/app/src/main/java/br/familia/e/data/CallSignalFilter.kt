package br.familia.e.data

sealed interface CallSignalAction {
    data object Ignore : CallSignalAction
    data object StopIfActive : CallSignalAction
    data class AcceptCall(val signal: SignalDoc, val callKey: String) : CallSignalAction
}

/**
 * Filtro anti-duplicação para signals/call:
 * - Ignora snapshots cujo status não seja "ringing" (evita reprocessar o eco de "accepted").
 * - Guarda o último request/offerSdp processado e o em andamento para não duplicar chamadas.
 */
class CallSignalFilter {
    private var lastHandledCallKey: String? = null
    private var inFlightCallKey: String? = null

    fun evaluate(signal: SignalDoc?, myUid: String): CallSignalAction {
        if (signal == null ||
            signal.status == HeProtocol.SIGNAL_STATUS_ENDED ||
            signal.status == HeProtocol.SIGNAL_STATUS_REJECTED ||
            signal.status == HeProtocol.SIGNAL_STATUS_IDLE
        ) {
            lastHandledCallKey = null
            inFlightCallKey = null
            return CallSignalAction.StopIfActive
        }

        if (signal.status != HeProtocol.SIGNAL_STATUS_RINGING) {
            return CallSignalAction.Ignore
        }

        val isSupportedType =
            signal.type == HeProtocol.TYPE_AUDIO_CALL || signal.type == HeProtocol.TYPE_VIDEO_CALL
        val offerSdp = signal.offerSdp
        if (!isSupportedType || signal.toUid != myUid || offerSdp.isNullOrBlank()) {
            return CallSignalAction.Ignore
        }

        val key = buildKey(signal, offerSdp)
        if (key == lastHandledCallKey || key == inFlightCallKey) {
            return CallSignalAction.Ignore
        }

        inFlightCallKey = key
        return CallSignalAction.AcceptCall(signal = signal, callKey = key)
    }

    fun markCompleted(callKey: String) {
        if (inFlightCallKey == callKey) {
            inFlightCallKey = null
        }
        lastHandledCallKey = callKey
    }

    fun reset() {
        lastHandledCallKey = null
        inFlightCallKey = null
    }

    companion object {
        fun buildKey(signal: SignalDoc, offerSdp: String): String {
            return "${signal.type}|${signal.fromUid}|${signal.toUid}|$offerSdp"
        }
    }
}
