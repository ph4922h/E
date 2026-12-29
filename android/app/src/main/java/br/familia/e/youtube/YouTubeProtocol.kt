package br.familia.e.youtube

import kotlin.math.abs
import kotlin.math.max
import kotlin.random.Random

/**
 * Constantes, tipos e funções puras do protocolo YouTube sincronizado
 * em `rooms/{roomCode}/signals/youtube`.
 *
 * Mantém compatibilidade estrita com `PROTOCOL_E_CONTRACT.md` (Seção 11 v2),
 * `src/lib/youtubeHelpers.ts` e `isValidYoutubeSignal()` em `firestore.rules`
 * do Projeto H (24 campos e 13 estados).
 */
object YouTubeProtocol {
    const val SIGNAL_YOUTUBE = "youtube"
    const val TYPE_YOUTUBE_SYNC = "youtube_sync"

    const val AUTH_PROMPT_TEXT = "Quer assistir a um vídeo?"
    const val AUTH_EXPIRED_MESSAGE = "Não foi possível obter confirmação de E."
    const val AUTH_TIMEOUT_MS = 30_000L
    const val SYNC_INTERVAL_MS = 5_000L
    const val READY_TIMEOUT_MS = 15_000L
    const val DRIFT_THRESHOLD_SEC = 5.0
    const val PREFERRED_QUALITY = "hd1080"
    const val ECHO_SUPPRESS_MS = 900L
    const val SEEK_ECHO_SUPPRESS_MS = 1_200L
    const val LOCAL_PAUSE_GRACE_MS = 2_000L
    const val LOCAL_SEEK_GRACE_MS = 4_000L

    // 13 estados válidos em isValidYoutubeSignal()
    const val STATUS_IDLE = "idle"
    const val STATUS_WAITING_AUTH = "waiting_auth"
    const val STATUS_AUTHORIZED = "authorized"
    const val STATUS_PREPARING = "preparing"
    const val STATUS_PLAYING = "playing"
    const val STATUS_PAUSED = "paused"
    const val STATUS_SYNCING = "syncing"
    const val STATUS_MINIMIZED = "minimized"
    const val STATUS_ENDING = "ending"
    const val STATUS_ENDED = "ended"
    const val STATUS_REJECTED = "rejected"
    const val STATUS_EXPIRED = "expired"
    const val STATUS_ERROR = "error"

    val VALID_STATUSES: Set<String> = setOf(
        STATUS_IDLE,
        STATUS_WAITING_AUTH,
        STATUS_AUTHORIZED,
        STATUS_PREPARING,
        STATUS_PLAYING,
        STATUS_PAUSED,
        STATUS_SYNCING,
        STATUS_MINIMIZED,
        STATUS_ENDING,
        STATUS_ENDED,
        STATUS_REJECTED,
        STATUS_EXPIRED,
        STATUS_ERROR
    )

    val ACTIVE_SESSION_STATUSES: Set<String> = setOf(
        STATUS_AUTHORIZED,
        STATUS_PREPARING,
        STATUS_PLAYING,
        STATUS_PAUSED,
        STATUS_SYNCING,
        STATUS_MINIMIZED
    )

    // Limites exatos das regras Firestore
    const val MAX_UID_LENGTH = 128
    const val MAX_ID_LENGTH = 128
    const val MAX_ACTION_SEQ = 100_000_000L
    const val MAX_VIDEO_ID_LENGTH = 32
    const val MAX_VIDEO_URL_LENGTH = 256
    const val MAX_VIDEO_TITLE_LENGTH = 200
    const val MAX_PROMPT_TEXT_LENGTH = 200
    const val MAX_QUALITY_LENGTH = 32
    const val MAX_ERROR_CODE_LENGTH = 64
    const val MAX_ERROR_MESSAGE_LENGTH = 300
    const val MAX_POSITION_SEC = 864_000.0
    const val MIN_PLAYBACK_RATE = 0.25
    const val MAX_PLAYBACK_RATE = 2.0

