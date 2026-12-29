package br.familia.e.youtube

import kotlin.math.ceil
import kotlin.math.max

enum class YouTubePhase {
    IDLE,
    WAITING_AUTH,
    AUTHORIZED,
    PREPARING,
    PLAYING,
    PAUSED,
    SYNCING,
    MINIMIZED,
    ENDING,
    ENDED,
    REJECTED,
    EXPIRED,
    ERROR
}

enum class YouTubeRemoteCommandKind {
    NONE,
    PLAY,
    PAUSE,
    SEEK,
    STOP
}

data class YouTubeRemoteCommand(
    val kind: YouTubeRemoteCommandKind,
    val positionSec: Double,
    val refTimeMs: Long,
    val seq: Long,
    val id: Long
)

data class YouTubeUiState(
    val phase: YouTubePhase = YouTubePhase.IDLE,
    val requestId: String? = null,
    val sessionId: String? = null,
    val videoId: String? = null,
    val videoUrl: String? = null,
    val videoTitle: String? = null,
    val promptText: String = YouTubeProtocol.AUTH_PROMPT_TEXT,
    val authSecondsLeft: Int = 0,
    val expiresAtMs: Long? = null,
    val positionSec: Double = 0.0,
    val isPlaying: Boolean = false,
    val hReady: Boolean = false,
    val eReady: Boolean = false,
    val actualQuality: String = "auto",
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val errorSource: YouTubeErrorSource? = null,
    val connectionWarning: String? = null,
    val isAuthPromptVisible: Boolean = false,
    val isPlayerVisible: Boolean = false,
    val isCallActive: Boolean = false,
    val isScreenShareActive: Boolean = false
)

sealed class YouTubeEffect {
    data class ShowAuthPrompt(val state: YouTubeUiState) : YouTubeEffect()
    object DismissAuthPrompt : YouTubeEffect()
    data class OpenPlayer(
        val sessionId: String,
        val videoId: String,
        val videoTitle: String?,
        val preferredQuality: String,
        val videoUrl: String? = null
    ) : YouTubeEffect()
    object ClosePlayer : YouTubeEffect()
    data class SwitchTrack(val videoId: String, val videoUrl: String? = null) : YouTubeEffect()
    data class ApplyRemoteCommand(val command: YouTubeRemoteCommand) : YouTubeEffect()
    data class WriteSignal(val payload: YouTubeSignalDoc) : YouTubeEffect()
    data class WriteSequentialEnd(
        val endingPayload: YouTubeSignalDoc,
        val endedPayload: YouTubeSignalDoc
    ) : YouTubeEffect()
    data class PostAuthNotification(val promptText: String, val videoTitle: String?) : YouTubeEffect()
    object CancelAuthNotification : YouTubeEffect()
}

/**
 * Máquina de estados pura (testável em JVM sem Android) da sessão YouTube no E.
 *
 * Paridade total com `PROTOCOL_E_CONTRACT.md` (Seção 11 v2) e `useYouTubeSession.ts` (H v2):
 * - Preservação de flags `hReady`/`eReady` (OR lógico dentro da mesma sessão).
 * - Sincronização de `actionSeq` a partir de `effectiveSeq` retornado pela transação.
 * - Heartbeat e seek separados de `PLAY` (usando `status = "syncing"`).
 * - Proteção contra `PLAY`/heartbeat atrasado sobre pausa local recente.
 * - Encerramento sequencial `ending` -> `ended`.
 * - Compensação temporal da posição inicial no handshake (`onReady`).
 * - Timeout de `PREPARING` (15s) mesmo se E já estiver pronto aguardando H.
 */
class YouTubeSessionStateController {

    var uiState: YouTubeUiState = YouTubeUiState()
        private set

    private var fromUid: String? = null
    private var toUid: String? = null
    private var actionSeq: Long = 0L
    private var lastKnownMaxSeq: Long = 0L
    private var lastAppliedSeq: Long = -1L
    private var lastAppliedKey: String? = null
    private var playbackRate: Double = 1.0
    private var refTimeMs: Long = 0L
    private var hPlaying: Boolean = false
    private var ePlaying: Boolean = false
    private var isLocalOnline: Boolean = true
    private var isEndingInFlight: Boolean = false
    private var startedPlaybackOnce: Boolean = false
    private var preparingStartedAtMs: Long? = null
    private var lastLocalUserPauseAtMs: Long = 0L
    private var lastLocalSeekAtMs: Long = 0L
    private var remoteCmdCounter: Long = 0L
    private val hasHandledRequests: LinkedHashSet<String> = LinkedHashSet()

    private fun markRequestHandled(reqId: String) {
        hasHandledRequests.remove(reqId)
        hasHandledRequests.add(reqId)
        while (hasHandledRequests.size > MAX_HANDLED_REQUESTS) {
            val oldest = hasHandledRequests.firstOrNull() ?: break
            hasHandledRequests.remove(oldest)
        }
    }

    private fun nextMonotonicSeq(): Long {
        val next = (max(actionSeq, lastKnownMaxSeq) + 1L)
            .coerceAtMost(YouTubeProtocol.MAX_ACTION_SEQ)
        actionSeq = next
        lastKnownMaxSeq = next
        return next
    }

    /**
     * Retroalimenta o controlador com o resultado efetivo da transação Firestore
     * (`effectiveSeq`, `hReady`, `eReady`, `sessionId`), mantendo `actionSeq` sincronizado.
     */
    fun onTransactionCommitted(result: MergedYouTubeSignalResult) {
        actionSeq = max(actionSeq, result.effectiveSeq)
        lastKnownMaxSeq = max(lastKnownMaxSeq, result.effectiveSeq)

        if (result.suppressedOverwrite) return
        val merged = result.merged
        if (merged.requestId == uiState.requestId &&
            merged.status in YouTubeProtocol.ACTIVE_SESSION_STATUSES
        ) {
            uiState = uiState.copy(
                sessionId = uiState.sessionId ?: merged.sessionId,
                hReady = uiState.hReady || merged.hReady,
                eReady = uiState.eReady || merged.eReady
            )
        }
    }

