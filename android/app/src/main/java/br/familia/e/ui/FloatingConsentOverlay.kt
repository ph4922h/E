package br.familia.e.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Exibe um pop-up pequeno e centralizado diretamente sobre qualquer tela (via TYPE_APPLICATION_OVERLAY)
 * para solicitações de mensagem, microfone ou câmera+microfone quando o app E está em segundo plano.
 */
class FloatingConsentOverlay(private val appContext: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var currentView: View? = null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun showMessage(
        senderName: String,
        messageText: String,
        onAcknowledge: () -> Unit
    ) {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            dismissInternal()

            val card = buildCardContainer()

            val titleView = TextView(appContext).apply {
                text = "Mensagem de $senderName"
                setTextColor(Color.parseColor("#E8EAED"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(typeface, Typeface.BOLD)
            }

            val bodyBox = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedRect("#222834", "#323A4A", 14f)
                val p = dp(12)
                setPadding(p, p, p, p)
            }

            val bodyView = TextView(appContext).apply {
                text = messageText
                setTextColor(Color.parseColor("#E8EAED"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setLineSpacing(dp(3).toFloat(), 1f)
            }
            bodyBox.addView(bodyView)

            val okBtn = buildButton(
                label = "OK",
                bgColor = "#6B9EFF",
                textColor = "#0B1220"
            ).apply {
                setOnClickListener {
                    dismissInternal()
                    onAcknowledge()
                }
            }

            card.addView(titleView, wrapParams(bottomMarginDp = 10))
            card.addView(bodyBox, matchWrapParams(bottomMarginDp = 14))
            card.addView(okBtn, matchWrapParams(heightDp = 46))

            attachCard(card)
        }
    }

    fun showCallRequest(
        senderName: String,
        isVideo: Boolean,
        isTwoWay: Boolean,
        onConfirm: () -> Unit,
        onCancel: () -> Unit
    ) {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            dismissInternal()

            val card = buildCardContainer()

            val titleView = TextView(appContext).apply {
                text = if (isVideo) {
                    "$senderName pediu câmera e microfone"
                } else {
                    "$senderName pediu o microfone"
                }
                setTextColor(Color.parseColor("#E8EAED"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(typeface, Typeface.BOLD)
            }

            val subtitleView = TextView(appContext).apply {
                text = if (isTwoWay) {
                    "Toque em Confirmar para iniciar (duas vias)."
                } else {
                    "Toque em Confirmar para liberar ou Cancelar para recusar."
                }
                setTextColor(Color.parseColor("#9AA0A6"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(dp(2).toFloat(), 1f)
            }

            val buttonsRow = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }

            lateinit var cancelBtn: Button
            lateinit var confirmBtn: Button

            cancelBtn = buildButton(
                label = "Cancelar",
                bgColor = "#222834",
                textColor = "#E8EAED"
            ).apply {
                setOnClickListener {
                    isEnabled = false
                    confirmBtn.isEnabled = false
                    dismissInternal()
                    onCancel()
                }
            }

            confirmBtn = buildButton(
                label = "Confirmar",
                bgColor = "#22C55E",
                textColor = "#FFFFFF"
            ).apply {
                setOnClickListener {
                    isEnabled = false
                    cancelBtn.isEnabled = false
                    // Android 15 exige que o overlay ainda esteja visível no instante em que
                    // o ForegroundService (câmera/microfone) chama startForeground().
                    onConfirm()
                    mainHandler.postDelayed({ dismissInternal() }, 450L)
                }
            }

            val cancelParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                marginEnd = dp(8)
            }
            val confirmParams = LinearLayout.LayoutParams(0, dp(46), 1f)
            buttonsRow.addView(cancelBtn, cancelParams)
            buttonsRow.addView(confirmBtn, confirmParams)

            card.addView(titleView, wrapParams(bottomMarginDp = 6))
            card.addView(subtitleView, wrapParams(bottomMarginDp = 16))
            card.addView(buttonsRow, matchWrapParams())

            attachCard(card)
        }
    }

    fun dismiss() {
        mainHandler.post { dismissInternal() }
    }

    private fun dismissInternal() {
        val view = currentView ?: return
        currentView = null
        runCatching { windowManager.removeViewImmediate(view) }
            .onFailure { runCatching { windowManager.removeView(view) } }
    }

    private fun attachCard(card: View) {
        val displayWidth = appContext.resources.displayMetrics.widthPixels
        val targetWidth = minOf((displayWidth * 0.88f).toInt(), dp(360))
        val params = WindowManager.LayoutParams(
            targetWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.45f
        }
        try {
            windowManager.addView(card, params)
            currentView = card
        } catch (e: Exception) {
            Log.w(TAG, "Failed adding floating consent overlay: ${e.message}")
            currentView = null
        }
    }

    private fun buildCardContainer(): LinearLayout {
        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect("#161A22", "#272D3A", 20f)
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
            elevation = dp(12).toFloat()
        }
    }

    private fun buildButton(label: String, bgColor: String, textColor: String): Button {
        return Button(appContext).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor(textColor))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            background = roundedRect(bgColor, null, 12f)
            stateListAnimator = null
        }
    }

    private fun roundedRect(fillHex: String, strokeHex: String?, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) {
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    private fun wrapParams(bottomMarginDp: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(bottomMarginDp)
        }
    }

    private fun matchWrapParams(heightDp: Int? = null, bottomMarginDp: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            heightDp?.let { dp(it) } ?: LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(bottomMarginDp)
        }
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
        private const val TAG = "HeFloatingOverlay"
    }
}