    val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

    private val LIST_ID_REGEX = Regex("^[A-Za-z0-9_-]{2,64}$")
    private val LIST_PARAM_REGEX = Regex("[?&]list=([A-Za-z0-9_-]{2,64})")
    private val INDEX_PARAM_REGEX = Regex("[?&]index=([0-9]{1,5})")

    fun isValidVideoId(videoId: String?): Boolean {
        val clean = videoId?.trim() ?: return false
        return VIDEO_ID_REGEX.matches(clean)
    }

    fun extractListId(rawUrl: String?): String? {
        val clean = rawUrl?.trim() ?: return null
        val candidate = LIST_PARAM_REGEX.find(clean)?.groupValues?.getOrNull(1) ?: return null
        return candidate.takeIf { LIST_ID_REGEX.matches(it) }
    }

    fun extractListIndex(rawUrl: String?): Int? {
        val clean = rawUrl?.trim() ?: return null
        val raw = INDEX_PARAM_REGEX.find(clean)?.groupValues?.getOrNull(1) ?: return null
        val parsed = raw.toIntOrNull() ?: return null
        return parsed.takeIf { it in 1..10000 }
    }

    fun buildOfficialWatchUrl(videoId: String): String {
        val clean = videoId.trim()
        require(VIDEO_ID_REGEX.matches(clean)) { "ID de vídeo do YouTube inválido." }
        return "https://www.youtube.com/watch?v=$clean"
    }

    fun generateUniqueId(prefix: String, nowMs: Long = System.currentTimeMillis()): String {
        val ts = nowMs.coerceAtLeast(0L).toString(36)
        val rand = Random.nextLong(1L, 0x7FFFFFFFL).toString(36)
        return "${prefix}_${ts}_$rand".take(MAX_ID_LENGTH)
    }

    fun shouldExpireAuth(
        status: String,
        expiresAtMs: Long?,
        nowMs: Long
    ): Boolean {
        if (status != STATUS_WAITING_AUTH) return false
        if (expiresAtMs == null || expiresAtMs < 0L) return false
        return nowMs >= expiresAtMs
    }

    fun shouldTimeoutPreparing(
        phase: YouTubePhase,
        preparingStartedAtMs: Long?,
        nowMs: Long,
        timeoutMs: Long = READY_TIMEOUT_MS
    ): Boolean {
        if (phase != YouTubePhase.PREPARING && phase != YouTubePhase.AUTHORIZED) return false
        val startedAt = preparingStartedAtMs ?: return false
        val limit = if (timeoutMs > 0L) timeoutMs else READY_TIMEOUT_MS
        return (nowMs - startedAt) >= limit
    }

    fun computeExpectedPositionSec(
        positionSec: Double,
        refTimeMs: Long,
        isPlaying: Boolean,
        playbackRate: Double = 1.0,
        nowMs: Long
    ): Double {
        val base = if (positionSec.isFinite()) max(0.0, positionSec) else 0.0
        if (!isPlaying) return base
        val rate = if (playbackRate.isFinite() &&
            playbackRate in MIN_PLAYBACK_RATE..MAX_PLAYBACK_RATE
        ) {
            playbackRate
        } else {
            1.0
        }
        val elapsedSec = max(0.0, (nowMs - refTimeMs) / 1000.0)
        return (base + elapsedSec * rate).coerceAtMost(MAX_POSITION_SEC)
    }

    /**
     * Compensa a posição inicial durante o handshake (`onReady`) caso o outro
     * dispositivo já tenha iniciado a reprodução.
     */
    fun resolveHandshakeStartPositionSec(
        existingPositionSec: Double,
        existingRefTimeMs: Long,
        existingPlaybackRate: Double = 1.0,
        peerAlreadyPlaying: Boolean,
        nowMs: Long
    ): Double {
        val base = if (existingPositionSec.isFinite()) max(0.0, existingPositionSec) else 0.0
        if (!peerAlreadyPlaying) return base.coerceAtMost(MAX_POSITION_SEC)
        return computeExpectedPositionSec(
            positionSec = base,
            refTimeMs = existingRefTimeMs,
            isPlaying = true,
            playbackRate = existingPlaybackRate,
            nowMs = nowMs
        )
    }