    fun onConnectionStateChanged(online: Boolean): List<YouTubeEffect> {
        val wasOnline = isLocalOnline
        isLocalOnline = online
        if (wasOnline == online) return emptyList()
        val phase = uiState.phase
        val activeSession = phase == YouTubePhase.PLAYING ||
            phase == YouTubePhase.PAUSED ||
            phase == YouTubePhase.SYNCING ||
            phase == YouTubePhase.PREPARING
        if (!online && (activeSession || phase == YouTubePhase.WAITING_AUTH)) {
            val nextPhase = if (phase == YouTubePhase.PLAYING || phase == YouTubePhase.PAUSED) {
                YouTubePhase.SYNCING
            } else {
                phase
            }
            uiState = uiState.copy(
                phase = nextPhase,
                connectionWarning = "Sem conexão com a internet. Sincronização pausada."
            )
            return emptyList()
        }
        if (online) {
            val restoredPhase = if (phase == YouTubePhase.SYNCING) {
                if (uiState.isPlaying) YouTubePhase.PLAYING else YouTubePhase.PAUSED
            } else {
                phase
            }
            uiState = uiState.copy(
                phase = restoredPhase,
                connectionWarning = null
            )
        }
        return emptyList()
    }

    fun updateCoexistenceFlags(callActive: Boolean, screenShareActive: Boolean) {
        uiState = uiState.copy(
            isCallActive = callActive,
            isScreenShareActive = screenShareActive
        )
    }

    fun dismissError() {
        if (uiState.phase == YouTubePhase.ERROR && !uiState.isPlayerVisible) {
            resetInternal(YouTubePhase.IDLE)
        }
    }

    /**
     * Processa um snapshot recebido de rooms/{roomCode}/signals/youtube.
     */
    fun onIncomingSignal(
        signal: YouTubeSignalDoc?,
        myUid: String?,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        if (signal == null || myUid.isNullOrBlank()) return emptyList()

        val evaluation = YouTubeProtocol.evaluateIncomingSignal(
            signal = signal,
            myUid = myUid,
            activeRequestId = uiState.requestId,
            activeSessionId = uiState.sessionId,
            lastAppliedSeq = lastAppliedSeq,
            lastAppliedKey = lastAppliedKey
        )

        when (evaluation.action) {
            YouTubeEvalAction.IGNORE_SELF,
            YouTubeEvalAction.IGNORE_DUPLICATE,
            YouTubeEvalAction.IGNORE_STALE_ID -> return emptyList()

            YouTubeEvalAction.INCOMING_AUTH_REQUEST -> {
                if (!YouTubeProtocol.isValidVideoId(signal.videoId)) return emptyList()
                val expiresAt = signal.expiresAtMs ?: return emptyList()
                if (nowMs >= expiresAt) {
                    return emptyList()
                }
                if (signal.requestId in hasHandledRequests) {
                    return emptyList()
                }
                if (uiState.requestId == signal.requestId && uiState.isPlayerVisible) {
                    return emptyList()
                }
                val effects = mutableListOf<YouTubeEffect>()
                if (uiState.isPlayerVisible) {
                    effects.add(YouTubeEffect.ClosePlayer)
                }

                lastAppliedKey = evaluation.dedupeKey
                lastAppliedSeq = signal.actionSeq
                lastKnownMaxSeq = max(lastKnownMaxSeq, signal.actionSeq)
                actionSeq = max(actionSeq, signal.actionSeq)

                fromUid = signal.fromUid
                toUid = signal.toUid
                playbackRate = signal.playbackRate
                refTimeMs = signal.refTimeMs
                hPlaying = false
                ePlaying = false
                isEndingInFlight = false
                startedPlaybackOnce = false
                preparingStartedAtMs = null
                lastLocalUserPauseAtMs = 0L
                lastLocalSeekAtMs = 0L

                val secsLeft = ceil(((expiresAt - nowMs).coerceAtLeast(0L)) / 1000.0).toInt()
                uiState = YouTubeUiState(
                    phase = YouTubePhase.WAITING_AUTH,
                    requestId = signal.requestId,
                    sessionId = null,
                    videoId = signal.videoId,
                    videoUrl = signal.videoUrl ?: signal.videoId?.let { YouTubeProtocol.buildOfficialWatchUrl(it) },
                    videoTitle = signal.videoTitle,
                    promptText = signal.promptText?.takeIf { it.isNotBlank() } ?: YouTubeProtocol.AUTH_PROMPT_TEXT,
                    authSecondsLeft = secsLeft,
                    expiresAtMs = expiresAt,
                    positionSec = 0.0,
                    isPlaying = false,
                    hReady = signal.hReady,
                    eReady = false,
                    actualQuality = "auto",
                    errorCode = null,
                    errorMessage = null,
                    connectionWarning = if (isLocalOnline) null else "Sem conexão com a internet.",
                    isAuthPromptVisible = true,
                    isPlayerVisible = false,
                    isCallActive = uiState.isCallActive,
                    isScreenShareActive = uiState.isScreenShareActive
                )
                effects.add(YouTubeEffect.ShowAuthPrompt(uiState))
                effects.add(YouTubeEffect.PostAuthNotification(uiState.promptText, uiState.videoTitle))
                return effects
            }

            YouTubeEvalAction.APPLY -> {
                lastAppliedKey = evaluation.dedupeKey
                lastAppliedSeq = max(lastAppliedSeq, signal.actionSeq)
                lastKnownMaxSeq = max(lastKnownMaxSeq, signal.actionSeq)
                actionSeq = max(actionSeq, signal.actionSeq)

                return applyValidRemoteSignal(signal, myUid, nowMs)
            }
        }
    }

