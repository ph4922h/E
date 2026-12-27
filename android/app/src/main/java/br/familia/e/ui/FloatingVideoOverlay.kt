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
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Minivisor flutuante personalizado do projeto E (substitui completamente o PiP nativo).
 *
 * Arquitetura de renderização:
 * - Usa TextureView + EglRenderer (em vez de SurfaceViewRenderer) para que o vídeo seja
 *   recortado de forma real pelos cantos arredondados via ViewOutlineProvider/clipToOutline,
 *   sem camada de superfície quadrada vazando pelas bordas.
 * - Durante o gesto de pinça com dois dedos, o root transparente se expande UMA única vez
 *   e o redimensionamento acontece exclusivamente na GPU (scaleX/scaleY/translationX/translationY),
 *   evitando fundo preto, piscadas, realocação da superfície EGL e relayouts a cada frame.
 * - Controles (blur leve, botão branco de expandir e símbolo X branco sem fundo/círculo)
 *   ficam ocultos inicialmente, aparecem juntos no toque simples e somem suavemente após 3 s.
 * - Fechamento exige 2 toques rápidos no X (1,5 s), silenciosamente e sem encerrar o WebRTC.
 */
class FloatingVideoOverlay(private val appContext: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootHost: FrameLayout? = null
    private var cardView: FrameLayout? = null
    private var videoView: RoundedTextureVideoView? = null
    private var blurScrimView: View? = null
    private var borderView: View? = null
    private var expandButton: ImageView? = null
    private var closeButton: ImageView? = null
    private var attachedTrack: VideoTrack? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var currentOnUserClosed: (() -> Unit)? = null

    private var aspectRatio: Float = 9f / 16f // largura / altura
    private var pendingAspectRatio: Float? = null
    private var desiredWidthPx: Int = 0
    private var cardLeftPx: Int = 0
    private var cardTopPx: Int = 0
    private var cardWidthPx: Int = 0
    private var cardHeightPx: Int = 0
    private var positionInitialized = false
    private var firstFrameRendered = false

    private var controlsVisible = false
    private var closeArmed = false
    private var isPinchActive = false
    private var isWindowFullscreen = false

    private val hideControlsRunnable = Runnable { setControlsVisible(false) }
    private val disarmCloseRunnable = Runnable { closeArmed = false }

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
        videoTrack: VideoTrack,
        eglBaseContext: EglBase.Context,
        onUserClosed: () -> Unit
    ) {
        mainHandler.post {
            if (!canDrawOverlays()) {
                dismissInternal()
                return@post
            }
            currentOnUserClosed = onUserClosed

            if (rootHost != null && attachedTrack === videoTrack) {
                return@post
            }

            if (rootHost != null && videoView != null) {
                val prev = attachedTrack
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
            cardWidthPx = initW
            cardHeightPx = initH

            val rawLeft = if (positionInitialized) cardLeftPx else screen.widthPx - initW - dp(14)
            val rawTop = if (positionInitialized) cardTopPx else screen.insetTopPx + dp(20)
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
            cardLeftPx = initLeft
            cardTopPx = initTop
            positionInitialized = true
            firstFrameRendered = false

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
                        firstFrameRendered = true
                        cardView?.setBackgroundColor(Color.TRANSPARENT)
                    }
                },
                onResolutionChanged = { rotW, rotH ->
                    mainHandler.post {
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

            // Botão branco de expandir (oculto inicialmente, aparece com o X e o blur por 3 s)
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
            // Oculto inicialmente; aparece junto com o botão expandir e o blur por 3 s.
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

            val card = FrameLayout(appContext).apply {
                setBackgroundColor(Color.rgb(16, 18, 22))
                outlineProvider = roundOutlineProvider
                clipToOutline = true
                elevation = dpF(8f)
                contentDescription = "Vídeo da chamada de H"
            }

            card.addView(
                textureVideo,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            card.addView(
                scrim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            card.addView(
                border,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            card.addView(
                expandBtn,
                FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER)
            )
            card.addView(
                closeBtn,
                FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(2)
                    marginEnd = dp(2)
                }
            )

            val host = FrameLayout(appContext).apply {
                setBackgroundColor(Color.TRANSPARENT)
                clipChildren = false
                clipToPadding = false
            }
            host.addView(
                card,
                FrameLayout.LayoutParams(initW, initH, Gravity.TOP or Gravity.START)
            )

            attachTouchController(host, card)

            try {
                windowManager.addView(host, params)
                rootHost = host
                cardView = card
                videoView = textureVideo
                blurScrimView = scrim
                borderView = border
                expandButton = expandBtn
                closeButton = closeBtn
                attachedTrack = videoTrack
                windowParams = params
                controlsVisible = false
                closeArmed = false
                isPinchActive = false
                isWindowFullscreen = false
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
        mainHandler.post {
            dismissInternal()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouchController(host: FrameLayout, card: FrameLayout) {
        val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop
        val minSpanPx = dpF(16f)

        var dragStartLeft = 0
        var dragStartTop = 0
        var dragStartRawX = 0f
        var dragStartRawY = 0f
        var lastCommittedX = Int.MIN_VALUE
        var lastCommittedY = Int.MIN_VALUE
        var dragging = false
        var multiTouchOccurred = false

        var pinchBaseW = 0
        var pinchBaseH = 0
        var pinchAnchorCenterX = 0f
        var pinchAnchorCenterY = 0f
        var pinchStartSpan = 0f
        var lastPinchTransform: FloatingVideoGeometry.ScaleTransform? = null
        var pinchScreenMetrics: ScreenMetrics? = null

        fun beginPinch(event: MotionEvent) {
            if (isPinchActive) return
            val params = windowParams ?: return
            val screen = readScreenMetrics()
            isPinchActive = true
            multiTouchOccurred = true
            dragging = false
            pinchScreenMetrics = screen
            pinchBaseW = cardWidthPx
            pinchBaseH = cardHeightPx
            pinchAnchorCenterX = cardLeftPx + cardWidthPx / 2f
            pinchAnchorCenterY = cardTopPx + cardHeightPx / 2f
            pinchStartSpan = if (event.pointerCount >= 2) {
                FloatingVideoGeometry.fingerSpan(
                    event.getX(0), event.getY(0), event.getX(1), event.getY(1)
                ).takeIf { it >= minSpanPx } ?: 0f
            } else {
                0f
            }
            lastPinchTransform = null

            // Esconde controles instantaneamente durante a pinça para não distorcer os ícones
            hideControlsImmediately()

            // Expande o host transparente UMA única vez para permitir escala fluida 100% na GPU
            if (!isWindowFullscreen) {
                isWindowFullscreen = true
                params.width = screen.widthPx
                params.height = screen.heightPx
                params.x = 0
                params.y = 0
                card.translationX = cardLeftPx.toFloat()
                card.translationY = cardTopPx.toFloat()
                runCatching { windowManager.updateViewLayout(host, params) }
            }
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

            val transform = FloatingVideoGeometry.computePinchTransform(
                baseWidthPx = pinchBaseW,
                baseHeightPx = pinchBaseH,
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
                insetTopPx = screen.insetTopPx,
                insetBottomPx = screen.insetBottomPx
            )
            lastPinchTransform = transform

            // Atualização pura de GPU RenderNode: zero IPC no WindowManager, zero relayout, zero fundo preto
            card.scaleX = transform.scale
            card.scaleY = transform.scale
            card.translationX = transform.translationX
            card.translationY = transform.translationY
        }

        fun finishPinch() {
            if (!isPinchActive) return
            val params = windowParams ?: return
            val screen = pinchScreenMetrics ?: readScreenMetrics()
            val transform = lastPinchTransform

            val bounds = if (transform != null) {
                FloatingVideoGeometry.finalizePinchBounds(
                    transform = transform,
                    aspectRatio = aspectRatio,
                    minWidthPx = dp(MIN_WIDTH_DP),
                    screenWidthPx = screen.widthPx,
                    screenHeightPx = screen.heightPx,
                    maxWidthFraction = MAX_WIDTH_FRACTION,
                    maxHeightFraction = MAX_HEIGHT_FRACTION,
                    minHeightPx = dp(MIN_HEIGHT_DP),
                    insetTopPx = screen.insetTopPx,
                    insetBottomPx = screen.insetBottomPx
                )
            } else {
                FloatingVideoGeometry.Bounds(cardLeftPx, cardTopPx, cardWidthPx, cardHeightPx)
            }

            isPinchActive = false
            isWindowFullscreen = false
            lastPinchTransform = null
            pinchScreenMetrics = null
            pinchStartSpan = 0f

            cardLeftPx = bounds.left
            cardTopPx = bounds.top
            cardWidthPx = bounds.width
            cardHeightPx = bounds.height
            desiredWidthPx = bounds.width

            // Restaura escala 1f e consolida o novo tamanho na janela compacta em uma única operação atômica
            card.scaleX = 1f
            card.scaleY = 1f
            card.translationX = 0f
            card.translationY = 0f
            val cardLp = (card.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(bounds.width, bounds.height, Gravity.TOP or Gravity.START)
            cardLp.width = bounds.width
            cardLp.height = bounds.height
            card.layoutParams = cardLp
            card.invalidateOutline()
            videoView?.invalidateOutline()
            videoView?.updateLayoutAspectRatio(bounds.width, bounds.height)

            params.width = bounds.width
            params.height = bounds.height
            params.x = bounds.left
            params.y = bounds.top
            lastCommittedX = bounds.left
            lastCommittedY = bounds.top
            runCatching { windowManager.updateViewLayout(host, params) }

            val pending = pendingAspectRatio
            if (pending != null) {
                pendingAspectRatio = null
                applyAspectRatioNow(pending)
            }
        }

        host.setOnTouchListener { _, event ->
            val params = windowParams ?: return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartLeft = cardLeftPx
                    dragStartTop = cardTopPx
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    lastCommittedX = cardLeftPx
                    lastCommittedY = cardTopPx
                    dragging = false
                    multiTouchOccurred = false
                    true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount >= 2) {
                        beginPinch(event)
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
                            left = dragStartLeft + dx,
                            top = dragStartTop + dy,
                            width = cardWidthPx,
                            height = cardHeightPx,
                            screenWidthPx = screen.widthPx,
                            screenHeightPx = screen.heightPx,
                            insetTopPx = screen.insetTopPx,
                            insetBottomPx = screen.insetBottomPx
                        )
                        if (nextLeft != lastCommittedX || nextTop != lastCommittedY) {
                            cardLeftPx = nextLeft
                            cardTopPx = nextTop
                            lastCommittedX = nextLeft
                            lastCommittedY = nextTop
                            params.x = nextLeft
                            params.y = nextTop
                            runCatching { windowManager.updateViewLayout(host, params) }
                        }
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
            // Renova a janela dos controles para permitir o segundo toque sem sumir no meio
            mainHandler.removeCallbacks(hideControlsRunnable)
            mainHandler.postDelayed(hideControlsRunnable, CONTROLS_AUTO_HIDE_MS)
            return
        }
        // Segundo toque rápido confirmado: fecha o minivisor sem encerrar a chamada WebRTC
        mainHandler.removeCallbacks(disarmCloseRunnable)
        mainHandler.removeCallbacks(hideControlsRunnable)
        val callback = currentOnUserClosed
        dismissInternal()
        callback?.invoke()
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

    private fun clearReferences() {
        rootHost = null
        cardView = null
        videoView = null
        blurScrimView = null
        borderView = null
        expandButton = null
        closeButton = null
        attachedTrack = null
        windowParams = null
        controlsVisible = false
        closeArmed = false
        isPinchActive = false
        isWindowFullscreen = false
        pendingAspectRatio = null
        firstFrameRendered = false
    }

    private fun updateAspectRatio(rotatedWidth: Int, rotatedHeight: Int) {
        if (rotatedWidth <= 0 || rotatedHeight <= 0) return
        val nextRatio = FloatingVideoGeometry.computeAspectRatio(rotatedWidth, rotatedHeight, aspectRatio)
        if (abs(nextRatio - aspectRatio) < 0.01f) return
        if (isPinchActive) {
            // Não disputa com o gesto de pinça; aplica assim que o usuário soltar os dedos
            pendingAspectRatio = nextRatio
            return
        }
        applyAspectRatioNow(nextRatio)
    }

    private fun applyAspectRatioNow(nextRatio: Float) {
        val host = rootHost ?: return
        val card = cardView ?: return
        val params = windowParams ?: return
        aspectRatio = nextRatio

        val screen = readScreenMetrics()
        val (newW, newH) = FloatingVideoGeometry.clampSizeForAspect(
            requestedWidthPx = desiredWidthPx.coerceAtLeast(cardWidthPx),
            aspectRatio = aspectRatio,
            minWidthPx = dp(MIN_WIDTH_DP),
            screenWidthPx = screen.widthPx,
            screenHeightPx = screen.heightPx,
            maxWidthFraction = MAX_WIDTH_FRACTION,
            maxHeightFraction = MAX_HEIGHT_FRACTION,
            minHeightPx = dp(MIN_HEIGHT_DP)
        )
        val (newLeft, newTop) = FloatingVideoGeometry.clampPosition(
            left = cardLeftPx,
            top = cardTopPx,
            width = newW,
            height = newH,
            screenWidthPx = screen.widthPx,
            screenHeightPx = screen.heightPx,
            insetTopPx = screen.insetTopPx,
            insetBottomPx = screen.insetBottomPx
        )
        if (newW != cardWidthPx || newH != cardHeightPx || newLeft != cardLeftPx || newTop != cardTopPx) {
            cardWidthPx = newW
            cardHeightPx = newH
            desiredWidthPx = newW
            cardLeftPx = newLeft
            cardTopPx = newTop
            val cardLp = (card.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(newW, newH, Gravity.TOP or Gravity.START)
            cardLp.width = newW
            cardLp.height = newH
            card.layoutParams = cardLp
            card.invalidateOutline()
            videoView?.invalidateOutline()
            videoView?.updateLayoutAspectRatio(newW, newH)
            params.width = newW
            params.height = newH
            params.x = newLeft
            params.y = newTop
            runCatching { windowManager.updateViewLayout(host, params) }
        }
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

        fun updateLayoutAspectRatio(width: Int, height: Int) {
            if (released || width <= 0 || height <= 0) return
            eglRenderer.setLayoutAspectRatio(width.toFloat() / height.toFloat())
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
        const val CONTROLS_AUTO_HIDE_MS = 3000L
        const val CLOSE_CONFIRM_WINDOW_MS = 1500L
    }
}