    fun shouldSeekForDrift(
        localPosSec: Double,
        expectedPosSec: Double,
        thresholdSec: Double = DRIFT_THRESHOLD_SEC
    ): Boolean {
        if (!localPosSec.isFinite() || !expectedPosSec.isFinite()) return false
        return abs(localPosSec - expectedPosSec) > thresholdSec
    }

    /**
     * Diferencia heartbeat periódico de um comando explícito de PLAY (paridade 1:1
     * com `decideRemotePlaybackCommand()` do Projeto H v2):
     * - Heartbeats (`syncing`, ou `playing` quando já reproduz localmente) nunca
     *   disparam `playVideo()` novamente.
     * - Pausas locais recentes não são revertidas por heartbeat ou `playing` atrasado.
     * - Correções de drift (> `thresholdSec`) emitem apenas `SEEK`.
     */
    fun decideRemotePlaybackCommand(
        status: String,
        signalPositionSec: Double,
        signalRefTimeMs: Long,
        signalPlaybackRate: Double,
        signalPeerPlaying: Boolean,
        localPositionSec: Double,
        localIsPlaying: Boolean,
        lastLocalUserPauseAtMs: Long,
        nowMs: Long,
        driftThresholdSec: Double = DRIFT_THRESHOLD_SEC,
        localPauseGraceMs: Long = LOCAL_PAUSE_GRACE_MS,
        lastLocalSeekAtMs: Long = 0L,
        localSeekGraceMs: Long = LOCAL_SEEK_GRACE_MS
    ): RemotePlaybackDecision {
        val isHeartbeat = status == STATUS_SYNCING || (status == STATUS_PLAYING && localIsPlaying)
        val effectiveRemotePlaying = when (status) {
            STATUS_PLAYING -> true
            STATUS_PAUSED -> false
            else -> signalPeerPlaying
        }

        val expectedPos = computeExpectedPositionSec(
            positionSec = signalPositionSec,
            refTimeMs = signalRefTimeMs,
            isPlaying = effectiveRemotePlaying,
            playbackRate = signalPlaybackRate,
            nowMs = nowMs
        )

        val hasRecentLocalSeek = lastLocalSeekAtMs > 0L && (
            signalRefTimeMs <= lastLocalSeekAtMs ||
                (nowMs - lastLocalSeekAtMs < localSeekGraceMs &&
                    signalRefTimeMs <= lastLocalSeekAtMs + 1_500L)
            )
        val needsSeek = !hasRecentLocalSeek &&
            shouldSeekForDrift(localPositionSec, expectedPos, driftThresholdSec)

        if (status == STATUS_PAUSED) {
            return RemotePlaybackDecision(
                kind = when {
                    localIsPlaying -> YouTubeRemoteCommandKind.PAUSE
                    needsSeek -> YouTubeRemoteCommandKind.SEEK
                    else -> YouTubeRemoteCommandKind.NONE
                },
                nextPhase = YouTubePhase.PAUSED,
                nextIsPlaying = false,
                targetPositionSec = expectedPos,
                isHeartbeat = false,
                ignoredStaleOverLocalPause = false
            )
        }

        if (status == STATUS_SYNCING) {
            if (!localIsPlaying) {
                return RemotePlaybackDecision(
                    kind = if (needsSeek) YouTubeRemoteCommandKind.SEEK else YouTubeRemoteCommandKind.NONE,
                    nextPhase = YouTubePhase.PAUSED,
                    nextIsPlaying = false,
                    targetPositionSec = expectedPos,
                    isHeartbeat = true,
                    ignoredStaleOverLocalPause = effectiveRemotePlaying
                )
            }
            return RemotePlaybackDecision(
                kind = if (needsSeek) YouTubeRemoteCommandKind.SEEK else YouTubeRemoteCommandKind.NONE,
                nextPhase = YouTubePhase.PLAYING,
                nextIsPlaying = true,
                targetPositionSec = expectedPos,
                isHeartbeat = true,
                ignoredStaleOverLocalPause = false
            )
        }

        // status == STATUS_PLAYING
        if (localIsPlaying) {
            return RemotePlaybackDecision(
                kind = if (needsSeek) YouTubeRemoteCommandKind.SEEK else YouTubeRemoteCommandKind.NONE,
                nextPhase = YouTubePhase.PLAYING,
                nextIsPlaying = true,
                targetPositionSec = expectedPos,
                isHeartbeat = true,
                ignoredStaleOverLocalPause = false
            )
        }

        val hasRecentLocalPause = lastLocalUserPauseAtMs > 0L && (
            signalRefTimeMs <= lastLocalUserPauseAtMs ||
                (nowMs - lastLocalUserPauseAtMs < localPauseGraceMs &&
                    signalRefTimeMs <= lastLocalUserPauseAtMs + localPauseGraceMs)
            )
        if (hasRecentLocalPause) {
            return RemotePlaybackDecision(
                kind = YouTubeRemoteCommandKind.NONE,
                nextPhase = YouTubePhase.PAUSED,
                nextIsPlaying = false,
                targetPositionSec = localPositionSec.coerceAtLeast(0.0),
                isHeartbeat = true,
                ignoredStaleOverLocalPause = true
            )
        }

        return RemotePlaybackDecision(
            kind = YouTubeRemoteCommandKind.PLAY,
            nextPhase = YouTubePhase.PLAYING,
            nextIsPlaying = true,
            targetPositionSec = expectedPos,
            isHeartbeat = false,
            ignoredStaleOverLocalPause = false
        )
    }

