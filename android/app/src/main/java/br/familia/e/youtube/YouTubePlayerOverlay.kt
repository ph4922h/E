package br.familia.e.youtube

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import androidx.core.content.ContextCompat
import br.familia.e.R
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Collections
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Display personalizado e totalmente independente para o player oficial
 * YouTube IFrame API no Projeto E.
 */
class YouTubePlayerOverlay(private val appContext: Context) {

    interface Listener {
        fun onPlayerReady(quality: String?)
        fun onLocalPlay(positionSec: Double)
        fun onLocalPause(positionSec: Double)
        fun onLocalSeek(positionSec: Double)
        fun onLocalVideoChanged(videoId: String, title: String?)
        fun onLocalProgress(positionSec: Double)
        fun onLocalQuality(quality: String?)
        fun onPlayerError(code: String, message: String)
        fun onCloseRequested()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootContainer: FrameLayout? = null
    private var mainStack: LinearLayout? = null
    private var headerView: LinearLayout? = null
    private var headerTitleView: TextView? = null
    private var webHost: TouchObservingFrameLayout? = null
    private var webView: WebView? = null
    private var resizeButton: ImageButton? = null
    private var fullscreenControlsOverlay: LinearLayout? = null
    private var fsCloseButton: ImageButton? = null
    private var fsMinimizeButton: ImageButton? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private var activeSessionId: String? = null
    private var activeVideoId: String? = null
    private var currentListener: Listener? = null

    @Volatile
    private var isExpanded = false

    @Volatile
    private var expandedAtElapsedMs = 0L

    private var fullscreenControlsVisible = false
    private val reapplyFullscreenBarsRunnable = Runnable {
        if (isExpanded) {
            syncFullscreenSafeInsets()
        }
    }
    private var lastCompactX = 0
    private var lastCompactY = 0
    private var compactPositionInitialized = false
    private var systemDialogReceiverRegistered = false

    private val hideFullscreenControlsRunnable = Runnable {
        hideFullscreenControls(animated = true)
    }