    private fun applyValidRemoteSignal(
        signal: YouTubeSignalDoc,
        myUid: String,
        nowMs: Long
    ): List<YouTubeEffect> {
        val effects = mutableListOf<YouTubeEffect>()

        // Preserva prontidão verdadeira recebida em qualquer estado ativo da mesma sessão
        if (signal.status in YouTubeProtocol.ACTIVE_SESSION_STATUSES &&
            signal.requestId == uiState.requestId
        ) {
            uiState = uiState.copy(
                hReady = uiState.hReady || signal.hReady,
                eReady = uiState.eReady || signal.eReady
            )
        }

        when (signal.status) {
            YouTubeProtocol.STATUS_ENDING,
            YouTubeProtocol.STATUS_ENDED -> {
                effects.add(YouTubeEffect.DismissAuthPrompt)
                effects.add(YouTubeEffect.CancelAuthNotification)
                if (uiState.isPlayerVisible) {
                    effects.add(
                        YouTubeEffect.ApplyRemoteCommand(
                            YouTubeRemoteCommand(
                                kind = YouTubeRemoteCommandKind.STOP,
                                positionSec = 0.0,
                                refTimeMs = nowMs,
                                seq = signal.actionSeq,
                                id = ++remoteCmdCounter
                            )
                        )
                    )
                    effects.add(YouTubeEffect.ClosePlayer)
                }
                uiState.requestId?.let { markRequestHandled(it) }
                resetInternal(YouTubePhase.ENDED)
                return effects
            }

            YouTubeProtocol.STATUS_REJECTED -> {
                effects.add(YouTubeEffect.DismissAuthPrompt)
                effects.add(YouTubeEffect.CancelAuthNotification)
                if (uiState.isPlayerVisible) {
                    effects.add(YouTubeEffect.ClosePlayer)
                }
                uiState.requestId?.let { markRequestHandled(it) }
                resetInternal(YouTubePhase.REJECTED, errorSource = YouTubeErrorSource.AUTH)
                return effects
            }

            YouTubeProtocol.STATUS_EXPIRED -> {
                effects.add(YouTubeEffect.DismissAuthPrompt)
                effects.add(YouTubeEffect.CancelAuthNotification)
                if (uiState.isPlayerVisible) {
                    effects.add(YouTubeEffect.ClosePlayer)
                }
                uiState.requestId?.let { markRequestHandled(it) }
                resetInternal(
                    YouTubePhase.EXPIRED,
                    errorMessage = YouTubeProtocol.AUTH_EXPIRED_MESSAGE,
                    errorSource = YouTubeErrorSource.TIMEOUT
                )
                return effects
            }

            YouTubeProtocol.STATUS_ERROR -> {
                if (uiState.isAuthPromptVisible) {
                    effects.add(YouTubeEffect.DismissAuthPrompt)
                    effects.add(YouTubeEffect.CancelAuthNotification)
                }
                preparingStartedAtMs = null
                val source = YouTubeProtocol.classifyErrorSource(
                    errorCode = signal.errorCode,
                    originUid = signal.originUid,
                    myUid = myUid,
                    phase = YouTubePhase.ERROR
                )
                uiState = uiState.copy(
                    phase = YouTubePhase.ERROR,
                    errorCode = signal.errorCode,
                    errorMessage = signal.errorMessage ?: "Erro de reprodução no dispositivo H.",
                    errorSource = source,
                    isPlaying = false,
                    isAuthPromptVisible = false
                )
                return effects
            }

            YouTubeProtocol.STATUS_AUTHORIZED,
            YouTubeProtocol.STATUS_PREPARING -> {
                val nextSessionId = signal.sessionId ?: uiState.sessionId
                val nextVideoId = signal.videoId ?: uiState.videoId
                val shouldOpenPlayer = !uiState.isPlayerVisible &&
                    !nextSessionId.isNullOrBlank() &&
                    YouTubeProtocol.isValidVideoId(nextVideoId)
                if (preparingStartedAtMs == null) {
                    preparingStartedAtMs = nowMs
                }
                playbackRate = signal.playbackRate
                if (signal.refTimeMs > 0L) {
                    refTimeMs = signal.refTimeMs
                }
                if (signal.hPlaying) {
                    hPlaying = true
                }
                val startPos = if (!startedPlaybackOnce) {
                    YouTubeProtocol.resolveHandshakeStartPositionSec(
                        existingPositionSec = max(uiState.positionSec, signal.positionSec),
                        existingRefTimeMs = if (signal.refTimeMs > 0L) signal.refTimeMs else refTimeMs,
                        existingPlaybackRate = signal.playbackRate,
                        peerAlreadyPlaying = signal.hPlaying,
                        nowMs = nowMs
                    )
                } else {
                    uiState.positionSec
                }
                uiState = uiState.copy(
                    phase = if (signal.status == YouTubeProtocol.STATUS_AUTHORIZED) {
                        YouTubePhase.AUTHORIZED
                    } else {
                        YouTubePhase.PREPARING
                    },
                    sessionId = nextSessionId,
                    videoId = nextVideoId,
                    videoUrl = signal.videoUrl ?: uiState.videoUrl,
                    videoTitle = signal.videoTitle ?: uiState.videoTitle,
                    hReady = uiState.hReady || signal.hReady,
                    eReady = uiState.eReady || signal.eReady,
                    positionSec = startPos,
                    expiresAtMs = null,
                    isAuthPromptVisible = false,
                    isPlayerVisible = uiState.isPlayerVisible || shouldOpenPlayer
                )
                val openSessionId = nextSessionId
                val openVideoId = nextVideoId
                if (shouldOpenPlayer && !openSessionId.isNullOrBlank() && !openVideoId.isNullOrBlank()) {
                    effects.add(YouTubeEffect.DismissAuthPrompt)
                    effects.add(YouTubeEffect.CancelAuthNotification)
                    effects.add(
                        YouTubeEffect.OpenPlayer(
                            sessionId = openSessionId,
                            videoId = openVideoId,
                            videoTitle = uiState.videoTitle,
                            preferredQuality = YouTubeProtocol.PREFERRED_QUALITY,
                            videoUrl = uiState.videoUrl
                        )
                    )
                }
                return effects
            }

            YouTubeProtocol.STATUS_PLAYING,
            YouTubeProtocol.STATUS_PAUSED,
            YouTubeProtocol.STATUS_SYNCING -> {
                if (uiState.phase == YouTubePhase.IDLE ||
                    uiState.phase == YouTubePhase.WAITING_AUTH ||
                    uiState.phase == YouTubePhase.ENDED ||
                    uiState.phase == YouTubePhase.REJECTED ||
                    uiState.phase == YouTubePhase.EXPIRED
                ) {
                    return emptyList()
                }

                val incomingVideoId = signal.videoId?.takeIf { YouTubeProtocol.isValidVideoId(it) }
                val switchedTrack = uiState.isPlayerVisible &&
                    incomingVideoId != null &&
                    incomingVideoId != uiState.videoId
                if (switchedTrack && incomingVideoId != null) {
                    val existingListId = YouTubeProtocol.extractListId(uiState.videoUrl)
                    val nextUrl = signal.videoUrl?.takeIf { it.isNotBlank() }
                        ?: if (!existingListId.isNullOrBlank()) {
                            "https://www.youtube.com/watch?v=$incomingVideoId&list=$existingListId"
                        } else {
                            YouTubeProtocol.buildOfficialWatchUrl(incomingVideoId)
                        }
                    uiState = uiState.copy(
                        videoId = incomingVideoId,
                        videoUrl = nextUrl,
                        videoTitle = signal.videoTitle?.takeIf { it.isNotBlank() } ?: uiState.videoTitle,
                        positionSec = signal.positionSec.coerceAtLeast(0.0)
                    )
                    effects.add(YouTubeEffect.SwitchTrack(incomingVideoId, nextUrl))
                }

                val decision = YouTubeProtocol.decideRemotePlaybackCommand(
                    status = signal.status,
                    signalPositionSec = signal.positionSec,
                    signalRefTimeMs = signal.refTimeMs,
                    signalPlaybackRate = signal.playbackRate,
                    signalPeerPlaying = signal.hPlaying,
                    localPositionSec = uiState.positionSec,
                    localIsPlaying = uiState.isPlaying,
                    lastLocalUserPauseAtMs = lastLocalUserPauseAtMs,
                    nowMs = nowMs,
                    lastLocalSeekAtMs = lastLocalSeekAtMs
                )

                if (decision.ignoredStaleOverLocalPause) {
                    return effects
                }

                playbackRate = signal.playbackRate
                if (signal.refTimeMs > 0L) {
                    refTimeMs = signal.refTimeMs
                }
                val nextSessionId = signal.sessionId ?: uiState.sessionId

                when (decision.kind) {
                    YouTubeRemoteCommandKind.NONE -> {
                        if (signal.status == YouTubeProtocol.STATUS_PLAYING ||
                            signal.status == YouTubeProtocol.STATUS_PAUSED
                        ) {
                            preparingStartedAtMs = null
                            startedPlaybackOnce = true
                            hPlaying = signal.status == YouTubeProtocol.STATUS_PLAYING
                        } else if (signal.status == YouTubeProtocol.STATUS_SYNCING) {
                            hPlaying = signal.hPlaying
                        }
                        uiState = uiState.copy(
                            sessionId = nextSessionId,
                            hReady = uiState.hReady || signal.hReady,
                            expiresAtMs = null
                        )
                        return effects
                    }

                    YouTubeRemoteCommandKind.SEEK -> {
                        if (signal.status == YouTubeProtocol.STATUS_SYNCING) {
                            hPlaying = signal.hPlaying
                        }
                        uiState = uiState.copy(
                            sessionId = nextSessionId,
                            hReady = uiState.hReady || signal.hReady,
                            positionSec = decision.targetPositionSec,
                            expiresAtMs = null
                        )
                        effects.add(
                            YouTubeEffect.ApplyRemoteCommand(
                                YouTubeRemoteCommand(
                                    kind = YouTubeRemoteCommandKind.SEEK,
                                    positionSec = decision.targetPositionSec,
                                    refTimeMs = signal.refTimeMs,
                                    seq = signal.actionSeq,
                                    id = ++remoteCmdCounter
                                )
                            )
                        )
                        return effects
                    }

                    YouTubeRemoteCommandKind.PLAY -> {
                        preparingStartedAtMs = null
                        startedPlaybackOnce = true
                        hPlaying = true
                        ePlaying = true
                        uiState = uiState.copy(
                            phase = YouTubePhase.PLAYING,
                            sessionId = nextSessionId,
                            hReady = uiState.hReady || signal.hReady,
                            positionSec = decision.targetPositionSec,
                            isPlaying = true,
                            expiresAtMs = null
                        )
                        effects.add(
                            YouTubeEffect.ApplyRemoteCommand(
                                YouTubeRemoteCommand(
                                    kind = YouTubeRemoteCommandKind.PLAY,
                                    positionSec = decision.targetPositionSec,
                                    refTimeMs = signal.refTimeMs,
                                    seq = signal.actionSeq,
                                    id = ++remoteCmdCounter
                                )
                            )
                        )
                        return effects
                    }

                    YouTubeRemoteCommandKind.PAUSE -> {
                        preparingStartedAtMs = null
                        startedPlaybackOnce = true
                        hPlaying = false
                        ePlaying = false
                        uiState = uiState.copy(
                            phase = YouTubePhase.PAUSED,
                            sessionId = nextSessionId,
                            hReady = uiState.hReady || signal.hReady,
                            positionSec = decision.targetPositionSec,
                            isPlaying = false,
                            expiresAtMs = null
                        )
                        effects.add(
                            YouTubeEffect.ApplyRemoteCommand(
                                YouTubeRemoteCommand(
                                    kind = YouTubeRemoteCommandKind.PAUSE,
                                    positionSec = decision.targetPositionSec,
                                    refTimeMs = signal.refTimeMs,
                                    seq = signal.actionSeq,
                                    id = ++remoteCmdCounter
                                )
                            )
                        )
                        return effects
                    }

                    YouTubeRemoteCommandKind.STOP -> return emptyList()
                }
            }

            else -> return emptyList()
        }
    }