    /**
     * Mescla de forma pura o documento existente com a escrita recebida para a
     * transação Firestore (paridade 1:1 com `mergeYouTubeSignalTransaction()` do Projeto H v2):
     * - Incremento estritamente monotônico de `actionSeq` (`effectiveSeq`).
     * - Preserva `hReady`/`eReady` verdadeiros durante a mesma sessão (`existing || incoming`).
     * - Preserva `sessionId` e metadados de vídeo quando uma atualização parcial traz `null`.
     * - Impede que uma escrita atrasada de `ending` sobrescreva um estado terminal `ended`.
     * - Reinicia prontidão apenas quando um novo `requestId` inicia nova solicitação.
     */
    fun mergeTransactionSignal(
        existing: YouTubeSignalDoc?,
        incoming: YouTubeSignalDoc
    ): MergedYouTubeSignalResult {
        val safeIncomingPos = if (incoming.positionSec.isFinite()) {
            incoming.positionSec.coerceIn(0.0, MAX_POSITION_SEC)
        } else {
            0.0
        }

        if (existing == null) {
            val firstSeq = max(1L, incoming.actionSeq).coerceAtMost(MAX_ACTION_SEQ)
            return MergedYouTubeSignalResult(
                effectiveSeq = firstSeq,
                merged = incoming.copy(
                    actionSeq = firstSeq,
                    positionSec = safeIncomingPos
                ),
                suppressedOverwrite = false,
                reason = "applied"
            )
        }

        val sameRequest = existing.requestId == incoming.requestId
        val existingSeq = existing.actionSeq.coerceIn(0L, MAX_ACTION_SEQ)
        val incomingSeq = incoming.actionSeq.coerceIn(0L, MAX_ACTION_SEQ)
        val effectiveSeq = (max(existingSeq, incomingSeq) + 1L).coerceAtMost(MAX_ACTION_SEQ)

        // Uma escrita atrasada de 'ending' nunca pode sobrescrever o estado terminal 'ended'
        if (sameRequest && existing.status == STATUS_ENDED && incoming.status == STATUS_ENDING) {
            return MergedYouTubeSignalResult(
                effectiveSeq = existingSeq,
                merged = existing.copy(actionSeq = existingSeq),
                suppressedOverwrite = true,
                reason = "ignored_ended_overwrite"
            )
        }

        val preserveReadiness = sameRequest &&
            incoming.status != STATUS_WAITING_AUTH &&
            incoming.status != STATUS_IDLE &&
            incoming.status != STATUS_ENDED &&
            incoming.status != STATUS_ENDING &&
            (existing.status in ACTIVE_SESSION_STATUSES || incoming.status in ACTIVE_SESSION_STATUSES)

        val mergedHReady = if (preserveReadiness) {
            existing.hReady || incoming.hReady
        } else {
            incoming.hReady
        }
        val mergedEReady = if (preserveReadiness) {
            existing.eReady || incoming.eReady
        } else {
            incoming.eReady
        }

        val mergedFromUid = if (sameRequest) {
            existing.fromUid.takeIf { it.isNotBlank() } ?: incoming.fromUid
        } else {
            incoming.fromUid
        }
        val mergedToUid = if (sameRequest) {
            existing.toUid.takeIf { it.isNotBlank() } ?: incoming.toUid
        } else {
            incoming.toUid
        }
        val mergedSessionId = if (sameRequest && incoming.status != STATUS_WAITING_AUTH) {
            incoming.sessionId ?: existing.sessionId
        } else {
            incoming.sessionId
        }
        val mergedVideoId = if (sameRequest) incoming.videoId ?: existing.videoId else incoming.videoId
        val mergedVideoUrl = if (sameRequest) incoming.videoUrl ?: existing.videoUrl else incoming.videoUrl
        val mergedVideoTitle = if (sameRequest) incoming.videoTitle ?: existing.videoTitle else incoming.videoTitle
        val mergedPromptText = if (sameRequest) incoming.promptText ?: existing.promptText else incoming.promptText

        val mergedHPlaying = if (sameRequest && incoming.status == STATUS_PREPARING && mergedHReady && mergedEReady) {
            existing.hPlaying || incoming.hPlaying
        } else {
            incoming.hPlaying
        }
        val mergedEPlaying = if (sameRequest && incoming.status == STATUS_PREPARING && mergedHReady && mergedEReady) {
            existing.ePlaying || incoming.ePlaying
        } else {
            incoming.ePlaying
        }

        val merged = incoming.copy(
            fromUid = mergedFromUid,
            toUid = mergedToUid,
            sessionId = mergedSessionId,
            actionSeq = effectiveSeq,
            videoId = mergedVideoId,
            videoUrl = mergedVideoUrl,
            videoTitle = mergedVideoTitle,
            promptText = mergedPromptText,
            positionSec = safeIncomingPos,
            hReady = mergedHReady,
            eReady = mergedEReady,
            hPlaying = mergedHPlaying,
            ePlaying = mergedEPlaying
        )

        return MergedYouTubeSignalResult(
            effectiveSeq = effectiveSeq,
            merged = merged,
            suppressedOverwrite = false,
            reason = "applied"
        )
    }

