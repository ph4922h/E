package br.familia.e

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import br.familia.e.data.CallSignalAction
import br.familia.e.data.CallSignalFilter
import br.familia.e.data.DeviceStateStore
import br.familia.e.data.HeProtocol
import br.familia.e.data.PeerConnPhase
import br.familia.e.data.RoomRepository
import br.familia.e.data.RoomState
import br.familia.e.data.SignalDoc
import br.familia.e.service.CallForegroundService
import br.familia.e.service.HeConnectionService
import br.familia.e.service.ScreenCaptureForegroundService
import br.familia.e.service.TelemetryWakeReceiver
import br.familia.e.telemetry.DeviceLockStateReader
import br.familia.e.telemetry.NetworkReconnectTracker
import br.familia.e.telemetry.NetworkTransition
import br.familia.e.telemetry.TelemetryReporter
import br.familia.e.ui.FloatingConsentOverlay
import br.familia.e.ui.FloatingVideoOverlay
import br.familia.e.ui.FloatingVideoStateController
import br.familia.e.ui.HeartFireworkSimulation
import br.familia.e.webrtc.HeWebRtcManager
import br.familia.e.youtube.YouTubeSessionManager
import br.familia.e.youtube.YouTubeUiState
import br.familia.e.webrtc.WebRtcConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.webrtc.EglBase
import org.webrtc.MediaStreamTrack
import org.webrtc.VideoTrack

data class SessionUiState(
    val isPaired: Boolean = false,
    val roomCode: String = "",
    val hostUid: String = "",
    val hostName: String = "H",
    val incomingMessage: SignalDoc? = null,
    val incomingScreenRequest: SignalDoc? = null,
    val activeCallType: String? = null,
    val activeCallTwoWay: Boolean = false,
    val callPhase: PeerConnPhase = PeerConnPhase.IDLE,
    val screenActive: Boolean = false,
    val screenPhase: PeerConnPhase = PeerConnPhase.IDLE,
    val remoteVideoTrack: VideoTrack? = null,
    val torchEnabled: Boolean = false,
    val cameraFacing: String = "back",
    val statusNotice: String? = null,
    val unpairEventSeq: Long = 0L,
    val screenLaunchRequestSeq: Long = 0L,
    val messagePopupInOverlay: Boolean = false
)

/**
 * Coordenador central de sessão H <-> E (escopo de processo).
 * Mantém listeners do Firestore, WebRTC nativo, ForegroundServices e telemetria
 * sincronizados independentemente da tela atual (Onboarding, Permissões ou LockedScreen).
 */
object HeSessionCoordinator {
    private const val TAG = "HeCoordinator"
    private const val INCOMING_CHANNEL_ID = "he_incoming_request_channel"
    private const val INCOMING_NOTIF_ID = 4201
    private const val YOUTUBE_AUTH_CHANNEL_ID = "he_youtube_auth_channel"
    private const val YOUTUBE_AUTH_NOTIF_ID = 4202

    private val _uiState = MutableStateFlow(SessionUiState())
    val uiState: StateFlow<SessionUiState> = _uiState.asStateFlow()

    val youTubeState: StateFlow<YouTubeUiState>
        get() = if (initialized) youTubeManager.uiState else _youTubeFallback.asStateFlow()

    @Volatile
    private var appInForeground: Boolean = false

    @Volatile
    private var initialized = false
    private lateinit var appContext: Context
    private lateinit var store: DeviceStateStore
    private lateinit var roomRepository: RoomRepository
    private lateinit var webRtcManager: HeWebRtcManager
    private lateinit var telemetryReporter: TelemetryReporter
    private lateinit var floatingOverlay: FloatingConsentOverlay
    private lateinit var floatingVideoOverlay: FloatingVideoOverlay
    private val videoOverlayState = FloatingVideoStateController()
    private lateinit var youTubeManager: YouTubeSessionManager
    private val _youTubeFallback = MutableStateFlow(YouTubeUiState())

    private const val REATTACH_DELAY_MS = 5_000L
    private const val NETWORK_REFRESH_THROTTLE_MS = 5_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeRoomCode: String? = null
    private var activeUserUid: String? = null
    private var roomListener: ListenerRegistration? = null
    private var messageListener: ListenerRegistration? = null
    private var callListener: ListenerRegistration? = null
    private var screenListener: ListenerRegistration? = null
    private var listenerReattachScheduled = false
    private val networkTracker = NetworkReconnectTracker(throttleMs = NETWORK_REFRESH_THROTTLE_MS)

    private val callSignalFilter = CallSignalFilter()
    private var activeCallSignal: SignalDoc? = null
    @Volatile
    private var activeCallSessionId: Long = 0L
    private var activeScreenSignal: SignalDoc? = null
    private var pendingScreenRequestSignal: SignalDoc? = null