    private val systemDialogReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_CLOSE_SYSTEM_DIALOGS) return
            val reason = intent.getStringExtra("reason").orEmpty()
            if (reason == "homekey" || reason == "recentapps") {
                minimizeToPip()
            }
        }
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isShowing(): Boolean = rootContainer != null

    fun isFullscreenExpanded(): Boolean = rootContainer != null && isExpanded

    fun isWithinFullscreenSettleWindow(): Boolean {
        return isExpanded && (SystemClock.elapsedRealtime() - expandedAtElapsedMs) < 700L
    }

    fun minimizeToPip() {
        mainHandler.post {
            if (rootContainer != null && isExpanded) {
                setExpanded(false)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun show(
        sessionId: String,
        videoId: String,
        videoTitle: String?,
        preferredQuality: String,
        listener: Listener,
        onShowFailed: () -> Unit = {},
        videoUrl: String? = null
    ) {
        val listId: String? = null
        val listIndexZeroBased = -1
        if (!YouTubeProtocol.isValidVideoId(videoId)) {
            listener.onPlayerError("invalid_video_id", "O identificador deste vídeo é inválido.")
            return
        }
        mainHandler.post {
            if (!canDrawOverlays()) {
                onShowFailed()
                return@post
            }
            if (rootContainer != null && activeSessionId == sessionId && activeVideoId == videoId) {
                currentListener = listener
                return@post
            }
            dismissInternal()
            currentListener = listener
            activeSessionId = sessionId
            activeVideoId = videoId
            isExpanded = false
            fullscreenControlsVisible = false

            val screen = readScreenBounds()
            val initWidth = (screen.widthPx - dp(24)).coerceIn(dp(260), dp(360))
            val videoHeight = (initWidth * 9f / 16f).roundToInt()
            val headerHeight = dp(48)
            val initHeight = videoHeight + headerHeight

            val x = if (compactPositionInitialized) {
                clamp(lastCompactX, dp(8), (screen.widthPx - initWidth - dp(8)).coerceAtLeast(dp(8)))
            } else {
                dp(12)
            }
            val y = if (compactPositionInitialized) {
                clamp(
                    lastCompactY,
                    screen.insetTopPx + dp(8),
                    (screen.heightPx - screen.insetBottomPx - initHeight - dp(8))
                        .coerceAtLeast(screen.insetTopPx + dp(8))
                )
            } else {
                (screen.heightPx - screen.insetBottomPx - initHeight - dp(24))
                    .coerceAtLeast(screen.insetTopPx + dp(8))
            }
            lastCompactX = x
            lastCompactY = y
            compactPositionInitialized = true

            val params = WindowManager.LayoutParams(
                initWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
            }

            val root = ImmersiveOverlayContainer(
                context = appContext,
                onWindowFocusChangedCb = { hasFocus ->
                    if (hasFocus && isExpanded) {
                        syncFullscreenSafeInsets()
                    }
                },
                onBackPressedCb = {
                    if (isExpanded) {
                        setExpanded(false)
                        true
                    } else {
                        false
                    }
                }
            ).apply {
                elevation = dp(10).toFloat()
                background = createCompactBackground()
                clipToOutline = true
                isFocusable = true
                isFocusableInTouchMode = true
                setOnApplyWindowInsetsListener { v, insets ->
                    if (isExpanded) {
                        applyFullscreenSystemBars(v, true)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            WindowInsets.CONSUMED
                        } else {
                            @Suppress("DEPRECATION")
                            insets.consumeSystemWindowInsets()
                        }
                    } else {
                        v.onApplyWindowInsets(insets)
                    }
                }
                @Suppress("DEPRECATION")
                setOnSystemUiVisibilityChangeListener { visibility ->
                    if (!isExpanded) return@setOnSystemUiVisibilityChangeListener
                    val navVisible = (visibility and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) == 0
                    val statusVisible = (visibility and View.SYSTEM_UI_FLAG_FULLSCREEN) == 0
                    if (navVisible || statusVisible) {
                        mainHandler.removeCallbacks(reapplyFullscreenBarsRunnable)
                        mainHandler.postDelayed(reapplyFullscreenBarsRunnable, 120L)
                    }
                }
            }

            val stack = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val header = buildHeaderView(videoTitle ?: "YouTube Sincronizado")
            headerView = header
            stack.addView(header)

            val host = TouchObservingFrameLayout(appContext) {
                if (isExpanded) {
                    showFullscreenControls()
                }
            }.apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    videoHeight
                )
            }

            val wv = createHardenedYouTubeWebView(sessionId, videoId, preferredQuality, listId, listIndexZeroBased)
            host.addView(
                wv,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            stack.addView(host)
            root.addView(stack)

            val overlayControls = buildFullscreenControlsOverlay()
            fullscreenControlsOverlay = overlayControls
            root.addView(
                overlayControls,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.END or Gravity.CENTER_VERTICAL
                ).apply {
                    marginEnd = dp(12)
                }
            )

            attachDragController(header)

            try {
                windowManager.addView(root, params)
                rootContainer = root
                mainStack = stack
                webHost = host
                webView = wv
                windowParams = params
                registerSystemDialogReceiver()
            } catch (e: Exception) {
                Log.w(TAG, "Failed adding YouTube player overlay: ${e.message}")
                destroyWebViewSafely(wv)
                clearReferences()
                onShowFailed()
            }
        }
    }

    fun applyRemoteCommand(command: YouTubeRemoteCommand) {
        mainHandler.post {
            val wv = webView ?: return@post
            val kind = when (command.kind) {
                YouTubeRemoteCommandKind.NONE -> return@post
                YouTubeRemoteCommandKind.PLAY -> "play"
                YouTubeRemoteCommandKind.PAUSE -> "pause"
                YouTubeRemoteCommandKind.SEEK -> "seek"
                YouTubeRemoteCommandKind.STOP -> "stop"
            }
            val pos = if (command.positionSec.isFinite()) command.positionSec.coerceAtLeast(0.0) else 0.0
            val suppressMs = if (command.kind == YouTubeRemoteCommandKind.SEEK) {
                YouTubeProtocol.SEEK_ECHO_SUPPRESS_MS
            } else {
                YouTubeProtocol.ECHO_SUPPRESS_MS
            }
            val js = "window.__heYtApplyCommand && window.__heYtApplyCommand('$kind', $pos, $suppressMs, ${YouTubeProtocol.DRIFT_THRESHOLD_SEC});"
            runCatching { wv.evaluateJavascript(js, null) }
        }
    }

    fun switchTrack(videoId: String, startPosSec: Double = 0.0, shouldPlay: Boolean = true) {
        val safeId = videoId.trim().replace(Regex("[^A-Za-z0-9_-]"), "")
        if (!YouTubeProtocol.isValidVideoId(safeId)) return
        val safePos = String.format(java.util.Locale.US, "%.2f", startPosSec.coerceAtLeast(0.0))
        val playFlag = if (shouldPlay) "true" else "false"
        mainHandler.post {
            val wv = webView ?: return@post
            val js = "window.__heYtSwitchTrack && window.__heYtSwitchTrack('$safeId', $safePos, $playFlag);"
            runCatching { wv.evaluateJavascript(js, null) }
        }
    }

    fun updateStatus(statusText: String, qualityLabel: String? = null) = Unit

    fun updateCoexistenceWarning(callActive: Boolean, screenShareActive: Boolean) = Unit

    fun showError(message: String) = Unit

    fun dismiss() {
        mainHandler.post {
            dismissInternal()
        }
    }

    private fun dismissInternal() {
        mainHandler.removeCallbacks(hideFullscreenControlsRunnable)
        mainHandler.removeCallbacks(reapplyFullscreenBarsRunnable)
        fullscreenControlsOverlay?.animate()?.cancel()
        unregisterSystemDialogReceiver()
        val root = rootContainer
        val wv = webView
        clearReferences()
        if (wv != null) {
            destroyWebViewSafely(wv)
        }
        if (root != null) {
            runCatching { windowManager.removeViewImmediate(root) }
                .onFailure { runCatching { windowManager.removeView(root) } }
        }
    }

    private fun clearReferences() {
        rootContainer = null
        mainStack = null
        headerView = null
        headerTitleView = null
        webHost = null
        webView = null
        resizeButton = null
        fullscreenControlsOverlay = null
        fsCloseButton = null
        fsMinimizeButton = null
        windowParams = null
        activeSessionId = null
        activeVideoId = null
        currentListener = null
        isExpanded = false
        fullscreenControlsVisible = false
    }

    private fun registerSystemDialogReceiver() {
        if (systemDialogReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                systemDialogReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            systemDialogReceiverRegistered = true
        }
    }

    private fun unregisterSystemDialogReceiver() {
        if (!systemDialogReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(systemDialogReceiver) }
        systemDialogReceiverRegistered = false
    }

    private fun createCompactBackground(): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(Color.rgb(16, 20, 28))
            setStroke(dp(1), Color.argb(120, 92, 148, 255))
        }
    }

    private fun buildHeaderView(title: String): LinearLayout {
        val header = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(2), dp(2))
            setBackgroundColor(Color.rgb(20, 26, 38))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }

        val textColumn = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleView = TextView(appContext).apply {
            text = title
            setTextColor(Color.rgb(242, 244, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headerTitleView = titleView

        textColumn.addView(titleView)
        header.addView(textColumn)

        val toggleBtn = ImageButton(appContext).apply {
            setImageResource(R.drawable.ic_yt_expand)
            setColorFilter(Color.rgb(92, 148, 255))
            background = null
            stateListAnimator = null
            contentDescription = "Expandir player do YouTube"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { setExpanded(true) }
        }
        resizeButton = toggleBtn
        header.addView(toggleBtn)

        val closeBtn = ImageButton(appContext).apply {
            setImageResource(R.drawable.ic_close_mini)
            setColorFilter(Color.rgb(248, 113, 113))
            background = null
            stateListAnimator = null
            contentDescription = "Fechar vídeo do YouTube"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener {
                currentListener?.onCloseRequested()
            }
        }
        header.addView(closeBtn)

        return header
    }

    private fun buildFullscreenControlsOverlay(): LinearLayout {
        val bar = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = null
            visibility = View.GONE
            alpha = 0f
            translationX = dp(72).toFloat()
        }

        val closeBtn = ImageButton(appContext).apply {
            setImageResource(R.drawable.ic_close_mini)
            setColorFilter(Color.rgb(239, 68, 68))
            background = null
            stateListAnimator = null
            contentDescription = "Fechar vídeo do YouTube"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener {
                mainHandler.removeCallbacks(hideFullscreenControlsRunnable)
                currentListener?.onCloseRequested()
            }
        }
        fsCloseButton = closeBtn
        bar.addView(closeBtn)

        bar.addView(
            Space(appContext).apply {
                layoutParams = LinearLayout.LayoutParams(dp(1), dp(20))
            }
        )

        val minimizeBtn = ImageButton(appContext).apply {
            setImageResource(R.drawable.ic_yt_minimize)
            setColorFilter(Color.rgb(226, 230, 239))
            background = null
            stateListAnimator = null
            contentDescription = "Voltar para o miniplayer"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener {
                mainHandler.removeCallbacks(hideFullscreenControlsRunnable)
                setExpanded(false)
            }
        }
        fsMinimizeButton = minimizeBtn
        bar.addView(minimizeBtn)

        return bar
    }

    private fun showFullscreenControls() {
        val overlay = fullscreenControlsOverlay ?: return
        mainHandler.removeCallbacks(hideFullscreenControlsRunnable)
        overlay.animate().cancel()
        if (!fullscreenControlsVisible || overlay.visibility != View.VISIBLE) {
            fullscreenControlsVisible = true
            overlay.visibility = View.VISIBLE
            overlay.translationX = dp(72).toFloat()
            overlay.alpha = 0f
            overlay.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(240L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            overlay.alpha = 1f
            overlay.translationX = 0f
        }
        mainHandler.postDelayed(hideFullscreenControlsRunnable, FULLSCREEN_CONTROLS_TIMEOUT_MS)
    }

    private fun hideFullscreenControls(animated: Boolean) {
        mainHandler.removeCallbacks(hideFullscreenControlsRunnable)
        val overlay = fullscreenControlsOverlay ?: return
        fullscreenControlsVisible = false
        overlay.animate().cancel()
        if (!animated || overlay.visibility != View.VISIBLE) {
            overlay.alpha = 0f
            overlay.translationX = dp(72).toFloat()
            overlay.visibility = View.GONE
            return
        }
        overlay.animate()
            .translationX(dp(72).toFloat())
            .alpha(0f)
            .setDuration(220L)
            .withEndAction {
                if (!fullscreenControlsVisible) {
                    overlay.visibility = View.GONE
                }
            }
            .start()
    }

    private fun setExpanded(expand: Boolean) {
        val root = rootContainer ?: return
        val stack = mainStack ?: return
        val host = webHost ?: return
        val params = windowParams ?: return
        if (isExpanded == expand) return

        if (expand) {
            lastCompactX = params.x
            lastCompactY = params.y
            isExpanded = true
            expandedAtElapsedMs = SystemClock.elapsedRealtime()

            root.background = ColorDrawable(Color.BLACK)
            stack.setBackgroundColor(Color.BLACK)
            host.setBackgroundColor(Color.BLACK)
            root.clipToOutline = false
            root.elevation = 0f
            root.setPadding(0, 0, 0, 0)

            stack.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            headerView?.visibility = View.GONE
            host.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )

            hideFullscreenControls(animated = false)

            params.width = WindowManager.LayoutParams.MATCH_PARENT
            params.height = WindowManager.LayoutParams.MATCH_PARENT
            params.x = 0
            params.y = 0
            params.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            @Suppress("DEPRECATION")
            params.flags = WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                params.fitInsetsTypes = 0
            }
            runCatching { windowManager.updateViewLayout(root, params) }
            root.requestFocus()
            applyFullscreenSystemBars(root, true)

            mainHandler.removeCallbacks(reapplyFullscreenBarsRunnable)
            mainHandler.postDelayed(reapplyFullscreenBarsRunnable, 160L)
            mainHandler.postDelayed({ if (isExpanded) syncFullscreenSafeInsets() }, 400L)
            mainHandler.postDelayed({ if (isExpanded) syncFullscreenSafeInsets() }, 800L)
        } else {
            isExpanded = false
            mainHandler.removeCallbacks(reapplyFullscreenBarsRunnable)
            hideFullscreenControls(animated = false)
            applyFullscreenSystemBars(root, false)

            root.background = createCompactBackground()
            stack.setBackgroundColor(Color.TRANSPARENT)
            root.clipToOutline = true
            root.elevation = dp(10).toFloat()
            root.setPadding(0, 0, 0, 0)

            stack.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            headerView?.visibility = View.VISIBLE

            params.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                params.fitInsetsTypes = WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
            }

            reapplyCompactBounds()
            mainHandler.postDelayed({
                if (!isExpanded) {
                    reapplyCompactBounds()
                }
            }, 350L)
        }
    }

    private fun syncFullscreenSafeInsets() {
        val root = rootContainer ?: return
        if (!isExpanded) return
        root.setPadding(0, 0, 0, 0)
        root.background = ColorDrawable(Color.BLACK)
        applyFullscreenSystemBars(root, true)
    }

    @Suppress("DEPRECATION")
    private fun applyFullscreenSystemBars(view: View, hidden: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ctrl = view.windowInsetsController
            if (ctrl != null) {
                if (hidden) {
                    ctrl.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                } else {
                    ctrl.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                }
            }
        }
        view.systemUiVisibility = if (hidden) {
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun reapplyCompactBounds() {
        val root = rootContainer ?: return
        val host = webHost ?: return
        val params = windowParams ?: return
        val screen = readScreenBounds()
        val targetW = (screen.widthPx - dp(24)).coerceIn(dp(260), dp(360))
        val targetVideoH = (targetW * 9f / 16f).roundToInt()

        host.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            targetVideoH
        )
        params.width = targetW
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.x = clamp(lastCompactX, dp(8), (screen.widthPx - targetW - dp(8)).coerceAtLeast(dp(8)))
        params.y = clamp(
            lastCompactY,
            screen.insetTopPx + dp(8),
            (screen.heightPx - screen.insetBottomPx - targetVideoH - dp(56))
                .coerceAtLeast(screen.insetTopPx + dp(8))
        )
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun attachDragController(header: View) {
        val slop = ViewConfiguration.get(appContext).scaledTouchSlop
        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        header.setOnTouchListener { _, event ->
            val root = rootContainer ?: return@setOnTouchListener false
            val params = windowParams ?: return@setOnTouchListener false
            if (isExpanded) return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startRawX).roundToInt()
                    val dy = (event.rawY - startRawY).roundToInt()
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val screen = readScreenBounds()
                        val rootW = root.width.coerceAtLeast(params.width)
                        val rootH = root.height.coerceAtLeast(dp(180))
                        params.x = clamp(startX + dx, dp(4), (screen.widthPx - rootW - dp(4)).coerceAtLeast(dp(4)))
                        params.y = clamp(
                            startY + dy,
                            screen.insetTopPx + dp(4),
                            (screen.heightPx - screen.insetBottomPx - rootH - dp(4))
                                .coerceAtLeast(screen.insetTopPx + dp(4))
                        )
                        lastCompactX = params.x
                        lastCompactY = params.y
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createHardenedYouTubeWebView(
        sessionId: String,
        videoId: String,
        preferredQuality: String,
        listId: String?,
        listIndexZeroBased: Int
    ): WebView {
        val packageName = appContext.packageName
        val playerOrigin = YouTubeEmbedConfig.buildPlayerOrigin(packageName)
        val baseUrl = YouTubeEmbedConfig.buildPlayerReferer(packageName)
        val historyUrl = YouTubeEmbedConfig.buildPlayerPageUrl(packageName)
        val html = YouTubeEmbedConfig.buildOfficialIframeHtml(
            videoId = videoId,
            preferredQuality = preferredQuality,
            packageName = packageName,
            bridgeName = JS_BRIDGE_NAME,
            listId = listId,
            listIndexZeroBased = listIndexZeroBased
        )
        val observedRefererUrls = Collections.synchronizedSet(LinkedHashSet<String>())

        val wv = WebView(appContext)
        wv.setBackgroundColor(Color.BLACK)

        runCatching {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
            }
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        val realUserAgent = runCatching { wv.settings.userAgentString.orEmpty() }.getOrDefault("")
        Log.i(
            TAG,
            "YT WebView init | session=$sessionId video=$videoId baseUrl=$baseUrl historyUrl=$historyUrl " +
                "origin=$playerOrigin widgetReferrer=$baseUrl referrerPolicy=${YouTubeEmbedConfig.REFERRER_POLICY_VALUE} " +
                "ua=$realUserAgent"
        )

        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                callback?.onCustomViewHidden()
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null) {
                    val diag = YouTubeEmbedConfig.formatConsoleDiagnostic(
                        level = consoleMessage.messageLevel()?.name,
                        sourceId = consoleMessage.sourceId(),
                        lineNumber = consoleMessage.lineNumber(),
                        message = consoleMessage.message()
                    )
                    when (consoleMessage.messageLevel()) {
                        ConsoleMessage.MessageLevel.ERROR -> Log.e(TAG, diag)
                        ConsoleMessage.MessageLevel.WARNING -> Log.w(TAG, diag)
                        else -> Log.d(TAG, diag)
                    }
                }
                return true
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                val host = uri.host?.lowercase().orEmpty()
                val path = uri.path.orEmpty()
                if (YouTubeEmbedConfig.shouldLogRequestReferer(host, path)) {
                    val key = "$host$path"
                    val shouldLog = synchronized(observedRefererUrls) {
                        if (observedRefererUrls.size < MAX_DIAG_ENTRIES) {
                            observedRefererUrls.add(key)
                        } else {
                            false
                        }
                    }
                    if (shouldLog) {
                        val referer = YouTubeEmbedConfig.extractRefererHeader(request.requestHeaders)
                        Log.i(
                            TAG,
                            YouTubeEmbedConfig.formatRequestRefererDiagnostic(
                                rawUrl = uri.toString(),
                                isForMainFrame = request.isForMainFrame,
                                referer = referer
                            )
                        )
                    }
                }
                return null
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri: Uri = request?.url ?: return true
                val allowed = YouTubeEmbedConfig.isAllowedNavigation(
                    scheme = uri.scheme,
                    host = uri.host,
                    path = uri.path,
                    isForMainFrame = request.isForMainFrame,
                    packageName = packageName
                )
                if (!allowed) {
                    Log.w(
                        TAG,
                        "YT nav blocked | mainFrame=${request.isForMainFrame} " +
                            "url=${YouTubeEmbedConfig.sanitizeDiagnosticUrl(uri.toString())}"
                    )
                }
                return !allowed
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                val referer = YouTubeEmbedConfig.extractRefererHeader(request?.requestHeaders)
                Log.w(
                    TAG,
                    YouTubeEmbedConfig.formatHttpErrorDiagnostic(
                        rawUrl = request?.url?.toString(),
                        statusCode = errorResponse?.statusCode,
                        reasonPhrase = errorResponse?.reasonPhrase,
                        isForMainFrame = request?.isForMainFrame == true,
                        referer = referer
                    )
                )
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                val referer = YouTubeEmbedConfig.extractRefererHeader(request?.requestHeaders)
                Log.w(
                    TAG,
                    "YT WebView error | mainFrame=${request?.isForMainFrame == true} " +
                        "code=${error?.errorCode} desc=${error?.description} " +
                        "url=${YouTubeEmbedConfig.sanitizeDiagnosticUrl(request?.url?.toString())} " +
                        "referer=${referer ?: "<ausente>"}"
                )
                if (view !== webView || activeSessionId != sessionId) return
                if (request?.isForMainFrame == true) {
                    currentListener?.onPlayerError(
                        YouTubeProtocol.ERROR_CODE_API_LOAD_FAILED,
                        "Não foi possível carregar o player oficial do YouTube."
                    )
                }
            }
        }
        wv.addJavascriptInterface(YouTubeJsBridge(wv, sessionId, realUserAgent), JS_BRIDGE_NAME)
        wv.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", historyUrl)
        return wv
    }

    private inner class YouTubeJsBridge(
        private val ownerWebView: WebView,
        private val ownerSessionId: String,
        private val realUserAgent: String
    ) {
        @JavascriptInterface
        fun onEvent(rawJson: String) {
            val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
            val event = json.optString("event")
            mainHandler.post {
                if (webView !== ownerWebView || activeSessionId != ownerSessionId) return@post
                val cb = currentListener ?: return@post
                when (event) {
                    "diag" -> {
                        Log.i(
                            TAG,
                            "YT JS diag | stage=${json.optString("stage")} " +
                                "origin=${json.optString("locationOrigin")} " +
                                "href=${YouTubeEmbedConfig.sanitizeDiagnosticUrl(json.optString("locationHref"))} " +
                                "docReferrer=${json.optString("docReferrer").ifBlank { "<ausente>" }} " +
                                "metaReferrer=${json.optString("metaReferrer")} " +
                                "iframeTag=${json.optString("iframeTag")} " +
                                "iframeSrc=${YouTubeEmbedConfig.sanitizeDiagnosticUrl(json.optString("iframeSrc"))} " +
                                "iframeReferrerPolicy=${json.optString("iframeReferrerPolicy")} " +
                                "iframeAllow=${json.optString("iframeAllow")}"
                        )
                    }
                    "ready" -> cb.onPlayerReady(json.optString("quality").takeIf { it.isNotBlank() })
                    "play" -> cb.onLocalPlay(json.optDouble("positionSec", 0.0))
                    "pause" -> cb.onLocalPause(json.optDouble("positionSec", 0.0))
                    "seek" -> cb.onLocalSeek(json.optDouble("positionSec", 0.0))
                    "video_changed" -> cb.onLocalVideoChanged(
                        json.optString("videoId"),
                        json.optString("title").takeIf { it.isNotBlank() }
                    )
                    "progress" -> cb.onLocalProgress(json.optDouble("positionSec", 0.0))
                    "quality" -> cb.onLocalQuality(json.optString("quality").takeIf { it.isNotBlank() })
                    "error" -> {
                        val code = json.optInt("code", -1)
                        val mapped = if (code == -99) {
                            YouTubeProtocol.ERROR_CODE_API_LOAD_FAILED to json.optString(
                                "message",
                                "Não foi possível carregar a API oficial do YouTube."
                            )
                        } else {
                            YouTubeProtocol.mapIFrameError(code)
                        }
                        Log.e(
                            TAG,
                            YouTubeEmbedConfig.formatIframeErrorDiagnostic(
                                rawCode = code,
                                mappedCode = mapped.first,
                                docReferrer = json.optString("docReferrer"),
                                iframeReferrerPolicy = json.optString("iframeReferrerPolicy"),
                                userAgent = realUserAgent
                            )
                        )
                        cb.onPlayerError(mapped.first, mapped.second)
                    }
                }
            }
        }
    }

    private fun destroyWebViewSafely(wv: WebView) {
        runCatching { wv.evaluateJavascript("window.__heYtCleanup && window.__heYtCleanup();", null) }
        runCatching { wv.removeJavascriptInterface(JS_BRIDGE_NAME) }
        runCatching { wv.stopLoading() }
        runCatching { wv.loadUrl("about:blank") }
        runCatching { wv.clearHistory() }
        runCatching { wv.destroy() }
    }

    private class ImmersiveOverlayContainer(
        context: Context,
        private val onWindowFocusChangedCb: (Boolean) -> Unit,
        private val onBackPressedCb: () -> Boolean
    ) : FrameLayout(context) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            onWindowFocusChangedCb(hasWindowFocus)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                if (onBackPressedCb()) {
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }
    }

    private class TouchObservingFrameLayout(
        context: Context,
        private val onSingleTap: () -> Unit
    ) : FrameLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var downTimeMs = 0L
        private var moved = false

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downTimeMs = SystemClock.uptimeMillis()
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && (abs(ev.x - downX) > touchSlop || abs(ev.y - downY) > touchSlop)) {
                        moved = true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val elapsed = SystemClock.uptimeMillis() - downTimeMs
                    if (!moved && elapsed < 350L) {
                        onSingleTap()
                    }
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    private data class ScreenBounds(
        val widthPx: Int,
        val heightPx: Int,
        val insetTopPx: Int,
        val insetBottomPx: Int,
        val insetLeftPx: Int,
        val insetRightPx: Int
    )

    private fun readScreenBounds(): ScreenBounds {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            ScreenBounds(
                widthPx = metrics.bounds.width(),
                heightPx = metrics.bounds.height(),
                insetTopPx = insets.top,
                insetBottomPx = insets.bottom,
                insetLeftPx = insets.left,
                insetRightPx = insets.right
            )
        } else {
            val dm = appContext.resources.displayMetrics
            val resId = appContext.resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBarH = if (resId > 0) appContext.resources.getDimensionPixelSize(resId) else dp(24)
            ScreenBounds(
                widthPx = dm.widthPixels,
                heightPx = dm.heightPixels,
                insetTopPx = statusBarH,
                insetBottomPx = 0,
                insetLeftPx = 0,
                insetRightPx = 0
            )
        }
    }

    private fun clamp(value: Int, minVal: Int, maxVal: Int): Int {
        return value.coerceIn(minVal, maxVal.coerceAtLeast(minVal))
    }

    private fun dp(value: Int): Int {
        return (value * appContext.resources.displayMetrics.density + 0.5f).toInt()
    }

    companion object {
        private const val TAG = "HeYouTubePlayerOverlay"
        private const val JS_BRIDGE_NAME = "HeYouTubeBridge"
        private const val MAX_DIAG_ENTRIES = 32
        private const val FULLSCREEN_CONTROLS_TIMEOUT_MS = 4_000L
    }
}

