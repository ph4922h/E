package br.familia.e.youtube

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import br.familia.e.ui.HeColors

data class SadRejectAnchor(
    val id: Long,
    val centerX: Float,
    val centerY: Float,
    val widthPx: Float,
    val heightPx: Float
)

/**
 * Overlay independente de autorização do YouTube (TYPE_APPLICATION_OVERLAY).
 * Não modifica nem depende de FloatingConsentOverlay / MessagePopupOverlayView.
 */
class YouTubeAuthOverlay(private val appContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: View? = null
    private var progressFillView: View? = null
    private var progressAnimator: ValueAnimator? = null
    private var activeRequestId: String? = null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isShowing(): Boolean = rootView != null

    fun show(
        requestId: String,
        promptText: String,
        videoTitle: String?,
        secondsLeft: Int,
        onAccept: () -> Unit,
        onReject: () -> Unit,
        onShowFailed: () -> Unit = {}
    ) {
        mainHandler.post {
            if (!canDrawOverlays()) {
                onShowFailed()
                return@post
            }
            if (rootView != null && activeRequestId == requestId) {
                syncProgressBarIfNeeded(secondsLeft)
                return@post
            }
            dismissInternal()

            val card = buildCardView(
                videoTitle = videoTitle,
                secondsLeft = secondsLeft,
                onAccept = {
                    dismissInternal()
                    onAccept()
                },
                onReject = { anchorX, anchorY, anchorW, anchorH ->
                    dismissInternal()
                    SadRejectBurstOverlay.launch(
                        context = appContext,
                        anchorScreenX = anchorX,
                        anchorScreenY = anchorY,
                        anchorWidthPx = anchorW,
                        anchorHeightPx = anchorH
                    )
                    onReject()
                }
            )

            val params = WindowManager.LayoutParams(
                dp(320),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }

            try {
                windowManager.addView(card, params)
                rootView = card
                activeRequestId = requestId
                startProgressAnimation(secondsLeft)
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding YouTube auth overlay: ${e.message}")
                progressAnimator?.cancel()
                progressAnimator = null
                rootView = null
                progressFillView = null
                activeRequestId = null
                onShowFailed()
            }
        }
    }

    fun updateCountdown(secondsLeft: Int) {
        mainHandler.post {
            syncProgressBarIfNeeded(secondsLeft)
        }
    }

    fun dismiss() {
        mainHandler.post {
            dismissInternal()
        }
    }

    private fun dismissInternal() {
        progressAnimator?.let {
            it.removeAllListeners()
            it.cancel()
        }
        progressAnimator = null
        val view = rootView ?: return
        rootView = null
        progressFillView = null
        activeRequestId = null
        runCatching { windowManager.removeViewImmediate(view) }
            .onFailure { runCatching { windowManager.removeView(view) } }
    }

    private fun startProgressAnimation(secondsLeft: Int) {
        val fill = progressFillView ?: return
        progressAnimator?.cancel()
        val safeSec = secondsLeft.coerceIn(0, AUTH_TOTAL_SECONDS)
        val startFraction = (safeSec.toFloat() / AUTH_TOTAL_SECONDS.toFloat()).coerceIn(0f, 1f)
        fill.pivotX = 0f
        fill.scaleX = startFraction
        val durationMs = safeSec * 1000L
        if (durationMs <= 0L) {
            fill.scaleX = 0f
            return
        }
        progressAnimator = ValueAnimator.ofFloat(startFraction, 0f).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                fill.pivotX = 0f
                fill.scaleX = (va.animatedValue as Float).coerceIn(0f, 1f)
            }
            start()
        }
    }

    private fun syncProgressBarIfNeeded(secondsLeft: Int) {
        val fill = progressFillView ?: return
        val expectedFraction = (secondsLeft.coerceIn(0, AUTH_TOTAL_SECONDS).toFloat() / AUTH_TOTAL_SECONDS.toFloat())
            .coerceIn(0f, 1f)
        val currentFraction = fill.scaleX
        if (progressAnimator == null || kotlin.math.abs(currentFraction - expectedFraction) > 0.08f) {
            startProgressAnimation(secondsLeft)
        }
    }

    private fun buildCardView(
        videoTitle: String?,
        secondsLeft: Int,
        onAccept: () -> Unit,
        onReject: (anchorX: Float, anchorY: Float, anchorW: Float, anchorH: Float) -> Unit
    ): View {
        val root = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(22), dp(22), dp(20))
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.rgb(20, 26, 38))
                setStroke(dp(1), Color.argb(140, 92, 148, 255))
            }
        }

        val headerTitle = TextView(appContext).apply {
            text = "YouTube"
            setTextColor(Color.rgb(242, 244, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = null
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(
            headerTitle,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        if (!videoTitle.isNullOrBlank()) {
            val videoTitleView = TextView(appContext).apply {
                text = videoTitle
                setTextColor(Color.rgb(197, 205, 220))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, 0, 0, dp(12))
            }
            root.addView(videoTitleView)
        }

        // Mesma barra azul contínua usada no pop-up de espera do H
        val track = FrameLayout(appContext).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Color.argb(20, 255, 255, 255))
            }
            clipToOutline = true
        }
        val fill = View(appContext).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Color.rgb(92, 148, 255))
            }
            pivotX = 0f
            scaleX = (secondsLeft.coerceIn(0, AUTH_TOTAL_SECONDS).toFloat() / AUTH_TOTAL_SECONDS.toFloat())
                .coerceIn(0f, 1f)
        }
        track.addView(
            fill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        progressFillView = fill
        root.addView(
            track,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(6)
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(18)
            }
        )

        val buttonsRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val noBtn = Button(appContext).apply {
            text = "Não"
            isAllCaps = false
            contentDescription = "Recusar assistir ao vídeo"
            setTextColor(Color.rgb(226, 230, 239))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48)
            minimumHeight = dp(48)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.rgb(28, 33, 44))
                setStroke(dp(1), Color.argb(40, 255, 255, 255))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { btn ->
                val loc = IntArray(2)
                btn.getLocationOnScreen(loc)
                onReject(
                    loc[0] + btn.width / 2f,
                    loc[1] + btn.height / 2f,
                    btn.width.toFloat(),
                    btn.height.toFloat()
                )
            }
        }

        val yesBtn = Button(appContext).apply {
            text = "Sim"
            isAllCaps = false
            contentDescription = "Aceitar assistir ao vídeo"
            setTextColor(Color.rgb(7, 10, 16))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(48)
            minimumHeight = dp(48)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.rgb(92, 148, 255))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener { onAccept() }
        }

        buttonsRow.addView(noBtn)
        buttonsRow.addView(yesBtn)
        root.addView(buttonsRow)

        return root
    }

    private fun dp(value: Int): Int {
        val density = appContext.resources.displayMetrics.density
        return (value * density + 0.5f).toInt()
    }

    companion object {
        private const val TAG = "HeYouTubeAuthOverlay"
        private const val AUTH_TOTAL_SECONDS = 30
    }
}