    /**
     * Avalia o contador de 30s da autorização. Nunca trata timeout como aceitação.
     */
    fun onAuthTick(
        myUid: String?,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        if (uiState.phase != YouTubePhase.WAITING_AUTH) return emptyList()
        val expiresAt = uiState.expiresAtMs ?: return emptyList()
        val remainingSec = max(0, ceil((expiresAt - nowMs) / 1000.0).toInt())
        if (!YouTubeProtocol.shouldExpireAuth(YouTubeProtocol.STATUS_WAITING_AUTH, expiresAt, nowMs)) {
            if (remainingSec != uiState.authSecondsLeft) {
                uiState = uiState.copy(authSecondsLeft = remainingSec)
            }
            return emptyList()
        }

        val reqId = uiState.requestId
        val fUid = fromUid
        val tUid = toUid
        val effects = mutableListOf<YouTubeEffect>(
            YouTubeEffect.DismissAuthPrompt,
            YouTubeEffect.CancelAuthNotification
        )
        if (isLocalOnline && !myUid.isNullOrBlank() && !reqId.isNullOrBlank() && !fUid.isNullOrBlank() && !tUid.isNullOrBlank()) {
            effects.add(
                YouTubeEffect.WriteSignal(
                    buildSignal(
                        status = YouTubeProtocol.STATUS_EXPIRED,
                        originUid = myUid,
                        fromUid = fUid,
                        toUid = tUid,
                        requestId = reqId,
                        sessionId = null,
                        positionSec = 0.0,
                        hPlaying = false,
                        ePlaying = false,
                        errorCode = "auth_timeout",
                        errorMessage = YouTubeProtocol.AUTH_EXPIRED_MESSAGE,
                        expiresAtMs = null,
                        refTimeMs = nowMs
                    )
                )
            )
        }
        reqId?.let { markRequestHandled(it) }
        resetInternal(
            YouTubePhase.EXPIRED,
            errorMessage = YouTubeProtocol.AUTH_EXPIRED_MESSAGE,
            errorSource = YouTubeErrorSource.TIMEOUT
        )
        return effects
    }