    fun formatQualityLabel(quality: String?): String {
        return when (quality?.trim()?.lowercase()) {
            "highres" -> "Alta resolução"
            "hd1080" -> "1080p HD"
            "hd720" -> "720p HD"
            "large" -> "480p"
            "medium" -> "360p"
            "small" -> "240p"
            "tiny" -> "144p"
            else -> "Qualidade automática (até 1080p)"
        }
    }

    const val ERROR_CODE_INVALID_VIDEO_ID = "invalid_video_id"
    const val ERROR_CODE_HTML5 = "html5_error"
    const val ERROR_CODE_VIDEO_NOT_FOUND = "video_not_found"
    const val ERROR_CODE_EMBED_RESTRICTED = "embed_restricted"
    const val ERROR_CODE_EMBED_UNAVAILABLE_152 = "embed_unavailable_152"
    const val ERROR_CODE_EMBED_REFERRER_153 = "embed_referrer_required"
    const val ERROR_CODE_API_LOAD_FAILED = "api_load_failed"
    const val ERROR_CODE_PREPARING_TIMEOUT = "preparing_timeout"
    const val ERROR_CODE_AUTH_TIMEOUT = "auth_timeout"
    const val ERROR_CODE_OVERLAY_UNAVAILABLE = "overlay_unavailable"