/**
 * Diálogo Compose exibido quando o app E está em primeiro plano.
 */
@Composable
fun YouTubeAuthDialog(
    state: YouTubeUiState,
    onAccept: () -> Unit,
    onReject: (SadRejectAnchor?) -> Unit
) {
    val startFraction = (state.authSecondsLeft.coerceIn(0, 30) / 30f).coerceIn(0f, 1f)
    val progressAnim = remember(state.requestId) { Animatable(startFraction) }

    LaunchedEffect(state.requestId) {
        val remainingMs = state.authSecondsLeft.coerceIn(0, 30) * 1000
        if (remainingMs <= 0) {
            progressAnim.snapTo(0f)
        } else {
            progressAnim.snapTo(startFraction)
            progressAnim.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = remainingMs, easing = LinearEasing)
            )
        }
    }

    var rejectBounds by remember { mutableStateOf<SadRejectAnchor?>(null) }

    Dialog(
        onDismissRequest = { /* Exige resposta explícita Sim/Não ou expiração de 30s */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        val dialogView = LocalView.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(ComposeColor(0xFF141A26))
                .border(1.dp, ComposeColor(0x8C5C94FF), RoundedCornerShape(24.dp))
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "YouTube",
                color = HeColors.TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            if (!state.videoTitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = state.videoTitle,
                    color = ComposeColor(0xFFC5CDDC),
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(ComposeColor(0x14FFFFFF))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            transformOrigin = TransformOrigin(0f, 0.5f)
                            scaleX = progressAnim.value.coerceIn(0f, 1f)
                        }
                        .background(ComposeColor(0xFF5C94FF), CircleShape)
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = { onReject(rejectBounds) },
                    border = BorderStroke(1.dp, ComposeColor(0x28FFFFFF)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = ComposeColor(0xFF1C212C),
                        contentColor = HeColors.TextPrimary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .onGloballyPositioned { coords ->
                            val winLoc = IntArray(2)
                            dialogView.getLocationOnScreen(winLoc)
                            val bounds = coords.boundsInWindow()
                            rejectBounds = SadRejectAnchor(
                                id = System.nanoTime(),
                                centerX = winLoc[0] + bounds.center.x,
                                centerY = winLoc[1] + bounds.center.y,
                                widthPx = bounds.width,
                                heightPx = bounds.height
                            )
                        },
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = "Não",
                        color = HeColors.TextPrimary,
                        fontWeight = FontWeight.Medium
                    )
                }

                Button(
                    onClick = onAccept,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.AccentBlue,
                        contentColor = HeColors.AccentBlueText
                    )
                ) {
                    Text(
                        text = "Sim",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}