    /**
     * Timeout controlado de PREPARING / AUTHORIZED (15s), tanto se o WebView local
     * não carregar quanto se E já estiver pronto aguardando H.
     */
    fun onPreparingTimeout(
        myUid: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        if (!YouTubeProtocol.shouldTimeoutPreparing(uiState.phase, preparingStartedAtMs, nowMs)) {
            return emptyList()
        }
        preparingStartedAtMs = null
        return if (!uiState.eReady) {
            onLocalPlayerError(
                myUid = myUid,
                code = YouTubeProtocol.ERROR_CODE_API_LOAD_FAILED,
                message = "Tempo esgotado ao carregar o player oficial do YouTube.",
                nowMs = nowMs,
                explicitSource = YouTubeErrorSource.TIMEOUT
            )
        } else {
            onLocalPlayerError(
                myUid = myUid,
                code = YouTubeProtocol.ERROR_CODE_PREPARING_TIMEOUT,
                message = "Tempo esgotado aguardando o player do dispositivo H ficar pronto.",
                nowMs = nowMs,
                explicitSource = YouTubeErrorSource.TIMEOUT
            )
        }
    }

    /**
     * Resposta explícita do usuário no E ("Sim" ou "Não").
     */
    fun respondToAuth(
        accept: Boolean,
        myUid: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        if (uiState.phase != YouTubePhase.WAITING_AUTH) return emptyList()
        val reqId = uiState.requestId ?: return emptyList()
        val fUid = fromUid ?: return emptyList()
        val tUid = toUid ?: return emptyList()
        val expiresAt = uiState.expiresAtMs

        if (expiresAt != null && nowMs >= expiresAt) {
            return onAuthTick(myUid, nowMs)
        }

        val effects = mutableListOf<YouTubeEffect>(
            YouTubeEffect.DismissAuthPrompt,
            YouTubeEffect.CancelAuthNotification
        )
        markRequestHandled(reqId)

        if (!accept) {
            val rejectPayload = buildSignal(
                status = YouTubeProtocol.STATUS_REJECTED,
                originUid = myUid,
                fromUid = fUid,
                toUid = tUid,
                requestId = reqId,
                sessionId = null,
                positionSec = 0.0,
                hPlaying = false,
                ePlaying = false,
                expiresAtMs = null,
                refTimeMs = nowMs
            )
            effects.add(YouTubeEffect.WriteSignal(rejectPayload))
            resetInternal(YouTubePhase.REJECTED, errorSource = YouTubeErrorSource.AUTH)
            return effects
        }

        val videoId = uiState.videoId
        if (!YouTubeProtocol.isValidVideoId(videoId) || videoId == null) {
            resetInternal(
                YouTubePhase.ERROR,
                errorMessage = "Identificador de vídeo inválido.",
                errorSource = YouTubeErrorSource.AUTH
            )
            return effects
        }

        val nextSessionId = uiState.sessionId ?: YouTubeProtocol.generateUniqueId("yt_ses", nowMs)
        preparingStartedAtMs = nowMs
        uiState = uiState.copy(
            phase = YouTubePhase.AUTHORIZED,
            sessionId = nextSessionId,
            expiresAtMs = null,
            authSecondsLeft = 0,
            isAuthPromptVisible = false,
            isPlayerVisible = true,
            errorCode = null,
            errorMessage = null,
            errorSource = null
        )

        effects.add(
            YouTubeEffect.WriteSignal(
                buildSignal(
                    status = YouTubeProtocol.STATUS_AUTHORIZED,
                    originUid = myUid,
                    fromUid = fUid,
                    toUid = tUid,
                    requestId = reqId,
                    sessionId = nextSessionId,
                    positionSec = 0.0,
                    hPlaying = false,
                    ePlaying = false,
                    expiresAtMs = null,
                    refTimeMs = nowMs
                )
            )
        )
        effects.add(
            YouTubeEffect.OpenPlayer(
                sessionId = nextSessionId,
                videoId = videoId,
                videoTitle = uiState.videoTitle,
                preferredQuality = YouTubeProtocol.PREFERRED_QUALITY,
                videoUrl = uiState.videoUrl
            )
        )
        return effects
    }