internal object YouTubeEmbedConfig {
    const val DEFAULT_APP_HOST = "br.familia.e"
    const val PLAYER_PAGE_PATH = "/youtube-player.html"
    const val REFERRER_POLICY_HEADER = "Referrer-Policy"
    const val REFERRER_POLICY_VALUE = "strict-origin-when-cross-origin"
    private const val MAX_LOG_TEXT_LENGTH = 500

    private val HOST_REGEX = Regex("^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$")
    private val ALLOWED_SUBFRAME_HOSTS = setOf(
        "www.youtube.com",
        "youtube.com",
        "m.youtube.com",
        "www.youtube-nocookie.com",
        "youtube-nocookie.com",
        "consent.youtube.com",
        "consent.google.com",
        "accounts.youtube.com",
        "accounts.google.com"
    )
    private val DIAGNOSTIC_REFERER_HOSTS = setOf(
        "www.youtube.com",
        "youtube.com",
        "m.youtube.com",
        "www.youtube-nocookie.com",
        "youtube-nocookie.com",
        "consent.youtube.com"
    )

    fun resolveAppHost(packageName: String?): String {
        val candidate = packageName?.trim()?.lowercase().orEmpty()
        if (candidate.isEmpty() ||
            !candidate.contains('.') ||
            !HOST_REGEX.matches(candidate) ||
            candidate.contains("youtube") ||
            candidate.contains("youtu.be") ||
            candidate == "localhost" ||
            candidate.endsWith(".localhost")
        ) {
            return DEFAULT_APP_HOST
        }
        return candidate
    }

