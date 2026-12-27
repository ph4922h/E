package br.familia.e.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import br.familia.e.MainActivity
import kotlin.math.abs
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/**
 * Mini visor flutuante (TYPE_APPLICATION_OVERLAY) exibido no canto superior direito
 * quando uma chamada de vídeo de H está ativa e o app E não está em primeiro plano nem em PiP.
 * Exibe EXCLUSIVAMENTE o vídeo remoto recebido de H — nunca a interface do app E.
 */
class FloatingVideoOverlay(private val appContext: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var containerView: FrameLayout? = null
    private var renderer: SurfaceViewRenderer? = null
    private var attachedTrack: VideoTrack? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isShowing(): Boolean = containerView != null

    @SuppressLint("ClickableViewAccessibility")
    fun show(videoTrack: VideoTrack, eglBaseContext: EglBase.Context) {
        mainHandler.post {
            if (!canDrawOverlays()) {
                dismissInternal()
                return@post
            }

            // Evita recriar renderer se o mesmo VideoTrack já estiver anexado
            if (containerView != null && attachedTrack === videoTrack) {
                return@post
            }

            // Se já existe janela mas mudou o track, apenas troca o sink sem piscar a janela
            if (containerView != null && renderer != null) {
                val prevTrack = attachedTrack
                attachedTrack = videoTrack
                if (prevTrack != null) {
                    runCatching { prevTrack.removeSink(renderer) }
                }
                runCatching { videoTrack.addSink(renderer) }
                return@post
            }

            dismissInternal()

            val widthPx = dp(116)
            val heightPx = dp(164)
            val marginEndPx = dp(14)
            val marginTopPx = dp(48)
            val cornerRadiusPx = dpF(16f)

            val params = WindowManager.LayoutParams(
                widthPx,
                heightPx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = marginEndPx
                y = marginTopPx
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

            val container = FrameLayout(appContext).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = cornerRadiusPx
                    setColor(Color.BLACK)
                    setStroke(dp(1), Color.argb(60, 255, 255, 255))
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
                surfaceRenderer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop
            var initialX = 0
            var initialY = 0
            var initialTouchX = 0f
            var initialTouchY = 0f
            var dragging = false

            container.setOnTouchListener { _, event ->
                val currentParams = layoutParams ?: return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = currentParams.x
                        initialY = currentParams.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            val metrics = appContext.resources.displayMetrics
                            // Gravity.END: x cresce para a esquerda
                            currentParams.x = (initialX - dx).coerceIn(0, (metrics.widthPixels - currentParams.width).coerceAtLeast(0))
                            currentParams.y = (initialY + dy).coerceIn(dp(24), (metrics.heightPixels - currentParams.height - dp(24)).coerceAtLeast(dp(24)))
                            runCatching { windowManager.updateViewLayout(container, currentParams) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragging) {
                            openMainApp()
                        }
                        true
                    }
                    else -> false
                }
            }

            try {
                runCatching { videoTrack.addSink(surfaceRenderer) }
                windowManager.addView(container, params)
                containerView = container
                renderer = surfaceRenderer
                attachedTrack = videoTrack
                layoutParams = params
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding floating video overlay: ${e.message}")
                runCatching { videoTrack.removeSink(surfaceRenderer) }
                runCatching { surfaceRenderer.release() }
                containerView = null
                renderer = null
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

    private fun dismissInternal() {
        val view = containerView
        val r = renderer
        val track = attachedTrack
        containerView = null
        renderer = null
        attachedTrack = null
        layoutParams = null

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
        val ratio = (effW.toFloat() / effH.toFloat()).coerceIn(0.55f, 1.8f)

        val targetW: Int
        val targetH: Int
        if (ratio >= 1f) {
            targetW = dp(164)
            targetH = (targetW / ratio).toInt().coerceIn(dp(92), dp(164))
        } else {
            targetH = dp(164)
            targetW = (targetH * ratio).toInt().coerceIn(dp(92), dp(164))
        }

        if (params.width != targetW || params.height != targetH) {
            params.width = targetW
            params.height = targetH
            runCatching { windowManager.updateViewLayout(container, params) }
        }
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
    }
}
