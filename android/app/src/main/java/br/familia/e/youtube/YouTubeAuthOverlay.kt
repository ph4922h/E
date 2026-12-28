package br.familia.e.youtube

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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import br.familia.e.ui.HeColors

/**
 * Overlay independente de autorização do YouTube (TYPE_APPLICATION_OVERLAY).
 * Não modifica nem depende de FloatingConsentOverlay / MessagePopupOverlayView.
 */
class YouTubeAuthOverlay(private val appContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: View? = null
    private var countdownView: TextView? = null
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
                countdownView?.text = "Expira em ${secondsLeft}s"
                return@post
            }
            dismissInternal()

            val card = buildCardView(
                promptText = promptText.ifBlank { YouTubeProtocol.AUTH_PROMPT_TEXT },
                videoTitle = videoTitle,
                secondsLeft = secondsLeft,
                onAccept = {
                    dismissInternal()
                    onAccept()
                },
                onReject = {
                    dismissInternal()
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
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding YouTube auth overlay: ${e.message}")
                rootView = null
                countdownView = null
                activeRequestId = null
                onShowFailed()
            }
        }
    }

    fun updateCountdown(secondsLeft: Int) {
        mainHandler.post {
            countdownView?.text = "Expira em ${secondsLeft.coerceAtLeast(0)}s"
        }
    }

    fun dismiss() {
        mainHandler.post {
            dismissInternal()
        }
    }

    private fun dismissInternal() {
        val view = rootView ?: return
        rootView = null
        countdownView = null
        activeRequestId = null
        runCatching { windowManager.removeViewImmediate(view) }
            .onFailure { runCatching { windowManager.removeView(view) } }
    }

    private fun buildCardView(
        promptText: String,
        videoTitle: String?,
        secondsLeft: Int,
        onAccept: () -> Unit,
        onReject: () -> Unit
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

        val badge = TextView(appContext).apply {
            text = "YouTube"
            setTextColor(Color.rgb(255, 110, 110))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Color.argb(45, 239, 68, 68))
                setStroke(dp(1), Color.argb(90, 239, 68, 68))
            }
        }
        root.addView(badge)

        val titleView = TextView(appContext).apply {
            text = promptText
            setTextColor(Color.rgb(242, 244, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(6))
        }
        root.addView(titleView)

        if (!videoTitle.isNullOrBlank()) {
            val videoTitleView = TextView(appContext).apply {
                text = videoTitle
                setTextColor(Color.rgb(197, 205, 220))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, 0, 0, dp(6))
            }
            root.addView(videoTitleView)
        }

        val countdown = TextView(appContext).apply {
            text = "Expira em ${secondsLeft.coerceAtLeast(0)}s"
            setTextColor(Color.rgb(141, 152, 173))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(16))
        }
        countdownView = countdown
        root.addView(countdown)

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
            setOnClickListener { onReject() }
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
    }
}

/**
 * Diálogo Compose exibido quando o app E está em primeiro plano.
 */
@Composable
fun YouTubeAuthDialog(
    state: YouTubeUiState,
    onAccept: () -> Unit,
    onReject: () -> Unit
) {
    Dialog(
        onDismissRequest = { /* Exige resposta explícita Sim/Não ou expiração de 30s */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(ComposeColor(0xFF141A26))
                .border(1.dp, ComposeColor(0x8C5C94FF), RoundedCornerShape(24.dp))
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(ComposeColor(0x26EF4444))
                    .border(1.dp, ComposeColor(0x4DEF4444), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "YouTube",
                    tint = ComposeColor(0xFFEF4444),
                    modifier = Modifier.size(28.dp)
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = state.promptText.ifBlank { YouTubeProtocol.AUTH_PROMPT_TEXT },
                color = HeColors.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )

            if (!state.videoTitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = state.videoTitle,
                    color = ComposeColor(0xFFC5CDDC),
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Expira em ${state.authSecondsLeft.coerceAtLeast(0)}s",
                color = HeColors.TextMuted,
                fontSize = 12.sp
            )

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onReject,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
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
