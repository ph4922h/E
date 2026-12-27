package br.familia.e.ui

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Exibe o pop-up unificado de mensagens de H diretamente sobre qualquer tela
 * (via TYPE_APPLICATION_OVERLAY) quando o app E está em segundo plano, fora do app,
 * em PiP ou durante transmissão de tela.
 */
class FloatingConsentOverlay(private val appContext: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var currentView: MessagePopupOverlayView? = null
    private var currentParams: WindowManager.LayoutParams? = null
    private var currentMessageKey: String? = null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isShowingMessage(): Boolean = currentView != null

    fun isAnimating(): Boolean = currentView?.isAnimating() == true

    fun showMessage(
        messageKey: String,
        messageText: String,
        onConfirmImmediate: () -> Unit,
        onAnimationComplete: () -> Unit,
        onShowFailed: () -> Unit = {}
    ) {
        mainHandler.post {
            if (!canDrawOverlays()) {
                onShowFailed()
                return@post
            }
            // Evita recriar ou interromper a mesma mensagem se já estiver aberta ou animando
            if (currentView != null && currentMessageKey == messageKey) {
                return@post
            }

            dismissInternal()

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }

            lateinit var popupView: MessagePopupOverlayView
            popupView = MessagePopupOverlayView(
                context = appContext,
                messageText = messageText,
                onConfirmImmediate = onConfirmImmediate,
                onAnimationStarted = {
                    // Libera toques fora enquanto os corações terminam a explosão por 3500 ms
                    if (currentView === popupView) {
                        params.flags = params.flags or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        runCatching { windowManager.updateViewLayout(popupView, params) }
                    }
                },
                onAnimationComplete = {
                    if (currentView === popupView) {
                        dismissInternal()
                    }
                    onAnimationComplete()
                }
            )

            try {
                windowManager.addView(popupView, params)
                currentView = popupView
                currentParams = params
                currentMessageKey = messageKey
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding floating message overlay: ${e.message}")
                currentView = null
                currentParams = null
                currentMessageKey = null
                onShowFailed()
            }
        }
    }

    /**
     * Fecha o overlay. Se [onlyIfNotAnimating] for true, permite que a animação de
     * explosão de corações de 3500 ms termine sem cortes ao ecoar ENDED ou abrir o app.
     */
    fun dismiss(onlyIfNotAnimating: Boolean = false) {
        mainHandler.post {
            if (onlyIfNotAnimating && currentView?.isAnimating() == true) {
                return@post
            }
            dismissInternal()
        }
    }

    private fun dismissInternal() {
        val view: View = currentView ?: return
        currentView = null
        currentParams = null
        currentMessageKey = null
        runCatching { windowManager.removeViewImmediate(view) }
            .onFailure { runCatching { windowManager.removeView(view) } }
    }

    companion object {
        private const val TAG = "HeFloatingOverlay"
    }
}