    /**
     * Player oficial do YouTube disparou onReady em E.
     * Compensa a posição inicial caso H já esteja reproduzindo antes de publicar `eReady = true`.
     */
    fun onLocalPlayerReady(
        myUid: String,
        quality: String?,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        val reqId = uiState.requestId ?: return emptyList()
        val sesId = uiState.sessionId ?: return emptyList()
        val fUid = fromUid ?: return emptyList()
        val tUid = toUid ?: return emptyList()

        val peerAlreadyPlaying = hPlaying || uiState.phase == YouTubePhase.PLAYING
        val startPos = YouTubeProtocol.resolveHandshakeStartPositionSec(
            existingPositionSec = uiState.positionSec,
            existingRefTimeMs = if (refTimeMs > 0L) refTimeMs else nowMs,
            existingPlaybackRate = playbackRate,
            peerAlreadyPlaying = peerAlreadyPlaying,
            nowMs = nowMs
        )

        val actualQ = quality?.takeIf { it.isNotBlank() } ?: uiState.actualQuality
        val nextPhase = when (uiState.phase) {
            YouTubePhase.PLAYING, YouTubePhase.PAUSED -> uiState.phase
            else -> YouTubePhase.PREPARING
        }
        if (nextPhase == YouTubePhase.PREPARING && preparingStartedAtMs == null) {
            preparingStartedAtMs = nowMs
        }
        uiState = uiState.copy(
            eReady = true,
            actualQuality = actualQ,
            positionSec = startPos,
            phase = nextPhase
        )

        val statusToSend = when (nextPhase) {
            YouTubePhase.PLAYING -> YouTubeProtocol.STATUS_PLAYING
            YouTubePhase.PAUSED -> YouTubeProtocol.STATUS_PAUSED
            else -> YouTubeProtocol.STATUS_PREPARING
        }

        val effects = mutableListOf<YouTubeEffect>(
            YouTubeEffect.WriteSignal(
                buildSignal(
                    status = statusToSend,
                    originUid = myUid,
                    fromUid = fUid,
                    toUid = tUid,
                    requestId = reqId,
                    sessionId = sesId,
                    positionSec = startPos,
                    hPlaying = hPlaying,
                    ePlaying = ePlaying,
                    expiresAtMs = null,
                    refTimeMs = nowMs
                )
            )
        )

        if (nextPhase == YouTubePhase.PLAYING) {
            effects.add(
                YouTubeEffect.ApplyRemoteCommand(
                    YouTubeRemoteCommand(
                        kind = YouTubeRemoteCommandKind.PLAY,
                        positionSec = startPos,
                        refTimeMs = nowMs,
                        seq = lastKnownMaxSeq,
                        id = ++remoteCmdCounter
                    )
                )
            )
        }
        return effects
    }

    fun onLocalPlay(
        myUid: String,
        positionSec: Double,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        val reqId = uiState.requestId ?: return emptyList()
        val sesId = uiState.sessionId ?: return emptyList()
        val fUid = fromUid ?: return emptyList()
        val tUid = toUid ?: return emptyList()
        val safePos = sanitizePos(positionSec)
        lastLocalUserPauseAtMs = 0L
        preparingStartedAtMs = null
        startedPlaybackOnce = true
        ePlaying = true
        refTimeMs = nowMs
        uiState = uiState.copy(
            phase = YouTubePhase.PLAYING,
            isPlaying = true,
            positionSec = safePos,
            eReady = true
        )
        return listOf(
            YouTubeEffect.WriteSignal(
                buildSignal(
                    status = YouTubeProtocol.STATUS_PLAYING,
                    originUid = myUid,
                    fromUid = fUid,
                    toUid = tUid,
                    requestId = reqId,
                    sessionId = sesId,
                    positionSec = safePos,
                    hPlaying = hPlaying,
                    ePlaying = true,
                    expiresAtMs = null,
                    refTimeMs = nowMs
                )
            )
        )
    }

    fun onLocalPause(
        myUid: String,
        positionSec: Double,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        val reqId = uiState.requestId ?: return emptyList()
        val sesId = uiState.sessionId ?: return emptyList()
        val fUid = fromUid ?: return emptyList()
        val tUid = toUid ?: return emptyList()
        val safePos = sanitizePos(positionSec)
        lastLocalUserPauseAtMs = nowMs
        preparingStartedAtMs = null
        hPlaying = false
        ePlaying = false
        refTimeMs = nowMs
        uiState = uiState.copy(
            phase = YouTubePhase.PAUSED,
            isPlaying = false,
            positionSec = safePos,
            eReady = true
        )
        return listOf(
            YouTubeEffect.WriteSignal(
                buildSignal(
                    status = YouTubeProtocol.STATUS_PAUSED,
                    originUid = myUid,
                    fromUid = fUid,
                    toUid = tUid,
                    requestId = reqId,
                    sessionId = sesId,
                    positionSec = safePos,
                    hPlaying = false,
                    ePlaying = false,
                    expiresAtMs = null,
                    refTimeMs = nowMs
                )
            )
        )
    }