    fun buildPlayerOrigin(packageName: String?): String {
        return "https://${resolveAppHost(packageName)}"
    }

    fun buildPlayerReferer(packageName: String?): String {
        return "${buildPlayerOrigin(packageName)}/"
    }

    fun buildPlayerPageUrl(packageName: String?): String {
        return "${buildPlayerOrigin(packageName)}$PLAYER_PAGE_PATH"
    }

    fun buildLoadHeaders(packageName: String?): Map<String, String> {
        return mapOf(
            "Referer" to buildPlayerReferer(packageName),
            REFERRER_POLICY_HEADER to REFERRER_POLICY_VALUE
        )
    }

    fun buildInterceptResponseHeaders(): Map<String, String> {
        return mapOf(
            REFERRER_POLICY_HEADER to REFERRER_POLICY_VALUE,
            "Cache-Control" to "no-store"
        )
    }

    fun buildOfficialEmbedUrl(videoId: String, packageName: String?): String {
        val safeId = videoId.trim().takeIf { YouTubeProtocol.isValidVideoId(it) } ?: ""
        val encodedOrigin = URLEncoder.encode(buildPlayerOrigin(packageName), "UTF-8")
        val encodedReferrer = URLEncoder.encode(buildPlayerReferer(packageName), "UTF-8")
        return "https://www.youtube.com/embed/$safeId" +
            "?enablejsapi=1&autoplay=0&controls=1&playsinline=1&rel=0&modestbranding=1&fs=0" +
            "&origin=$encodedOrigin&widget_referrer=$encodedReferrer"
    }

