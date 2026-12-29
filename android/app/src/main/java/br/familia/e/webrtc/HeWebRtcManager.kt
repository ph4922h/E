package br.familia.e.webrtc

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.util.Range
import android.view.Surface
import android.view.WindowManager
import br.familia.e.data.HeProtocol
import br.familia.e.data.IceCandidatePayload
import br.familia.e.data.PeerConnPhase
import br.familia.e.data.RoomRepository
import br.familia.e.data.SignalDoc
import br.familia.e.service.RemoteControlAccessibilityService
import br.familia.e.telemetry.DeviceLockSnapshot
import com.google.firebase.firestore.ListenerRegistration
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Capturer
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerationAndroid
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.Executors

class HeWebRtcManager(
    private val appContext: Context,
    private val roomRepository: RoomRepository
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HeWebRtcThread").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var factoryInitialized = false

    // Estado da sessão de chamada (microfone / câmera)
    private var callPc: PeerConnection? = null
    private var callDataChannel: DataChannel? = null
    private var callCandidatesListener: ListenerRegistration? = null
    private val callIceQueue = IceCandidateQueue()
    private var callAudioSource: AudioSource? = null
    private var callAudioTrack: AudioTrack? = null
    private var callVideoSource: VideoSource? = null
    private var callVideoTrack: VideoTrack? = null
    private var callCameraCapturer: CameraVideoCapturer? = null
    private var callSurfaceHelper: SurfaceTextureHelper? = null
    @Volatile
    private var callSessionActive = false
    @Volatile
    private var callHasVideo = false
    @Volatile
    private var currentCallSessionId: Long = 0L

    fun hasActiveVideoCall(): Boolean =
        callSessionActive && callHasVideo && callPc != null
    private var currentCameraFacing = "back"
    private var torchEnabled = false
    private var lastSentLockState: DeviceLockSnapshot? = null
    private var lastSentLockAtMs: Long = 0L
    private var previousAudioMode: Int? = null
    private var previousSpeakerphone: Boolean? = null

    // Estado da sessão de transmissão de tela
    private var screenPc: PeerConnection? = null
    private var screenDataChannel: DataChannel? = null
    private var screenCandidatesListener: ListenerRegistration? = null
    private val screenIceQueue = IceCandidateQueue()
    private var screenVideoSource: VideoSource? = null
    private var screenVideoTrack: VideoTrack? = null
    private var screenCapturer: VideoCapturer? = null
    private var screenSurfaceHelper: SurfaceTextureHelper? = null
    private var screenSessionActive = false
    private var screenRemoteAnswerApplied = false

    fun getEglBaseContext(): EglBase.Context {
        synchronized(this) {
            if (eglBase == null) {
                eglBase = EglBase.create()
            }
            return eglBase!!.eglBaseContext
        }
    }

    private fun ensureFactory(): PeerConnectionFactory {
        synchronized(this) {
            if (!factoryInitialized) {
                val initOptions = PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(initOptions)
                factoryInitialized = true
            }
            if (eglBase == null) {
                eglBase = EglBase.create()
            }
            if (peerConnectionFactory == null) {
                val eglCtx = eglBase!!.eglBaseContext
                val encoderFactory = DefaultVideoEncoderFactory(eglCtx, true, true)
                val decoderFactory = DefaultVideoDecoderFactory(eglCtx)
                peerConnectionFactory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoderFactory)
                    .setVideoDecoderFactory(decoderFactory)
                    .createPeerConnectionFactory()
            }
            return peerConnectionFactory!!
        }
    }

    // =========================================================================
    // CHAMADA: Microfone e Câmera (signals/call)
    // =========================================================================

    fun acceptIncomingCall(
        roomCode: String,
        myUid: String,
        signal: SignalDoc,
        onPhaseChanged: (PeerConnPhase) -> Unit,
        onRemoteVideoTrack: (VideoTrack?) -> Unit,
        onControlStateChanged: (torch: Boolean, facing: String) -> Unit,
        onAccepted: () -> Unit = {},
        onFailed: (String) -> Unit,
        lockStateProvider: (() -> DeviceLockSnapshot)? = null
    ) {
        val offerSdp = signal.offerSdp
        if (offerSdp.isNullOrBlank()) {
            onFailed("Oferta WebRTC ausente.")
            return
        }

        val sessionId = synchronized(this) {
            currentCallSessionId += 1L
            callSessionActive = false
            callHasVideo = false
            currentCallSessionId
        }
        executor.execute {
            if (currentCallSessionId != sessionId) return@execute
            try {
                cleanupCallInternal()
                if (currentCallSessionId != sessionId) return@execute
                val factory = ensureFactory()
                val isVideo = signal.type == HeProtocol.TYPE_VIDEO_CALL
                val directions = WebRtcConfig.inspectOfferDirections(offerSdp)

                callSessionActive = true
                callHasVideo = isVideo
                torchEnabled = false
                callIceQueue.clear()

                configureAudioForCall(enableSpeaker = isVideo || directions.audioSendRecv)
                emitPhase(onPhaseChanged, PeerConnPhase.CONNECTING)

                val pc = factory.createPeerConnection(
                    WebRtcConfig.buildRtcConfiguration(),
                    object : PeerConnection.Observer {
                        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

                        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                            if (currentCallSessionId != sessionId || !callSessionActive) return
                            val phase = mapRtcPhase(callPc?.connectionState(), state)
                            emitPhase(onPhaseChanged, phase)
                            if (phase == PeerConnPhase.FAILED) {
                                mainHandler.post {
                                    if (currentCallSessionId == sessionId) {
                                        onFailed("Não foi possível conectar áudio/vídeo diretamente com H (verifique rede/TURN).")
                                    }
                                }
                            } else if (phase == PeerConnPhase.CLOSED) {
                                mainHandler.post {
                                    if (currentCallSessionId == sessionId) {
                                        onFailed("Conexão de chamada encerrada por H.")
                                    }
                                }
                            }
                        }

                        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                            if (currentCallSessionId != sessionId || !callSessionActive) return
                            val phase = mapRtcPhase(newState, callPc?.iceConnectionState())
                            emitPhase(onPhaseChanged, phase)
                            if (phase == PeerConnPhase.FAILED) {
                                mainHandler.post {
                                    if (currentCallSessionId == sessionId) {
                                        onFailed("Falha na conexão P2P durante a chamada.")
                                    }
                                }
                            } else if (phase == PeerConnPhase.CLOSED) {
                                mainHandler.post {
                                    if (currentCallSessionId == sessionId) {
                                        onFailed("Conexão de chamada encerrada por H.")
                                    }
                                }
                            }
                        }

                        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit

                        override fun onIceCandidate(candidate: IceCandidate?) {
                            if (candidate == null || !callSessionActive) return
                            roomRepository.addIceCandidate(
                                roomCode = roomCode,
                                channel = HeProtocol.SIGNAL_CALL,
                                fromUid = myUid,
                                candidate = candidate.sdp,
                                sdpMid = candidate.sdpMid,
                                sdpMLineIndex = candidate.sdpMLineIndex
                            )
                        }

                        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                        override fun onAddStream(stream: MediaStream?) = Unit
                        override fun onRemoveStream(stream: MediaStream?) = Unit

                        override fun onDataChannel(dc: DataChannel?) {
                            if (dc != null && dc.label() == HeProtocol.DATA_CHANNEL_CONTROLS) {
                                executor.execute {
                                    attachControlsDataChannel(dc, onControlStateChanged, lockStateProvider)
                                }
                            }
                        }

                        override fun onRenegotiationNeeded() = Unit

                        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                            if (currentCallSessionId != sessionId || !callSessionActive || !callHasVideo) return
                            val track = receiver?.track()
                            if (track is VideoTrack) {
                                mainHandler.post {
                                    if (currentCallSessionId == sessionId && callSessionActive && callHasVideo) {
                                        onRemoteVideoTrack(track)
                                    }
                                }
                            }
                        }
                    }
                ) ?: run {
                    cleanupCallInternal()
                    mainHandler.post { onFailed("Não foi possível criar PeerConnection.") }
                    return@execute
                }
                callPc = pc

                // 1. Aplica offerSdp remoto primeiro (Unified Plan cria os transceivers)
                val remoteOffer = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
                pc.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        executor.execute {
                            try {
                                if (currentCallSessionId != sessionId || !callSessionActive || callPc !== pc) return@execute
                                // 2. Começa a escutar ICE candidates remotos e drena fila
                                subscribeAndFlushCallCandidates(pc, roomCode, myUid)

                                // 3. Inicia captura de áudio/vídeo primeiro; falha antes de aceitar se hardware falhar
                                val audioTrack = createLocalAudioTrack(factory)
                                callAudioTrack = audioTrack

                                var videoTrack: VideoTrack? = null
                                if (isVideo) {
                                    videoTrack = createLocalCameraTrack(factory)
                                        ?: throw IllegalStateException("Não foi possível iniciar a câmera.")
                                    callVideoTrack = videoTrack
                                }

                                attachTracksToCallTransceivers(
                                    pc = pc,
                                    audioTrack = audioTrack,
                                    videoTrack = videoTrack,
                                    directions = directions
                                )

                            // 4. Cria answerSdp, define localDescription e publica em signals/call
                            val constraints = MediaConstraints().apply {
                                mandatory.add(
                                    MediaConstraints.KeyValuePair(
                                        "OfferToReceiveAudio",
                                        if (directions.audioSendRecv) "true" else "false"
                                    )
                                )
                                mandatory.add(
                                    MediaConstraints.KeyValuePair(
                                        "OfferToReceiveVideo",
                                        if (isVideo && directions.videoSendRecv) "true" else "false"
                                    )
                                )
                            }

                            pc.createAnswer(object : SimpleSdpObserver() {
                                override fun onCreateSuccess(answer: SessionDescription?) {
                                    if (answer == null) {
                                        mainHandler.post { onFailed("Falha ao criar resposta WebRTC.") }
                                        return
                                    }
                                    if (answer.description.length > HeProtocol.MAX_SDP_LENGTH) {
                                        mainHandler.post { onFailed("SDP de resposta excede o limite de 16 KB.") }
                                        return
                                    }
                                    pc.setLocalDescription(object : SimpleSdpObserver() {
                                        override fun onSetSuccess() {
                                            if (currentCallSessionId != sessionId || !callSessionActive || callPc !== pc) return
                                            roomRepository.writeSignal(
                                                roomCode = roomCode,
                                                channel = HeProtocol.SIGNAL_CALL,
                                                signal = SignalDoc(
                                                    type = signal.type,
                                                    status = HeProtocol.SIGNAL_STATUS_ACCEPTED,
                                                    fromUid = signal.fromUid,
                                                    toUid = signal.toUid,
                                                    messageText = null,
                                                    offerSdp = offerSdp,
                                                    answerSdp = answer.description
                                                )
                                            ) { res ->
                                                res.onSuccess {
                                                    mainHandler.post { onAccepted() }
                                                }
                                                res.onFailure { err ->
                                                    mainHandler.post {
                                                        onFailed("Falha ao publicar resposta de chamada: ${err.message}")
                                                    }
                                                }
                                            }
                                        }

                                        override fun onSetFailure(error: String?) {
                                            mainHandler.post { onFailed("Erro ao definir SDP local: $error") }
                                        }
                                    }, answer)
                                }

                                override fun onCreateFailure(error: String?) {
                                    mainHandler.post { onFailed("Erro ao criar resposta SDP: $error") }
                                }
                            }, constraints)
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed starting call capture before answer", e)
                                cleanupCallInternal()
                                mainHandler.post { onFailed("Erro ao iniciar captura: ${e.message}") }
                            }
                        }
                    }

                    override fun onSetFailure(error: String?) {
                        executor.execute { cleanupCallInternal() }
                        mainHandler.post { onFailed("Erro ao aplicar oferta SDP de H: $error") }
                    }
                }, remoteOffer)
            } catch (e: Exception) {
                Log.e(TAG, "acceptIncomingCall error", e)
                cleanupCallInternal()
                mainHandler.post { onFailed("Erro ao iniciar mídia: ${e.message}") }
            }
        }
    }

    private fun attachTracksToCallTransceivers(
        pc: PeerConnection,
        audioTrack: AudioTrack?,
        videoTrack: VideoTrack?,
        directions: OfferMediaDirections
    ) {
        var audioBound = false
        var videoBound = false

        for (transceiver in pc.transceivers) {
            when (transceiver.mediaType) {
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO -> {
                    if (!audioBound && audioTrack != null) {
                        transceiver.sender.setTrack(audioTrack, false)
                        transceiver.direction = if (directions.audioSendRecv) {
                            RtpTransceiver.RtpTransceiverDirection.SEND_RECV
                        } else {
                            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
                        }
                        audioBound = true
                    }
                }
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO -> {
                    if (!videoBound && videoTrack != null) {
                        transceiver.sender.setTrack(videoTrack, false)
                        transceiver.direction = if (directions.videoSendRecv) {
                            RtpTransceiver.RtpTransceiverDirection.SEND_RECV
                        } else {
                            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
                        }
                        videoBound = true
                    }
                }
                else -> Unit
            }
        }

        if (!audioBound && audioTrack != null) {
            pc.addTrack(audioTrack, listOf("he_stream"))
        }
        if (!videoBound && videoTrack != null) {
            pc.addTrack(videoTrack, listOf("he_stream"))
        }
    }

    private fun subscribeAndFlushCallCandidates(
        pc: PeerConnection,
        roomCode: String,
        myUid: String
    ) {
        callCandidatesListener?.remove()
        callCandidatesListener = roomRepository.subscribeRemoteCandidates(
            roomCode = roomCode,
            channel = HeProtocol.SIGNAL_CALL,
            myUid = myUid,
            onCandidate = { candidate ->
                executor.execute {
                    if (!callSessionActive || callPc !== pc) return@execute
                    addOrQueueCandidate(pc, callIceQueue, candidate)
                }
            }
        )
        flushCandidateQueue(pc, callIceQueue)
    }

    private fun createLocalAudioTrack(factory: PeerConnectionFactory): AudioTrack {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        }
        val source = factory.createAudioSource(constraints)
        callAudioSource = source
        return factory.createAudioTrack("he_audio_track", source).apply {
            setEnabled(true)
        }
    }

    private fun createLocalCameraTrack(factory: PeerConnectionFactory): VideoTrack? {
        val enumerator = Camera2Enumerator(appContext)
        val deviceNames = enumerator.deviceNames
        if (deviceNames.isEmpty()) {
            Log.w(TAG, "No cameras available on device")
            return null
        }

        // Prefere câmera traseira (suporte à lanterna), fallback para frontal
        val backName = deviceNames.firstOrNull { enumerator.isBackFacing(it) }
        val frontName = deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
        val selectedName = backName ?: frontName ?: deviceNames.first()
        currentCameraFacing = if (enumerator.isFrontFacing(selectedName)) "front" else "back"

        val capturer = enumerator.createCapturer(selectedName, object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(errorDescription: String?) {
                Log.e(TAG, "Camera error: $errorDescription")
            }

            override fun onCameraDisconnected() {
                Log.w(TAG, "Camera disconnected")
            }

            override fun onCameraFreezed(errorDescription: String?) {
                Log.w(TAG, "Camera freezed: $errorDescription")
            }

            override fun onCameraOpening(cameraName: String?) = Unit
            override fun onFirstFrameAvailable() = Unit
            override fun onCameraClosed() = Unit
        }) ?: return null

        val eglCtx = getEglBaseContext()
        val helper = SurfaceTextureHelper.create("HeCameraCaptureThread", eglCtx)
        val source = factory.createVideoSource(false)
        capturer.initialize(helper, appContext, source.capturerObserver)
        capturer.startCapture(640, 480, 24)

        callCameraCapturer = capturer
        callSurfaceHelper = helper
        callVideoSource = source

        return factory.createVideoTrack("he_video_track", source).apply {
            setEnabled(true)
        }
    }

    // =========================================================================
    // CONTROLES P2P via RTCDataChannel ("controls")
    // =========================================================================

    private fun attachControlsDataChannel(
        dc: DataChannel,
        onControlStateChanged: (torch: Boolean, facing: String) -> Unit,
        lockStateProvider: (() -> DeviceLockSnapshot)? = null
    ) {
        callDataChannel?.let { old ->
            runCatching {
                old.unregisterObserver()
                old.close()
            }
        }
        callDataChannel = dc
        lastSentLockState = null
        lastSentLockAtMs = 0L
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                Log.i(TAG, "controls DataChannel state=${dc.state()}")
                if (dc.state() == DataChannel.State.CLOSING || dc.state() == DataChannel.State.CLOSED) {
                    lastSentLockState = null
                    lastSentLockAtMs = 0L
                }
                if (dc.state() == DataChannel.State.OPEN) {
                    // Envia o estado inicial de bloqueio tanto em áudio quanto em vídeo
                    executor.execute {
                        lockStateProvider?.invoke()?.let { initialLock ->
                            sendDeviceLockStateInternal(initialLock, force = true)
                        }
                    }
                    if (callHasVideo) {
                        sendControlAck(JSONObject().put("type", "camera_facing").put("facing", currentCameraFacing))
                        sendControlAck(JSONObject().put("type", "torch_state").put("enabled", torchEnabled))
                    }
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || buffer.binary) return
                val data = buffer.data ?: return
                val bytes = ByteArray(data.remaining())
                data.get(bytes)
                val raw = String(bytes, Charsets.UTF_8)
                executor.execute { handleControlCommand(raw, onControlStateChanged) }
            }
        })
    }

    private fun handleControlCommand(
        rawJson: String,
        onControlStateChanged: (torch: Boolean, facing: String) -> Unit
    ) {
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        when (json.optString("type")) {
            "torch" -> {
                if (!callSessionActive || !callHasVideo || callCameraCapturer == null) {
                    sendControlError("video_inactive")
                    return
                }
                val requested = json.optBoolean("enabled", false)
                val result = setCameraTorchEnabled(requested)
                if (result.isSuccess) {
                    torchEnabled = requested
                    sendControlAck(
                        JSONObject()
                            .put("type", "torch_state")
                            .put("enabled", torchEnabled)
                    )
                    mainHandler.post { onControlStateChanged(torchEnabled, currentCameraFacing) }
                } else {
                    val code = result.exceptionOrNull()?.message ?: "no_flash"
                    sendControlError(code)
                }
            }
            "switch_camera" -> {
                val capturer = callCameraCapturer
                if (!callSessionActive || !callHasVideo || capturer == null) {
                    sendControlError("video_inactive")
                    return
                }
                val enumerator = Camera2Enumerator(appContext)
                if (enumerator.deviceNames.size < 2) {
                    sendControlError("single_camera")
                    return
                }
                capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                    override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                        executor.execute {
                            currentCameraFacing = if (isFrontCamera) "front" else "back"
                            if (torchEnabled && isFrontCamera) {
                                torchEnabled = false
                                sendControlAck(
                                    JSONObject()
                                        .put("type", "torch_state")
                                        .put("enabled", false)
                                )
                            }
                            sendControlAck(
                                JSONObject()
                                    .put("type", "camera_facing")
                                    .put("facing", currentCameraFacing)
                            )
                            mainHandler.post { onControlStateChanged(torchEnabled, currentCameraFacing) }
                        }
                    }

                    override fun onCameraSwitchError(errorDescription: String?) {
                        Log.w(TAG, "switchCamera error: $errorDescription")
                        sendControlError("switch_failed")
                    }
                })
            }
        }
    }

    /**
     * Ativa/desativa a lanterna na CameraCaptureSession ativa do Camera2Capturer
     * sem conflitar com o uso exclusivo da câmera (evita CAMERA_IN_USE).
     */
    private fun setCameraTorchEnabled(enabled: Boolean): Result<Unit> {
        val capturer = callCameraCapturer as? Camera2Capturer
            ?: return Result.failure(IllegalStateException("no_flash"))

        if (currentCameraFacing == "front") {
            return Result.failure(IllegalStateException("front_camera"))
        }

        return try {
            val cameraCapturerClass = Class.forName("org.webrtc.CameraCapturer")
            val stateLockField = cameraCapturerClass.getDeclaredField("stateLock")
                .apply { isAccessible = true }
            val currentSessionField = cameraCapturerClass.getDeclaredField("currentSession")
                .apply { isAccessible = true }
            val lock = stateLockField.get(capturer) ?: return Result.failure(IllegalStateException("no_flash"))

            val session: Any = synchronized(lock) {
                currentSessionField.get(capturer)
            } ?: return Result.failure(IllegalStateException("camera_busy"))

            val sessionClass = session.javaClass
            val characteristics = sessionClass.getDeclaredField("cameraCharacteristics")
                .apply { isAccessible = true }
                .get(session) as? CameraCharacteristics
                ?: return Result.failure(IllegalStateException("no_flash"))

            val hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) {
                return Result.failure(IllegalStateException("no_flash"))
            }

            val cameraDevice = sessionClass.getDeclaredField("cameraDevice")
                .apply { isAccessible = true }
                .get(session) as? CameraDevice
                ?: return Result.failure(IllegalStateException("camera_busy"))

            val captureSession = sessionClass.getDeclaredField("captureSession")
                .apply { isAccessible = true }
                .get(session) as? CameraCaptureSession
                ?: return Result.failure(IllegalStateException("camera_busy"))

            val surface = sessionClass.getDeclaredField("surface")
                .apply { isAccessible = true }
                .get(session) as? Surface
                ?: return Result.failure(IllegalStateException("camera_busy"))

            val handler = sessionClass.getDeclaredField("cameraThreadHandler")
                .apply { isAccessible = true }
                .get(session) as? Handler

            val captureFormat = sessionClass.getDeclaredField("captureFormat")
                .apply { isAccessible = true }
                .get(session) as? CameraEnumerationAndroid.CaptureFormat

            val builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(surface)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (captureFormat != null) {
                val fpsRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                if (!fpsRanges.isNullOrEmpty()) {
                    val unitFactor = if (fpsRanges.any { it.upper > 1000 }) 1000 else 1
                    val target = Range(
                        captureFormat.framerate.min / (if (unitFactor == 1) 1000 else 1),
                        captureFormat.framerate.max / (if (unitFactor == 1) 1000 else 1)
                    )
                    val closest = fpsRanges.minByOrNull {
                        kotlin.math.abs(it.lower - target.lower) + kotlin.math.abs(it.upper - target.upper)
                    }
                    if (closest != null) {
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, closest)
                    }
                }
            }
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (enabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )

            captureSession.setRepeatingRequest(builder.build(), null, handler)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "Active Camera2 torch failed, attempting CameraManager fallback", e)
            try {
                val cm = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val backFlashId = cm.cameraIdList.firstOrNull { id ->
                    val chars = cm.getCameraCharacteristics(id)
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                        chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return Result.failure(IllegalStateException("no_flash"))
                cm.setTorchMode(backFlashId, enabled)
                Result.success(Unit)
            } catch (fallbackError: Exception) {
                Log.w(TAG, "Torch fallback failed", fallbackError)
                Result.failure(IllegalStateException("no_flash"))
            }
        }
    }

    /**
     * Publica o estado de bloqueio/tela no RTCDataChannel "controls" durante uma chamada ativa.
     * Deduplica estados iguais e ignora silenciosamente se o canal estiver fechado.
     */
    fun sendDeviceLockState(snapshot: DeviceLockSnapshot, force: Boolean = false) {
        if (!snapshot.isKnown) return
        executor.execute {
            sendDeviceLockStateInternal(snapshot, force)
        }
    }

    private fun sendDeviceLockStateInternal(snapshot: DeviceLockSnapshot, force: Boolean) {
        if (!snapshot.isKnown) return
        val dc = callDataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val nowMs = System.currentTimeMillis()
        if (!force && !snapshot.shouldSendControlUpdate(
                previous = lastSentLockState,
                previousSentAtMs = lastSentLockAtMs,
                minKeepaliveIntervalMs = HeProtocol.CONTROL_LOCK_KEEPALIVE_INTERVAL_MS,
                nowMs = nowMs
            )
        ) {
            return
        }
        val raw = snapshot.toControlPayloadJson() ?: return
        val bytes = raw.toByteArray(Charsets.UTF_8)
        if (dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))) {
            lastSentLockState = snapshot
            lastSentLockAtMs = nowMs
        }
    }

    private fun sendControlAck(payload: JSONObject) {
        val dc = callDataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    private fun sendControlError(code: String) {
        val safeCode = code.take(HeProtocol.MAX_CONTROL_ERROR_CODE_LENGTH)
        sendControlAck(JSONObject().put("type", "control_error").put("code", safeCode))
    }

    fun stopCall() {
        synchronized(this) {
            currentCallSessionId += 1L
            callSessionActive = false
            callHasVideo = false
        }
        executor.execute { cleanupCallInternal() }
    }

    private fun cleanupCallInternal() {
        callSessionActive = false
        callHasVideo = false

        if (torchEnabled) {
            runCatching { setCameraTorchEnabled(false) }
            torchEnabled = false
        }

        callCandidatesListener?.remove()
        callCandidatesListener = null
        callIceQueue.clear()

        callDataChannel?.let { dc ->
            runCatching {
                dc.unregisterObserver()
                dc.close()
                dc.dispose()
            }
        }
        callDataChannel = null
        lastSentLockState = null
        lastSentLockAtMs = 0L

        callCameraCapturer?.let { cap ->
            runCatching { cap.stopCapture() }
            runCatching { cap.dispose() }
        }
        callCameraCapturer = null

        callSurfaceHelper?.let { helper ->
            runCatching { helper.dispose() }
        }
        callSurfaceHelper = null

        callVideoTrack?.let { runCatching { it.dispose() } }
        callVideoTrack = null
        callVideoSource?.let { runCatching { it.dispose() } }
        callVideoSource = null

        callAudioTrack?.let { runCatching { it.dispose() } }
        callAudioTrack = null
        callAudioSource?.let { runCatching { it.dispose() } }
        callAudioSource = null

        callPc?.let { pc ->
            runCatching { pc.close() }
            runCatching { pc.dispose() }
        }
        callPc = null

        restoreAudioMode()
    }

    private fun configureAudioForCall(enableSpeaker: Boolean) {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (previousAudioMode == null) {
            previousAudioMode = audioManager.mode
            @Suppress("DEPRECATION")
            previousSpeakerphone = audioManager.isSpeakerphoneOn
        }
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = enableSpeaker
    }

    private fun restoreAudioMode() {
        val mode = previousAudioMode ?: return
        val speaker = previousSpeakerphone ?: false
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            audioManager.mode = mode
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = speaker
        }
        previousAudioMode = null
        previousSpeakerphone = null
    }

    // =========================================================================
    // TRANSMISSÃO DE TELA (signals/screen) — E cria offerSdp com papéis invertidos
    // =========================================================================

    fun startScreenShareOffer(
        roomCode: String,
        myUid: String,
        peerUid: String,
        mediaProjectionData: Intent,
        onPhaseChanged: (PeerConnPhase) -> Unit,
        onProjectionStoppedBySystem: () -> Unit,
        onFailed: (String) -> Unit
    ) {
        executor.execute {
            try {
                cleanupScreenInternal()
                val factory = ensureFactory()
                screenSessionActive = true
                screenRemoteAnswerApplied = false
                screenIceQueue.clear()
                emitPhase(onPhaseChanged, PeerConnPhase.CONNECTING)

                val capturer = ScreenCapturerAndroid(
                    mediaProjectionData,
                    object : MediaProjection.Callback() {
                        override fun onStop() {
                            Log.i(TAG, "MediaProjection stopped by user/system")
                            mainHandler.post { onProjectionStoppedBySystem() }
                        }
                    }
                )

                val (captureWidth, captureHeight) = computeScreenCaptureSize()
                val helper = SurfaceTextureHelper.create("HeScreenCaptureThread", getEglBaseContext())
                val source = factory.createVideoSource(true)
                capturer.initialize(helper, appContext, source.capturerObserver)
                capturer.startCapture(captureWidth, captureHeight, 15)

                screenCapturer = capturer
                screenSurfaceHelper = helper
                screenVideoSource = source

                val videoTrack = factory.createVideoTrack("he_screen_track", source).apply {
                    setEnabled(true)
                }
                screenVideoTrack = videoTrack

                val pc = factory.createPeerConnection(
                    WebRtcConfig.buildRtcConfiguration(),
                    object : PeerConnection.Observer {
                        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

                        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                            val phase = mapRtcPhase(screenPc?.connectionState(), state)
                            emitPhase(onPhaseChanged, phase)
                            if (phase == PeerConnPhase.FAILED) {
                                mainHandler.post {
                                    onFailed("Não foi possível estabelecer conexão P2P para a tela (verifique rede/TURN).")
                                }
                            }
                        }

                        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                            val phase = mapRtcPhase(newState, screenPc?.iceConnectionState())
                            emitPhase(onPhaseChanged, phase)
                            if (phase == PeerConnPhase.FAILED) {
                                mainHandler.post {
                                    onFailed("Falha na conexão P2P durante transmissão de tela.")
                                }
                            }
                        }

                        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit

                        override fun onIceCandidate(candidate: IceCandidate?) {
                            if (candidate == null || !screenSessionActive) return
                            roomRepository.addIceCandidate(
                                roomCode = roomCode,
                                channel = HeProtocol.SIGNAL_SCREEN,
                                fromUid = myUid,
                                candidate = candidate.sdp,
                                sdpMid = candidate.sdpMid,
                                sdpMLineIndex = candidate.sdpMLineIndex
                            )
                        }

                        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                        override fun onAddStream(stream: MediaStream?) = Unit
                        override fun onRemoveStream(stream: MediaStream?) = Unit
                        override fun onDataChannel(dc: DataChannel?) = Unit
                        override fun onRenegotiationNeeded() = Unit
                        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
                    }
                ) ?: run {
                    cleanupScreenInternal()
                    mainHandler.post { onFailed("Não foi possível criar PeerConnection para tela.") }
                    return@execute
                }
                screenPc = pc

                pc.addTrack(videoTrack, listOf("he_screen"))
                val screenDc = runCatching {
                    pc.createDataChannel(HeProtocol.DATA_CHANNEL_SCREEN_CONTROLS, DataChannel.Init())
                }.getOrNull()
                if (screenDc != null) {
                    attachScreenControlsDataChannel(screenDc)
                }

                roomRepository.clearCandidates(roomCode, HeProtocol.SIGNAL_SCREEN) {
                    executor.execute {
                        if (!screenSessionActive || screenPc !== pc) return@execute
                        screenCandidatesListener?.remove()
                        screenCandidatesListener = roomRepository.subscribeRemoteCandidates(
                            roomCode = roomCode,
                            channel = HeProtocol.SIGNAL_SCREEN,
                            myUid = myUid,
                            onCandidate = { candidate ->
                                executor.execute {
                                    if (!screenSessionActive || screenPc !== pc) return@execute
                                    addOrQueueCandidate(pc, screenIceQueue, candidate)
                                }
                            }
                        )

                        val offerConstraints = MediaConstraints().apply {
                            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
                            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
                        }

                        pc.createOffer(object : SimpleSdpObserver() {
                            override fun onCreateSuccess(offer: SessionDescription?) {
                                if (offer == null) {
                                    mainHandler.post { onFailed("Falha ao criar oferta de tela.") }
                                    return
                                }
                                if (offer.description.length > HeProtocol.MAX_SDP_LENGTH) {
                                    mainHandler.post { onFailed("SDP de tela excede 16 KB.") }
                                    return
                                }
                                pc.setLocalDescription(object : SimpleSdpObserver() {
                                    override fun onSetSuccess() {
                                        // Convenção do contrato: E inverte fromUid/toUid ao publicar offerSdp!
                                        roomRepository.writeSignal(
                                            roomCode = roomCode,
                                            channel = HeProtocol.SIGNAL_SCREEN,
                                            signal = SignalDoc(
                                                type = HeProtocol.TYPE_SCREEN_SHARE,
                                                status = HeProtocol.SIGNAL_STATUS_ACCEPTED,
                                                fromUid = myUid,
                                                toUid = peerUid,
                                                messageText = null,
                                                offerSdp = offer.description,
                                                answerSdp = null
                                            )
                                        ) { res ->
                                            res.onFailure { err ->
                                                mainHandler.post {
                                                    onFailed("Falha ao publicar oferta de tela: ${err.message}")
                                                }
                                            }
                                        }
                                    }

                                    override fun onSetFailure(error: String?) {
                                        mainHandler.post { onFailed("Erro ao definir SDP local da tela: $error") }
                                    }
                                }, offer)
                            }

                            override fun onCreateFailure(error: String?) {
                                mainHandler.post { onFailed("Erro ao criar oferta SDP da tela: $error") }
                            }
                        }, offerConstraints)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "startScreenShareOffer error", e)
                cleanupScreenInternal()
                mainHandler.post { onFailed("Falha ao iniciar captura de tela: ${e.message}") }
            }
        }
    }

    fun applyScreenAnswer(answerSdp: String, onError: (String) -> Unit) {
        executor.execute {
            val pc = screenPc ?: return@execute
            if (!screenSessionActive || screenRemoteAnswerApplied) return@execute
            screenRemoteAnswerApplied = true

            val remoteAnswer = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
            pc.setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    executor.execute {
                        if (!screenSessionActive || screenPc !== pc) return@execute
                        flushCandidateQueue(pc, screenIceQueue)
                    }
                }

                override fun onSetFailure(error: String?) {
                    screenRemoteAnswerApplied = false
                    mainHandler.post { onError("Erro ao aplicar resposta SDP da tela: $error") }
                }
            }, remoteAnswer)
        }
    }

    fun stopScreenShare() {
        executor.execute { cleanupScreenInternal() }
    }

    private fun cleanupScreenInternal() {
        screenSessionActive = false
        screenRemoteAnswerApplied = false

        screenCandidatesListener?.remove()
        screenCandidatesListener = null
        screenIceQueue.clear()

        screenCapturer?.let { cap ->
            runCatching { cap.stopCapture() }
            runCatching { cap.dispose() }
        }
        screenCapturer = null

        screenSurfaceHelper?.let { runCatching { it.dispose() } }
        screenSurfaceHelper = null

        screenVideoTrack?.let { runCatching { it.dispose() } }
        screenVideoTrack = null
        screenVideoSource?.let { runCatching { it.dispose() } }
        screenVideoSource = null

        screenDataChannel?.let { dc ->
            runCatching {
                dc.unregisterObserver()
                dc.close()
                dc.dispose()
            }
        }
        screenDataChannel = null

        screenPc?.let { pc ->
            runCatching { pc.close() }
            runCatching { pc.dispose() }
        }
        screenPc = null
    }

    private fun attachScreenControlsDataChannel(dc: DataChannel) {
        screenDataChannel?.let { old ->
            runCatching {
                old.unregisterObserver()
                old.close()
            }
        }
        screenDataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                Log.i(TAG, "screen_controls DataChannel state=${dc.state()}")
                if (dc.state() == DataChannel.State.OPEN) {
                    sendScreenControlMessage(
                        JSONObject()
                            .put("type", "remote_control_state")
                            .put("enabled", RemoteControlAccessibilityService.isServiceEnabled(appContext))
                    )
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || buffer.binary) return
                val data = buffer.data ?: return
                val bytes = ByteArray(data.remaining())
                data.get(bytes)
                val raw = String(bytes, Charsets.UTF_8)
                executor.execute { handleScreenControlCommand(raw) }
            }
        })
    }

    private fun handleScreenControlCommand(rawJson: String) {
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        when (json.optString("type")) {
            "remote_control_ping" -> {
                sendScreenControlMessage(
                    JSONObject()
                        .put("type", "remote_control_state")
                        .put("enabled", RemoteControlAccessibilityService.isServiceEnabled(appContext))
                )
            }
            "remote_tap" -> {
                if (!screenSessionActive) return
                if (!RemoteControlAccessibilityService.isServiceEnabled(appContext)) {
                    sendScreenControlMessage(
                        JSONObject()
                            .put("type", "remote_control_error")
                            .put("code", "accessibility_disabled")
                    )
                    return
                }
                val x = json.optDouble("x", Double.NaN)
                val y = json.optDouble("y", Double.NaN)
                if (!x.isFinite() || !y.isFinite()) return
                mainHandler.post {
                    RemoteControlAccessibilityService.performTap(x, y) { ok ->
                        if (!ok) {
                            sendScreenControlMessage(
                                JSONObject()
                                    .put("type", "remote_control_error")
                                    .put("code", "gesture_failed")
                            )
                        }
                    }
                }
            }
            "remote_swipe" -> {
                if (!screenSessionActive) return
                if (!RemoteControlAccessibilityService.isServiceEnabled(appContext)) {
                    sendScreenControlMessage(
                        JSONObject()
                            .put("type", "remote_control_error")
                            .put("code", "accessibility_disabled")
                    )
                    return
                }
                val arr = json.optJSONArray("points") ?: return
                if (arr.length() < 2) return
                val pts = mutableListOf<Pair<Double, Double>>()
                for (i in 0 until minOf(arr.length(), 32)) {
                    val item = arr.optJSONArray(i) ?: continue
                    val px = item.optDouble(0, Double.NaN)
                    val py = item.optDouble(1, Double.NaN)
                    if (px.isFinite() && py.isFinite()) {
                        pts.add(Pair(px, py))
                    }
                }
                if (pts.size < 2) return
                val dur = json.optLong("durationMs", 240L).coerceIn(80L, 1200L)
                mainHandler.post {
                    RemoteControlAccessibilityService.performSwipe(pts, dur) { ok ->
                        if (!ok) {
                            sendScreenControlMessage(
                                JSONObject()
                                    .put("type", "remote_control_error")
                                    .put("code", "gesture_failed")
                            )
                        }
                    }
                }
            }
            "remote_nav" -> {
                if (!screenSessionActive) return
                if (!RemoteControlAccessibilityService.isServiceEnabled(appContext)) {
                    sendScreenControlMessage(
                        JSONObject()
                            .put("type", "remote_control_error")
                            .put("code", "accessibility_disabled")
                    )
                    return
                }
                val action = json.optString("action", "")
                if (action != "back" && action != "home" && action != "recents") return
                mainHandler.post {
                    RemoteControlAccessibilityService.performGlobalNav(action) { ok ->
                        if (!ok) {
                            sendScreenControlMessage(
                                JSONObject()
                                    .put("type", "remote_control_error")
                                    .put("code", "gesture_failed")
                            )
                        }
                    }
                }
            }
        }
    }

    private fun sendScreenControlMessage(payload: JSONObject) {
        val dc = screenDataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        runCatching {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        }
    }

    private fun computeScreenCaptureSize(): Pair<Int, Int> {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val widthPx: Int
        val heightPx: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            widthPx = bounds.width()
            heightPx = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            widthPx = metrics.widthPixels
            heightPx = metrics.heightPixels
        }

        val maxSide = maxOf(widthPx, heightPx).coerceAtLeast(1)
        val scale = if (maxSide > 1280) 1280f / maxSide.toFloat() else 1f
        val scaledW = ((widthPx * scale).toInt() / 2 * 2).coerceAtLeast(360)
        val scaledH = ((heightPx * scale).toInt() / 2 * 2).coerceAtLeast(360)
        return Pair(scaledW, scaledH)
    }

    // =========================================================================
    // Helpers comuns
    // =========================================================================

    private fun addOrQueueCandidate(
        pc: PeerConnection,
        queue: IceCandidateQueue,
        payload: IceCandidatePayload
    ) {
        if (pc.remoteDescription == null) {
            queue.enqueue(payload)
            return
        }
        if (!queue.markSeen(payload)) return
        val ice = IceCandidate(payload.sdpMid, payload.sdpMLineIndex ?: 0, payload.candidate)
        runCatching { pc.addIceCandidate(ice) }
    }

    private fun flushCandidateQueue(pc: PeerConnection, queue: IceCandidateQueue) {
        if (pc.remoteDescription == null) return
        for (payload in queue.drain()) {
            val ice = IceCandidate(payload.sdpMid, payload.sdpMLineIndex ?: 0, payload.candidate)
            runCatching { pc.addIceCandidate(ice) }
        }
    }

    private fun mapRtcPhase(
        connState: PeerConnection.PeerConnectionState?,
        iceState: PeerConnection.IceConnectionState?
    ): PeerConnPhase {
        return when {
            connState == PeerConnection.PeerConnectionState.CONNECTED ||
                iceState == PeerConnection.IceConnectionState.CONNECTED ||
                iceState == PeerConnection.IceConnectionState.COMPLETED -> PeerConnPhase.CONNECTED
            connState == PeerConnection.PeerConnectionState.FAILED ||
                iceState == PeerConnection.IceConnectionState.FAILED -> PeerConnPhase.FAILED
            connState == PeerConnection.PeerConnectionState.CLOSED ||
                iceState == PeerConnection.IceConnectionState.CLOSED -> PeerConnPhase.CLOSED
            connState == PeerConnection.PeerConnectionState.DISCONNECTED ||
                iceState == PeerConnection.IceConnectionState.DISCONNECTED -> PeerConnPhase.RECONNECTING
            connState == PeerConnection.PeerConnectionState.CONNECTING ||
                iceState == PeerConnection.IceConnectionState.CHECKING ||
                iceState == PeerConnection.IceConnectionState.NEW -> PeerConnPhase.CONNECTING
            else -> PeerConnPhase.IDLE
        }
    }

    private fun emitPhase(callback: (PeerConnPhase) -> Unit, phase: PeerConnPhase) {
        mainHandler.post { callback(phase) }
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    companion object {
        private const val TAG = "HeWebRtc"
    }
}
