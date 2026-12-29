package br.familia.e.youtube

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordenador de ciclo de vida da funcionalidade YouTube sincronizado no Projeto E.
 *
 * Mantém HeSessionCoordinator enxuto e isola listener Firestore, timeout de 30s,
 * timeout de preparação (15s), heartbeat de 5s (`syncing`), escritas sequenciais
 * `ending` -> `ended`, retroalimentação de `effectiveSeq`, overlays e limpeza.
 */
class YouTubeSessionManager(
    private val appContext: Context,
    private val canPresentOverlayNow: () -> Boolean,
    private val isAppInForeground: () -> Boolean,
    private val isCallActive: () -> Boolean,
    private val isScreenShareActive: () -> Boolean,
    private val isMessagePopupActive: () -> Boolean,
    private val postNotification: (title: String, body: String) -> Unit,
    private val cancelNotification: () -> Unit,
    private val onListenerError: () -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val repo = YouTubeFirestoreRepository()
    private val stateController = YouTubeSessionStateController()
    private val authOverlay = YouTubeAuthOverlay(appContext)
    private val playerOverlay = YouTubePlayerOverlay(appContext)

    private val _uiState = MutableStateFlow(YouTubeUiState())
    val uiState: StateFlow<YouTubeUiState> = _uiState.asStateFlow()

    private var listener: ListenerRegistration? = null
    private var activeRoomCode: String? = null
    private var activeUserUid: String? = null
    private var authTickRunning = false
    private var heartbeatRunning = false
    private var readyTimeoutPending = false

    private val authTickRunnable = object : Runnable {
        override fun run() {
            if (!authTickRunning) return
            val effects = stateController.onAuthTick(activeUserUid)
            applyEffects(effects)
            if (stateController.uiState.phase == YouTubePhase.WAITING_AUTH) {
                authOverlay.updateCountdown(stateController.uiState.authSecondsLeft)
                mainHandler.postDelayed(this, AUTH_TICK_INTERVAL_MS)
            } else {
                authTickRunning = false
            }
        }
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!heartbeatRunning) return
            val roomCode = activeRoomCode
            val myUid = activeUserUid
            if (!roomCode.isNullOrBlank() && !myUid.isNullOrBlank()) {
                val hb = stateController.buildHeartbeatSignalIfPlaying(myUid)
                if (hb != null) {
                    writeSignalAndSync(roomCode, hb)
                }
            }
            if (stateController.uiState.phase == YouTubePhase.PLAYING) {
                mainHandler.postDelayed(this, YouTubeProtocol.SYNC_INTERVAL_MS)
            } else {
                heartbeatRunning = false
            }
        }
    }

    private val readyTimeoutRunnable = Runnable {
        if (!readyTimeoutPending) return@Runnable
        readyTimeoutPending = false
        val myUid = activeUserUid ?: return@Runnable
        val effects = stateController.onPreparingTimeout(myUid)
        if (effects.isNotEmpty()) {
            applyEffects(effects)
            val st = stateController.uiState
            Log.w(
                TAG,
                "YouTube preparing timeout | source=${st.errorSource?.name} code=${st.errorCode} msg=${st.errorMessage}"
            )
        }
    }

    fun attachListener(roomCode: String, myUid: String) {
        detachListener()
        activeRoomCode = roomCode
        activeUserUid = myUid
        listener = repo.subscribeYouTubeSignal(
            roomCode = roomCode,
            onSignal = { signal ->
                mainHandler.post {
                    stateController.updateCoexistenceFlags(
                        callActive = isCallActive(),
                        screenShareActive = isScreenShareActive()
                    )
                    val effects = stateController.onIncomingSignal(signal, myUid)
                    applyEffects(effects)
                }
            },
            onError = { err ->
                Log.w(TAG, "YouTube listener error: ${err.message}")
                onListenerError()
            }
        )
    }

    fun detachListener() {
        listener?.remove()
        listener = null
    }

    fun isListenerAttached(): Boolean = listener != null

    fun onForegroundChanged(inForeground: Boolean) {
        mainHandler.post {
            val st = stateController.uiState
            if (st.phase == YouTubePhase.WAITING_AUTH && st.isAuthPromptVisible) {
                if (inForeground) {
                    authOverlay.dismiss()
                } else {
                    presentAuthSurfaceIfPossible(st)
                }
            }
            syncCoexistenceUi()
        }
    }

    fun onDeviceLockStateChanged(action: String? = null) {
        mainHandler.post {
            val st = stateController.uiState
            if (action == android.content.Intent.ACTION_SCREEN_OFF) {
                // Fecha o overlay flutuante enquanto a tela estiver apagada/bloqueada
                authOverlay.dismiss()
                return@post
            }
            if (st.phase == YouTubePhase.WAITING_AUTH && st.isAuthPromptVisible && !isAppInForeground()) {
                if (canPresentOverlayNow()) {
                    presentAuthSurfaceIfPossible(st)
                } else {
                    authOverlay.dismiss()
                }
            }
            syncCoexistenceUi()
        }
    }

    fun onCoexistenceStateChanged() {
        mainHandler.post {
            syncCoexistenceUi()
            val st = stateController.uiState
            if (st.phase == YouTubePhase.WAITING_AUTH && st.isAuthPromptVisible && !isAppInForeground()) {
                if (isMessagePopupActive()) {
                    // Cede espaço ao pop-up MATCH_PARENT de mensagem para não deixar botões inacessíveis
                    authOverlay.dismiss()
                } else if (!authOverlay.isShowing()) {
                    presentAuthSurfaceIfPossible(st)
                }
            }
        }
    }

    fun onNetworkLost() {
        mainHandler.post {
            val effects = stateController.onConnectionStateChanged(online = false)
            applyEffects(effects)
            stopHeartbeat()
        }
    }

    fun onNetworkRestored() {
        mainHandler.post {
            val effects = stateController.onConnectionStateChanged(online = true)
            applyEffects(effects)
            if (stateController.uiState.phase == YouTubePhase.PLAYING) {
                startHeartbeat()
            }
        }
    }

    fun respondToAuth(accept: Boolean) {
        val myUid = activeUserUid ?: return
        mainHandler.post {
            val effects = stateController.respondToAuth(accept, myUid)
            applyEffects(effects)
        }
    }

    fun endSessionByUser() {
        mainHandler.post {
            val effects = stateController.endSessionLocally(activeUserUid)
            applyEffects(effects)
        }
    }

    fun dismissError() {
        mainHandler.post {
            stateController.dismissError()
            _uiState.value = stateController.uiState
        }
    }

    fun stopAndDetachForUnpair() {
        detachListener()
        stopAllTimers()
        mainHandler.post {
            val effects = stateController.resetForUnpair()
            applyEffects(effects)
        }
        activeRoomCode = null
        activeUserUid = null
    }

    fun clearRemoteDocument(roomCode: String, onComplete: (() -> Unit)? = null) {
        repo.clearYouTubeSignal(roomCode, onComplete)
    }

    private fun writeSignalAndSync(
        roomCode: String,
        payload: YouTubeSignalDoc,
        onComplete: ((Result<MergedYouTubeSignalResult>) -> Unit)? = null
    ) {
        repo.writeYouTubeSignal(roomCode, payload) { res ->
            mainHandler.post {
                res.onSuccess { merged ->
                    stateController.onTransactionCommitted(merged)
                    val st = stateController.uiState
                    _uiState.value = st
                    updatePlayerUiStatus(st)
                }
                onComplete?.invoke(res)
            }
        }
    }

    private fun applyEffects(effects: List<YouTubeEffect>) {
        val roomCode = activeRoomCode
        for (effect in effects) {
            when (effect) {
                is YouTubeEffect.ShowAuthPrompt -> {
                    startAuthTick()
                    if (!isAppInForeground()) {
                        presentAuthSurfaceIfPossible(effect.state)
                    }
                }
                YouTubeEffect.DismissAuthPrompt -> {
                    stopAuthTick()
                    authOverlay.dismiss()
                }
                is YouTubeEffect.OpenPlayer -> {
                    openPlayerOverlay(effect)
                }
                YouTubeEffect.ClosePlayer -> {
                    cancelReadyTimeout()
                    stopHeartbeat()
                    playerOverlay.dismiss()
                }
                is YouTubeEffect.SwitchTrack -> {
                    playerOverlay.switchTrack(effect.videoId, effect.positionSec, effect.shouldPlay)
                }
                is YouTubeEffect.ApplyRemoteCommand -> {
                    playerOverlay.applyRemoteCommand(effect.command)
                }
                is YouTubeEffect.WriteSignal -> {
                    if (!roomCode.isNullOrBlank()) {
                        writeSignalAndSync(roomCode, effect.payload)
                    }
                }
                is YouTubeEffect.WriteSequentialEnd -> {
                    if (!roomCode.isNullOrBlank()) {
                        writeSignalAndSync(roomCode, effect.endingPayload) {
                            writeSignalAndSync(roomCode, effect.endedPayload)
                        }
                    }
                }
                is YouTubeEffect.PostAuthNotification -> {
                    if (!isAppInForeground()) {
                        val body = effect.videoTitle?.takeIf { it.isNotBlank() }
                            ?: "Toque para responder (expira em 30s)."
                        postNotification(effect.promptText, body)
                    }
                }
                YouTubeEffect.CancelAuthNotification -> {
                    cancelNotification()
                }
            }
        }

        val st = stateController.uiState
        _uiState.value = st
        updatePlayerUiStatus(st)

        if (st.phase == YouTubePhase.PLAYING) {
            cancelReadyTimeout()
            startHeartbeat()
        } else {
            stopHeartbeat()
            if (st.phase == YouTubePhase.PAUSED ||
                st.phase == YouTubePhase.ERROR ||
                st.phase == YouTubePhase.ENDED ||
                st.phase == YouTubePhase.IDLE
            ) {
                cancelReadyTimeout()
            } else if (st.phase == YouTubePhase.PREPARING || st.phase == YouTubePhase.AUTHORIZED) {
                if (!readyTimeoutPending && st.isPlayerVisible) {
                    startReadyTimeout()
                }
            }
        }
    }

    private fun presentAuthSurfaceIfPossible(state: YouTubeUiState) {
        if (isMessagePopupActive()) {
            return
        }
        if (!canPresentOverlayNow()) {
            return
        }
        val reqId = state.requestId ?: return
        authOverlay.show(
            requestId = reqId,
            promptText = state.promptText,
            videoTitle = state.videoTitle,
            secondsLeft = state.authSecondsLeft,
            onAccept = { respondToAuth(accept = true) },
            onReject = { respondToAuth(accept = false) },
            onShowFailed = {
                val body = state.videoTitle?.takeIf { it.isNotBlank() }
                    ?: "Abra o app para responder (expira em 30s)."
                postNotification(state.promptText, body)
            }
        )
    }

    private fun openPlayerOverlay(effect: YouTubeEffect.OpenPlayer) {
        startReadyTimeout()
        val listener = object : YouTubePlayerOverlay.Listener {
            override fun onPlayerReady(quality: String?) {
                val myUid = activeUserUid ?: return
                val effects = stateController.onLocalPlayerReady(myUid, quality)
                applyEffects(effects)
            }

            override fun onLocalPlay(positionSec: Double) {
                val myUid = activeUserUid ?: return
                val effects = stateController.onLocalPlay(myUid, positionSec)
                applyEffects(effects)
            }

            override fun onLocalPause(positionSec: Double) {
                val myUid = activeUserUid ?: return
                val effects = stateController.onLocalPause(myUid, positionSec)
                applyEffects(effects)
            }

            override fun onLocalSeek(positionSec: Double) {
                val myUid = activeUserUid ?: return
                val effects = stateController.onLocalSeek(myUid, positionSec)
                applyEffects(effects)
            }

            override fun onLocalVideoChanged(videoId: String, title: String?) {
                val myUid = activeUserUid ?: return
                val effects = stateController.onLocalVideoChanged(myUid, videoId, title)
                applyEffects(effects)
            }

            override fun onLocalProgress(positionSec: Double) {
                stateController.onLocalProgress(positionSec)
                _uiState.value = stateController.uiState
            }

            override fun onLocalQuality(quality: String?) {
                stateController.onLocalQuality(quality)
                val st = stateController.uiState
                _uiState.value = st
                updatePlayerUiStatus(st)
            }

            override fun onPlayerError(code: String, message: String) {
                cancelReadyTimeout()
                val myUid = activeUserUid ?: return
                val effects = stateController.onLocalPlayerError(myUid, code, message)
                applyEffects(effects)
                val st = stateController.uiState
                Log.w(
                    TAG,
                    "YouTube error | source=${st.errorSource?.name} code=$code msg=$message"
                )
            }

            override fun onCloseRequested() {
                endSessionByUser()
            }
        }

        playerOverlay.show(
            sessionId = effect.sessionId,
            videoId = effect.videoId,
            videoTitle = effect.videoTitle,
            preferredQuality = effect.preferredQuality,
            videoUrl = effect.videoUrl,
            listener = listener,
            onShowFailed = {
                cancelReadyTimeout()
                val myUid = activeUserUid ?: return@show
                val effects = stateController.onLocalPlayerError(
                    myUid = myUid,
                    code = "overlay_unavailable",
                    message = "Permissão de sobreposição indisponível para abrir o display do YouTube."
                )
                applyEffects(effects)
            }
        )
        syncCoexistenceUi()
    }

    private fun syncCoexistenceUi() {
        val callActive = isCallActive()
        val screenActive = isScreenShareActive()
        stateController.updateCoexistenceFlags(callActive, screenActive)
        _uiState.value = stateController.uiState
        playerOverlay.updateCoexistenceWarning(callActive, screenActive)
    }

    private fun updatePlayerUiStatus(state: YouTubeUiState) {
        if (!playerOverlay.isShowing()) return
        val statusLabel = when (state.phase) {
            YouTubePhase.AUTHORIZED, YouTubePhase.PREPARING -> "Preparando reprodução"
            YouTubePhase.PLAYING -> "Reproduzindo"
            YouTubePhase.PAUSED -> "Pausado"
            YouTubePhase.SYNCING -> "Sincronizando"
            YouTubePhase.ERROR -> "Erro"
            else -> ""
        }
        val qualityLabel = YouTubeProtocol.formatQualityLabel(state.actualQuality)
        playerOverlay.updateStatus(statusLabel, qualityLabel)
        if (!state.errorMessage.isNullOrBlank()) {
            val formatted = YouTubeProtocol.formatErrorMessageWithSource(
                source = state.errorSource,
                message = state.errorMessage
            )
            playerOverlay.showError(formatted)
        }
    }

    private fun startAuthTick() {
        if (authTickRunning) return
        authTickRunning = true
        mainHandler.post(authTickRunnable)
    }

    private fun stopAuthTick() {
        authTickRunning = false
        mainHandler.removeCallbacks(authTickRunnable)
    }

    private fun startHeartbeat() {
        if (heartbeatRunning) return
        heartbeatRunning = true
        mainHandler.postDelayed(heartbeatRunnable, YouTubeProtocol.SYNC_INTERVAL_MS)
    }

    private fun stopHeartbeat() {
        heartbeatRunning = false
        mainHandler.removeCallbacks(heartbeatRunnable)
    }

    private fun startReadyTimeout() {
        cancelReadyTimeout()
        readyTimeoutPending = true
        mainHandler.postDelayed(readyTimeoutRunnable, YouTubeProtocol.READY_TIMEOUT_MS)
    }

    private fun cancelReadyTimeout() {
        readyTimeoutPending = false
        mainHandler.removeCallbacks(readyTimeoutRunnable)
    }

    private fun stopAllTimers() {
        stopAuthTick()
        stopHeartbeat()
        cancelReadyTimeout()
    }

    companion object {
        private const val TAG = "HeYouTubeManager"
        private const val AUTH_TICK_INTERVAL_MS = 500L
    }
}
