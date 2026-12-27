package br.familia.e.data

object HeProtocol {
    const val FIRESTORE_DATABASE_ID = "ai-studio-hhe-2dc1da6b-5ef4-4862-aba7-8382c109d399"

    const val ROLE_H = "H"
    const val ROLE_E = "E"

    const val STATUS_WAITING = "waiting"
    const val STATUS_PAIRED = "paired"

    const val SIGNAL_CALL = "call"
    const val SIGNAL_SCREEN = "screen"
    const val SIGNAL_MESSAGE = "message"

    const val TYPE_AUDIO_CALL = "audio_call"
    const val TYPE_VIDEO_CALL = "video_call"
    const val TYPE_SCREEN_SHARE = "screen_share"
    const val TYPE_SCREEN_MESSAGE = "screen_message"

    const val SIGNAL_STATUS_IDLE = "idle"
    const val SIGNAL_STATUS_RINGING = "ringing"
    const val SIGNAL_STATUS_ACCEPTED = "accepted"
    const val SIGNAL_STATUS_REJECTED = "rejected"
    const val SIGNAL_STATUS_ENDED = "ended"

    const val DATA_CHANNEL_CONTROLS = "controls"
    const val CONTROL_TYPE_DEVICE_LOCK_STATE = "device_lock_state"
    const val LOCK_STATE_FRESH_WINDOW_MS = 2 * 60 * 1000L
    const val CONTROL_LOCK_KEEPALIVE_INTERVAL_MS = 30_000L

    /**
     * Mantido false até confirmar que as firestore.rules atualizadas (presentes no commit
     * ba73e04 do repo H) foram efetivamente publicadas em burnished-thinker-n4flp
     * (database ai-studio-hhe-2dc1da6b-5ef4-4862-aba7-8382c109d399).
     * Enquanto false, preserva integralmente os 14 campos originais (evita PERMISSION_DENIED).
     */
    const val ENABLE_LOCK_STATE_TELEMETRY = false

    const val MIN_ROOM_CODE_LENGTH = 6
    const val MAX_ROOM_CODE_LENGTH = 32
    const val MAX_DISPLAY_NAME_LENGTH = 40
    const val MAX_MESSAGE_LENGTH = 280
    const val MAX_SDP_LENGTH = 16000
    const val MAX_CANDIDATE_LENGTH = 2048
    const val MAX_SDP_MID_LENGTH = 64
    const val MAX_SDP_MLINE_INDEX = 10
    const val MAX_WIFI_NAME_LENGTH = 64
    const val MAX_APP_NAME_LENGTH = 60
    const val MAX_NOTIFICATION_TITLE_LENGTH = 120
    const val MAX_NOTIFICATION_BODY_LENGTH = 500
    const val MAX_CONTROL_ERROR_CODE_LENGTH = 64
}

data class RoomState(
    val roomCode: String,
    val hostUid: String,
    val hostName: String,
    val guestUid: String?,
    val guestName: String?,
    val status: String
)

data class SignalDoc(
    val type: String,
    val status: String,
    val fromUid: String,
    val toUid: String,
    val messageText: String? = null,
    val offerSdp: String? = null,
    val answerSdp: String? = null
)

data class IceCandidatePayload(
    val fromUid: String,
    val candidate: String,
    val sdpMid: String? = null,
    val sdpMLineIndex: Int? = null
)

data class TelemetrySnapshot(
    val ownerUid: String,
    val batteryPercent: Int? = null,
    val batteryCharging: Boolean? = null,
    val hasBatteryUpdate: Boolean = false,
    val wifiName: String? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    val accuracyMeters: Double? = null,
    val locationSharing: Boolean = false,
    val hasLocationUpdate: Boolean = false,
    val cameraSharing: Boolean = false,
    val micSharing: Boolean = false,
    val screenSharing: Boolean = false,
    val deviceLocked: Boolean? = null,
    val screenOn: Boolean? = null,
    val hasLockStateUpdate: Boolean = false,
    val lockStateUpdatedAtMs: Long? = null
)

enum class PeerConnPhase {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    FAILED,
    CLOSED
}
