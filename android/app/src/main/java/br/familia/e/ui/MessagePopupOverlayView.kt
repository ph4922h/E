package br.familia.e.ui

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
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Layout
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import br.familia.e.R
import br.familia.e.data.MessageChunkUtils
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Componente visual único para pop-up de mensagens vindas de H:
 * utilizado tanto em primeiro plano (SessionOverlays) quanto em segundo plano
 * (FloatingConsentOverlay sobre outros apps e durante transmissão de tela).
 *
 * - Sem título ("Mensagem de Celular H" removido).
 * - Sem caixa/fundo próprio ao redor do texto (usa o fundo do card).
 * - Limite máximo de altura vertical com rolagem manual por arrastar.
 * - Botão de coração pixel art transparente (sem quadrado/ripple preto).
 * - Ao tocar, envia confirmação imediata (protegida contra toques duplos),
 *   apaga card/texto/fundo, encolhe o coração principal até sumir e dispara
 *   uma explosão de corações pequenos em 360° com duração exata de 3500 ms.
 */
class MessagePopupOverlayView(
    context: Context,
    messageText: String,
    private val onConfirmImmediate: () -> Unit,
    private val onAnimationStarted: () -> Unit = {},
    private val onAnimationComplete: () -> Unit
) : FrameLayout(context) {

    private val confirmed = AtomicBoolean(false)
    private val completed = AtomicBoolean(false)
    private var animator: ValueAnimator? = null

    private val scrimView: View
    private val cardView: LinearLayout
    private val heartButton: ImageView
    private val fireworkView: HeartFireworkCanvasView

    private val heartBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(context.resources, R.drawable.ic_pixel_heart)
    }.getOrNull()

    init {
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false
        isClickable = true
        isFocusable = true

        // 1. Fundo escurecido suave (desaparece junto com o card ao tocar no coração)
        scrimView = View(context).apply {
            setBackgroundColor(Color.argb(128, 0, 0, 0))
            isClickable = false
        }
        addView(scrimView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 2. Card centralizado: sem título, sem fundo interno para o texto, rolagem com altura máxima
        val metrics = context.resources.displayMetrics
        val cardWidth = min((metrics.widthPixels * 0.88f).toInt(), dp(360))
        val innerTextWidth = (cardWidth - dp(44)).coerceAtLeast(dp(120))
        val maxScrollHeight = min((metrics.heightPixels * 0.42f).toInt(), dp(260))

        cardView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(22f)
                setColor(Color.parseColor("#161A22"))
                setStroke(dp(1), Color.argb(28, 255, 255, 255))
            }
            val padH = dp(22)
            val padTop = dp(22)
            val padBottom = dp(16)
            setPadding(padH, padTop, padH, padBottom)
            elevation = dp(12).toFloat()
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
        }

        // Para mensagens gigantes (ex.: múltiplas partes / > 24.000 caracteres),
        // usa ListView reciclável em segmentos para manter baixo uso de memória e rolagem fluida.
        val textContainer: View = if (messageText.length > GIANT_MESSAGE_CHAR_THRESHOLD) {
            val segments = MessageChunkUtils.splitIntoDisplaySegments(messageText, maxSegmentChars = 1200)
            val listView = MaxHeightListView(context, maxScrollHeight).apply {
                divider = null
                dividerHeight = 0
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                isScrollbarFadingEnabled = true
                overScrollMode = View.OVER_SCROLL_NEVER
                clipChildren = true
                clipToPadding = true
                setBackgroundColor(Color.TRANSPARENT)
                selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                adapter = object : ArrayAdapter<String>(context, 0, segments) {
                    override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                        val tv = (convertView as? TextView) ?: TextView(context).apply {
                            layoutParams = android.widget.AbsListView.LayoutParams(
                                LayoutParams.MATCH_PARENT,
                                LayoutParams.WRAP_CONTENT
                            )
                            maxWidth = innerTextWidth
                            setTextColor(Color.parseColor("#E8EAED"))
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                            setLineSpacing(dpF(4f), 1f)
                            setBackgroundColor(Color.TRANSPARENT)
                            setPadding(0, dp(2), 0, dp(2))
                            gravity = Gravity.START
                            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
                                hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                            }
                        }
                        tv.text = getItem(position).orEmpty()
                        return tv
                    }
                }
            }
            listView
        } else {
            val scrollView = MaxHeightScrollView(context, maxScrollHeight).apply {
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                isScrollbarFadingEnabled = true
                overScrollMode = View.OVER_SCROLL_NEVER
                clipChildren = true
                clipToPadding = true
                setBackgroundColor(Color.TRANSPARENT)
            }

            val messageView = TextView(context).apply {
                text = messageText
                maxWidth = innerTextWidth
                setTextColor(Color.parseColor("#E8EAED"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setLineSpacing(dpF(4f), 1f)
                setBackgroundColor(Color.TRANSPARENT)
                setPadding(0, dp(2), 0, dp(4))
                gravity = Gravity.CENTER_HORIZONTAL
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
                    hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                }
            }
            scrollView.addView(
                messageView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
            scrollView
        }

        // Contêiner transparente do coração (sem ripple, sem selector, sem quadrado preto)
        val heartContainer = FrameLayout(context).apply {
            background = null
            clipChildren = false
            clipToPadding = false
        }

        heartButton = ImageView(context).apply {
            background = null
            defaultFocusHighlightEnabled = false
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            contentDescription = "Confirmar mensagem"
            if (heartBitmap != null) {
                setImageBitmap(heartBitmap)
            } else {
                setImageResource(R.drawable.ic_pixel_heart)
            }
            setOnClickListener { triggerHeartExplosion() }
        }
        heartContainer.setOnClickListener { triggerHeartExplosion() }

        // Coração (56x50 dp, preservando a proporção 256:230 de vermelho.png)
        // com área de toque mínima acessível de 48 dp de altura.
        heartContainer.minimumHeight = dp(48)
        heartContainer.addView(
            heartButton,
            LayoutParams(dp(56), dp(50), Gravity.CENTER)
        )

        cardView.addView(
            textContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(14)
            }
        )
        cardView.addView(
            heartContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        addView(
            cardView,
            LayoutParams(cardWidth, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        // 3. Camada full-screen da explosão (por cima de tudo para que nenhuma partícula seja cortada ou escondida)
        fireworkView = HeartFireworkCanvasView(context, heartBitmap).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        addView(fireworkView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun isAnimating(): Boolean = confirmed.get() && !completed.get()

    private fun triggerHeartExplosion() {
        if (!confirmed.compareAndSet(false, true)) return

        // Dispara confirmação imediatamente (sem duplicar em toques rápidos)
        onConfirmImmediate()
        onAnimationStarted()

        // Torna o container passivo para toques enquanto as partículas voam pela tela
        isClickable = false
        isFocusable = false
        heartButton.isEnabled = false
        heartButton.isClickable = false
        (heartButton.parent as? View)?.isClickable = false

        // Calcula o centro exato do coração principal na tela
        val rootLoc = IntArray(2)
        val heartLoc = IntArray(2)
        getLocationOnScreen(rootLoc)
        heartButton.getLocationOnScreen(heartLoc)

        val centerX = (heartLoc[0] - rootLoc[0]) + heartButton.width / 2f
        val centerY = (heartLoc[1] - rootLoc[1]) + heartButton.height / 2f
        val heartW = heartButton.width.toFloat().coerceAtLeast(dpF(56f))
        val heartH = heartButton.height.toFloat().coerceAtLeast(dpF(50f))
        val minScreenDim = min(width, height).toFloat()
            .takeIf { it > 0f }
            ?: min(
                context.resources.displayMetrics.widthPixels,
                context.resources.displayMetrics.heightPixels
            ).toFloat()

        // Esconde o ImageView estático e assume o desenho suave no Canvas full-screen
        heartButton.visibility = View.INVISIBLE
        fireworkView.configure(
            centerX = centerX,
            centerY = centerY,
            baseHeartWidth = heartW,
            baseHeartHeight = heartH,
            specs = HeartFireworkSimulation.generateParticles(
                originRadiusPx = min(heartW, heartH) * 0.45f,
                minScreenDimPx = minScreenDim
            )
        )
        fireworkView.visibility = View.VISIBLE

        val anim = ValueAnimator.ofFloat(0f, HeartFireworkSimulation.TOTAL_DURATION_MS.toFloat()).apply {
            duration = HeartFireworkSimulation.TOTAL_DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val elapsedMs = (va.animatedValue as Float).toLong()
                val frame = HeartFireworkSimulation.evaluate(elapsedMs, fireworkView.specs)
                cardView.alpha = frame.cardAlpha
                cardView.scaleX = frame.cardScale
                cardView.scaleY = frame.cardScale
                scrimView.alpha = frame.scrimAlpha
                fireworkView.updateFrame(frame)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (completed.compareAndSet(false, true)) {
                        cardView.alpha = 0f
                        scrimView.alpha = 0f
                        fireworkView.visibility = View.GONE
                        onAnimationComplete()
                    }
                }
            })
        }
        animator = anim
        anim.start()
    }

    override fun onDetachedFromWindow() {
        animator?.let { anim ->
            anim.removeAllListeners()
            anim.cancel()
        }
        animator = null
        super.onDetachedFromWindow()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        )

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val child = getChildAt(0) as? TextView
            if (child != null) {
                val availWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
                    .coerceAtLeast(1)
                val childWidthSpec = MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST)
                val fullHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                child.measure(childWidthSpec, fullHeightSpec)
                val needsScroll = child.measuredHeight > maxHeightPx
                val desiredGravity = if (needsScroll) Gravity.START else Gravity.CENTER_HORIZONTAL
                val desiredAlignment = if (needsScroll) {
                    View.TEXT_ALIGNMENT_VIEW_START
                } else {
                    View.TEXT_ALIGNMENT_CENTER
                }
                if (child.gravity != desiredGravity || child.textAlignment != desiredAlignment) {
                    child.gravity = desiredGravity
                    child.textAlignment = desiredAlignment
                }
            }
            val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cappedSpec)
            if (measuredHeight > maxHeightPx) {
                setMeasuredDimension(measuredWidth, maxHeightPx)
            }
        }

        override fun onTouchEvent(ev: MotionEvent?): Boolean {
            parent?.requestDisallowInterceptTouchEvent(true)
            return super.onTouchEvent(ev)
        }
    }

    private class MaxHeightListView(
        context: Context,
        private val maxHeightPx: Int
    ) : ListView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cappedSpec)
            if (measuredHeight > maxHeightPx) {
                setMeasuredDimension(measuredWidth, maxHeightPx)
            }
        }

        override fun onTouchEvent(ev: MotionEvent?): Boolean {
            parent?.requestDisallowInterceptTouchEvent(true)
            return super.onTouchEvent(ev)
        }
    }

    companion object {
        private const val GIANT_MESSAGE_CHAR_THRESHOLD = 24_000
    }

    private class HeartFireworkCanvasView(
        context: Context,
        private val bitmap: Bitmap?
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val matrix = Matrix()

        private var centerX: Float = 0f
        private var centerY: Float = 0f
        private var baseW: Float = 1f
        private var baseH: Float = 1f
        var specs: List<HeartParticleSpec> = emptyList()
            private set
        private var currentFrame: HeartFireworkFrame? = null

        init {
            setBackgroundColor(Color.TRANSPARENT)
        }

        fun configure(
            centerX: Float,
            centerY: Float,
            baseHeartWidth: Float,
            baseHeartHeight: Float,
            specs: List<HeartParticleSpec>
        ) {
            this.centerX = centerX
            this.centerY = centerY
            this.baseW = baseHeartWidth
            this.baseH = baseHeartHeight
            this.specs = specs
            this.currentFrame = HeartFireworkSimulation.evaluate(0L, specs)
            invalidate()
        }

        fun updateFrame(frame: HeartFireworkFrame) {
            currentFrame = frame
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = bitmap ?: return
            val frame = currentFrame ?: return
            if (frame.isFinished) return

            // 1. Primeiro desenha o coração principal encolhendo até sumir
            if (frame.mainHeartAlpha > 0.005f && frame.mainHeartScale > 0.005f) {
                drawHeartAt(
                    canvas = canvas,
                    bmp = bmp,
                    cx = centerX,
                    cy = centerY,
                    drawW = baseW * frame.mainHeartScale,
                    drawH = baseH * frame.mainHeartScale,
                    rotationDeg = 0f,
                    alpha = frame.mainHeartAlpha
                )
            }

            // 2. Depois desenha todas as partículas POR CIMA (nunca ficam escondidas atrás do coração principal)
            for (particle in frame.particles) {
                if (!particle.visible) continue
                drawHeartAt(
                    canvas = canvas,
                    bmp = bmp,
                    cx = centerX + particle.dx,
                    cy = centerY + particle.dy,
                    drawW = baseW * particle.scale,
                    drawH = baseH * particle.scale,
                    rotationDeg = particle.rotationDeg,
                    alpha = particle.alpha
                )
            }
        }

        private fun drawHeartAt(
            canvas: Canvas,
            bmp: Bitmap,
            cx: Float,
            cy: Float,
            drawW: Float,
            drawH: Float,
            rotationDeg: Float,
            alpha: Float
        ) {
            val aspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
            val targetAspect = drawW / drawH.coerceAtLeast(1f)
            val finalW: Float
            val finalH: Float
            if (aspect >= targetAspect) {
                finalW = drawW
                finalH = drawW / aspect
            } else {
                finalH = drawH
                finalW = drawH * aspect
            }

            matrix.reset()
            matrix.postScale(finalW / bmp.width.toFloat(), finalH / bmp.height.toFloat())
            matrix.postTranslate(-finalW / 2f, -finalH / 2f)
            if (rotationDeg != 0f) {
                matrix.postRotate(rotationDeg)
            }
            matrix.postTranslate(cx, cy)

            paint.alpha = (alpha.coerceIn(0f, 1f) * 255f).toInt()
            canvas.drawBitmap(bmp, matrix, paint)
        }
    }
}