    fun isAllowedNavigation(
        scheme: String?,
        host: String?,
        path: String?,
        isForMainFrame: Boolean,
        packageName: String?
    ): Boolean {
        val s = scheme?.lowercase().orEmpty()
        if (s != "https") return false
        val h = host?.lowercase().orEmpty()
        if (h.isEmpty()) return false
        if (isForMainFrame) {
            val expectedHost = resolveAppHost(packageName)
            val cleanPath = path?.takeIf { it.isNotEmpty() } ?: "/"
            return h == expectedHost && (cleanPath == "/" || cleanPath == PLAYER_PAGE_PATH)
        }
        return h in ALLOWED_SUBFRAME_HOSTS
    }

    fun shouldLogRequestReferer(host: String?, path: String?): Boolean {
        val h = host?.lowercase().orEmpty()
        if (h !in DIAGNOSTIC_REFERER_HOSTS) return false
        val p = path.orEmpty()
        return p.startsWith("/embed/") || p == "/iframe_api" || p.startsWith("/s/player/")
    }

    fun extractRefererHeader(headers: Map<String, String>?): String? {
        if (headers.isNullOrEmpty()) return null
        return headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
    }

    fun sanitizeDiagnosticUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return ""
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return rawUrl.take(MAX_LOG_TEXT_LENGTH)
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.encodedPath.orEmpty()
        return if (scheme.isNotEmpty() && host.isNotEmpty()) {
            "$scheme://$host$path".take(MAX_LOG_TEXT_LENGTH)
        } else {
            rawUrl.substringBefore('?').take(MAX_LOG_TEXT_LENGTH)
        }
    }

    fun formatRequestRefererDiagnostic(
        rawUrl: String?,
        isForMainFrame: Boolean,
        referer: String?
    ): String {
        val cleanUrl = sanitizeDiagnosticUrl(rawUrl)
        val cleanRef = referer?.takeIf { it.isNotBlank() } ?: "<ausente>"
        return "YT req | mainFrame=$isForMainFrame url=$cleanUrl referer=$cleanRef"
    }

    fun formatHttpErrorDiagnostic(
        rawUrl: String?,
        statusCode: Int?,
        reasonPhrase: String?,
        isForMainFrame: Boolean,
        referer: String?
    ): String {
        val cleanUrl = sanitizeDiagnosticUrl(rawUrl)
        val cleanRef = referer?.takeIf { it.isNotBlank() } ?: "<ausente>"
        return "YT HTTP error | mainFrame=$isForMainFrame status=${statusCode ?: -1} " +
            "reason=${reasonPhrase ?: ""} url=$cleanUrl referer=$cleanRef"
    }

    fun formatConsoleDiagnostic(
        level: String?,
        sourceId: String?,
        lineNumber: Int,
        message: String?
    ): String {
        val cleanSource = sanitizeDiagnosticUrl(sourceId)
        val cleanMsg = message?.replace('\n', ' ')?.take(MAX_LOG_TEXT_LENGTH).orEmpty()
        return "YT JS console | level=${level ?: "LOG"} src=$cleanSource:$lineNumber msg=$cleanMsg"
    }

    fun formatIframeErrorDiagnostic(
        rawCode: Int,
        mappedCode: String,
        docReferrer: String?,
        iframeReferrerPolicy: String?,
        userAgent: String?
    ): String {
        val cleanRef = docReferrer?.takeIf { it.isNotBlank() } ?: "<ausente>"
        val cleanPolicy = iframeReferrerPolicy?.takeIf { it.isNotBlank() } ?: "<ausente>"
        val cleanUa = userAgent?.take(MAX_LOG_TEXT_LENGTH).orEmpty()
        return "YT IFrame error | rawCode=$rawCode mapped=$mappedCode docReferrer=$cleanRef iframeReferrerPolicy=$cleanPolicy ua=$cleanUa"
    }

    fun buildOfficialIframeHtml(
        videoId: String,
        preferredQuality: String,
        packageName: String?,
        bridgeName: String = "HeYouTubeBridge",
        listId: String? = null,
        listIndexZeroBased: Int = -1
    ): String {
        val safeId = videoId.trim().takeIf { YouTubeProtocol.isValidVideoId(it) } ?: ""
        val topLevelVideoIdLine = if (safeId.isNotEmpty()) "            videoId: '$safeId',\n" else ""
        val safeQuality = preferredQuality.trim().replace(Regex("[^a-zA-Z0-9_]"), "")
            .ifEmpty { YouTubeProtocol.PREFERRED_QUALITY }
        val safeBridge = bridgeName.trim().replace(Regex("[^a-zA-Z0-9_]"), "")
            .ifEmpty { "HeYouTubeBridge" }
        val playerOrigin = buildPlayerOrigin(packageName)
        val playerReferer = buildPlayerReferer(packageName)
        return """
<!DOCTYPE html>
<html lang="pt-BR">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
  <meta name="referrer" content="$REFERRER_POLICY_VALUE" />
  <style>
    html, body, #player { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; overflow: hidden; border: 0; display: block; }
  </style>
</head>
<body>
  <div id="player" data-youtube-pip-disabled="true"></div>
  <script>
    (function() {
      var player = null;
      var suppressUntilMs = 0;
      var progressTimer = null;
      var preferredQuality = '$safeQuality';
      var videoId = '$safeId';
      var expectedMasterVideoId = videoId;
      var expectedMasterShouldPlay = true;
      var lastTrackId = videoId;
      var pendingSwitchVideoId = '';
      var pendingSwitchPosSec = 0;
      var pendingSwitchPlay = true;
      var lastProgressSec = -1;
      var playerOrigin = '$playerOrigin';
      var playerReferer = '$playerReferer';

      function emit(payload) {
        try {
          if (window.$safeBridge && window.$safeBridge.onEvent) {
            window.$safeBridge.onEvent(JSON.stringify(payload));
          }
        } catch (e) {}
      }

      function readMetaReferrer() {
        try {
          var meta = document.querySelector('meta[name="referrer"]');
          return meta ? (meta.getAttribute('content') || '') : '';
        } catch (e) {
          return '';
        }
      }

      function getManagedIframe() {
        try {
          if (player && typeof player.getIframe === 'function') {
            var f = player.getIframe();
            if (f) return f;
          }
        } catch (e) {}
        try {
          var el = document.getElementById('player');
          if (el && el.tagName && el.tagName.toUpperCase() === 'IFRAME') return el;
        } catch (e) {}
        return null;
      }

      function enforceIframeAttributes() {
        var iframe = getManagedIframe();
        if (!iframe) return null;
        try {
          iframe.setAttribute('referrerpolicy', '$REFERRER_POLICY_VALUE');
          iframe.referrerPolicy = '$REFERRER_POLICY_VALUE';
          iframe.setAttribute('allow', 'autoplay; encrypted-media');
          iframe.removeAttribute('allowfullscreen');
          iframe.setAttribute('data-youtube-pip-disabled', 'true');
        } catch (e) {}
        return iframe;
      }

      function emitDiag(stage) {
        var iframe = getManagedIframe();
        emit({
          event: 'diag',
          stage: stage,
          locationOrigin: String(window.location && window.location.origin || ''),
          locationHref: String(window.location && window.location.href || ''),
          docReferrer: String(document.referrer || ''),
          metaReferrer: readMetaReferrer(),
          iframeTag: iframe ? String(iframe.tagName || '') : '',
          iframeSrc: iframe ? String(iframe.getAttribute('src') || iframe.src || '') : '',
          iframeReferrerPolicy: iframe ? String(iframe.getAttribute('referrerpolicy') || '') : '',
          iframeAllow: iframe ? String(iframe.getAttribute('allow') || '') : ''
        });
      }

      emitDiag('boot');

      window.__heYtCleanup = function() {
        try {
          if (progressTimer) {
            clearInterval(progressTimer);
            progressTimer = null;
          }
        } catch (e) {}
        try {
          if (player && typeof player.destroy === 'function') {
            player.destroy();
          }
        } catch (e) {}
        player = null;
      };

      window.__heYtApplyCommand = function(kind, posSec, suppressMs, driftThreshold) {
        if (!player || kind === 'none') return;
        try {
          var playerState = typeof player.getPlayerState === 'function' ? player.getPlayerState() : undefined;
          if (kind === 'stop') {
            suppressUntilMs = Date.now() + (suppressMs || 900);
            if (playerState !== 2 && playerState !== 0) {
              player.pauseVideo();
            }
            return;
          }
          var localPos = Number(player.getCurrentTime ? player.getCurrentTime() : 0) || 0;
          var drifted = Math.abs(localPos - posSec) > (driftThreshold || 5.0);
          if (kind === 'seek') {
            if (drifted) {
              suppressUntilMs = Date.now() + (suppressMs || 1200);
              lastProgressSec = Math.max(0, posSec);
              player.seekTo(Math.max(0, posSec), true);
            }
            return;
          }
          if (drifted) {
            suppressUntilMs = Date.now() + (suppressMs || 900);
            lastProgressSec = Math.max(0, posSec);
            player.seekTo(Math.max(0, posSec), true);
          }
          if (kind === 'play') {
            if (playerState !== 1) {
              suppressUntilMs = Date.now() + (suppressMs || 900);
              try { player.setPlaybackQuality(preferredQuality); } catch (e) {}
              player.playVideo();
            }
          } else if (kind === 'pause') {
            if (playerState !== 2) {
              suppressUntilMs = Date.now() + (suppressMs || 900);
              player.pauseVideo();
            }
          }
        } catch (e) {}
      };

      window.__heYtSwitchTrack = function(nextVideoId, startPosSec, shouldPlay) {
        if (!nextVideoId) return;
        var safePos = Math.max(0, Number(startPosSec || 0) || 0);
        var playAfterLoad = (shouldPlay !== false);
        expectedMasterVideoId = nextVideoId;
        expectedMasterShouldPlay = playAfterLoad;
        if (!player || typeof player.loadVideoById !== 'function') {
          pendingSwitchVideoId = nextVideoId;
          pendingSwitchPosSec = safePos;
          pendingSwitchPlay = playAfterLoad;
          return;
        }
        var currentLoadedId = '';
        try {
          var curVd = player.getVideoData && player.getVideoData();
          if (curVd && curVd.video_id) currentLoadedId = curVd.video_id;
        } catch (e) {}
        if (currentLoadedId === nextVideoId && nextVideoId === lastTrackId && Math.abs((lastProgressSec || 0) - safePos) <= 2.0) return;
        try {
          suppressUntilMs = Date.now() + 2500;
          lastTrackId = nextVideoId;
          lastProgressSec = safePos;
          if (playAfterLoad && typeof player.loadVideoById === 'function') {
            player.loadVideoById({
              videoId: nextVideoId,
              startSeconds: safePos,
              suggestedQuality: preferredQuality
            });
          } else if (typeof player.cueVideoById === 'function') {
            player.cueVideoById({
              videoId: nextVideoId,
              startSeconds: safePos,
              suggestedQuality: preferredQuality
            });
          } else if (typeof player.loadVideoById === 'function') {
            player.loadVideoById(nextVideoId, safePos);
          }
        } catch (e) {}
      };

      window.onYouTubeIframeAPIReady = function() {
        try {
          var pVars = {
            autoplay: 0,
            controls: 1,
            playsinline: 1,
            rel: 0,
            modestbranding: 1,
            iv_load_policy: 3,
            cc_load_policy: 0,
            fs: 0,
            enablejsapi: 1,
            origin: playerOrigin,
            widget_referrer: playerReferer
          };
          var pConfig = {
            width: '100%',
            height: '100%',
$topLevelVideoIdLine            playerVars: pVars,
            events: {
              onReady: function(ev) {
                if (ev && ev.target && (!player || typeof player.loadVideoById !== 'function')) {
                  player = ev.target;
                }
                enforceIframeAttributes();
                emitDiag('player_ready');
                try { ev.target.setPlaybackQuality(preferredQuality); } catch (e) {}
                var q = '';
                try { q = ev.target.getPlaybackQuality() || preferredQuality; } catch (e) { q = preferredQuality; }
                if (!pendingSwitchVideoId) {
                  try {
                    var initVd = ev.target.getVideoData && ev.target.getVideoData();
                    if (initVd && initVd.video_id) {
                      lastTrackId = initVd.video_id;
                    }
                  } catch (e) {}
                }
                if (pendingSwitchVideoId) {
                  var swId = pendingSwitchVideoId;
                  var swPos = pendingSwitchPosSec;
                  var swPlay = pendingSwitchPlay;
                  pendingSwitchVideoId = '';
                  pendingSwitchPosSec = 0;
                  pendingSwitchPlay = true;
                  window.__heYtSwitchTrack(swId, swPos, swPlay);
                }
                emit({ event: 'ready', quality: q });
                if (progressTimer) clearInterval(progressTimer);
                progressTimer = setInterval(function() {
                  if (!player || !player.getCurrentTime) return;
                  try {
                    var t = Number(player.getCurrentTime() || 0);
                    if (isFinite(t)) {
                      if (lastProgressSec >= 0 && Date.now() >= suppressUntilMs && Math.abs(t - lastProgressSec) > 5.0) {
                        suppressUntilMs = Date.now() + 900;
                        emit({ event: 'seek', positionSec: t });
                      }
                      lastProgressSec = t;
                      emit({ event: 'progress', positionSec: t });
                    }
                  } catch (e) {}
                }, 500);
              },
              onStateChange: function(ev) {
                try {
                  var q = ev.target.getPlaybackQuality && ev.target.getPlaybackQuality();
                  if (q) emit({ event: 'quality', quality: q });
                } catch (e) {}
                if (Date.now() < suppressUntilMs) return;
                var pos = 0;
                try { pos = Number(ev.target.getCurrentTime() || 0); } catch (e) {}
                if (ev.data === 1 || ev.data === 3) {
                  try {
                    var vd = ev.target.getVideoData && ev.target.getVideoData();
                    if (vd && vd.video_id && expectedMasterVideoId && vd.video_id !== expectedMasterVideoId) {
                      suppressUntilMs = Date.now() + 2500;
                      lastTrackId = expectedMasterVideoId;
                      lastProgressSec = Math.max(0, lastProgressSec || 0);
                      if (expectedMasterShouldPlay && typeof player.loadVideoById === 'function') {
                        player.loadVideoById({ videoId: expectedMasterVideoId, startSeconds: lastProgressSec, suggestedQuality: preferredQuality });
                      } else if (typeof player.cueVideoById === 'function') {
                        player.cueVideoById({ videoId: expectedMasterVideoId, startSeconds: lastProgressSec, suggestedQuality: preferredQuality });
                      }
                      return;
                    }
                  } catch (e) {}
                }
                if (ev.data === 1) {
                  emit({ event: 'play', positionSec: pos });
                } else if (ev.data === 2) {
                  emit({ event: 'pause', positionSec: pos });
                } else if (ev.data === 0) {
                  // E apenas aguarda o H enviar a próxima faixa da playlist
                }
              },
              onPlaybackQualityChange: function(ev) {
                if (ev && ev.data) emit({ event: 'quality', quality: ev.data });
              },
              onError: function(ev) {
                var iframe = getManagedIframe();
                emit({
                  event: 'error',
                  code: ev && typeof ev.data === 'number' ? ev.data : -1,
                  docReferrer: String(document.referrer || ''),
                  iframeReferrerPolicy: iframe ? String(iframe.getAttribute('referrerpolicy') || '') : ''
                });
              }
            }
          };
          player = new YT.Player('player', pConfig);
          enforceIframeAttributes();
          emitDiag('player_created');
        } catch (err) {
          emit({
            event: 'error',
            code: -99,
            message: 'Falha ao inicializar player oficial do YouTube.',
            docReferrer: String(document.referrer || ''),
            iframeReferrerPolicy: ''
          });
        }
      };

      var tag = document.createElement('script');
      tag.src = 'https://www.youtube.com/iframe_api';
      tag.async = true;
      tag.onerror = function() {
        emit({
          event: 'error',
          code: -99,
          message: 'Falha ao baixar a API oficial do YouTube.',
          docReferrer: String(document.referrer || ''),
          iframeReferrerPolicy: ''
        });
      };
      document.head.appendChild(tag);
    })();
  </script>
</body>
</html>
        """.trimIndent()
    }
}
