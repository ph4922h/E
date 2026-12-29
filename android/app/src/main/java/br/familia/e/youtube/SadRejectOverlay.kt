package br.familia.e.youtube

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import br.familia.e.R
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * Animação leve de ~20 imagens pequenas (corações partidos e flores murchas)
 * saindo diretamente da área do botão "Não", caindo suavemente e sumindo
 * de forma aleatória próximo ao botão.
 */
class SadRejectBurstView(
    context: Context,
    private val anchorScreenX: Float,
    private val anchorScreenY: Float,
    private val anchorWidthPx: Float,
    private val anchorHeightPx: Float,
    private val onFinished: () -> Unit = {}
) : View(context) {

    private data class Particle(
        val useHeart: Boolean,
        val startOffsetX: Float,
        val startOffsetY: Float,
        val sizePx: Float,
        val fallDistancePx: Float,
        val driftXPx: Float,
        val swayAmpPx: Float,
        val startRotDeg: Float,
        val spinDeg: Float,
        val delayMs: Float,
        val durationMs: Float,
        val fadeStartFrac: Float
    )

    private val brokenHeartBmp: Bitmap? = runCatching {
        BitmapFactory.decodeResource(context.resources, R.drawable.ic_sad_broken_heart)
    }.getOrNull()

    private val wiltedRoseBmp: Bitmap? = runCatching {
        BitmapFactory.decodeResource(context.resources, R.drawable.ic_sad_wilted_rose)
    }.getOrNull()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val particles: List<Particle>
    private val totalDurationMs = 1650L
    private var elapsedMs = 0f
    private var animator: ValueAnimator? = null
    private var finishedReported = false

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false

        val rnd = Random.Default
        val safeW = anchorWidthPx.coerceAtLeast(dpF(96f))
        val safeH = anchorHeightPx.coerceAtLeast(dpF(40f))
        val count = 20
        particles = List(count) { idx ->
            val useHeart = if (idx < 10) idx % 2 == 0 else rnd.nextBoolean()
            Particle(
                useHeart = useHeart,
                startOffsetX = (rnd.nextFloat() - 0.5f) * safeW * 0.92f,
                startOffsetY = (rnd.nextFloat() - 0.45f) * safeH * 0.55f,
                sizePx = dpF(16f + rnd.nextFloat() * 8f),
                fallDistancePx = dpF(56f + rnd.nextFloat() * 82f),
                driftXPx = (rnd.nextFloat() - 0.5f) * dpF(58f),
                swayAmpPx = dpF(3f + rnd.nextFloat() * 6f),
                startRotDeg = (rnd.nextFloat() - 0.5f) * 32f,
                spinDeg = (rnd.nextFloat() - 0.5f) * 56f,
                delayMs = rnd.nextFloat() * 220f,
                durationMs = 820f + rnd.nextFloat() * 560f,
                fadeStartFrac = 0.25f + rnd.nextFloat() * 0.35f
            )
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimation()
    }

    override fun onDetachedFromWindow() {
        animator?.let {
            it.removeAllListeners()
            it.cancel()
        }
        animator = null
        super.onDetachedFromWindow()
    }

    fun startAnimation() {
        if (animator != null) return
        val anim = ValueAnimator.ofFloat(0f, totalDurationMs.toFloat()).apply {
            duration = totalDurationMs
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                elapsedMs = va.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!finishedReported) {
                        finishedReported = true
                        onFinished()
                    }
                }
            })
        }
        animator = anim
        anim.start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val baseX = anchorScreenX - loc[0]
        val baseY = anchorScreenY - loc[1]

        for (p in particles) {
            val localElapsed = elapsedMs - p.delayMs
            if (localElapsed < 0f || localElapsed >= p.durationMs) continue

            val t = (localElapsed / p.durationMs).coerceIn(0f, 1f)
            val fallEase = t.pow(1.25f)
            val sway = sin(t * Math.PI * 2.2).toFloat() * p.swayAmpPx
            val cx = baseX + p.startOffsetX + p.driftXPx * t + sway
            val cy = baseY + p.startOffsetY + p.fallDistancePx * fallEase

            val alpha = when {
                t < 0.12f -> t / 0.12f
                t < p.fadeStartFrac -> 1f
                else -> {
                    val fadeT = (t - p.fadeStartFrac) / (1f - p.fadeStartFrac).coerceAtLeast(0.05f)
                    (1f - fadeT).pow(1.3f)
                }
            }.coerceIn(0f, 1f)
            if (alpha <= 0.01f) continue

            val bmp = (if (p.useHeart) brokenHeartBmp else wiltedRoseBmp)
                ?: brokenHeartBmp
                ?: wiltedRoseBmp
                ?: continue

            val aspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
            val drawW: Float
            val drawH: Float
            if (aspect >= 1f) {
                drawW = p.sizePx
                drawH = p.sizePx / aspect
            } else {
                drawH = p.sizePx
                drawW = p.sizePx * aspect
            }

            matrix.reset()
            matrix.postScale(drawW / bmp.width.toFloat(), drawH / bmp.height.toFloat())
            matrix.postTranslate(-drawW / 2f, -drawH / 2f)
            matrix.postRotate(p.startRotDeg + p.spinDeg * t)
            matrix.postTranslate(cx, cy)

            paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, matrix, paint)
        }
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        )
}

object SadRejectBurstOverlay {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun launch(
        context: Context,
        anchorScreenX: Float,
        anchorScreenY: Float,
        anchorWidthPx: Float,
        anchorHeightPx: Float
    ) {
        val appContext = context.applicationContext
        if (!Settings.canDrawOverlays(appContext)) return
        mainHandler.post {
            val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            lateinit var burstView: SadRejectBurstView
            burstView = SadRejectBurstView(
                context = appContext,
                anchorScreenX = anchorScreenX,
                anchorScreenY = anchorScreenY,
                anchorWidthPx = anchorWidthPx,
                anchorHeightPx = anchorHeightPx,
                onFinished = {
                    runCatching { wm.removeViewImmediate(burstView) }
                        .onFailure { runCatching { wm.removeView(burstView) } }
                }
            )
            runCatching { wm.addView(burstView, params) }
        }
    }
}
