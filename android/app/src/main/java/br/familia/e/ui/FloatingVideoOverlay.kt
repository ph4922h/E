package br.familia.e.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import br.familia.e.MainActivity
import br.familia.e.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/**
 * Minivisor flutuante personalizado do projeto E (substitui completamente o PiP nativo).
 * Recursos:
 * - Exibido sobre a tela inicial e outros apps via TYPE_APPLICATION_OVERLAY.
 * - Redimensionamento suave por gesto de pinça com 2 dedos, preservando proporção.
 * - Movimentação com 1 dedo mantendo o tamanho escolhido dentro dos limites da tela.
 * - Toque simples: efeito blur leve + botão branco de expandir por ~3 s, sumindo suavemente.
 * - Botão X no canto superior direito: exige dois toques rápidos (1,5 s) para fechar.
 *   Fechar o minivisor NÃO encerra a chamada WebRTC.
 */
class FloatingVideoOverlay(private val appContext: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var containerView: FrameLayout? = null
    private var videoWrapper: FrameLayout? = null
    private var renderer: SurfaceViewRenderer? = null
    private var blurScrimView: View? = null
    private var expandButton: ImageView? = null
    private var closeButton: ImageView? = null
    private var attachedTrack: VideoTrack? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentOnUserClosed: (() -> Unit)? = null

    private var aspectRatio: Float = 9f / 16f // largura / altura
    private var desiredWidthPx: Int = 0
    private var controlsVisible = false
    private var closeArmed = false

    private val hideControlsRunnable = Runnable { setControlsVisible(false) }
    private val disarmCloseRunnable = Runnable { setCloseArmed(false) }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isShowing(): Boolean = containerView != null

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

            if (containerView != null && attachedTrack === videoTrack) {
                return@post
            }

            if (containerView != null && renderer != null) {
                val prev = attachedTrack
                attachedTrack = videoTrack
                if (prev != null) {
                    runCatching { prev.removeSink(renderer) }
                }
                runCatching { videoTrack.addSink(renderer) }
                return@post
            }

            dismissInternal()

            val cornerRadiusPx = dpF(16f)
            if (desiredWidthPx <= 0) {
                desiredWidthPx = dp(132)
            }
            val (initW, initH) = clampSizeForAspect(desiredWidthPx, aspectRatio)
            desiredWidthPx = initW

            val params = WindowManager.LayoutParams(
                initW,
                initH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(14)
                y = dp(48)
            }

            val surfaceRenderer = SurfaceViewRenderer(appContext).apply {
                init(eglBaseContext, object : RendererCommon.RendererEvents {
                    override fun onFirstFrameRendered() = Unit
                    override fun onFrameResolutionChanged(
                        videoWidth: Int,
                        videoHeight: Int,
                        rotation: Int
                    ) {
                        mainHandler.post {
                            updateAspectRatio(videoWidth, videoHeight, rotation)
                        }
                    }
                })
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                setEnableHardwareScaler(true)
                setMirror(false)
            }

            val wrapper = FrameLayout(appContext).apply {
                setBackgroundColor(Color.BLACK)
            }
            wrapper.addView(
                surfaceRenderer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            // Scrim leve de apoio para dispositivos sem RenderEffect (API < 31) e reforço discreto no API 31+
            val scrim = View(appContext).apply {
                setBackgroundColor(Color.argb(90, 8, 10, 14))
                alpha = 0f
                visibility = View.GONE
                isClickable = false
            }

            // Botão branco de expandir (exibido por 3s após toque simples no visor)
            val expandBtn = ImageView(appContext).apply {
                setImageResource(R.drawable.ic_expand_fullscreen)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                contentDescription = "Expandir chamada"
                val pad = dp(11)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(72, 0, 0, 0))
                }
                alpha = 0f
                visibility = View.GONE
                setOnClickListener {
                    mainHandler.removeCallbacks(hideControlsRunnable)
                    mainHandler.removeCallbacks(disarmCloseRunnable)
                    openMainApp()
                }
            }

            // Botão X no canto superior direito (exige 2 toques rápidos em até 1,5 s para fechar)
            val closeBtn = ImageView(appContext).apply {
                setImageResource(R.drawable.ic_close_mini)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                contentDescription = "Fechar minivisor (toque duas vezes)"
                val pad = dp(7)
                setPadding(pad, pad, pad, pad)
                background = createCloseBg(armed = false)
                setOnClickListener {
                    handleCloseButtonTap()
                }
            }

            val container = FrameLayout(appContext).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = cornerRadiusPx
                    setColor(Color.BLACK)
                    setStroke(dp(1), Color.argb(46, 255, 255, 255))
                }
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                    }
                }
                clipToOutline = true
                elevation = dpF(10f)
                contentDescription = "Vídeo da chamada de H"
            }

            container.addView(
                wrapper,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            container.addView(
                scrim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            container.addView(
                expandBtn,
                FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER)
            )
            container.addView(
                closeBtn,
                FrameLayout.LayoutParams(dp(34), dp(34), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(6)
                    marginEnd = dp(6)
                }
            )

            // Gestos: pinça (2 dedos) redimensiona mantendo proporção; arraste (1 dedo) move; toque simples ativa blur+expandir
            val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop
            var initialX = 0
            var initialY = 0
            var initialTouchX = 0f
            var initialTouchY = 0f
            var dragging = false
            var scalingOccurred = false

            val scaleDetector = ScaleGestureDetector(
                appContext,
                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                        scalingOccurred = true
                        return true
                    }

                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                        val currentParams = layoutParams ?: return false
                        val factor = detector.scaleFactor.coerceIn(0.85f, 1.18f)
                        val targetW = (currentParams.width * factor).toInt()
                        val (newW, newH) = clampSizeForAspect(targetW, aspectRatio)
                        if (newW != currentParams.width || newH != currentParams.height) {
                            // Mantém centro visual aproximado durante o gesto de pinça
                            val deltaW = newW - currentParams.width
                            val deltaH = newH - currentParams.height
                            currentParams.width = newW
                            currentParams.height = newH
                            currentParams.x = currentParams.x - deltaW / 2
                            currentParams.y = currentParams.y - deltaH / 2
                            clampPosition(currentParams)
                            desiredWidthPx = newW
                            runCatching { windowManager.updateViewLayout(container, currentParams) }
                        }
                        return true
                    }
                }
            )

            container.setOnTouchListener { _, event ->
                val currentParams = layoutParams ?: return@setOnTouchListener false
                scaleDetector.onTouchEvent(event)

                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = currentParams.x
                        initialY = currentParams.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        dragging = false
                        scalingOccurred = false
                        true
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        scalingOccurred = true
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (event.pointerCount > 1 || scaleDetector.isInProgress || scalingOccurred) {
                            return@setOnTouchListener true
                        }
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            currentParams.x = initialX - dx // Gravity.END: x cresce para a esquerda
                            currentParams.y = initialY + dy
                            clampPosition(currentParams)
                            runCatching { windowManager.updateViewLayout(container, currentParams) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragging && !scalingOccurred) {
                            // Toque simples exibe o blur leve + botão branco de expandir por ~3 segundos
                            triggerControlsOverlay()
                        }
                        dragging = false
                        scalingOccurred = false
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        scalingOccurred = false
                        true
                    }
                    else -> false
                }
            }

            try {
                runCatching { videoTrack.addSink(surfaceRenderer) }
                windowManager.addView(container, params)
                containerView = container
                videoWrapper = wrapper
                renderer = surfaceRenderer
                blurScrimView = scrim
                expandButton = expandBtn
                closeButton = closeBtn
                attachedTrack = videoTrack
                layoutParams = params
                controlsVisible = false
                closeArmed = false
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding floating video overlay: ${e.message}")
                runCatching { videoTrack.removeSink(surfaceRenderer) }
                runCatching { surfaceRenderer.release() }
                containerView = null
                videoWrapper = null
                renderer = null
                blurScrimView = null
                expandButton = null
                closeButton = null
                attachedTrack = null
                layoutParams = null
            }
        }
    }

    fun dismiss() {
        mainHandler.post {
            dismissInternal()
        }
    }

    private fun handleCloseButtonTap() {
        if (!closeArmed) {
            setCloseArmed(true)
            mainHandler.removeCallbacks(disarmCloseRunnable)
            mainHandler.postDelayed(disarmCloseRunnable, CLOSE_CONFIRM_WINDOW_MS)
            return
        }
        // Segundo toque rápido confirmado: remove o minivisor sem encerrar a chamada WebRTC
        mainHandler.removeCallbacks(disarmCloseRunnable)
        mainHandler.removeCallbacks(hideControlsRunnable)
        val callback = currentOnUserClosed
        dismissInternal()
        callback?.invoke()
    }

    private fun setCloseArmed(armed: Boolean) {
        closeArmed = armed
        closeButton?.background = createCloseBg(armed = armed)
    }

    private fun createCloseBg(armed: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(
                if (armed) Color.argb(220, 220, 38, 38) else Color.argb(115, 0, 0, 0)
            )
            if (armed) {
                setStroke(dp(1), Color.argb(230, 255, 255, 255))
            }
        }

    private fun triggerControlsOverlay() {
        setControlsVisible(true)
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.postDelayed(hideControlsRunnable, CONTROLS_AUTO_HIDE_MS)
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        val wrapper = videoWrapper
        val scrim = blurScrimView
        val expandBtn = expandButton
        if (visible) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                wrapper?.setRenderEffect(
                    RenderEffect.createBlurEffect(10f, 10f, Shader.TileMode.CLAMP)
                )
            }
            scrim?.animate()?.cancel()
            expandBtn?.animate()?.cancel()
            scrim?.visibility = View.VISIBLE
            expandBtn?.visibility = View.VISIBLE
            scrim?.animate()?.alpha(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.45f else 0.78f)
                ?.setDuration(180L)
                ?.start()
            expandBtn?.animate()?.alpha(1f)?.setDuration(180L)?.start()
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                wrapper?.setRenderEffect(null)
            }
            scrim?.animate()?.cancel()
            expandBtn?.animate()?.cancel()
            scrim?.animate()?.alpha(0f)?.setDuration(260L)?.withEndAction {
                if (!controlsVisible) scrim.visibility = View.GONE
            }?.start()
            expandBtn?.animate()?.alpha(0f)?.setDuration(260L)?.withEndAction {
                if (!controlsVisible) expandBtn.visibility = View.GONE
            }?.start()
        }
    }

    private fun dismissInternal() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.removeCallbacks(disarmCloseRunnable)
        val view = containerView
        val r = renderer
        val track = attachedTrack
        containerView = null
        videoWrapper = null
        renderer = null
        blurScrimView = null
        expandButton = null
        closeButton = null
        attachedTrack = null
        layoutParams = null
        controlsVisible = false
        closeArmed = false

        if (track != null && r != null) {
            runCatching { track.removeSink(r) }
        }
        if (view != null) {
            runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { runCatching { windowManager.removeView(view) } }
        }
        if (r != null) {
            runCatching { r.release() }
        }
    }

    private fun updateAspectRatio(videoWidth: Int, videoHeight: Int, rotation: Int) {
        val container = containerView ?: return
        val params = layoutParams ?: return
        if (videoWidth <= 0 || videoHeight <= 0) return

        val rotated = rotation == 90 || rotation == 270
        val effW = if (rotated) videoHeight else videoWidth
        val effH = if (rotated) videoWidth else videoHeight
        aspectRatio = (effW.toFloat() / effH.toFloat()).coerceIn(0.48f, 2.0f)

        val (newW, newH) = clampSizeForAspect(desiredWidthPx.coerceAtLeast(params.width), aspectRatio)
        if (params.width != newW || params.height != newH) {
            params.width = newW
            params.height = newH
            desiredWidthPx = newW
            clampPosition(params)
            runCatching { windowManager.updateViewLayout(container, params) }
        }
    }

    private fun clampSizeForAspect(requestedWidthPx: Int, ratio: Float): Pair<Int, Int> {
        val metrics = appContext.resources.displayMetrics
        val minW = dp(MIN_WIDTH_DP)
        val maxWByScreen = (metrics.widthPixels * MAX_WIDTH_FRACTION).toInt().coerceAtLeast(minW)
        val maxHByScreen = (metrics.heightPixels * MAX_HEIGHT_FRACTION).toInt().coerceAtLeast(dp(MIN_WIDTH_DP))
        val maxWByHeight = (maxHByScreen * ratio).toInt().coerceAtLeast(minW)
        val maxW = min(maxWByScreen, maxWByHeight).coerceAtLeast(minW)

        val finalW = requestedWidthPx.coerceIn(minW, maxW)
        val finalH = max(dp(72), (finalW / ratio).toInt()).coerceAtMost(maxHByScreen)
        return finalW to finalH
    }

    private fun clampPosition(params: WindowManager.LayoutParams) {
        val metrics = appContext.resources.displayMetrics
        val maxX = (metrics.widthPixels - params.width).coerceAtLeast(0)
        val minY = dp(24)
        val maxY = (metrics.heightPixels - params.height - dp(24)).coerceAtLeast(minY)
        params.x = params.x.coerceIn(0, maxX)
        params.y = params.y.coerceIn(minY, maxY)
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

    companion object {
        private const val TAG = "HeFloatingVideo"
        private const val MIN_WIDTH_DP = 96
        private const val MAX_WIDTH_FRACTION = 0.82f
        private const val MAX_HEIGHT_FRACTION = 0.65f
        const val CONTROLS_AUTO_HIDE_MS = 3000L
        const val CLOSE_CONFIRM_WINDOW_MS = 1500L
    }
}