    val AUTH_ERROR_CODES: Set<String> = setOf(
        "auth_rejected",
        "auth_expired",
        "auth_denied",
        "auth_unavailable",
        "auth_invalid",
        "unauthorized"
    )

    val TIMEOUT_ERROR_CODES: Set<String> = setOf(
        ERROR_CODE_AUTH_TIMEOUT,
        ERROR_CODE_PREPARING_TIMEOUT
    )

    fun mapIFrameError(errorCode: Int): Pair<String, String> {
        return when (errorCode) {
            2 -> ERROR_CODE_INVALID_VIDEO_ID to "O identificador deste vídeo é inválido."
            5 -> ERROR_CODE_HTML5 to "O player oficial do YouTube não conseguiu reproduzir este vídeo neste dispositivo."
            100 -> ERROR_CODE_VIDEO_NOT_FOUND to "Vídeo não encontrado, privado ou removido no YouTube."
            101, 150 -> ERROR_CODE_EMBED_RESTRICTED to
                "O proprietário deste vídeo não permite reprodução incorporada pelo player oficial do YouTube."
            152 -> ERROR_CODE_EMBED_UNAVAILABLE_152 to
                "O player oficial do YouTube recusou a reprodução incorporada neste WebView (código 152). Verifique a configuração do player incorporado."
            153 -> ERROR_CODE_EMBED_REFERRER_153 to
                "Falha de configuração do player incorporado do YouTube: cabeçalho Referer ou origem ausente/inválido (código 153)."
            else -> "yt_err_$errorCode" to "Erro ao carregar o vídeo no player oficial do YouTube (código $errorCode)."
        }
    }

    fun classifyErrorSource(
        errorCode: String?,
        originUid: String?,
        myUid: String?,
        phase: YouTubePhase = YouTubePhase.ERROR,
        explicitSource: YouTubeErrorSource? = null
    ): YouTubeErrorSource {
        if (explicitSource != null) return explicitSource
        if (errorCode in TIMEOUT_ERROR_CODES || phase == YouTubePhase.EXPIRED) {
            return YouTubeErrorSource.TIMEOUT
        }
        if (errorCode in AUTH_ERROR_CODES || phase == YouTubePhase.REJECTED) {
            return YouTubeErrorSource.AUTH
        }
        if (!originUid.isNullOrBlank() && !myUid.isNullOrBlank() && originUid != myUid) {
            return YouTubeErrorSource.REMOTE_H
        }
        return YouTubeErrorSource.LOCAL_E
    }

    fun formatErrorMessageWithSource(source: YouTubeErrorSource?, message: String?): String {
        val clean = message?.trim().orEmpty()
        if (clean.isEmpty()) return source?.label.orEmpty()
        return if (source != null) "[${source.label}] $clean" else clean
    }

    fun buildDedupeKey(signal: YouTubeSignalDoc): String {
        return "${signal.requestId}|${signal.sessionId.orEmpty()}|${signal.actionSeq}|${signal.status}|${signal.originUid}"
    }

