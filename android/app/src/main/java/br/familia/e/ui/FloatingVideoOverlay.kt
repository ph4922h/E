package br.familia.e.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import br.familia.e.MainActivity
import br.familia.e.R
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Minivisor flutuante personalizado do projeto E (substitui completamente o PiP nativo).
 *
 * Arquitetura (opção 1 — zero salto de composição no SurfaceFlinger):
 * - Mantém uma ÚNICA janela compacta TYPE_APPLICATION_OVERLAY do início ao fim.
 * - NUNCA expande a janela para tela cheia, NUNCA alterna params.x entre 0 e cardLeft,
 *   e NUNCA usa translationX/translationY ou scaleX/scaleY para compensar janela.
 * - Tanto a pinça (2 dedos) quanto o arraste (1 dedo) gravam apenas os bounds desejados
 *   e consolidam no máximo 1 atualização de WindowManager.updateViewLayout por VSYNC
 *   via Choreographer.
 * - Usa TextureView + EglRenderer (sem SurfaceView) com clipToOutline real para manter
 *   cantos arredondados verdadeiros e vídeo visível sem fundo preto durante o redimensionamento.
 */
class FloatingVideoOverlay(private val appContext: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val choreographer = Choreographer.getInstance()
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val overlayGeneration = AtomicLong(0L)

    private var rootHost: FrameLayout? = null
    private var videoView: RoundedTextureVideoView? = null
    private var blurScrimView: View? = null
    private var borderView: View? = null
    private var expandButton: ImageView? = null
    private var closeButton: ImageView? = null
    private var attachedTrack: VideoTrack? = null
    private var activeSessionId: Long = 0L
    private var windowParams: WindowManager.LayoutParams? = null
    private var currentOnUserClosed: ((Long) -> Unit)? = null

    private var aspectRatio: Float = 9f / 16f // largura / altura
    private var pendingAspectRatio: Float? = null
    private var desiredWidthPx: Int = 0

    // Estado coerente da janela compacta (única fonte de verdade)
    private var committedLeftPx: Int = 0
    private var committedTopPx: Int = 0
    private var committedWidthPx: Int = 0
    private var committedHeightPx: Int = 0
    private var compactScreenLeftPx: Int = 0
    private var compactScreenTopPx: Int = 0
    private var compactOriginOffsetX: Int = 0
    private var compactOriginOffsetY: Int = 0
    private var positionInitialized = false

    // Coalescência de atualizações via Choreographer (máximo 1 updateViewLayout por VSYNC)
    private var pendingBounds: FloatingVideoGeometry.Bounds? = null
    private var frameUpdateScheduled = false

    // Estado de gesto de pinça
    private var isPinchActive = false
    private var pinchBaseW = 0
    private var pinchAnchorCenterX = 0f
    private var pinchAnchorCenterY = 0f
    private var pinchStartSpan = 0f
    private var pinchEffectiveInsetTop = 0
    private var pinchEffectiveInsetBottom = 0
    private var pinchScreenMetrics: ScreenMetrics? = null

    private var controlsVisible = false
    private var closeArmed = false

    private val hideControlsRunnable = Runnable { setControlsVisible(false) }
    private val disarmCloseRunnable = Runnable { closeArmed = false }

    private val frameCallback = Choreographer.FrameCallback {
        frameUpdateScheduled = false
        commitPendingBounds()
    }

    private data class ScreenMetrics(
        val widthPx: Int,
        val heightPx: Int,
        val insetTopPx: Int,
        val insetBottomPx: Int
    )

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isShowing(): Boolean = rootHost != null

    @SuppressLint("ClickableViewAccessibility")
    fun show(
        sessionId: Long,
        videoTrack: VideoTrack,
        eglBaseContext: EglBase.Context,
        onUserClosed: (Long) -> Unit
    ) {
        val gen = overlayGeneration.incrementAndGet()
        mainHandler.post {
            // Descarta qualquer chamada show() superada por um dismiss() ou nova sessão
            if (overlayGeneration.get() != gen) return@post
            if (!canDrawOverlays()) {
                dismissInternal()
                return@post
            }
            currentOnUserClosed = onUserClosed

            if (rootHost != null && activeSessionId == sessionId && attachedTrack === videoTrack) {
                return@post
            }

            if (rootHost != null && videoView != null) {
                val prev = attachedTrack
                activeSessionId = sessionId
                attachedTrack = videoTrack
                if (prev != null) {
                    runCatching { prev.removeSink(videoView) }
                }
                runCatching { videoTrack.addSink(videoView) }
                return@post
            }

            dismissInternal()

            val screen = readScreenMetrics()
            val cornerRadiusPx = dpF(CORNER_RADIUS_DP)
            if (desiredWidthPx <= 0) {
                desiredWidthPx = dp(DEFAULT_WIDTH_DP)
            }
            val (initW, initH) = FloatingVideoGeometry.clampSizeForAspect(
                requestedWidthPx = desiredWidthPx,
                aspectRatio = aspectRatio,
                minWidthPx = dp(MIN_WIDTH_DP),
                screenWidthPx = screen.widthPx,
                screenHeightPx = screen.heightPx,
                maxWidthFraction = MAX_WIDTH_FRACTION,
                maxHeightFraction = MAX_HEIGHT_FRACTION,
                minHeightPx = dp(MIN_HEIGHT_DP)
            )
            desiredWidthPx = initW

            val rawLeft = if (positionInitialized) committedLeftPx else screen.widthPx - initW - dp(14)
            val rawTop = if (positionInitialized) committedTopPx else screen.insetTopPx + dp(20)
            val (initLeft, initTop) = FloatingVideoGeometry.clampPosition(
                left = rawLeft,
                top = rawTop,
                width = initW,
                height = initH,
                screenWidthPx = screen.widthPx,
                screenHeightPx = screen.heightPx,
                insetTopPx = screen.insetTopPx,
                insetBottomPx = screen.insetBottomPx
            )
            committedLeftPx = initLeft
            committedTopPx = initTop
            committedWidthPx = initW
            committedHeightPx = initH
            compactScreenLeftPx = initLeft
            compactScreenTopPx = initTop
            positionInitialized = true

            val params = WindowManager.LayoutParams(
                initW,
                initH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initLeft
                y = initTop
            }

            val roundOutlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }

            val textureVideo = RoundedTextureVideoView(
                context = appContext,
                eglBaseContext = eglBaseContext,
                initialAspectRatio = aspectRatio,
                onFirstFrame = {
                    mainHandler.post {
                        if (overlayGeneration.get() != gen) return@post
                        rootHost?.setBackgroundColor(Color.TRANSPARENT)
                    }
                },
                onResolutionChanged = { rotW, rotH ->
                    mainHandler.post {
                        if (overlayGeneration.get() != gen) return@post
                        updateAspectRatio(rotW, rotH)
                    }
                }
            ).apply {
                isOpaque = false
                outlineProvider = roundOutlineProvider
                clipToOutline = true
            }

            // Scrim sutil durante exibição dos controles (e fallback leve em API < 31)
            val scrim = View(appContext).apply {
                setBackgroundColor(Color.argb(92, 8, 10, 14))
                alpha = 0f
                visibility = View.GONE
                isClickable = false
                isFocusable = false
            }

            // Contorno fino e discreto acompanhando exatamente o recorte arredondado
            val border = View(appContext).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = cornerRadiusPx
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), Color.argb(46, 255, 255, 255))
                }
                isClickable = false
                isFocusable = false
            }

            // Botão branco de expandir (oculto inicialmente; aparece com o X e o blur por 2 s)
            val expandBtn = ImageView(appContext).apply {
                setImageResource(R.drawable.ic_expand_fullscreen)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                contentDescription = "Expandir chamada"
                val pad = dp(11)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(64, 0, 0, 0))
                }
                alpha = 0f
                visibility = View.GONE
                setOnClickListener {
                    mainHandler.removeCallbacks(hideControlsRunnable)
                    mainHandler.removeCallbacks(disarmCloseRunnable)
                    closeArmed = false
                    openMainApp()
                }
            }

            // Símbolo X exclusivamente branco (sem círculo, sem fundo e sem contorno)
            // Oculto inicialmente; aparece junto com o botão expandir e o blur por 2 s.
            val closeBtn = ImageView(appContext).apply {
                setImageResource(R.drawable.ic_close_mini)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                contentDescription = "Fechar minivisor"
                val pad = dp(9)
                setPadding(pad, pad, pad, pad)
                background = null
                alpha = 0f
                visibility = View.GONE
                setOnClickListener {
                    handleCloseButtonTap()
                }
            }

            // Única view raiz compacta: recorte real via clipToOutline + TextureView
            val host = FrameLayout(appContext).apply {
                setBackgroundColor(Color.rgb(16, 18, 22))
                outlineProvider = roundOutlineProvider
                clipToOutline = true
                elevation = dpF(8f)
                contentDescription = "Vídeo da chamada de H"
            }

            host.addView(
                textureVideo,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            host.addView(
                scrim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            host.addView(
                border,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            host.addView(
                expandBtn,
                FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER)
            )
            host.addView(
                closeBtn,
                FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(2)
                    marginEnd = dp(2)
                }
            )

            attachTouchController(host)

            try {
                windowManager.addView(host, params)
                rootHost = host
                videoView = textureVideo
                blurScrimView = scrim
                borderView = border
                expandButton = expandBtn
                closeButton = closeBtn
                activeSessionId = sessionId
                attachedTrack = videoTrack
                windowParams = params
                controlsVisible = false
                closeArmed = false
                cancelPendingFrameUpdate()
                resetPinchState()
                runCatching { videoTrack.addSink(textureVideo) }
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding floating video overlay: ${e.message}")
                runCatching { videoTrack.removeSink(textureVideo) }
                runCatching { textureVideo.releaseResources() }
                clearReferences()
            }
        }
    }

    fun dismiss() {
        // Incrementa o token imediatamente para cancelar qualquer show() pendente na fila
        overlayGeneration.incrementAndGet()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissInternal()
        } else {
            mainHandler.post {
                dismissInternal()
            }
        }
    }

    private fun scheduleBoundsUpdate(screenBounds: FloatingVideoGeometry.Bounds) {
        pendingBounds = screenBounds
        if (!frameUpdateScheduled) {
            frameUpdateScheduled = true
            choreographer.postFrameCallback(frameCallback)
        }
    }

    private fun cancelPendingFrameUpdate() {
        if (frameUpdateScheduled) {
            choreographer.removeFrameCallback(frameCallback)
            frameUpdateScheduled = false
        }
        pendingBounds = null
    }

    /**
     * Única função que aplica posição e tamanho na janela compacta do WindowManager,
     * executada no máximo 1 vez por VSYNC via Choreographer.
     */
    private fun commitPendingBounds() {
        val target = pendingBounds ?: return
        pendingBounds = null
        val host = rootHost ?: return
        val params = windowParams ?: return

        val paramLeft = target.left - compactOriginOffsetX
        val paramTop = target.top - compactOriginOffsetY
        val posChanged = paramLeft != committedLeftPx || paramTop != committedTopPx
        val sizeChanged = target.width != committedWidthPx || target.height != committedHeightPx
        if (!posChanged && !sizeChanged) return

        committedLeftPx = paramLeft
        committedTopPx = paramTop
        compactScreenLeftPx = target.left
        compactScreenTopPx = target.top
        committedWidthPx = target.width
        committedHeightPx = target.height
        desiredWidthPx = target.width

        params.x = paramLeft
        params.y = paramTop
        params.width = target.width
        params.height = target.height
        runCatching { windowManager.updateViewLayout(host, params) }

        if (sizeChanged) {
            host.invalidateOutline()
            videoView?.invalidateOutline()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouchController(host: FrameLayout) {
        val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop
        val minSpanPx = dpF(16f)

        var dragStartScreenLeft = 0
        var dragStartScreenTop = 0
        var dragStartRawX = 0f
        var dragStartRawY = 0f
        var dragging = false
        var multiTouchOccurred = false

        fun syncWindowOrigin(params: WindowManager.LayoutParams) {
            val loc = IntArray(2)
            host.getLocationOnScreen(loc)
            compactScreenLeftPx = loc[0]
            compactScreenTopPx = loc[1]
            compactOriginOffsetX = loc[0] - params.x
            compactOriginOffsetY = loc[1] - params.y
        }

        fun beginPinch(event: MotionEvent, params: WindowManager.LayoutParams) {
            if (isPinchActive) return
            syncWindowOrigin(params)
            val screen = readScreenMetrics()

            isPinchActive = true
            multiTouchOccurred = true
            dragging = false
            pinchScreenMetrics = screen
            pinchBaseW = committedWidthPx
            // Âncora fixa no centro físico atual: somente o tamanho muda durante o gesto
            pinchAnchorCenterX = compactScreenLeftPx + committedWidthPx / 2f
            pinchAnchorCenterY = compactScreenTopPx + committedHeightPx / 2f
            // Evita empurrar o visor para dentro caso já esteja próximo a uma borda/barra
            pinchEffectiveInsetTop = minOf(screen.insetTopPx, compactScreenTopPx.coerceAtLeast(0))
            val distBottom = (screen.heightPx - (compactScreenTopPx + committedHeightPx)).coerceAtLeast(0)
            pinchEffectiveInsetBottom = minOf(screen.insetBottomPx, distBottom)
            pinchStartSpan = if (event.pointerCount >= 2) {
                FloatingVideoGeometry.fingerSpan(
                    event.getX(0), event.getY(0), event.getX(1), event.getY(1)
                ).takeIf { it >= minSpanPx } ?: 0f
            } else {
                0f
            }

            // Oculta controles imediatamente para não comprimir ou deslocar ícones durante a pinça
            hideControlsImmediately()
        }

        fun updatePinch(event: MotionEvent) {
            if (!isPinchActive || event.pointerCount < 2) return
            val screen = pinchScreenMetrics ?: readScreenMetrics()
            val currentSpan = FloatingVideoGeometry.fingerSpan(
                event.getX(0), event.getY(0), event.getX(1), event.getY(1)
            )
            if (currentSpan < minSpanPx) return
            if (pinchStartSpan <= 0f) {
                pinchStartSpan = currentSpan
                return
            }

            val nextBounds = FloatingVideoGeometry.computeCompactPinchBounds(
                baseWidthPx = pinchBaseW,
                anchorCenterX = pinchAnchorCenterX,
                anchorCenterY = pinchAnchorCenterY,
                startSpanPx = pinchStartSpan,
                currentSpanPx = currentSpan,
                aspectRatio = aspectRatio,
                minWidthPx = dp(MIN_WIDTH_DP),
                screenWidthPx = screen.widthPx,
                screenHeightPx = screen.heightPx,
                maxWidthFraction = MAX_WIDTH_FRACTION,
                maxHeightFraction = MAX_HEIGHT_FRACTION,
                minHeightPx = dp(MIN_HEIGHT_DP),
                insetTopPx = pinchEffectiveInsetTop,
                insetBottomPx = pinchEffectiveInsetBottom
            )
            scheduleBoundsUpdate(nextBounds)
        }

        fun finishPinch() {
            if (!isPinchActive) return
            isPinchActive = false
            pinchStartSpan = 0f
            pinchScreenMetrics = null

            val pending = pendingAspectRatio
            if (pending != null) {
                pendingAspectRatio = null
                // Aplica eventual mudança de orientação do vídeo remoto somente após a pinça
                applyAspectRatioNow(pending)
            }
        }

        host.setOnTouchListener { _, event ->
            val params = windowParams ?: return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    syncWindowOrigin(params)
                    dragStartScreenLeft = compactScreenLeftPx
                    dragStartScreenTop = compactScreenTopPx
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    dragging = false
                    multiTouchOccurred = false
                    true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount >= 2) {
                        beginPinch(event, params)
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (isPinchActive) {
                        updatePinch(event)
                        return@setOnTouchListener true
                    }
                    if (multiTouchOccurred || event.pointerCount > 1) {
                        return@setOnTouchListener true
                    }
                    val dx = (event.rawX - dragStartRawX).roundToInt()
                    val dy = (event.rawY - dragStartRawY).roundToInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val screen = readScreenMetrics()
                        val (nextLeft, nextTop) = FloatingVideoGeometry.clampPosition(
                            left = dragStartScreenLeft + dx,
                            top = dragStartScreenTop + dy,
                            width = committedWidthPx,
                            height = committedHeightPx,
                            screenWidthPx = screen.widthPx,
                            screenHeightPx = screen.heightPx,
                            insetTopPx = screen.insetTopPx,
                            insetBottomPx = screen.insetBottomPx
                        )
                        scheduleBoundsUpdate(
                            FloatingVideoGeometry.Bounds(
                                left = nextLeft,
                                top = nextTop,
                                width = committedWidthPx,
                                height = committedHeightPx
                            )
                        )
                    }
                    true
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    if (isPinchActive && event.pointerCount <= 2) {
                        finishPinch()
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isPinchActive) {
                        finishPinch()
                    } else if (!dragging && !multiTouchOccurred) {
                        triggerControlsOverlay()
                    }
                    dragging = false
                    multiTouchOccurred = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (isPinchActive) {
                        finishPinch()
                    }
                    dragging = false
                    multiTouchOccurred = false
                    true
                }

                else -> false
            }
        }
    }

    private fun handleCloseButtonTap() {
        if (!closeArmed) {
            // Primeiro toque: prepara confirmação silenciosamente (sem círculo vermelho, sem aviso)
            closeArmed = true
            mainHandler.removeCallbacks(disarmCloseRunnable)
            mainHandler.postDelayed(disarmCloseRunnable, CLOSE_CONFIRM_WINDOW_MS)
            // Renova a janela de 2 segundos para permitir o segundo toque sem sumir no meio
            mainHandler.removeCallbacks(hideControlsRunnable)
            mainHandler.postDelayed(hideControlsRunnable, CONTROLS_AUTO_HIDE_MS)
            return
        }
        // Segundo toque rápido confirmado: fecha o minivisor sem encerrar a chamada WebRTC
        mainHandler.removeCallbacks(disarmCloseRunnable)
        mainHandler.removeCallbacks(hideControlsRunnable)
        val callback = currentOnUserClosed
        val sessionId = activeSessionId
        overlayGeneration.incrementAndGet()
        dismissInternal()
        callback?.invoke(sessionId)
    }

    private fun triggerControlsOverlay() {
        setControlsVisible(true)
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.postDelayed(hideControlsRunnable, CONTROLS_AUTO_HIDE_MS)
    }

    private fun hideControlsImmediately() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.removeCallbacks(disarmCloseRunnable)
        controlsVisible = false
        closeArmed = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            videoView?.setRenderEffect(null)
        }
        blurScrimView?.let {
            it.animate().cancel()
            it.alpha = 0f
            it.visibility = View.GONE
        }
        expandButton?.let {
            it.animate().cancel()
            it.alpha = 0f
            it.visibility = View.GONE
        }
        closeButton?.let {
            it.animate().cancel()
            it.alpha = 0f
            it.visibility = View.GONE
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        val video = videoView
        val scrim = blurScrimView
        val expandBtn = expandButton
        val closeBtn = closeButton
        if (visible) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                video?.setRenderEffect(
                    RenderEffect.createBlurEffect(BLUR_RADIUS_PX, BLUR_RADIUS_PX, Shader.TileMode.CLAMP)
                )
            }
            scrim?.animate()?.cancel()
            expandBtn?.animate()?.cancel()
            closeBtn?.animate()?.cancel()
            scrim?.visibility = View.VISIBLE
            expandBtn?.visibility = View.VISIBLE
            closeBtn?.visibility = View.VISIBLE
            scrim?.animate()
                ?.alpha(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.36f else 0.72f)
                ?.setDuration(CONTROLS_FADE_IN_MS)
                ?.start()
            expandBtn?.animate()?.alpha(1f)?.setDuration(CONTROLS_FADE_IN_MS)?.start()
            closeBtn?.animate()?.alpha(1f)?.setDuration(CONTROLS_FADE_IN_MS)?.start()
        } else {
            mainHandler.removeCallbacks(disarmCloseRunnable)
            closeArmed = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                video?.setRenderEffect(null)
            }
            scrim?.animate()?.cancel()
            expandBtn?.animate()?.cancel()
            closeBtn?.animate()?.cancel()
            scrim?.animate()?.alpha(0f)?.setDuration(CONTROLS_FADE_OUT_MS)?.withEndAction {
                if (!controlsVisible) scrim.visibility = View.GONE
            }?.start()
            expandBtn?.animate()?.alpha(0f)?.setDuration(CONTROLS_FADE_OUT_MS)?.withEndAction {
                if (!controlsVisible) expandBtn.visibility = View.GONE
            }?.start()
            closeBtn?.animate()?.alpha(0f)?.setDuration(CONTROLS_FADE_OUT_MS)?.withEndAction {
                if (!controlsVisible) closeBtn.visibility = View.GONE
            }?.start()
        }
    }

    private fun dismissInternal() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.removeCallbacks(disarmCloseRunnable)
        cancelPendingFrameUpdate()
        val host = rootHost
        val video = videoView
        val track = attachedTrack
        blurScrimView?.animate()?.cancel()
        expandButton?.animate()?.cancel()
        closeButton?.animate()?.cancel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            video?.setRenderEffect(null)
        }
        clearReferences()

        if (track != null && video != null) {
            runCatching { track.removeSink(video) }
        }
        if (host != null) {
            runCatching { windowManager.removeViewImmediate(host) }
                .onFailure { runCatching { windowManager.removeView(host) } }
        }
        if (video != null) {
            runCatching { video.releaseResources() }
        }
    }

    private fun resetPinchState() {
        isPinchActive = false
        pinchStartSpan = 0f
        pinchScreenMetrics = null
    }

    private fun clearReferences() {
        rootHost = null
        videoView = null
        blurScrimView = null
        borderView = null
        expandButton = null
        closeButton = null
        attachedTrack = null
        activeSessionId = 0L
        windowParams = null
        controlsVisible = false
        closeArmed = false
        pendingAspectRatio = null
        resetPinchState()
    }

    private fun updateAspectRatio(rotatedWidth: Int, rotatedHeight: Int) {
        if (rotatedWidth <= 0 || rotatedHeight <= 0) return
        val nextRatio = FloatingVideoGeometry.computeAspectRatio(rotatedWidth, rotatedHeight, aspectRatio)
        if (abs(nextRatio - aspectRatio) < 0.01f) return
        if (isPinchActive) {
            pendingAspectRatio = nextRatio
            return
        }
        applyAspectRatioNow(nextRatio)
    }

    private fun applyAspectRatioNow(nextRatio: Float) {
        if (rootHost == null || windowParams == null) return
        aspectRatio = nextRatio

        val screen = readScreenMetrics()
        val baseW = pendingBounds?.width ?: committedWidthPx
        val baseH = pendingBounds?.height ?: committedHeightPx
        val baseLeft = pendingBounds?.left ?: compactScreenLeftPx
        val baseTop = pendingBounds?.top ?: compactScreenTopPx
        val (newW, newH) = FloatingVideoGeometry.clampSizeForAspect(
            requestedWidthPx = desiredWidthPx.coerceAtLeast(baseW),
            aspectRatio = aspectRatio,
            minWidthPx = dp(MIN_WIDTH_DP),
            screenWidthPx = screen.widthPx,
            screenHeightPx = screen.heightPx,
            maxWidthFraction = MAX_WIDTH_FRACTION,
            maxHeightFraction = MAX_HEIGHT_FRACTION,
            minHeightPx = dp(MIN_HEIGHT_DP)
        )
        val (newScreenLeft, newScreenTop) = FloatingVideoGeometry.clampPosition(
            left = baseLeft,
            top = baseTop,
            width = newW,
            height = newH,
            screenWidthPx = screen.widthPx,
            screenHeightPx = screen.heightPx,
            insetTopPx = minOf(screen.insetTopPx, baseTop.coerceAtLeast(0)),
            insetBottomPx = minOf(
                screen.insetBottomPx,
                (screen.heightPx - (baseTop + baseH)).coerceAtLeast(0)
            )
        )
        scheduleBoundsUpdate(
            FloatingVideoGeometry.Bounds(
                left = newScreenLeft,
                top = newScreenTop,
                width = newW,
                height = newH
            )
        )
    }

    private fun readScreenMetrics(): ScreenMetrics {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val bounds = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            val top = maxOf(insets.top, dp(12))
            val bottom = maxOf(insets.bottom, dp(12))
            return ScreenMetrics(
                widthPx = bounds.width().coerceAtLeast(dp(MIN_WIDTH_DP)),
                heightPx = bounds.height().coerceAtLeast(dp(MIN_HEIGHT_DP)),
                insetTopPx = top,
                insetBottomPx = bottom
            )
        }
        val dm = appContext.resources.displayMetrics
        return ScreenMetrics(
            widthPx = dm.widthPixels.coerceAtLeast(dp(MIN_WIDTH_DP)),
            heightPx = dm.heightPixels.coerceAtLeast(dp(MIN_HEIGHT_DP)),
            insetTopPx = dp(24),
            insetBottomPx = dp(24)
        )
    }

    private fun openMainApp() {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        runCatching { appContext.startActivity(intent) }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics
        ).toInt()

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            appContext.resources.displayMetrics
        )

    /**
     * Renderizador WebRTC baseado em TextureView + EglRenderer.
     * Mantém a superfície EGL ativa durante redimensionamentos e respeita clipToOutline.
     */
    private class RoundedTextureVideoView(
        context: Context,
        eglBaseContext: EglBase.Context,
        initialAspectRatio: Float,
        private val onFirstFrame: () -> Unit,
        private val onResolutionChanged: (rotatedWidth: Int, rotatedHeight: Int) -> Unit
    ) : TextureView(context), TextureView.SurfaceTextureListener, VideoSink {
        private val eglRenderer = EglRenderer("HeFloatingVideoEgl")

        @Volatile
        private var released = false

        @Volatile
        private var eglSurfaceActive = false

        @Volatile
        private var notifiedFirstFrame = false

        @Volatile
        private var lastRotatedW = 0

        @Volatile
        private var lastRotatedH = 0

        init {
            eglRenderer.init(eglBaseContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
            eglRenderer.setMirror(false)
            eglRenderer.setLayoutAspectRatio(initialAspectRatio)
            surfaceTextureListener = this
        }

        override fun onFrame(frame: VideoFrame) {
            if (released) return
            if (!notifiedFirstFrame) {
                notifiedFirstFrame = true
                onFirstFrame()
            }
            val rotW = frame.rotatedWidth
            val rotH = frame.rotatedHeight
            if (rotW > 0 && rotH > 0 && (rotW != lastRotatedW || rotH != lastRotatedH)) {
                lastRotatedW = rotW
                lastRotatedH = rotH
                onResolutionChanged(rotW, rotH)
            }
            eglRenderer.onFrame(frame)
        }

        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            if (released) return
            eglSurfaceActive = true
            eglRenderer.createEglSurface(surface)
            if (width > 0 && height > 0) {
                eglRenderer.setLayoutAspectRatio(width.toFloat() / height.toFloat())
            }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            // Apenas ajusta a proporção de recorte — não recria a superfície EGL
            if (released || width <= 0 || height <= 0) return
            eglRenderer.setLayoutAspectRatio(width.toFloat() / height.toFloat())
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            if (eglSurfaceActive) {
                eglSurfaceActive = false
                val latch = CountDownLatch(1)
                eglRenderer.releaseEglSurface { latch.countDown() }
                runCatching { latch.await(500L, TimeUnit.MILLISECONDS) }
            }
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

        fun releaseResources() {
            if (released) return
            released = true
            surfaceTextureListener = null
            if (eglSurfaceActive) {
                eglSurfaceActive = false
                val latch = CountDownLatch(1)
                eglRenderer.releaseEglSurface { latch.countDown() }
                runCatching { latch.await(500L, TimeUnit.MILLISECONDS) }
            }
            runCatching { eglRenderer.release() }
        }
    }

    companion object {
        private const val TAG = "HeFloatingVideo"
        private const val CORNER_RADIUS_DP = 16f
        private const val DEFAULT_WIDTH_DP = 132
        private const val MIN_WIDTH_DP = 96
        private const val MIN_HEIGHT_DP = 72
        private const val MAX_WIDTH_FRACTION = 0.82f
        private const val MAX_HEIGHT_FRACTION = 0.65f
        private const val BLUR_RADIUS_PX = 10f
        private const val CONTROLS_FADE_IN_MS = 180L
        private const val CONTROLS_FADE_OUT_MS = 260L
        const val CONTROLS_AUTO_HIDE_MS = 2000L
        const val CLOSE_CONFIRM_WINDOW_MS = 1500L
    }
}
