package br.familia.e

import br.familia.e.youtube.YouTubeEffect
import br.familia.e.youtube.YouTubeEvalAction
import br.familia.e.youtube.YouTubePhase
import br.familia.e.youtube.MergedYouTubeSignalResult
import br.familia.e.youtube.YouTubeProtocol
import br.familia.e.youtube.YouTubeRemoteCommandKind
import br.familia.e.youtube.YouTubeEmbedConfig
import br.familia.e.youtube.YouTubeErrorSource
import br.familia.e.youtube.YouTubeSessionStateController
import br.familia.e.youtube.YouTubeSignalDoc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeSessionTest {

    private val hUid = "uid_host_h"
    private val eUid = "uid_guest_e"
    private val validVideoId = "dQw4w9WgXcQ"
    private val validUrl = "https://www.youtube.com/watch?v=$validVideoId"

    private fun makeAuthRequest(
        reqId: String = "yt_req_1",
        seq: Long = 1L,
        nowMs: Long = 1_000_000L,
        expiresAtMs: Long = nowMs + YouTubeProtocol.AUTH_TIMEOUT_MS,
        videoId: String = validVideoId
    ) = YouTubeSignalDoc(
        type = YouTubeProtocol.TYPE_YOUTUBE_SYNC,
        status = YouTubeProtocol.STATUS_WAITING_AUTH,
        fromUid = hUid,
        toUid = eUid,
        originUid = hUid,
        requestId = reqId,
        sessionId = null,
        actionSeq = seq,
        videoId = videoId,
        videoUrl = YouTubeProtocol.buildOfficialWatchUrl(videoId),
        videoTitle = "Video Teste",
        promptText = YouTubeProtocol.AUTH_PROMPT_TEXT,
        positionSec = 0.0,
        playbackRate = 1.0,
        preferredQuality = YouTubeProtocol.PREFERRED_QUALITY,
        hReady = false,
        eReady = false,
        hPlaying = false,
        ePlaying = false,
        expiresAtMs = expiresAtMs,
        refTimeMs = nowMs
    )

    @Test
    fun acceptFlowOpensPlayerAndWritesAuthorizedWithMonotonicSeq() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        val showEffects = ctrl.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)

        assertTrue(showEffects.any { it is YouTubeEffect.ShowAuthPrompt })
        assertEquals(YouTubePhase.WAITING_AUTH, ctrl.uiState.phase)
        assertEquals(YouTubeProtocol.AUTH_PROMPT_TEXT, ctrl.uiState.promptText)
        assertEquals(30, ctrl.uiState.authSecondsLeft)

        val acceptEffects = ctrl.respondToAuth(accept = true, myUid = eUid, nowMs = now + 2_000L)
        val write = acceptEffects.filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        val open = acceptEffects.filterIsInstance<YouTubeEffect.OpenPlayer>().single()

        assertEquals(YouTubeProtocol.STATUS_AUTHORIZED, write.status)
        assertEquals(hUid, write.fromUid)
        assertEquals(eUid, write.toUid)
        assertEquals(eUid, write.originUid)
        assertTrue(write.actionSeq > 1L)
        assertNotNull(write.sessionId)
        assertNull(write.expiresAtMs)
        assertEquals(YouTubeProtocol.PREFERRED_QUALITY, open.preferredQuality)
        assertEquals(validVideoId, open.videoId)
        assertTrue(YouTubeProtocol.validatePayload(write).isSuccess)
    }

    @Test
    fun rejectFlowDismissesPromptAndNeverOpensPlayer() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)

        val effects = ctrl.respondToAuth(accept = false, myUid = eUid, nowMs = now + 1_500L)
        assertTrue(effects.any { it is YouTubeEffect.DismissAuthPrompt })
        assertFalse(effects.any { it is YouTubeEffect.OpenPlayer })

        val write = effects.filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        assertEquals(YouTubeProtocol.STATUS_REJECTED, write.status)
        assertEquals(eUid, write.originUid)
        assertTrue(write.actionSeq > 1L)
        assertNull(write.expiresAtMs)
        assertEquals(YouTubePhase.REJECTED, ctrl.uiState.phase)
    }

    @Test
    fun authExpiresAt30SecondsAndNeverAccepts() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)

        val stillWaiting = ctrl.onAuthTick(eUid, now + 29_500L)
        assertTrue(stillWaiting.isEmpty())
        assertEquals(YouTubePhase.WAITING_AUTH, ctrl.uiState.phase)
        assertEquals(1, ctrl.uiState.authSecondsLeft)

        val expired = ctrl.onAuthTick(eUid, now + 30_000L)
        assertTrue(expired.any { it is YouTubeEffect.DismissAuthPrompt })
        assertFalse(expired.any { it is YouTubeEffect.OpenPlayer })

        val write = expired.filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        assertEquals(YouTubeProtocol.STATUS_EXPIRED, write.status)
        assertEquals("auth_timeout", write.errorCode)
        assertEquals(YouTubeProtocol.AUTH_EXPIRED_MESSAGE, write.errorMessage)
        assertNull(write.expiresAtMs)
        assertEquals(YouTubePhase.EXPIRED, ctrl.uiState.phase)

        // Aceite tardio após expiração é ignorado
        assertTrue(ctrl.respondToAuth(true, eUid, now + 31_000L).isEmpty())
    }

    @Test
    fun alreadyExpiredIncomingRequestIsIgnored() {
        val ctrl = YouTubeSessionStateController()
        val now = 2_000_000L
        val effects = ctrl.onIncomingSignal(
            makeAuthRequest(nowMs = now - 40_000L, expiresAtMs = now - 10_000L),
            eUid,
            now
        )
        assertTrue(effects.isEmpty())
        assertEquals(YouTubePhase.IDLE, ctrl.uiState.phase)
    }

    @Test
    fun offlineDuringAuthExpiresLocallyWithoutWritingOrAccepting() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)
        ctrl.onConnectionStateChanged(online = false)

        val expired = ctrl.onAuthTick(eUid, now + 30_000L)
        assertTrue(expired.any { it is YouTubeEffect.DismissAuthPrompt })
        assertFalse(expired.any { it is YouTubeEffect.WriteSignal })
        assertFalse(expired.any { it is YouTubeEffect.OpenPlayer })
        assertEquals(YouTubePhase.EXPIRED, ctrl.uiState.phase)
    }

    @Test
    fun connectionLossAndRecoveryMarksSyncingWithoutClosingPlayer() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)
        ctrl.respondToAuth(true, eUid, now + 1_000L)
        ctrl.onLocalPlayerReady(eUid, "hd1080", now + 2_000L)
        ctrl.onLocalPlay(eUid, 12.0, now + 3_000L)
        assertEquals(YouTubePhase.PLAYING, ctrl.uiState.phase)

        val offEffects = ctrl.onConnectionStateChanged(online = false)
        assertFalse(offEffects.any { it is YouTubeEffect.ClosePlayer })
        assertEquals(YouTubePhase.SYNCING, ctrl.uiState.phase)
        assertNotNull(ctrl.uiState.connectionWarning)
        assertNull(ctrl.buildHeartbeatSignalIfPlaying(eUid, now + 8_000L))

        ctrl.onConnectionStateChanged(online = true)
        assertEquals(YouTubePhase.PLAYING, ctrl.uiState.phase)
        assertNull(ctrl.uiState.connectionWarning)
        assertNotNull(ctrl.buildHeartbeatSignalIfPlaying(eUid, now + 9_000L))
    }

    @Test
    fun playPauseSeekSyncAndDriftCompensationWorkBidirectionally() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)
        val accept = ctrl.respondToAuth(true, eUid, now + 1_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        val sesId = accept.sessionId!!

        // H envia play em t=10s; E recebe 3s depois -> expectedPos = 13s
        val playFromH = accept.copy(
            status = YouTubeProtocol.STATUS_PLAYING,
            originUid = hUid,
            actionSeq = accept.actionSeq + 1L,
            positionSec = 10.0,
            playbackRate = 1.0,
            hReady = true,
            hPlaying = true,
            ePlaying = true,
            refTimeMs = now + 2_000L
        )
        val playEffects = ctrl.onIncomingSignal(playFromH, eUid, now + 5_000L)
        val cmd = playEffects.filterIsInstance<YouTubeEffect.ApplyRemoteCommand>().single().command
        assertEquals(YouTubeRemoteCommandKind.PLAY, cmd.kind)
        assertEquals(13.0, cmd.positionSec, 0.01)
        assertEquals(5.0, YouTubeProtocol.DRIFT_THRESHOLD_SEC, 0.001)
        assertFalse(YouTubeProtocol.shouldSeekForDrift(10.0, cmd.positionSec))
        assertTrue(YouTubeProtocol.shouldSeekForDrift(7.5, cmd.positionSec))

        // Seek local em E envia status "syncing" (H v2 nunca dispara novo PLAY em seek)
        val seekWrite = ctrl.onLocalSeek(eUid, 45.5, now + 6_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        assertEquals(YouTubeProtocol.STATUS_SYNCING, seekWrite.status)
        assertTrue(seekWrite.ePlaying)
        assertEquals(45.5, seekWrite.positionSec, 0.01)
        assertEquals(sesId, seekWrite.sessionId)
        assertTrue(seekWrite.actionSeq > playFromH.actionSeq)

        // Pausa local em E
        val pauseWrite = ctrl.onLocalPause(eUid, 46.0, now + 7_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        assertEquals(YouTubeProtocol.STATUS_PAUSED, pauseWrite.status)
        assertFalse(pauseWrite.hPlaying)
        assertFalse(pauseWrite.ePlaying)

        // Seek enquanto pausado envia status "syncing" com ePlaying = false
        val pausedSeek = ctrl.onLocalSeek(eUid, 90.0, now + 8_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        assertEquals(YouTubeProtocol.STATUS_SYNCING, pausedSeek.status)
        assertFalse(pausedSeek.ePlaying)
        assertEquals(90.0, pausedSeek.positionSec, 0.01)
    }

    @Test
    fun bidirectionalEndFromHAndFromE() {
        // Caso 1: encerrado por H
        val ctrl1 = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl1.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)
        val accept = ctrl1.respondToAuth(true, eUid, now + 1_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        val endFromH = accept.copy(
            status = YouTubeProtocol.STATUS_ENDED,
            originUid = hUid,
            actionSeq = accept.actionSeq + 1L
        )
        val hEffects = ctrl1.onIncomingSignal(endFromH, eUid, now + 2_000L)
        assertTrue(hEffects.any { it is YouTubeEffect.ClosePlayer })
        assertTrue(
            hEffects.filterIsInstance<YouTubeEffect.ApplyRemoteCommand>()
                .any { it.command.kind == YouTubeRemoteCommandKind.STOP }
        )
        assertEquals(YouTubePhase.ENDED, ctrl1.uiState.phase)

        // Caso 2: encerrado por E
        val ctrl2 = YouTubeSessionStateController()
        ctrl2.onIncomingSignal(makeAuthRequest(reqId = "yt_req_2", nowMs = now), eUid, now)
        ctrl2.respondToAuth(true, eUid, now + 1_000L)
        val eEffects = ctrl2.endSessionLocally(eUid, now + 2_000L)
        assertTrue(eEffects.any { it is YouTubeEffect.ClosePlayer })
        val seqEnd = eEffects.filterIsInstance<YouTubeEffect.WriteSequentialEnd>().single()
        assertEquals(YouTubeProtocol.STATUS_ENDING, seqEnd.endingPayload.status)
        assertEquals(YouTubeProtocol.STATUS_ENDED, seqEnd.endedPayload.status)
        assertTrue(seqEnd.endedPayload.actionSeq > seqEnd.endingPayload.actionSeq)
        assertEquals(YouTubePhase.IDLE, ctrl2.uiState.phase)
    }

    @Test
    fun unpairDuringActiveSessionCleansUpImmediately() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)
        ctrl.respondToAuth(true, eUid, now + 1_000L)
        assertTrue(ctrl.uiState.isPlayerVisible)

        val unpairEffects = ctrl.resetForUnpair()
        assertTrue(unpairEffects.any { it is YouTubeEffect.ClosePlayer })
        assertEquals(YouTubePhase.IDLE, ctrl.uiState.phase)
        assertNull(ctrl.uiState.requestId)
        assertNull(ctrl.uiState.sessionId)
        assertFalse(ctrl.uiState.isPlayerVisible)
    }

    @Test
    fun selfDuplicateAndStaleSignalsAreIgnored() {
        val base = makeAuthRequest(reqId = "yt_req_10", seq = 5L)

        // Eco próprio
        assertEquals(
            YouTubeEvalAction.IGNORE_SELF,
            YouTubeProtocol.evaluateIncomingSignal(
                signal = base.copy(originUid = eUid),
                myUid = eUid,
                activeRequestId = "yt_req_10",
                activeSessionId = "yt_ses_10",
                lastAppliedSeq = 4L,
                lastAppliedKey = null
            ).action
        )

        // Duplicado exato
        val key = YouTubeProtocol.buildDedupeKey(base.copy(status = YouTubeProtocol.STATUS_PLAYING))
        assertEquals(
            YouTubeEvalAction.IGNORE_DUPLICATE,
            YouTubeProtocol.evaluateIncomingSignal(
                signal = base.copy(status = YouTubeProtocol.STATUS_PLAYING),
                myUid = eUid,
                activeRequestId = "yt_req_10",
                activeSessionId = "yt_ses_10",
                lastAppliedSeq = 5L,
                lastAppliedKey = key
            ).action
        )

        // requestId antigo
        assertEquals(
            YouTubeEvalAction.IGNORE_STALE_ID,
            YouTubeProtocol.evaluateIncomingSignal(
                signal = base.copy(requestId = "yt_req_old", status = YouTubeProtocol.STATUS_PLAYING),
                myUid = eUid,
                activeRequestId = "yt_req_10",
                activeSessionId = "yt_ses_10",
                lastAppliedSeq = 5L,
                lastAppliedKey = null
            ).action
        )

        // actionSeq regressivo dentro do mesmo requestId
        assertEquals(
            YouTubeEvalAction.IGNORE_DUPLICATE,
            YouTubeProtocol.evaluateIncomingSignal(
                signal = base.copy(actionSeq = 3L, status = YouTubeProtocol.STATUS_PAUSED),
                myUid = eUid,
                activeRequestId = "yt_req_10",
                activeSessionId = null,
                lastAppliedSeq = 5L,
                lastAppliedKey = null
            ).action
        )
    }

    @Test
    fun qualityFormattingAndIFrameErrorMappingMatchHContract() {
        assertEquals("1080p HD", YouTubeProtocol.formatQualityLabel("hd1080"))
        assertEquals("720p HD", YouTubeProtocol.formatQualityLabel("hd720"))
        assertEquals("Qualidade automática (até 1080p)", YouTubeProtocol.formatQualityLabel("auto"))

        assertEquals("invalid_video_id", YouTubeProtocol.mapIFrameError(2).first)
        assertEquals("html5_error", YouTubeProtocol.mapIFrameError(5).first)
        assertEquals("video_not_found", YouTubeProtocol.mapIFrameError(100).first)
        assertEquals("embed_restricted", YouTubeProtocol.mapIFrameError(101).first)
        assertEquals("embed_restricted", YouTubeProtocol.mapIFrameError(150).first)
        assertEquals("yt_err_999", YouTubeProtocol.mapIFrameError(999).first)
    }

    @Test
    fun coexistenceFlagsDoNotAlterPlaybackOrAuthRules() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.updateCoexistenceFlags(callActive = true, screenShareActive = true)
        assertTrue(ctrl.uiState.isCallActive)
        assertTrue(ctrl.uiState.isScreenShareActive)

        ctrl.onIncomingSignal(makeAuthRequest(nowMs = now), eUid, now)
        assertTrue(ctrl.uiState.isCallActive)
        assertTrue(ctrl.uiState.isScreenShareActive)
        assertEquals(YouTubePhase.WAITING_AUTH, ctrl.uiState.phase)
    }

    @Test
    fun payloadValidationRejectsSchemaViolations() {
        val valid = makeAuthRequest()
        assertTrue(YouTubeProtocol.validatePayload(valid).isSuccess)
        assertTrue(YouTubeProtocol.validatePayload(valid.copy(type = "other")).isFailure)
        assertTrue(YouTubeProtocol.validatePayload(valid.copy(status = "bogus")).isFailure)
        assertTrue(YouTubeProtocol.validatePayload(valid.copy(fromUid = valid.toUid)).isFailure)
        assertTrue(YouTubeProtocol.validatePayload(valid.copy(videoId = "bad")).isFailure)
        assertTrue(YouTubeProtocol.validatePayload(valid.copy(playbackRate = 3.0)).isFailure)
        assertTrue(YouTubeProtocol.validatePayload(valid.copy(positionSec = -1.0)).isFailure)
        assertTrue(YouTubeProtocol.validatePayload(valid.copy(actionSeq = -1L)).isFailure)
        assertTrue(YouTubeProtocol.validatePayload(valid.copy(videoUrl = validUrl)).isSuccess)
    }

    @Test
    fun mergeTransactionPreservesReadinessFlagsBothOrders() {
        val base = makeAuthRequest(reqId = "yt_req_h", seq = 2L).copy(
            status = YouTubeProtocol.STATUS_PREPARING,
            sessionId = "yt_ses_h"
        )

        // Caso 1: E fica pronto primeiro, H envia update atrasado com eReady = false
        val eReadyDoc = base.copy(originUid = eUid, actionSeq = 3L, hReady = false, eReady = true)
        val hLatePreparing = base.copy(originUid = hUid, actionSeq = 3L, hReady = true, eReady = false)
        val merged1 = YouTubeProtocol.mergeTransactionSignal(eReadyDoc, hLatePreparing)
        assertFalse(merged1.suppressedOverwrite)
        assertTrue(merged1.merged.hReady)
        assertTrue(merged1.merged.eReady)
        assertEquals(4L, merged1.effectiveSeq)

        // Caso 2: H fica pronto primeiro, E envia update atrasado com hReady = false
        val hReadyDoc = base.copy(originUid = hUid, actionSeq = 5L, hReady = true, eReady = false)
        val eLatePreparing = base.copy(originUid = eUid, actionSeq = 4L, hReady = false, eReady = true)
        val merged2 = YouTubeProtocol.mergeTransactionSignal(hReadyDoc, eLatePreparing)
        assertTrue(merged2.merged.hReady)
        assertTrue(merged2.merged.eReady)
        assertEquals(6L, merged2.effectiveSeq)

        // Caso 3: Novo requestId reinicia flags de prontidão
        val newReq = base.copy(
            requestId = "yt_req_new",
            status = YouTubeProtocol.STATUS_WAITING_AUTH,
            sessionId = null,
            hReady = false,
            eReady = false,
            actionSeq = 1L
        )
        val mergedNew = YouTubeProtocol.mergeTransactionSignal(merged1.merged, newReq)
        assertFalse(mergedNew.merged.hReady)
        assertFalse(mergedNew.merged.eReady)
        assertNull(mergedNew.merged.sessionId)
        assertEquals(5L, mergedNew.effectiveSeq)
    }

    @Test
    fun mergeTransactionBlocksLateEndingOverEnded() {
        val endedDoc = makeAuthRequest(reqId = "yt_req_end", seq = 10L).copy(
            status = YouTubeProtocol.STATUS_ENDED,
            sessionId = "yt_ses_end",
            hPlaying = false,
            ePlaying = false
        )
        val lateEnding = endedDoc.copy(
            status = YouTubeProtocol.STATUS_ENDING,
            originUid = eUid,
            actionSeq = 9L
        )
        val res = YouTubeProtocol.mergeTransactionSignal(endedDoc, lateEnding)
        assertTrue(res.suppressedOverwrite)
        assertEquals("ignored_ended_overwrite", res.reason)
        assertEquals(YouTubeProtocol.STATUS_ENDED, res.merged.status)
        assertEquals(10L, res.effectiveSeq)
    }

    @Test
    fun onTransactionCommittedSyncsEffectiveSeqAndReadinessFlags() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(reqId = "yt_req_seq", nowMs = now), eUid, now)
        val accept = ctrl.respondToAuth(true, eUid, now + 1_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload

        // Transação elevou actionSeq para 25 e trouxe hReady = true em paralelo
        val txResult = MergedYouTubeSignalResult(
            effectiveSeq = 25L,
            merged = accept.copy(
                status = YouTubeProtocol.STATUS_PREPARING,
                actionSeq = 25L,
                hReady = true,
                eReady = false
            ),
            suppressedOverwrite = false,
            reason = "applied"
        )
        ctrl.onTransactionCommitted(txResult)
        assertTrue(ctrl.uiState.hReady)

        val readyWrite = ctrl.onLocalPlayerReady(eUid, "hd1080", now + 2_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        assertEquals(26L, readyWrite.actionSeq)
        assertTrue(readyWrite.hReady)
        assertTrue(readyWrite.eReady)
    }

    @Test
    fun handshakeCompensatesPositionWhenPeerAlreadyPlaying() {
        val startPos = YouTubeProtocol.resolveHandshakeStartPositionSec(
            existingPositionSec = 10.0,
            existingRefTimeMs = 1_000L,
            existingPlaybackRate = 1.0,
            peerAlreadyPlaying = true,
            nowMs = 4_500L
        )
        assertEquals(13.5, startPos, 0.01)

        val pausedPos = YouTubeProtocol.resolveHandshakeStartPositionSec(
            existingPositionSec = 10.0,
            existingRefTimeMs = 1_000L,
            existingPlaybackRate = 1.0,
            peerAlreadyPlaying = false,
            nowMs = 4_500L
        )
        assertEquals(10.0, pausedPos, 0.01)

        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(reqId = "yt_req_comp", nowMs = now), eUid, now)
        val accept = ctrl.respondToAuth(true, eUid, now + 1_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload

        // H já inicia tocando em t=20s antes do WebView de E terminar onReady
        ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_PLAYING,
                originUid = hUid,
                actionSeq = accept.actionSeq + 1L,
                positionSec = 20.0,
                hReady = true,
                hPlaying = true,
                ePlaying = false,
                refTimeMs = now + 2_000L
            ),
            eUid,
            now + 2_000L
        )

        // E termina onReady 3s depois -> deve compensar para ~23s
        val readyEffects = ctrl.onLocalPlayerReady(eUid, "hd1080", now + 5_000L)
        val readyWrite = readyEffects.filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        val cmd = readyEffects.filterIsInstance<YouTubeEffect.ApplyRemoteCommand>().single().command
        assertEquals(23.0, readyWrite.positionSec, 0.05)
        assertEquals(23.0, cmd.positionSec, 0.05)
        assertEquals(YouTubeRemoteCommandKind.PLAY, cmd.kind)
    }

    @Test
    fun heartbeatUsesSyncingAndNeverReplaysOrSwallowsPause() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(reqId = "yt_req_hb", nowMs = now), eUid, now)
        val accept = ctrl.respondToAuth(true, eUid, now + 1_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        ctrl.onLocalPlayerReady(eUid, "hd1080", now + 2_000L)
        ctrl.onLocalPlay(eUid, 30.0, now + 3_000L)

        // Heartbeat local sai como "syncing"
        val hb = ctrl.buildHeartbeatSignalIfPlaying(eUid, now + 8_000L)
        assertNotNull(hb)
        assertEquals(YouTubeProtocol.STATUS_SYNCING, hb!!.status)
        assertTrue(hb.ePlaying)

        // Heartbeat "playing" remoto enquanto já toca sem drift NÃO gera comando PLAY
        val dupPlay = ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_PLAYING,
                originUid = hUid,
                actionSeq = 10L,
                positionSec = 30.5,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 8_000L
            ),
            eUid,
            now + 8_000L
        )
        assertTrue(dupPlay.isEmpty())

        // Heartbeat "syncing" com drift > 5.0s gera apenas SEEK
        val driftSync = ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_SYNCING,
                originUid = hUid,
                actionSeq = 11L,
                positionSec = 40.0,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 9_000L
            ),
            eUid,
            now + 9_000L
        )
        val seekCmd = driftSync.filterIsInstance<YouTubeEffect.ApplyRemoteCommand>().single().command
        assertEquals(YouTubeRemoteCommandKind.SEEK, seekCmd.kind)
        assertEquals(YouTubePhase.PLAYING, ctrl.uiState.phase)

        // Usuário pausa localmente
        ctrl.onLocalPause(eUid, 40.0, now + 10_000L)
        assertEquals(YouTubePhase.PAUSED, ctrl.uiState.phase)

        // Heartbeat "syncing" do par não reativa reprodução pausada localmente
        val syncWhilePaused = ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_SYNCING,
                originUid = hUid,
                actionSeq = 12L,
                positionSec = 40.5,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 10_500L
            ),
            eUid,
            now + 10_500L
        )
        assertTrue(syncWhilePaused.isEmpty())
        assertEquals(YouTubePhase.PAUSED, ctrl.uiState.phase)
        assertFalse(ctrl.uiState.isPlaying)

        // PLAY atrasado dentro da janela de graça de 2s é ignorado
        val stalePlay = ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_PLAYING,
                originUid = hUid,
                actionSeq = 13L,
                positionSec = 41.0,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 9_500L
            ),
            eUid,
            now + 11_000L
        )
        assertTrue(stalePlay.isEmpty())
        assertEquals(YouTubePhase.PAUSED, ctrl.uiState.phase)

        // PLAY explícito mais novo após a janela de graça retoma reprodução
        val freshPlay = ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_PLAYING,
                originUid = hUid,
                actionSeq = 14L,
                positionSec = 41.0,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 13_000L
            ),
            eUid,
            now + 13_000L
        )
        val resumeCmd = freshPlay.filterIsInstance<YouTubeEffect.ApplyRemoteCommand>().single().command
        assertEquals(YouTubeRemoteCommandKind.PLAY, resumeCmd.kind)
        assertEquals(YouTubePhase.PLAYING, ctrl.uiState.phase)
        assertTrue(ctrl.uiState.isPlaying)
    }

    @Test
    fun driftToleranceSeekPingPongAndPlaylistSwitch() {
        val ctrl = YouTubeSessionStateController()
        val now = 2_000_000L
        ctrl.onIncomingSignal(
            makeAuthRequest(
                reqId = "yt_req_sync_5s",
                nowMs = now
            ).copy(
                videoUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLTEST12345"
            ),
            eUid,
            now
        )
        val accept = ctrl.respondToAuth(true, eUid, now + 1_000L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        ctrl.onLocalPlayerReady(eUid, "hd1080", now + 2_000L)
        ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_PLAYING,
                originUid = hUid,
                actionSeq = 10L,
                positionSec = 60.0,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 3_000L
            ),
            eUid,
            now + 3_000L
        )
        // Drift de 4.5s não dispara SEEK (tolerância unificada = 5.0s)
        assertEquals(5.0, YouTubeProtocol.DRIFT_THRESHOLD_SEC, 0.001)
        val smallDrift = ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_SYNCING,
                originUid = hUid,
                actionSeq = 11L,
                positionSec = 64.5,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 4_000L
            ),
            eUid,
            now + 4_000L
        )
        assertTrue(smallDrift.filterIsInstance<YouTubeEffect.ApplyRemoteCommand>().isEmpty())

        // Seek local para 120s suprime heartbeat atrasado (67s) evitando ping-pong
        ctrl.onLocalSeek(eUid, 120.0, now + 5_000L)
        val staleAfterSeek = ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_SYNCING,
                originUid = hUid,
                actionSeq = 12L,
                positionSec = 67.0,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 4_900L
            ),
            eUid,
            now + 5_300L
        )
        assertTrue(staleAfterSeek.filterIsInstance<YouTubeEffect.ApplyRemoteCommand>().isEmpty())
        assertEquals(120.0, ctrl.uiState.positionSec, 0.01)

        // Troca de faixa na playlist enviada pelo H dispara SwitchTrack com o videoId exato
        val newTrackId = "abcDEF12345"
        val trackSwitchEffects = ctrl.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_SYNCING,
                originUid = hUid,
                actionSeq = 13L,
                videoId = newTrackId,
                videoUrl = "https://www.youtube.com/watch?v=$newTrackId&list=PLTEST12345",
                positionSec = 0.0,
                hReady = true,
                hPlaying = true,
                refTimeMs = now + 10_000L
            ),
            eUid,
            now + 10_000L
        )
        val switchFx = trackSwitchEffects.filterIsInstance<YouTubeEffect.SwitchTrack>().single()
        assertEquals(newTrackId, switchFx.videoId)
        assertEquals(0.0, switchFx.positionSec, 0.01)
        assertTrue(switchFx.shouldPlay)
        assertEquals(newTrackId, ctrl.uiState.videoId)
        assertTrue(ctrl.uiState.isPlaying)

        // E tentando trocar de faixa localmente não altera o estado nem envia sinal para o H
        val localAttemptEffects = ctrl.onLocalVideoChanged(eUid, "zzzYYY99999", "Fake Track", now + 11_000L)
        assertTrue(localAttemptEffects.isEmpty())
        assertEquals(newTrackId, ctrl.uiState.videoId)
    }

    @Test
    fun embedHtmlUsesSingleVideoIdWithoutPlaylistQueueOnE() {
        val html = br.familia.e.youtube.YouTubeEmbedConfig.buildOfficialIframeHtml(
            videoId = validVideoId,
            preferredQuality = "hd1080",
            packageName = "br.familia.e",
            listId = "PLTEST12345",
            listIndexZeroBased = 0
        )
        assertTrue(html.contains("videoId: '$validVideoId'"))
        assertFalse(html.contains("listType = 'playlist'"))
        assertFalse(html.contains("player.nextVideo()"))
    }

    @Test
    fun preparingTimeoutHandlesBothLocalLoadFailureAndWaitingForH() {
        // Caso 1: E ainda não carregou WebView em 15s -> api_load_failed
        val ctrl1 = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl1.onIncomingSignal(makeAuthRequest(reqId = "yt_req_t1", nowMs = now), eUid, now)
        ctrl1.respondToAuth(true, eUid, now + 1_000L)
        assertTrue(ctrl1.onPreparingTimeout(eUid, now + 10_000L).isEmpty())
        val eff1 = ctrl1.onPreparingTimeout(eUid, now + 16_000L)
        val w1 = eff1.filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        assertEquals(YouTubeProtocol.STATUS_ERROR, w1.status)
        assertEquals("api_load_failed", w1.errorCode)

        // Caso 2: E já está pronto (eReady = true), mas H não responde em 15s -> preparing_timeout
        val ctrl2 = YouTubeSessionStateController()
        ctrl2.onIncomingSignal(makeAuthRequest(reqId = "yt_req_t2", nowMs = now), eUid, now)
        ctrl2.respondToAuth(true, eUid, now + 1_000L)
        ctrl2.onLocalPlayerReady(eUid, "hd1080", now + 2_000L)
        val eff2 = ctrl2.onPreparingTimeout(eUid, now + 16_000L)
        val w2 = eff2.filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        assertEquals(YouTubeProtocol.STATUS_ERROR, w2.status)
        assertEquals("preparing_timeout", w2.errorCode)
        assertEquals(YouTubePhase.ERROR, ctrl2.uiState.phase)
    }

    @Test
    fun dismissErrorResetsOverlayUnavailableStateToIdle() {
        val ctrl = YouTubeSessionStateController()
        val now = 1_000_000L
        ctrl.onIncomingSignal(makeAuthRequest(reqId = "yt_req_ov", nowMs = now), eUid, now)
        ctrl.respondToAuth(true, eUid, now + 1_000L)
        ctrl.onLocalPlayerError(eUid, "overlay_unavailable", "Permissão ausente.", now + 2_000L)
        assertFalse(ctrl.uiState.isPlayerVisible)
        assertEquals(YouTubePhase.ERROR, ctrl.uiState.phase)
        assertEquals("overlay_unavailable", ctrl.uiState.errorCode)
        ctrl.dismissError()
        assertEquals(YouTubePhase.IDLE, ctrl.uiState.phase)
        assertNull(ctrl.uiState.errorCode)
    }

    @Test
    fun iframeErrorMappingSeparates152And153From101And150() {
        val err101 = YouTubeProtocol.mapIFrameError(101)
        val err150 = YouTubeProtocol.mapIFrameError(150)
        val err152 = YouTubeProtocol.mapIFrameError(152)
        val err153 = YouTubeProtocol.mapIFrameError(153)

        assertEquals(YouTubeProtocol.ERROR_CODE_EMBED_RESTRICTED, err101.first)
        assertEquals(YouTubeProtocol.ERROR_CODE_EMBED_RESTRICTED, err150.first)
        assertEquals(YouTubeProtocol.ERROR_CODE_EMBED_UNAVAILABLE_152, err152.first)
        assertEquals(YouTubeProtocol.ERROR_CODE_EMBED_REFERRER_153, err153.first)
        assertTrue(err152.second.contains("152"))
        assertTrue(err153.second.contains("153"))
        assertFalse(err152.second.contains("proprietário"))
        assertFalse(err153.second.contains("proprietário"))
    }

    @Test
    fun handledRequestHistoryIsBoundedToPreventUnboundedGrowth() {
        val ctrl = YouTubeSessionStateController()
        val baseTime = 1_000_000L
        // Processa 70 solicitações recusadas (limite interno = 64)
        for (i in 1..70) {
            val req = makeAuthRequest(reqId = "yt_req_bound_$i", seq = i.toLong(), nowMs = baseTime + i * 100L)
            ctrl.onIncomingSignal(req, eUid, baseTime + i * 100L)
            ctrl.respondToAuth(false, eUid, baseTime + i * 100L + 10L)
        }
        // A mais recente ainda deve ser ignorada como já tratada
        val recentDup = ctrl.onIncomingSignal(
            makeAuthRequest(reqId = "yt_req_bound_70", seq = 70L, nowMs = baseTime + 8_000L),
            eUid,
            baseTime + 8_000L
        )
        assertTrue(recentDup.isEmpty())

        // A mais antiga (expulsa do limite de 64) pode ser avaliada novamente se ainda válida
        val oldestEvicted = ctrl.onIncomingSignal(
            makeAuthRequest(reqId = "yt_req_bound_1", seq = 71L, nowMs = baseTime + 8_100L),
            eUid,
            baseTime + 8_100L
        )
        assertTrue(oldestEvicted.any { it is YouTubeEffect.ShowAuthPrompt })
    }


    @Test
    fun embedConfigIdentifiesAppOriginAndRefererWithoutSpoofingYouTube() {
        val origin = YouTubeEmbedConfig.buildPlayerOrigin("br.familia.e")
        val referer = YouTubeEmbedConfig.buildPlayerReferer("br.familia.e")
        val pageUrl = YouTubeEmbedConfig.buildPlayerPageUrl("br.familia.e")
        val headers = YouTubeEmbedConfig.buildLoadHeaders("br.familia.e")
        val interceptHeaders = YouTubeEmbedConfig.buildInterceptResponseHeaders()

        assertEquals("https://br.familia.e", origin)
        assertEquals("https://br.familia.e/", referer)
        assertEquals("https://br.familia.e/youtube-player.html", pageUrl)
        assertEquals("https://br.familia.e/", headers["Referer"])
        assertEquals("strict-origin-when-cross-origin", headers["Referrer-Policy"])
        assertEquals("strict-origin-when-cross-origin", interceptHeaders["Referrer-Policy"])

        // Rejeita origens proibidas / spoofing e volta para o host seguro do app
        assertEquals("br.familia.e", YouTubeEmbedConfig.resolveAppHost("www.youtube.com"))
        assertEquals("br.familia.e", YouTubeEmbedConfig.resolveAppHost("about:blank"))
        assertEquals("br.familia.e", YouTubeEmbedConfig.resolveAppHost("localhost"))
        assertEquals("br.familia.e", YouTubeEmbedConfig.resolveAppHost(""))
    }

    @Test
    fun embedHtmlAndUrlSetReferrerPolicyOriginAndKeepNativePipDisabled() {
        val embedUrl = YouTubeEmbedConfig.buildOfficialEmbedUrl(validVideoId, "br.familia.e")
        assertTrue(embedUrl.startsWith("https://www.youtube.com/embed/$validVideoId?"))
        assertTrue(embedUrl.contains("enablejsapi=1"))
        assertTrue(embedUrl.contains("playsinline=1"))
        assertTrue(embedUrl.contains("fs=0"))
        assertTrue(embedUrl.contains("origin=https%3A%2F%2Fbr.familia.e"))
        assertTrue(embedUrl.contains("widget_referrer=https%3A%2F%2Fbr.familia.e%2F"))
        assertFalse(embedUrl.contains("origin=https%3A%2F%2Fwww.youtube.com"))

        val html = YouTubeEmbedConfig.buildOfficialIframeHtml(validVideoId, "hd1080", "br.familia.e")
        assertTrue(html.contains("<meta name=\"referrer\" content=\"strict-origin-when-cross-origin\" />"))
        assertTrue(html.contains("<div id=\"player\" data-youtube-pip-disabled=\"true\"></div>"))
        assertFalse(html.contains("document.createElement('iframe')"))
        assertTrue(html.contains("new YT.Player('player'"))
        assertTrue(html.contains("videoId: '$validVideoId'"))
        assertTrue(html.contains("origin: playerOrigin"))
        assertTrue(html.contains("widget_referrer: playerReferer"))
        assertTrue(html.contains("var playerOrigin = 'https://br.familia.e'"))
        assertTrue(html.contains("var playerReferer = 'https://br.familia.e/'"))
        assertTrue(html.contains("iframe.setAttribute('referrerpolicy', 'strict-origin-when-cross-origin')"))
        assertTrue(html.contains("iframe.setAttribute('allow', 'autoplay; encrypted-media')"))
        assertTrue(html.contains("iframe.removeAttribute('allowfullscreen')"))
        assertTrue(html.contains("emitDiag('boot')"))
        assertTrue(html.contains("emitDiag('player_created')"))
        assertTrue(html.contains("emitDiag('player_ready')"))
        assertFalse(html.contains("picture-in-picture"))
        assertFalse(html.contains("origin: 'https://www.youtube.com'"))
    }

    @Test
    fun navigationAllowlistRestrictsMainFrameToPlayerPageAndAllowsYouTubeSubframes() {
        assertTrue(
            YouTubeEmbedConfig.isAllowedNavigation(
                scheme = "https",
                host = "br.familia.e",
                path = "/youtube-player.html",
                isForMainFrame = true,
                packageName = "br.familia.e"
            )
        )
        assertFalse(
            YouTubeEmbedConfig.isAllowedNavigation(
                scheme = "https",
                host = "www.youtube.com",
                path = "/watch",
                isForMainFrame = true,
                packageName = "br.familia.e"
            )
        )
        assertFalse(
            YouTubeEmbedConfig.isAllowedNavigation(
                scheme = "file",
                host = "",
                path = "/data/local/tmp/x.html",
                isForMainFrame = true,
                packageName = "br.familia.e"
            )
        )
        assertTrue(
            YouTubeEmbedConfig.isAllowedNavigation(
                scheme = "https",
                host = "www.youtube.com",
                path = "/embed/dQw4w9WgXcQ",
                isForMainFrame = false,
                packageName = "br.familia.e"
            )
        )
        assertTrue(
            YouTubeEmbedConfig.isAllowedNavigation(
                scheme = "https",
                host = "consent.youtube.com",
                path = "/m",
                isForMainFrame = false,
                packageName = "br.familia.e"
            )
        )
        assertFalse(
            YouTubeEmbedConfig.isAllowedNavigation(
                scheme = "https",
                host = "evil.example.com",
                path = "/",
                isForMainFrame = false,
                packageName = "br.familia.e"
            )
        )
    }

    @Test
    fun errorSourceDistinguishesLocalERemoteHAuthAndTimeout() {
        val now = 1_000_000L

        // 1. Erro local do WebView em E -> LOCAL_E
        val ctrlLocal = YouTubeSessionStateController()
        ctrlLocal.onIncomingSignal(makeAuthRequest(reqId = "yt_req_src_e", nowMs = now), eUid, now)
        ctrlLocal.respondToAuth(true, eUid, now + 500L)
        ctrlLocal.onLocalPlayerError(eUid, YouTubeProtocol.ERROR_CODE_EMBED_REFERRER_153, "Referer inválido", now + 1_000L)
        assertEquals(YouTubeErrorSource.LOCAL_E, ctrlLocal.uiState.errorSource)

        // 2. Erro remoto enviado por H -> REMOTE_H
        val ctrlRemote = YouTubeSessionStateController()
        ctrlRemote.onIncomingSignal(makeAuthRequest(reqId = "yt_req_src_h", nowMs = now), eUid, now)
        val accept = ctrlRemote.respondToAuth(true, eUid, now + 500L)
            .filterIsInstance<YouTubeEffect.WriteSignal>().single().payload
        ctrlRemote.onIncomingSignal(
            accept.copy(
                status = YouTubeProtocol.STATUS_ERROR,
                originUid = hUid,
                actionSeq = 10L,
                errorCode = YouTubeProtocol.ERROR_CODE_EMBED_UNAVAILABLE_152,
                errorMessage = "Falha 152 em H"
            ),
            eUid,
            now + 1_200L
        )
        assertEquals(YouTubeErrorSource.REMOTE_H, ctrlRemote.uiState.errorSource)

        // 3. Falha de autorização -> AUTH
        assertEquals(
            YouTubeErrorSource.AUTH,
            YouTubeProtocol.classifyErrorSource("auth_unavailable", hUid, eUid, YouTubePhase.ERROR)
        )
        val ctrlReject = YouTubeSessionStateController()
        ctrlReject.onIncomingSignal(makeAuthRequest(reqId = "yt_req_src_rej", nowMs = now), eUid, now)
        ctrlReject.respondToAuth(false, eUid, now + 500L)
        assertEquals(YouTubeErrorSource.AUTH, ctrlReject.uiState.errorSource)

        // 4. Timeout de autorização e preparação -> TIMEOUT
        val ctrlAuthTo = YouTubeSessionStateController()
        ctrlAuthTo.onIncomingSignal(makeAuthRequest(reqId = "yt_req_src_ato", nowMs = now), eUid, now)
        ctrlAuthTo.onAuthTick(eUid, now + YouTubeProtocol.AUTH_TIMEOUT_MS + 100L)
        assertEquals(YouTubeErrorSource.TIMEOUT, ctrlAuthTo.uiState.errorSource)

        val ctrlPrepLocalTo = YouTubeSessionStateController()
        ctrlPrepLocalTo.onIncomingSignal(makeAuthRequest(reqId = "yt_req_src_pto1", nowMs = now), eUid, now)
        ctrlPrepLocalTo.respondToAuth(true, eUid, now + 500L)
        ctrlPrepLocalTo.onPreparingTimeout(eUid, now + 16_000L)
        assertEquals(YouTubeProtocol.ERROR_CODE_API_LOAD_FAILED, ctrlPrepLocalTo.uiState.errorCode)
        assertEquals(YouTubeErrorSource.TIMEOUT, ctrlPrepLocalTo.uiState.errorSource)

        val ctrlPrepRemoteTo = YouTubeSessionStateController()
        ctrlPrepRemoteTo.onIncomingSignal(makeAuthRequest(reqId = "yt_req_src_pto2", nowMs = now), eUid, now)
        ctrlPrepRemoteTo.respondToAuth(true, eUid, now + 500L)
        ctrlPrepRemoteTo.onLocalPlayerReady(eUid, "hd1080", now + 1_000L)
        ctrlPrepRemoteTo.onPreparingTimeout(eUid, now + 16_000L)
        assertEquals(YouTubeProtocol.ERROR_CODE_PREPARING_TIMEOUT, ctrlPrepRemoteTo.uiState.errorCode)
        assertEquals(YouTubeErrorSource.TIMEOUT, ctrlPrepRemoteTo.uiState.errorSource)
    }

    @Test
    fun diagnosticHelpersSanitizeUrlsAndFormatRefererConsoleAndHttpLogs() {
        assertEquals(
            "https://www.youtube.com/embed/$validVideoId",
            YouTubeEmbedConfig.sanitizeDiagnosticUrl("https://www.youtube.com/embed/$validVideoId?token=secret#frag")
        )
        assertEquals(
            "https://br.familia.e/",
            YouTubeEmbedConfig.extractRefererHeader(mapOf("referer" to "https://br.familia.e/"))
        )
        assertNull(YouTubeEmbedConfig.extractRefererHeader(mapOf("Accept" to "text/html")))
        assertTrue(YouTubeEmbedConfig.shouldLogRequestReferer("www.youtube.com", "/iframe_api"))
        assertTrue(YouTubeEmbedConfig.shouldLogRequestReferer("www.youtube.com", "/embed/$validVideoId"))
        assertFalse(YouTubeEmbedConfig.shouldLogRequestReferer("example.com", "/other"))

        val httpLog = YouTubeEmbedConfig.formatHttpErrorDiagnostic(
            rawUrl = "https://www.youtube.com/embed/$validVideoId?secret=1",
            statusCode = 403,
            reasonPhrase = "Forbidden",
            isForMainFrame = false,
            referer = "https://br.familia.e/"
        )
        assertTrue(httpLog.contains("status=403"))
        assertTrue(httpLog.contains("referer=https://br.familia.e/"))
        assertFalse(httpLog.contains("secret=1"))

        val consoleLog = YouTubeEmbedConfig.formatConsoleDiagnostic(
            level = "ERROR",
            sourceId = "https://br.familia.e/youtube-player.html?foo=bar",
            lineNumber = 42,
            message = "Player error test"
        )
        assertTrue(consoleLog.contains("level=ERROR"))
        assertTrue(consoleLog.contains("br.familia.e/youtube-player.html:42"))
        assertFalse(consoleLog.contains("foo=bar"))

        val iframeErrLog = YouTubeEmbedConfig.formatIframeErrorDiagnostic(
            rawCode = 153,
            mappedCode = YouTubeProtocol.ERROR_CODE_EMBED_REFERRER_153,
            docReferrer = "",
            iframeReferrerPolicy = "strict-origin-when-cross-origin",
            userAgent = "Mozilla/5.0 (Linux; Android 14; wv)"
        )
        assertTrue(iframeErrLog.contains("rawCode=153"))
        assertTrue(iframeErrLog.contains("docReferrer=<ausente>"))
        assertTrue(iframeErrLog.contains("wv"))
    }
}