    fun validatePayload(payload: YouTubeSignalDoc): Result<Unit> {
        if (payload.type != TYPE_YOUTUBE_SYNC) {
            return Result.failure(IllegalArgumentException("Tipo de sinal YouTube inválido."))
        }
        if (payload.status !in VALID_STATUSES) {
            return Result.failure(IllegalArgumentException("Status YouTube inválido: ${payload.status}."))
        }
        if (payload.fromUid.isBlank() || payload.fromUid.length > MAX_UID_LENGTH) {
            return Result.failure(IllegalArgumentException("fromUid inválido."))
        }
        if (payload.toUid.isBlank() || payload.toUid.length > MAX_UID_LENGTH) {
            return Result.failure(IllegalArgumentException("toUid inválido."))
        }
        if (payload.fromUid == payload.toUid) {
            return Result.failure(IllegalArgumentException("fromUid e toUid não podem ser iguais."))
        }
        if (payload.originUid.isBlank() || payload.originUid.length > MAX_UID_LENGTH) {
            return Result.failure(IllegalArgumentException("originUid inválido."))
        }
        if (payload.requestId.isBlank() || payload.requestId.length > MAX_ID_LENGTH) {
            return Result.failure(IllegalArgumentException("requestId ausente ou fora do limite."))
        }
        if (payload.sessionId != null && (payload.sessionId.isBlank() || payload.sessionId.length > MAX_ID_LENGTH)) {
            return Result.failure(IllegalArgumentException("sessionId fora do limite."))
        }
        if (payload.actionSeq < 0L || payload.actionSeq > MAX_ACTION_SEQ) {
            return Result.failure(IllegalArgumentException("actionSeq fora do limite."))
        }
        if (payload.videoId != null && !isValidVideoId(payload.videoId)) {
            return Result.failure(IllegalArgumentException("ID de vídeo do YouTube inválido."))
        }
        if (payload.videoUrl != null && payload.videoUrl.length > MAX_VIDEO_URL_LENGTH) {
            return Result.failure(IllegalArgumentException("videoUrl acima do limite."))
        }
        if (payload.videoTitle != null && payload.videoTitle.length > MAX_VIDEO_TITLE_LENGTH) {
            return Result.failure(IllegalArgumentException("videoTitle acima do limite."))
        }
        if (payload.promptText != null && payload.promptText.length > MAX_PROMPT_TEXT_LENGTH) {
            return Result.failure(IllegalArgumentException("promptText acima do limite."))
        }
        if (!payload.positionSec.isFinite() || payload.positionSec < 0.0 || payload.positionSec > MAX_POSITION_SEC) {
            return Result.failure(IllegalArgumentException("positionSec inválido."))
        }
        if (!payload.playbackRate.isFinite() || payload.playbackRate < MIN_PLAYBACK_RATE || payload.playbackRate > MAX_PLAYBACK_RATE) {
            return Result.failure(IllegalArgumentException("playbackRate inválido."))
        }
        if (payload.preferredQuality.isBlank() || payload.preferredQuality.length > MAX_QUALITY_LENGTH) {
            return Result.failure(IllegalArgumentException("preferredQuality inválido."))
        }
        if (payload.errorCode != null && payload.errorCode.length > MAX_ERROR_CODE_LENGTH) {
            return Result.failure(IllegalArgumentException("errorCode acima do limite."))
        }
        if (payload.errorMessage != null && payload.errorMessage.length > MAX_ERROR_MESSAGE_LENGTH) {
            return Result.failure(IllegalArgumentException("errorMessage acima do limite."))
        }
        if (payload.expiresAtMs != null && payload.expiresAtMs < 0L) {
            return Result.failure(IllegalArgumentException("expiresAtMs inválido."))
        }
        if (payload.refTimeMs < 0L) {
            return Result.failure(IllegalArgumentException("refTimeMs inválido."))
        }
        return Result.success(Unit)
    }