    private var activeConfirmingMessageKey: String? = null
    private var ackedMessageKey: String? = null
    private var messageFinishFallbackRunnable: Runnable? = null
    private var activeLoadingMessageId: String? = null

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (initialized) return
        appContext = context.applicationContext
        store = DeviceStateStore(appContext)
        roomRepository = RoomRepository()
        webRtcManager = HeWebRtcManager(appContext, roomRepository)
        telemetryReporter = TelemetryReporter(appContext, roomRepository).also { reporter ->
            reporter.onLockStateRefreshed = { lockState ->
                if (activeRoomCode != null && activeUserUid != null && lockState.isKnown) {
                    webRtcManager.sendDeviceLockState(lockState)
                }
            }
        }
        floatingOverlay = FloatingConsentOverlay(appContext)
        floatingVideoOverlay = FloatingVideoOverlay(appContext)
        youTubeManager = YouTubeSessionManager(
            appContext = appContext,
            canPresentOverlayNow = { canPresentFloatingOverlayNow() },
            isAppInForeground = { appInForeground },
            isCallActive = { _uiState.value.activeCallType != null },
            isScreenShareActive = { _uiState.value.screenActive },
            isMessagePopupActive = {
                _uiState.value.incomingMessage != null || floatingOverlay.isShowingMessage()
            },
            postNotification = { title, body -> postYouTubeAuthNotification(title, body) },
            cancelNotification = { cancelYouTubeAuthNotification() },
            onListenerError = { scheduleSilentReattach() }
        )
        ensureIncomingChannel()
        initialized = true
    }

    fun getEglBaseContext(context: Context): EglBase.Context {
        ensureInitialized(context)
        return webRtcManager.getEglBaseContext()
    }

    fun isAppInForeground(): Boolean = appInForeground

    fun setAppForeground(inForeground: Boolean) {
        appInForeground = inForeground
        videoOverlayState.onForegroundChanged(inForeground)
        if (!initialized) return
        youTubeManager.onForegroundChanged(inForeground)
        if (inForeground) {
            floatingVideoOverlay.dismiss()
            floatingOverlay.dismiss(onlyIfNotAnimating = true)
            if (!floatingOverlay.isAnimating()) {
                _uiState.update { it.copy(messagePopupInOverlay = false) }
            }
            cancelIncomingNotification()
            if (activeRoomCode != null && activeUserUid != null) {
                telemetryReporter.onDeviceLockStateChanged()
            }
        } else {
            val msg = _uiState.value.incomingMessage
            val text = msg?.messageText
            if (msg != null && !text.isNullOrBlank() && activeConfirmingMessageKey == null) {
                val key = messageKey(msg)
                if (ackedMessageKey != key) {
                    if (canPresentFloatingOverlayNow()) {
                        showMessageInOverlay(msg, text)
                    } else {
                        val sender = _uiState.value.hostName.ifBlank { "H" }
                        postIncomingNotification("Mensagem de $sender", text.take(100))
                    }
                }
            }
            syncCustomVideoOverlay()
        }
    }

    private fun syncCustomVideoOverlay() {
        if (!initialized) return
        val state = _uiState.value
        val signal = activeCallSignal
        val sessionId = activeCallSessionId
        val track = state.remoteVideoTrack
        val isTrackLive = track != null && runCatching {
            track.state() != MediaStreamTrack.State.ENDED
        }.getOrDefault(false)
        val hasActiveSignal = signal != null &&
            signal.status != HeProtocol.SIGNAL_STATUS_ENDED &&
            signal.status != HeProtocol.SIGNAL_STATUS_REJECTED &&
            signal.status != HeProtocol.SIGNAL_STATUS_IDLE
        val isVideoCallActive = state.activeCallType == HeProtocol.TYPE_VIDEO_CALL &&
            hasActiveSignal &&
            webRtcManager.hasActiveVideoCall()

        videoOverlayState.updateCallState(
            sessionId = sessionId,
            hasActiveSession = isVideoCallActive,
            isVideoCall = state.activeCallType == HeProtocol.TYPE_VIDEO_CALL,
            hasRemoteVideoTrack = isTrackLive,
            phase = state.callPhase
        )

        if (!isVideoCallActive || !isTrackLive || track == null ||
            !videoOverlayState.shouldShowOverlay() || !canPresentFloatingOverlayNow()
        ) {
            floatingVideoOverlay.dismiss()
            return
        }
        floatingVideoOverlay.show(
            sessionId = sessionId,
            videoTrack = track,
            eglBaseContext = webRtcManager.getEglBaseContext(),
            onUserClosed = { closedSessionId ->
                // Regra obrigatória: fechar pelo duplo toque no X NÃO encerra o WebRTC
                // e impede reabertura automática até o usuário entrar no E e sair novamente.
                if (closedSessionId == activeCallSessionId) {
                    videoOverlayState.onUserDismissedWithDoubleTap(closedSessionId)
                }
            }
        )
    }

    private fun canPresentFloatingOverlayNow(): Boolean {
        if (!Settings.canDrawOverlays(appContext)) return false
        return DeviceLockStateReader.canPresentOverlay(appContext)
    }

    /**
     * Ponto central chamado por HeConnectionService no início e em eventos
     * ACTION_SCREEN_ON, ACTION_SCREEN_OFF e ACTION_USER_PRESENT.
     * Não reativa sessões nem publica telemetria se o dispositivo estiver desvinculado.
     */
    fun onDeviceLockStateChanged(
        context: Context,
        action: String? = null,
        reason: String = "system_event"
    ) {
        ensureInitialized(context)
        if (activeRoomCode == null || activeUserUid == null) {
            return
        }
        val snapshot = telemetryReporter.onDeviceLockStateChanged(action)
        Log.d(TAG, "Lock state updated ($reason): status=${snapshot.status}")
        syncCustomVideoOverlay()
        youTubeManager.onDeviceLockStateChanged(action)
    }

    fun respondToYouTubeAuth(context: Context, accept: Boolean) {
        ensureInitialized(context)
        youTubeManager.respondToAuth(accept)
    }

    fun endYouTubeSession(context: Context) {
        ensureInitialized(context)
        youTubeManager.endSessionByUser()
    }

    fun dismissYouTubeError(context: Context) {
        ensureInitialized(context)
        youTubeManager.dismissError()
    }

    fun isYouTubeFullscreenExpanded(): Boolean =
        initialized && youTubeManager.isPlayerFullscreenExpanded()

    fun isYouTubeWithinFullscreenSettleWindow(): Boolean =
        initialized && youTubeManager.isPlayerWithinFullscreenSettleWindow()

    fun minimizeYouTubeIfExpanded() {
        if (initialized) {
            youTubeManager.minimizePlayerToPip()
        }
    }

    fun clearStatusNotice() {
        _uiState.update { it.copy(statusNotice = null) }
    }

    fun onPermissionsChanged() {
        if (!initialized) return
        if (activeRoomCode != null && HeConnectionService.isRunning) {
            HeConnectionService.start(appContext)
        }
        telemetryReporter.onPermissionsChanged()
        syncCustomVideoOverlay()
    }

    fun onWifiSsidChanged(context: Context, ssid: String?) {
        ensureInitialized(context)
        telemetryReporter.updateModernWifiSsid(ssid)
    }

    fun onHeartbeatAlarm(context: Context, onComplete: () -> Unit) {
        ensureInitialized(context)
        if (activeRoomCode == null || activeUserUid == null) {
            restoreSessionIfPaired(appContext, startService = false)
        }
        if (activeRoomCode == null || activeUserUid == null) {
            onComplete()
            return
        }
        telemetryReporter.onHeartbeatAlarm(onComplete)
    }

    @Synchronized
    fun restoreSessionIfPaired(context: Context, startService: Boolean = true) {
        ensureInitialized(context)
        runCatching {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext)
            }
        }
        val user = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull() ?: return
        val roomCode = store.getRoomId().trim()
        if (roomCode.isEmpty()) return
        startSession(appContext, roomCode, user, startConnectionService = startService)
    }

    @Synchronized
    fun onNetworkLost() {
        networkTracker.onNetworkLost()
        if (initialized) youTubeManager.onNetworkLost()
    }

    @Synchronized
    fun onNetworkCapabilitiesChanged(
        context: Context,
        hasInternet: Boolean,
        isValidated: Boolean
    ) {
        ensureInitialized(context)
        val transition = networkTracker.onNetworkCapabilities(
            hasInternet = hasInternet,
            isValidated = isValidated,
            nowMs = System.currentTimeMillis()
        )
        if (transition == NetworkTransition.NOT_READY || transition == NetworkTransition.THROTTLED) {
            return
        }

        runCatching {
            FirebaseFirestore.getInstance(HeProtocol.FIRESTORE_DATABASE_ID).enableNetwork()
        }

        val roomCode = activeRoomCode ?: store.getRoomId().trim().takeIf { it.isNotEmpty() }
        val user = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()
        if (roomCode != null && user != null) {
            if (transition == NetworkTransition.RECONNECTED ||
                roomListener == null || messageListener == null || callListener == null || screenListener == null ||
                !youTubeManager.isListenerAttached()
            ) {
                attachListeners(roomCode, user.uid)
            }
            telemetryReporter.onNetworkRestored()
            youTubeManager.onNetworkRestored()
        }
    }

    @Synchronized
    fun startSession(
        context: Context,
        roomCode: String,
        user: FirebaseUser,
        startConnectionService: Boolean = true
    ) {
        ensureInitialized(context)
        val normalized = roomRepository.normalizeRoomCode(roomCode)
        if (normalized.isBlank()) return

        if (startConnectionService) {
            HeConnectionService.start(appContext)
        }

        if (activeRoomCode == normalized && activeUserUid == user.uid && roomListener != null) {
            telemetryReporter.publishNow()
            return
        }

        detachListeners()
        activeRoomCode = normalized
        activeUserUid = user.uid

        _uiState.update {
            it.copy(
                isPaired = true,
                roomCode = normalized,
                hostUid = store.getHostUid(),
                hostName = store.getHostName(),
                statusNotice = null
            )
        }

        telemetryReporter.start(normalized, user.uid)
        attachListeners(normalized, user.uid)
    }

    private fun attachListeners(normalized: String, myUid: String) {
        detachListeners()
        listenerReattachScheduled = false

        // 1. Listener da sala (pareamento / desvinculação iniciada por H)
        roomListener = roomRepository.subscribeRoom(
            roomCode = normalized,
            onRoom = { room -> handleRoomUpdate(room, myUid) },
            onError = { err ->
                Log.w(TAG, "Room listener error: ${err.message}")
                scheduleSilentReattach()
            }
        )

        // 2. Listener de mensagens na tela (signals/message)
        messageListener = roomRepository.subscribeSignal(
            roomCode = normalized,
            channel = HeProtocol.SIGNAL_MESSAGE,
            onSignal = { signal -> handleMessageSignal(signal, myUid) },
            onError = { err ->
                Log.w(TAG, "Message listener error: ${err.message}")
                scheduleSilentReattach()
            }
        )

        // 3. Listener de microfone e câmera (signals/call)
        callListener = roomRepository.subscribeSignal(
            roomCode = normalized,
            channel = HeProtocol.SIGNAL_CALL,
            onSignal = { signal -> handleCallSignal(signal, myUid) },
            onError = { err ->
                Log.w(TAG, "Call listener error: ${err.message}")
                scheduleSilentReattach()
            }
        )

        // 4. Listener de transmissão de tela (signals/screen)
        screenListener = roomRepository.subscribeSignal(
            roomCode = normalized,
            channel = HeProtocol.SIGNAL_SCREEN,
            onSignal = { signal -> handleScreenSignal(signal, myUid) },
            onError = { err ->
                Log.w(TAG, "Screen listener error: ${err.message}")
                scheduleSilentReattach()
            }
        )

        // 5. Listener independente de YouTube sincronizado (signals/youtube)
        youTubeManager.attachListener(normalized, myUid)
    }

    private fun scheduleSilentReattach() {
        if (listenerReattachScheduled) return
        val roomCode = activeRoomCode ?: return
        val myUid = activeUserUid ?: return
        listenerReattachScheduled = true
        mainHandler.postDelayed({
            synchronized(this) {
                listenerReattachScheduled = false
                if (activeRoomCode == roomCode && activeUserUid == myUid) {
                    runCatching {
                        FirebaseFirestore.getInstance(HeProtocol.FIRESTORE_DATABASE_ID).enableNetwork()
                    }
                    attachListeners(roomCode, myUid)
                }
            }
        }, REATTACH_DELAY_MS)
    }

    @Synchronized
    fun stopAllAndDetach(context: Context) {
        ensureInitialized(context)
        stopCallInternal(notifyRemote = false)
        stopScreenInternal(notifyRemote = false)
        detachListeners()
        TelemetryWakeReceiver.cancelTaskRecoveryAlarm(appContext)
        telemetryReporter.stop()
        HeConnectionService.stop(appContext)
        youTubeManager.stopAndDetachForUnpair()
        videoOverlayState.reset()
        floatingVideoOverlay.dismiss()
        floatingOverlay.dismiss()
        clearMessageConfirmState()
        cancelIncomingNotification()
        callSignalFilter.reset()
        activeRoomCode = null
        activeUserUid = null
        _uiState.update {
            SessionUiState(unpairEventSeq = it.unpairEventSeq)
        }
    }

    fun unpairFromE(context: Context, user: FirebaseUser, onComplete: () -> Unit) {
        ensureInitialized(context)
        val roomCode = activeRoomCode ?: store.getRoomId()

        stopCallInternal(notifyRemote = false)
        stopScreenInternal(notifyRemote = false)
        detachListeners()
        TelemetryWakeReceiver.cancelTaskRecoveryAlarm(appContext)
        telemetryReporter.stop()
        HeConnectionService.stop(appContext)
        youTubeManager.stopAndDetachForUnpair()
        videoOverlayState.reset()
        floatingVideoOverlay.dismiss()
        floatingOverlay.dismiss()
        clearMessageConfirmState()
        cancelIncomingNotification()

        val finalizeLocal = {
            callSignalFilter.reset()
            store.clearPairing()
            activeRoomCode = null
            activeUserUid = null
            _uiState.update {
                SessionUiState(unpairEventSeq = it.unpairEventSeq)
            }
            onComplete()
        }

        if (roomCode.isNotBlank()) {
            roomRepository.unpairFromRoomCleanly(roomCode, user) {
                finalizeLocal()
            }
        } else {
            roomRepository.unpairProfile(true, user) {
                finalizeLocal()
            }
        }
    }

    private fun detachListeners() {
        roomListener?.remove()
        roomListener = null
        messageListener?.remove()
        messageListener = null
        callListener?.remove()
        callListener = null
        screenListener?.remove()
        screenListener = null
        if (initialized) youTubeManager.detachListener()
    }

    // =========================================================================
    // 1. Sala / Desvinculação remota
    // =========================================================================

    private fun handleRoomUpdate(room: RoomState?, myUid: String) {
        val isInvalidated = room == null ||
            room.guestUid == null ||
            room.guestUid != myUid ||
            room.status == HeProtocol.STATUS_WAITING

        if (isInvalidated) {
            Log.i(TAG, "Room invalidated/unpaired remotely; cleaning up media and returning to onboarding")
            stopCallInternal(notifyRemote = false)
            stopScreenInternal(notifyRemote = false)
            detachListeners()
            telemetryReporter.stop()
            HeConnectionService.stop(appContext)
            youTubeManager.stopAndDetachForUnpair()
            videoOverlayState.reset()
            floatingVideoOverlay.dismiss()
            floatingOverlay.dismiss()
            clearMessageConfirmState()
            cancelIncomingNotification()
            store.clearPairing()
            activeRoomCode = null
            activeUserUid = null
            _uiState.update {
                SessionUiState(
                    statusNotice = "O vínculo com H foi encerrado.",
                    unpairEventSeq = it.unpairEventSeq + 1L
                )
            }
            return
        }

        store.setHostUid(room.hostUid)
        store.setHostName(room.hostName)
        _uiState.update {
            it.copy(
                isPaired = true,
                hostUid = room.hostUid,
                hostName = room.hostName
            )
        }
    }

    // =========================================================================
    // 2. Mensagens na tela (signals/message)
    // =========================================================================

    fun messageKey(signal: SignalDoc): String {
        val id = signal.messageId
        if (!id.isNullOrBlank()) {
            return "id:$id"
        }
        val text = signal.messageText.orEmpty()
        return "${signal.fromUid}|${signal.toUid}|${text.length}|${text.hashCode()}"
    }

    private fun handleMessageSignal(signal: SignalDoc?, myUid: String) {
        val isRingingForMe = signal != null &&
            signal.type == HeProtocol.TYPE_SCREEN_MESSAGE &&
            signal.status == HeProtocol.SIGNAL_STATUS_RINGING &&
            signal.toUid == myUid

        val chunkCount = signal?.chunkCount
        val messageId = signal?.messageId
        val isChunked = isRingingForMe &&
            chunkCount != null && chunkCount > 1 &&
            !messageId.isNullOrBlank()

        if (isChunked && signal != null && messageId != null && chunkCount != null) {
            val key = messageKey(signal)
            if (activeConfirmingMessageKey == key || ackedMessageKey == key || activeLoadingMessageId == messageId) {
                return
            }
            val roomCode = activeRoomCode ?: return
            activeLoadingMessageId = messageId
            roomRepository.fetchMessageChunks(roomCode, messageId, chunkCount) { res ->
                if (activeLoadingMessageId == messageId) {
                    activeLoadingMessageId = null
                }
                res.onSuccess { assembledText ->
                    if (assembledText.isBlank()) return@onSuccess
                    val fullSignal = signal.copy(messageText = assembledText)
                    presentIncomingMessage(fullSignal, assembledText)
                }.onFailure { e ->
                    Log.e(TAG, "Failed assembling chunked message $messageId: ${e.message}")
                }
            }
            return
        }

        val text = signal?.messageText
        if (isRingingForMe && signal != null && !text.isNullOrBlank()) {
            activeLoadingMessageId = null
            presentIncomingMessage(signal, text)
        } else {
            activeLoadingMessageId = null
            // Se há uma animação de explosão em curso, ignora o eco ENDED até os 3500 ms acabarem
            if (activeConfirmingMessageKey != null) {
                return
            }
            ackedMessageKey = null
            _uiState.update {
                it.copy(
                    incomingMessage = null,
                    messagePopupInOverlay = false
                )
            }
            floatingOverlay.dismiss(onlyIfNotAnimating = true)
            cancelIncomingNotificationIfIdle()
        }
    }

    private fun presentIncomingMessage(signal: SignalDoc, text: String) {
        val key = messageKey(signal)
        if (activeConfirmingMessageKey == key || ackedMessageKey == key) {
            return
        }
        _uiState.update { it.copy(incomingMessage = signal) }
        if (initialized) mainHandler.post { youTubeManager.onCoexistenceStateChanged() }
        if (!appInForeground) {
            if (canPresentFloatingOverlayNow()) {
                showMessageInOverlay(signal, text)
            } else {
                val sender = _uiState.value.hostName.ifBlank { "H" }
                postIncomingNotification("Mensagem de $sender", text.take(100))
            }
        }
    }

    private fun showMessageInOverlay(signal: SignalDoc, text: String) {
        val key = messageKey(signal)
        _uiState.update { it.copy(messagePopupInOverlay = true) }
        floatingOverlay.showMessage(
            messageKey = key,
            messageText = text,
            onConfirmImmediate = {
                acknowledgeMessageImmediate(appContext, signal)
            },
            onAnimationComplete = {
                finishMessagePresentation(key)
            },
            onShowFailed = {
                _uiState.update { it.copy(messagePopupInOverlay = false) }
                val sender = _uiState.value.hostName.ifBlank { "H" }
                postIncomingNotification("Mensagem de $sender", text.take(100))
            }
        )
    }

    fun acknowledgeMessageImmediate(context: Context, signal: SignalDoc) {
        ensureInitialized(context)
        val key = messageKey(signal)
        // Bloqueia confirmações duplicadas por toques rápidos
        if (ackedMessageKey == key || activeConfirmingMessageKey == key) {
            return
        }
        ackedMessageKey = key
        activeConfirmingMessageKey = key
        cancelIncomingNotification()

        // Fallback de segurança caso a View seja destacada antes do término da animação (ex.: sair do app durante explosão)
        messageFinishFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        val fallback = Runnable { finishMessagePresentation(key) }
        messageFinishFallbackRunnable = fallback
        mainHandler.postDelayed(fallback, HeartFireworkSimulation.TOTAL_DURATION_MS + 600L)

        val roomCode = activeRoomCode ?: return
        val isChunked = signal.chunkCount != null && signal.chunkCount > 1 && !signal.messageId.isNullOrBlank()
        val ackSignal = if (isChunked) {
            // Não regrava texto gigante dentro do documento principal ao confirmar
            signal.copy(status = HeProtocol.SIGNAL_STATUS_ENDED, messageText = null)
        } else {
            signal.copy(status = HeProtocol.SIGNAL_STATUS_ENDED)
        }
        roomRepository.writeSignal(
            roomCode = roomCode,
            channel = HeProtocol.SIGNAL_MESSAGE,
            signal = ackSignal
        ) {
            if (isChunked && !signal.messageId.isNullOrBlank()) {
                roomRepository.deleteMessageChunks(roomCode, signal.messageId)
            }
        }
    }

    fun finishMessagePresentation(messageKey: String) {
        if (initialized) mainHandler.post { youTubeManager.onCoexistenceStateChanged() }
        if (activeConfirmingMessageKey != messageKey && ackedMessageKey != messageKey) {
            return
        }
        messageFinishFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        messageFinishFallbackRunnable = null
        activeConfirmingMessageKey = null
        val currentMsg = _uiState.value.incomingMessage
        val shouldClearCurrent = currentMsg == null || messageKey(currentMsg) == messageKey
        if (shouldClearCurrent) {
            _uiState.update {
                it.copy(
                    incomingMessage = null,
                    messagePopupInOverlay = false
                )
            }
        } else {
            _uiState.update { it.copy(messagePopupInOverlay = false) }
        }
        floatingOverlay.dismiss(onlyIfNotAnimating = false)
        cancelIncomingNotificationIfIdle()
    }

    private fun clearMessageConfirmState() {
        activeLoadingMessageId = null
        messageFinishFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        messageFinishFallbackRunnable = null
        activeConfirmingMessageKey = null
        ackedMessageKey = null
    }

    // =========================================================================
    // 3. Microfone e Câmera (signals/call)
    // =========================================================================

    private fun handleCallSignal(signal: SignalDoc?, myUid: String) {
        when (val action = callSignalFilter.evaluate(signal, myUid)) {
            CallSignalAction.Ignore -> Unit
            CallSignalAction.StopIfActive -> {
                activeCallSignal = null
                stopCallInternal(notifyRemote = false)
                floatingOverlay.dismiss()
                cancelIncomingNotificationIfIdle()
            }
            is CallSignalAction.AcceptCall -> {
                acceptIncomingCallAutomatically(action.signal, action.callKey)
            }
        }
    }

    private fun rejectCallSignal(roomCode: String, signal: SignalDoc) {
        roomRepository.writeSignal(
            roomCode = roomCode,
            channel = HeProtocol.SIGNAL_CALL,
            signal = signal.copy(
                status = HeProtocol.SIGNAL_STATUS_REJECTED,
                answerSdp = null
            )
        )
    }

    /**
     * Fluxo automático para câmera/microfone (sem diálogo/pop-up):
     * 1) Valida permissões runtime.
     * 2) Garante ForegroundService (CallForegroundService ou fallback no HeConnectionService).
     * 3) Inicia captura de áudio/vídeo primeiro; só no sucesso publica status = "accepted" + answerSdp.
     */
    private fun acceptIncomingCallAutomatically(signal: SignalDoc, callKey: String) {
        val roomCode = activeRoomCode ?: run {
            callSignalFilter.markCompleted(callKey)
            return
        }
        val myUid = activeUserUid ?: run {
            callSignalFilter.markCompleted(callKey)
            return
        }

        val isVideo = signal.type == HeProtocol.TYPE_VIDEO_CALL
        if (!CallForegroundService.hasRequiredPermissions(appContext, includeCamera = isVideo)) {
            Log.w(TAG, "Missing runtime permissions for automatic call (${signal.type}); rejecting")
            callSignalFilter.markCompleted(callKey)
            rejectCallSignal(roomCode, signal)
            return
        }

        val sessionId = activeCallSessionId + 1L
        activeCallSessionId = sessionId
        activeCallSignal = signal
        val isTwoWay = WebRtcConfig.offerIsTwoWay(signal.offerSdp)

        videoOverlayState.reset()
        floatingVideoOverlay.dismiss()
        _uiState.update {
            it.copy(
                activeCallType = signal.type,
                activeCallTwoWay = isTwoWay,
                callPhase = PeerConnPhase.CONNECTING,
                remoteVideoTrack = null,
                torchEnabled = false,
                statusNotice = null
            )
        }
        floatingOverlay.dismiss()
        cancelIncomingNotificationIfIdle()

        youTubeManager.onCoexistenceStateChanged()
        CallForegroundService.start(appContext, includeCamera = isVideo) { callFgsStarted ->
            if (activeCallSessionId != sessionId || activeCallSignal !== signal ||
                activeRoomCode != roomCode || activeUserUid != myUid
            ) {
                callSignalFilter.markCompleted(callKey)
                return@start
            }

            val foregroundReady = if (callFgsStarted) {
                true
            } else {
                HeConnectionService.promoteCallMedia(includeCamera = isVideo)
            }

            if (!foregroundReady && !HeConnectionService.isRunning) {
                Log.w(TAG, "Foreground service unavailable for ${signal.type}; rejecting call")
                callSignalFilter.markCompleted(callKey)
                stopCallInternal(notifyRemote = false, expectedSessionId = sessionId)
                rejectCallSignal(roomCode, signal)
                return@start
            }
            if (!foregroundReady) {
                Log.w(TAG, "Media FGS promotion blocked in background for ${signal.type}; continuing under active HeConnectionService")
            }

            telemetryReporter.updateMediaFlags(
                camera = isVideo,
                mic = true,
                screen = _uiState.value.screenActive
            )

            var acceptedSent = false
            webRtcManager.acceptIncomingCall(
                roomCode = roomCode,
                myUid = myUid,
                signal = signal,
                onPhaseChanged = { phase ->
                    if (activeCallSessionId != sessionId) return@acceptIncomingCall
                    _uiState.update { it.copy(callPhase = phase) }
                    if (phase == PeerConnPhase.CONNECTED ||
                        phase == PeerConnPhase.IDLE ||
                        phase == PeerConnPhase.FAILED ||
                        phase == PeerConnPhase.CLOSED
                    ) {
                        syncCustomVideoOverlay()
                    }
                },
                onRemoteVideoTrack = { track ->
                    if (activeCallSessionId != sessionId || !isVideo) return@acceptIncomingCall
                    _uiState.update { it.copy(remoteVideoTrack = track) }
                    syncCustomVideoOverlay()
                },
                onControlStateChanged = { torch, facing ->
                    if (activeCallSessionId != sessionId) return@acceptIncomingCall
                    _uiState.update { it.copy(torchEnabled = torch, cameraFacing = facing) }
                },
                onAccepted = {
                    if (activeCallSessionId != sessionId) return@acceptIncomingCall
                    acceptedSent = true
                    callSignalFilter.markCompleted(callKey)
                },
                onFailed = { message ->
                    if (activeCallSessionId != sessionId) return@acceptIncomingCall
                    Log.w(TAG, "Call session ended with error: $message")
                    callSignalFilter.markCompleted(callKey)
                    if (!acceptedSent) {
                        stopCallInternal(notifyRemote = false, expectedSessionId = sessionId)
                        rejectCallSignal(roomCode, signal)
                    } else {
                        stopCallInternal(notifyRemote = true, expectedSessionId = sessionId)
                    }
                },
                lockStateProvider = { DeviceLockStateReader.read(appContext) }
            )
        }
    }

    fun stopCallFromUser(context: Context) {
        ensureInitialized(context)
        stopCallInternal(notifyRemote = true)
    }

    private fun stopCallInternal(notifyRemote: Boolean, expectedSessionId: Long? = null) {
        if (initialized) mainHandler.post { youTubeManager.onCoexistenceStateChanged() }
        if (expectedSessionId != null && activeCallSessionId != expectedSessionId) return
        activeCallSessionId += 1L
        val prevSignal = activeCallSignal
        val wasActive = _uiState.value.activeCallType != null || CallForegroundService.isRunning
        activeCallSignal = null

        webRtcManager.stopCall()
        CallForegroundService.stop(appContext)
        HeConnectionService.demoteCallMedia()
        videoOverlayState.reset()
        floatingVideoOverlay.dismiss()

        _uiState.update {
            it.copy(
                activeCallType = null,
                activeCallTwoWay = false,
                callPhase = PeerConnPhase.IDLE,
                remoteVideoTrack = null,
                torchEnabled = false
            )
        }

        if (initialized) {
            telemetryReporter.updateMediaFlags(
                camera = false,
                mic = false,
                screen = _uiState.value.screenActive
            )
        }

        if (notifyRemote && wasActive && prevSignal != null) {
            val roomCode = activeRoomCode ?: return
            roomRepository.writeSignal(
                roomCode = roomCode,
                channel = HeProtocol.SIGNAL_CALL,
                signal = prevSignal.copy(
                    status = HeProtocol.SIGNAL_STATUS_ENDED
                )
            )
        }
    }

    // =========================================================================
    // 4. Transmissão de tela (signals/screen) — E cria offerSdp com papéis invertidos
    // =========================================================================

    private fun handleScreenSignal(signal: SignalDoc?, myUid: String) {
        if (signal == null ||
            signal.status == HeProtocol.SIGNAL_STATUS_ENDED ||
            signal.status == HeProtocol.SIGNAL_STATUS_REJECTED ||
            signal.status == HeProtocol.SIGNAL_STATUS_IDLE
        ) {
            pendingScreenRequestSignal = null
            activeScreenSignal = null
            stopScreenInternal(notifyRemote = false)
            _uiState.update { it.copy(incomingScreenRequest = null) }
            cancelIncomingNotificationIfIdle()
            return
        }

        // H solicitou a tela: dispara diretamente o diálogo nativo oficial do Android (MediaProjection)
        // sem abrir o app E (via Activity proxy transparente quando em segundo plano com overlay).
        if (signal.type == HeProtocol.TYPE_SCREEN_SHARE &&
            signal.status == HeProtocol.SIGNAL_STATUS_RINGING &&
            signal.toUid == myUid
        ) {
            val isSamePending = pendingScreenRequestSignal == signal && _uiState.value.incomingScreenRequest != null
            pendingScreenRequestSignal = signal
            _uiState.update {
                it.copy(
                    incomingScreenRequest = signal,
                    screenLaunchRequestSeq = if (isSamePending) it.screenLaunchRequestSeq else it.screenLaunchRequestSeq + 1L
                )
            }
            if (!appInForeground && !isSamePending && canPresentFloatingOverlayNow()) {
                runCatching {
                    appContext.startActivity(ScreenProjectionProxyActivity.createIntent(appContext))
                }.onFailure { e ->
                    Log.w(TAG, "Unable to open ScreenProjectionProxyActivity from background: ${e.message}")
                }
            }
            return
        }

        // H respondeu com answerSdp para a oferta criada por E (fromUid == E_UID)
        val answerSdp = signal.answerSdp
        if (signal.type == HeProtocol.TYPE_SCREEN_SHARE &&
            signal.status == HeProtocol.SIGNAL_STATUS_ACCEPTED &&
            signal.fromUid == myUid &&
            !answerSdp.isNullOrBlank()
        ) {
            activeScreenSignal = signal
            webRtcManager.applyScreenAnswer(answerSdp) { err ->
                Log.w(TAG, "applyScreenAnswer failed: $err")
                stopScreenInternal(notifyRemote = true)
            }
        }
    }

    fun rejectIncomingScreen(context: Context) {
        ensureInitialized(context)
        val roomCode = activeRoomCode ?: return
        val req = _uiState.value.incomingScreenRequest ?: pendingScreenRequestSignal ?: return
        pendingScreenRequestSignal = null
        activeScreenSignal = null
        _uiState.update { it.copy(incomingScreenRequest = null) }
        cancelIncomingNotificationIfIdle()

        roomRepository.writeSignal(
            roomCode = roomCode,
            channel = HeProtocol.SIGNAL_SCREEN,
            signal = req.copy(status = HeProtocol.SIGNAL_STATUS_REJECTED)
        )
    }

    fun clearIncomingScreenPromptOnly() {
        _uiState.update { it.copy(incomingScreenRequest = null) }
        cancelIncomingNotificationIfIdle()
    }

    /**
     * Inicia a transmissão de tela somente APÓS novo MediaProjection RESULT_OK do Android.
     * Nunca reutiliza permissão salva em SharedPreferences.
     */
    fun startScreenShareWithProjection(
        context: Context,
        projectionData: Intent,
        onServiceReady: (() -> Unit)? = null
    ) {
        ensureInitialized(context)
        val roomCode = activeRoomCode ?: run {
            onServiceReady?.invoke()
            return
        }
        val myUid = activeUserUid ?: run {
            onServiceReady?.invoke()
            return
        }
        val req = pendingScreenRequestSignal ?: _uiState.value.incomingScreenRequest
        val peerUid = req?.fromUid?.takeIf { it.isNotBlank() && it != myUid }
            ?: _uiState.value.hostUid.takeIf { it.isNotBlank() && it != myUid }
            ?: run {
                onServiceReady?.invoke()
                return
            }

        pendingScreenRequestSignal = null
        activeScreenSignal = SignalDoc(
            type = HeProtocol.TYPE_SCREEN_SHARE,
            status = HeProtocol.SIGNAL_STATUS_ACCEPTED,
            fromUid = myUid,
            toUid = peerUid
        )
        _uiState.update {
            it.copy(
                incomingScreenRequest = null,
                screenActive = true,
                screenPhase = PeerConnPhase.CONNECTING,
                statusNotice = null
            )
        }
        cancelIncomingNotificationIfIdle()

        youTubeManager.onCoexistenceStateChanged()
        // Android 14/15: iniciar ForegroundService mediaProjection ANTES de getMediaProjection()
        ScreenCaptureForegroundService.startAndAwait(appContext) { ready ->
            onServiceReady?.invoke()
            if (!ready) {
                _uiState.update {
                    it.copy(
                        screenActive = false,
                        screenPhase = PeerConnPhase.FAILED,
                        statusNotice = "Não foi possível iniciar o serviço de transmissão de tela."
                    )
                }
                stopScreenInternal(notifyRemote = true)
                return@startAndAwait
            }

            telemetryReporter.updateMediaFlags(
                camera = _uiState.value.activeCallType == HeProtocol.TYPE_VIDEO_CALL,
                mic = _uiState.value.activeCallType != null,
                screen = true
            )

            webRtcManager.startScreenShareOffer(
                roomCode = roomCode,
                myUid = myUid,
                peerUid = peerUid,
                mediaProjectionData = projectionData,
                onPhaseChanged = { phase ->
                    _uiState.update { it.copy(screenPhase = phase) }
                },
                onProjectionStoppedBySystem = {
                    stopScreenInternal(notifyRemote = true)
                },
                onFailed = { message ->
                    Log.w(TAG, "Screen share ended with error: $message")
                    stopScreenInternal(notifyRemote = true)
                }
            )
        }
    }

    fun stopScreenFromUser(context: Context) {
        ensureInitialized(context)
        stopScreenInternal(notifyRemote = true)
    }

    private fun stopScreenInternal(notifyRemote: Boolean) {
        if (initialized) mainHandler.post { youTubeManager.onCoexistenceStateChanged() }
        val prev = activeScreenSignal
        val wasActive = _uiState.value.screenActive || ScreenCaptureForegroundService.isRunning
        activeScreenSignal = null

        webRtcManager.stopScreenShare()
        ScreenCaptureForegroundService.stop(appContext)

        _uiState.update {
            it.copy(
                screenActive = false,
                screenPhase = PeerConnPhase.IDLE
            )
        }

        if (initialized) {
            telemetryReporter.updateMediaFlags(
                camera = _uiState.value.activeCallType == HeProtocol.TYPE_VIDEO_CALL,
                mic = _uiState.value.activeCallType != null,
                screen = false
            )
        }

        if (notifyRemote && wasActive && prev != null) {
            val roomCode = activeRoomCode ?: return
            roomRepository.writeSignal(
                roomCode = roomCode,
                channel = HeProtocol.SIGNAL_SCREEN,
                signal = prev.copy(status = HeProtocol.SIGNAL_STATUS_ENDED)
            )
        }
    }

    // =========================================================================
    // Notificações de solicitação recebida em segundo plano
    // =========================================================================

    private fun ensureIncomingChannel() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            INCOMING_CHANNEL_ID,
            "Mensagens e chamadas de vídeo de H",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Avisos apenas quando H enviar uma mensagem ou iniciar uma chamada de vídeo."
        }
        nm.createNotificationChannel(channel)
        val ytChannel = NotificationChannel(
            YOUTUBE_AUTH_CHANNEL_ID,
            "Convites de vídeo do YouTube",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Avisos quando H pedir autorização para assistir a um vídeo do YouTube."
        }
        nm.createNotificationChannel(ytChannel)
    }

    private fun postYouTubeAuthNotification(title: String, body: String) {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            appContext,
            302,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(appContext, YOUTUBE_AUTH_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_custom)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        runCatching { nm.notify(YOUTUBE_AUTH_NOTIF_ID, notification) }
    }

    private fun cancelYouTubeAuthNotification() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(YOUTUBE_AUTH_NOTIF_ID) }
    }

    private fun postIncomingNotification(title: String, body: String) {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            appContext,
            301,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(appContext, INCOMING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_custom)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        runCatching { nm.notify(INCOMING_NOTIF_ID, notification) }
    }

    private fun cancelIncomingNotificationIfIdle() {
        val state = _uiState.value
        if (state.incomingMessage == null) {
            cancelIncomingNotification()
        }
    }

    private fun cancelIncomingNotification() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(INCOMING_NOTIF_ID) }
    }
}