    /**
     * Envia seek como `status = "syncing"` (alinhado ao Projeto H v2 — nunca dispara novo PLAY).
     */
    fun onLocalSeek(
        myUid: String,
        positionSec: Double,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        val reqId = uiState.requestId ?: return emptyList()
        val sesId = uiState.sessionId ?: return emptyList()
        val fUid = fromUid ?: return emptyList()
        val tUid = toUid ?: return emptyList()
        val safePos = sanitizePos(positionSec)
        val playing = uiState.isPlaying
        lastLocalSeekAtMs = nowMs
        refTimeMs = nowMs
        uiState = uiState.copy(positionSec = safePos)
        return listOf(
            YouTubeEffect.WriteSignal(
                buildSignal(
                    status = YouTubeProtocol.STATUS_SYNCING,
                    originUid = myUid,
                    fromUid = fUid,
                    toUid = tUid,
                    requestId = reqId,
                    sessionId = sesId,
                    positionSec = safePos,
                    hPlaying = hPlaying,
                    ePlaying = playing,
                    expiresAtMs = null,
                    refTimeMs = nowMs
                )
            )
        )
    }

    /**
     * Quando o E avança/volta dentro da mesma playlist, informa o videoId exato ao H.
     */
    fun onLocalVideoChanged(
        myUid: String,
        videoId: String,
        title: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        val cleanId = videoId.trim()
        if (!YouTubeProtocol.isValidVideoId(cleanId)) return emptyList()
        if (uiState.videoId == cleanId) return emptyList()
        val reqId = uiState.requestId ?: return emptyList()
        val sesId = uiState.sessionId ?: return emptyList()
        val fUid = fromUid ?: return emptyList()
        val tUid = toUid ?: return emptyList()
        val existingListId = YouTubeProtocol.extractListId(uiState.videoUrl)
        val nextUrl = if (!existingListId.isNullOrBlank()) {
            "https://www.youtube.com/watch?v=$cleanId&list=$existingListId"
        } else {
            YouTubeProtocol.buildOfficialWatchUrl(cleanId)
        }
        lastLocalSeekAtMs = nowMs
        refTimeMs = nowMs
        uiState = uiState.copy(
            videoId = cleanId,
            videoUrl = nextUrl,
            videoTitle = title?.takeIf { it.isNotBlank() } ?: uiState.videoTitle,
            positionSec = 0.0
        )
        return listOf(
            YouTubeEffect.WriteSignal(
                buildSignal(
                    status = YouTubeProtocol.STATUS_SYNCING,
                    originUid = myUid,
                    fromUid = fUid,
                    toUid = tUid,
                    requestId = reqId,
                    sessionId = sesId,
                    positionSec = 0.0,
                    hPlaying = hPlaying,
                    ePlaying = uiState.isPlaying,
                    expiresAtMs = null,
                    refTimeMs = nowMs
                )
            )
        )
    }

    fun onLocalProgress(positionSec: Double) {
        if (positionSec.isFinite() && positionSec >= 0.0) {
            uiState = uiState.copy(positionSec = positionSec.coerceAtMost(YouTubeProtocol.MAX_POSITION_SEC))
        }
    }

    fun onLocalQuality(quality: String?) {
        if (!quality.isNullOrBlank()) {
            uiState = uiState.copy(actualQuality = quality)
        }
    }

    /**
     * Heartbeat periódico enviado com `status = "syncing"` (NUNCA como `playing`).
     */
    fun buildHeartbeatSignalIfPlaying(
        myUid: String,
        nowMs: Long = System.currentTimeMillis()
    ): YouTubeSignalDoc? {
        if (!isLocalOnline || uiState.phase != YouTubePhase.PLAYING || !uiState.isPlaying) return null
        val reqId = uiState.requestId ?: return null
        val sesId = uiState.sessionId ?: return null
        val fUid = fromUid ?: return null
        val tUid = toUid ?: return null
        return buildSignal(
            status = YouTubeProtocol.STATUS_SYNCING,
            originUid = myUid,
            fromUid = fUid,
            toUid = tUid,
            requestId = reqId,
            sessionId = sesId,
            positionSec = uiState.positionSec,
            hPlaying = hPlaying,
            ePlaying = true,
            expiresAtMs = null,
            refTimeMs = nowMs
        )
    }

    fun onLocalPlayerError(
        myUid: String,
        code: String,
        message: String,
        nowMs: Long = System.currentTimeMillis(),
        explicitSource: YouTubeErrorSource? = null
    ): List<YouTubeEffect> {
        val reqId = uiState.requestId
        val sesId = uiState.sessionId
        val fUid = fromUid
        val tUid = toUid
        preparingStartedAtMs = null
        val source = YouTubeProtocol.classifyErrorSource(
            errorCode = code,
            originUid = myUid,
            myUid = myUid,
            phase = YouTubePhase.ERROR,
            explicitSource = explicitSource
        )
        uiState = uiState.copy(
            phase = YouTubePhase.ERROR,
            errorCode = code,
            errorMessage = message,
            errorSource = source,
            isPlaying = false,
            isPlayerVisible = if (code == YouTubeProtocol.ERROR_CODE_OVERLAY_UNAVAILABLE) false else uiState.isPlayerVisible
        )
        if (reqId.isNullOrBlank() || fUid.isNullOrBlank() || tUid.isNullOrBlank()) {
            return emptyList()
        }
        return listOf(
            YouTubeEffect.WriteSignal(
                buildSignal(
                    status = YouTubeProtocol.STATUS_ERROR,
                    originUid = myUid,
                    fromUid = fUid,
                    toUid = tUid,
                    requestId = reqId,
                    sessionId = sesId,
                    positionSec = uiState.positionSec,
                    hPlaying = false,
                    ePlaying = false,
                    errorCode = code,
                    errorMessage = message,
                    expiresAtMs = null,
                    refTimeMs = nowMs
                )
            )
        )
    }