    /**
     * Avalia mensagens recebidas seguindo exatamente a lógica de
     * evaluateIncomingYouTubeSignal() do Projeto H.
     */
    fun evaluateIncomingSignal(
        signal: YouTubeSignalDoc?,
        myUid: String?,
        activeRequestId: String?,
        activeSessionId: String?,
        lastAppliedSeq: Long,
        lastAppliedKey: String?
    ): YouTubeSignalEvaluation {
        if (signal == null || myUid.isNullOrBlank()) {
            return YouTubeSignalEvaluation(YouTubeEvalAction.IGNORE_DUPLICATE, null)
        }
        val dedupeKey = buildDedupeKey(signal)
        if (signal.originUid == myUid) {
            return YouTubeSignalEvaluation(YouTubeEvalAction.IGNORE_SELF, dedupeKey)
        }
        if (dedupeKey == lastAppliedKey) {
            return YouTubeSignalEvaluation(YouTubeEvalAction.IGNORE_DUPLICATE, dedupeKey)
        }
        if (signal.status == STATUS_WAITING_AUTH && signal.toUid == myUid) {
            return YouTubeSignalEvaluation(YouTubeEvalAction.INCOMING_AUTH_REQUEST, dedupeKey)
        }
        if (!activeRequestId.isNullOrBlank() && signal.requestId != activeRequestId) {
            return YouTubeSignalEvaluation(YouTubeEvalAction.IGNORE_STALE_ID, dedupeKey)
        }
        val isTerminal = signal.status == STATUS_ENDED ||
            signal.status == STATUS_REJECTED ||
            signal.status == STATUS_EXPIRED
        if (!activeSessionId.isNullOrBlank() &&
            !signal.sessionId.isNullOrBlank() &&
            signal.sessionId != activeSessionId &&
            !isTerminal
        ) {
            return YouTubeSignalEvaluation(YouTubeEvalAction.IGNORE_STALE_ID, dedupeKey)
        }
        if (!activeRequestId.isNullOrBlank() &&
            signal.requestId == activeRequestId &&
            signal.actionSeq < lastAppliedSeq
        ) {
            return YouTubeSignalEvaluation(YouTubeEvalAction.IGNORE_DUPLICATE, dedupeKey)
        }
        return YouTubeSignalEvaluation(YouTubeEvalAction.APPLY, dedupeKey)
    }
}

enum class YouTubeErrorSource(val label: String) {
    LOCAL_E("Dispositivo E"),
    REMOTE_H("Dispositivo H"),
    AUTH("Autorização"),
    TIMEOUT("Timeout")
}

enum class YouTubeEvalAction {
    APPLY,
    IGNORE_SELF,
    IGNORE_STALE_ID,
    IGNORE_DUPLICATE,
    INCOMING_AUTH_REQUEST
}

data class YouTubeSignalEvaluation(
    val action: YouTubeEvalAction,
    val dedupeKey: String?
)

data class MergedYouTubeSignalResult(
    val effectiveSeq: Long,
    val merged: YouTubeSignalDoc,
    val suppressedOverwrite: Boolean,
    val reason: String
)

data class RemotePlaybackDecision(
    val kind: YouTubeRemoteCommandKind,
    val nextPhase: YouTubePhase,
    val nextIsPlaying: Boolean,
    val targetPositionSec: Double,
    val isHeartbeat: Boolean,
    val ignoredStaleOverLocalPause: Boolean
)

/**
 * Representação exata do documento rooms/{roomCode}/signals/youtube
 * (todos os 24 campos permitidos por isValidYoutubeSignal nas firestore.rules de H).
 */
data class YouTubeSignalDoc(
    val type: String = YouTubeProtocol.TYPE_YOUTUBE_SYNC,
    val status: String,
    val fromUid: String,
    val toUid: String,
    val originUid: String,
    val requestId: String,
    val sessionId: String? = null,
    val actionSeq: Long = 0L,
    val videoId: String? = null,
    val videoUrl: String? = null,
    val videoTitle: String? = null,
    val promptText: String? = YouTubeProtocol.AUTH_PROMPT_TEXT,
    val positionSec: Double = 0.0,
    val playbackRate: Double = 1.0,
    val preferredQuality: String = YouTubeProtocol.PREFERRED_QUALITY,
    val hReady: Boolean = false,
    val eReady: Boolean = false,
    val hPlaying: Boolean = false,
    val ePlaying: Boolean = false,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val expiresAtMs: Long? = null,
    val refTimeMs: Long = 0L
)