    /**
     * Encerramento bidirecional iniciado pelo usuário no E:
     * emite `WriteSequentialEnd` para gravar `ending` e somente depois `ended`.
     */
    fun endSessionLocally(
        myUid: String?,
        nowMs: Long = System.currentTimeMillis()
    ): List<YouTubeEffect> {
        if (isEndingInFlight) return emptyList()
        isEndingInFlight = true
        val effects = mutableListOf<YouTubeEffect>()
        if (uiState.isAuthPromptVisible) {
            effects.add(YouTubeEffect.DismissAuthPrompt)
            effects.add(YouTubeEffect.CancelAuthNotification)
        }
        if (uiState.isPlayerVisible) {
            effects.add(YouTubeEffect.ClosePlayer)
        }
        val reqId = uiState.requestId
        val sesId = uiState.sessionId
        val fUid = fromUid
        val tUid = toUid
        if (!myUid.isNullOrBlank() && !reqId.isNullOrBlank() &&
            !fUid.isNullOrBlank() && !tUid.isNullOrBlank()
        ) {
            val endingPayload = buildSignal(
                status = YouTubeProtocol.STATUS_ENDING,
                originUid = myUid,
                fromUid = fUid,
                toUid = tUid,
                requestId = reqId,
                sessionId = sesId,
                positionSec = 0.0,
                hPlaying = false,
                ePlaying = false,
                expiresAtMs = null,
                refTimeMs = nowMs
            )
            val endedPayload = buildSignal(
                status = YouTubeProtocol.STATUS_ENDED,
                originUid = myUid,
                fromUid = fUid,
                toUid = tUid,
                requestId = reqId,
                sessionId = sesId,
                positionSec = 0.0,
                hPlaying = false,
                ePlaying = false,
                expiresAtMs = null,
                refTimeMs = nowMs
            )
            effects.add(YouTubeEffect.WriteSequentialEnd(endingPayload, endedPayload))
            markRequestHandled(reqId)
        }
        resetInternal(YouTubePhase.IDLE)
        return effects
    }

    /**
     * Limpeza imediata no despareamento (local ou remoto).
     */
    fun resetForUnpair(): List<YouTubeEffect> {
        val effects = mutableListOf<YouTubeEffect>()
        if (uiState.isAuthPromptVisible) {
            effects.add(YouTubeEffect.DismissAuthPrompt)
            effects.add(YouTubeEffect.CancelAuthNotification)
        }
        if (uiState.isPlayerVisible) {
            effects.add(YouTubeEffect.ClosePlayer)
        }
        hasHandledRequests.clear()
        actionSeq = 0L
        lastKnownMaxSeq = 0L
        resetInternal(YouTubePhase.IDLE)
        return effects
    }

    private fun resetInternal(
        nextPhase: YouTubePhase,
        errorMessage: String? = null,
        errorSource: YouTubeErrorSource? = null
    ) {
        fromUid = null
        toUid = null
        lastAppliedSeq = -1L
        lastAppliedKey = null
        playbackRate = 1.0
        refTimeMs = 0L
        hPlaying = false
        ePlaying = false
        isEndingInFlight = false
        startedPlaybackOnce = false
        preparingStartedAtMs = null
        lastLocalUserPauseAtMs = 0L
        lastLocalSeekAtMs = 0L
        uiState = YouTubeUiState(
            phase = nextPhase,
            errorMessage = errorMessage,
            errorSource = errorSource,
            isCallActive = uiState.isCallActive,
            isScreenShareActive = uiState.isScreenShareActive
        )
    }

    private fun buildSignal(
        status: String,
        originUid: String,
        fromUid: String,
        toUid: String,
        requestId: String,
        sessionId: String?,
        positionSec: Double,
        hPlaying: Boolean,
        ePlaying: Boolean,
        errorCode: String? = null,
        errorMessage: String? = null,
        expiresAtMs: Long? = null,
        refTimeMs: Long
    ): YouTubeSignalDoc {
        return YouTubeSignalDoc(
            type = YouTubeProtocol.TYPE_YOUTUBE_SYNC,
            status = status,
            fromUid = fromUid,
            toUid = toUid,
            originUid = originUid,
            requestId = requestId,
            sessionId = sessionId,
            actionSeq = nextMonotonicSeq(),
            videoId = uiState.videoId,
            videoUrl = uiState.videoUrl,
            videoTitle = uiState.videoTitle?.take(YouTubeProtocol.MAX_VIDEO_TITLE_LENGTH),
            promptText = uiState.promptText.take(YouTubeProtocol.MAX_PROMPT_TEXT_LENGTH),
            positionSec = sanitizePos(positionSec),
            playbackRate = playbackRate.coerceIn(YouTubeProtocol.MIN_PLAYBACK_RATE, YouTubeProtocol.MAX_PLAYBACK_RATE),
            preferredQuality = YouTubeProtocol.PREFERRED_QUALITY,
            hReady = uiState.hReady,
            eReady = uiState.eReady,
            hPlaying = hPlaying,
            ePlaying = ePlaying,
            errorCode = errorCode?.take(YouTubeProtocol.MAX_ERROR_CODE_LENGTH),
            errorMessage = errorMessage?.take(YouTubeProtocol.MAX_ERROR_MESSAGE_LENGTH),
            expiresAtMs = expiresAtMs,
            refTimeMs = refTimeMs.coerceAtLeast(0L)
        )
    }

    private fun sanitizePos(pos: Double): Double {
        return if (pos.isFinite()) pos.coerceIn(0.0, YouTubeProtocol.MAX_POSITION_SEC) else 0.0
    }

    companion object {
        private const val MAX_HANDLED_REQUESTS = 64
    }
}
