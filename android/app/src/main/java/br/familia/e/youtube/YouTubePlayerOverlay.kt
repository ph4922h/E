package br.familia.e.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Display personalizado e totalmente independente para o player oficial
 * YouTube IFrame API no Projeto E.
 *
 * Regras de isolamento garantidas:
 * - Zero referência a FloatingVideoOverlay, FloatingVideoStateController,
 *   FloatingVideoGeometry, RoundedTextureVideoView, EglBase ou WebRTC.
 * - Zero uso de PiP nativo (fs=0, onShowCustomView suprimido, sem enterPictureInPictureMode).
 * - Minimização/expansão interna mantém a MESMA WebView montada sem interromper o vídeo.
 */
class YouTubePlayerOverlay(private val appContext: Context) {

    interface Listener {
        fun onPlayerReady(quality: String?)
        fun onLocalPlay(positionSec: Double)
        fun onLocalPause(positionSec: Double)
        fun onLocalProgress(positionSec: Double)
        fun onLocalQuality(quality: String?)
        fun onPlayerError(code: String, message: String)
        fun onCloseRequested()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootContainer: LinearLayout? = null
    private var headerTitleView: TextView? = null
    private var statusBadgeView: TextView? = null
    private var coexistenceView: TextView? = null
    private var errorBannerView: TextView? = null
    private var webHost: FrameLayout? = null
    private var webView: WebView? = null
    private var resizeButton: ImageButton? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private var activeSessionId: String? = null
    private var activeVideoId: String? = null
    private var currentListener: Listener? = null
    private var isExpanded = false
    private var lastCompactX = 0
    private var lastCompactY = 0
    private var compactPositionInitialized = false

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun isShowing(): Boolean = rootContainer != null

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun show(
        sessionId: String,
        videoId: String,
        videoTitle: String?,
        preferredQuality: String,
        listener: Listener,
        onShowFailed: () -> Unit = {}
    ) {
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
            // Posição padrão inferior esquerda — oposta ao canto superior direito do miniplayer WebRTC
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

            val root = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                elevation = dp(10).toFloat()
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.rgb(16, 20, 28))
                    setStroke(dp(1), Color.argb(120, 92, 148, 255))
                }
                clipToOutline = true
            }

            val header = buildHeaderView(videoTitle ?: "YouTube Sincronizado")
            root.addView(header)

            val coex = TextView(appContext).apply {
                setTextColor(Color.rgb(251, 191, 36))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setBackgroundColor(Color.argb(40, 251, 191, 36))
                visibility = View.GONE
            }
            coexistenceView = coex
            root.addView(coex)

            val errBanner = TextView(appContext).apply {
                setTextColor(Color.rgb(254, 202, 202))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setBackgroundColor(Color.argb(75, 220, 38, 38))
                visibility = View.GONE
            }
            errorBannerView = errBanner
            root.addView(errBanner)

            val host = FrameLayout(appContext).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    videoHeight
                )
            }
            val wv = createHardenedYouTubeWebView(sessionId, videoId, preferredQuality)
            host.addView(
                wv,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            root.addView(host)

            attachDragController(header)

            try {
                windowManager.addView(root, params)
                rootContainer = root
                webHost = host
                webView = wv
                windowParams = params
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

    fun updateStatus(statusText: String, qualityLabel: String? = null) {
        mainHandler.post {
            val badge = statusBadgeView ?: return@post
            badge.text = if (!qualityLabel.isNullOrBlank()) "$statusText · $qualityLabel" else statusText
        }
    }

    fun updateCoexistenceWarning(callActive: Boolean, screenShareActive: Boolean) {
        mainHandler.post {
            val view = coexistenceView ?: return@post
            val parts = mutableListOf<String>()
            if (callActive) {
                parts.add("Chamada ativa: áudio em modo comunicação")
            }
            if (screenShareActive) {
                parts.add("Transmissão de tela ativa")
            }
            if (parts.isEmpty()) {
                view.visibility = View.GONE
            } else {
                view.text = parts.joinToString(" • ")
                view.visibility = View.VISIBLE
            }
        }
    }

    fun showError(message: String) {
        mainHandler.post {
            val view = errorBannerView ?: return@post
            view.text = message
            view.visibility = View.VISIBLE
        }
    }

    fun dismiss() {
        mainHandler.post {
            dismissInternal()
        }
    }

    private fun dismissInternal() {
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
        headerTitleView = null
        statusBadgeView = null
        coexistenceView = null
        errorBannerView = null
        webHost = null
        webView = null
        resizeButton = null
        windowParams = null
        activeSessionId = null
        activeVideoId = null
        currentListener = null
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

        val statusView = TextView(appContext).apply {
            text = "Preparando reprodução"
            setTextColor(Color.rgb(141, 152, 173))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusBadgeView = statusView

        textColumn.addView(titleView)
        textColumn.addView(statusView)
        header.addView(textColumn)

        val toggleBtn = ImageButton(appContext).apply {
            setImageResource(android.R.drawable.ic_menu_crop)
            setColorFilter(Color.rgb(226, 230, 239))
            background = null
            contentDescription = "Expandir ou minimizar player do YouTube"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { toggleExpandedSize() }
        }
        resizeButton = toggleBtn
        header.addView(toggleBtn)

        val closeBtn = ImageButton(appContext).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.rgb(248, 113, 113))
            background = null
            contentDescription = "Fechar vídeo do YouTube"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener {
                val cb = currentListener
                cb?.onCloseRequested()
            }
        }
        header.addView(closeBtn)

        return header
    }

    private fun toggleExpandedSize() {
        val root = rootContainer ?: return
        val host = webHost ?: return
        val params = windowParams ?: return
        val screen = readScreenBounds()
        isExpanded = !isExpanded

        val targetW = if (isExpanded) {
            (screen.widthPx - dp(12)).coerceAtLeast(dp(280))
        } else {
            (screen.widthPx - dp(24)).coerceIn(dp(260), dp(360))
        }
        val targetVideoH = (targetW * 9f / 16f).roundToInt()
        val hostParams = host.layoutParams
        hostParams.height = targetVideoH
        host.layoutParams = hostParams

        params.width = targetW
        if (isExpanded) {
            lastCompactX = params.x
            lastCompactY = params.y
            params.x = ((screen.widthPx - targetW) / 2).coerceAtLeast(dp(4))
            params.y = screen.insetTopPx + dp(24)
        } else {
            params.x = clamp(lastCompactX, dp(8), (screen.widthPx - targetW - dp(8)).coerceAtLeast(dp(8)))
            params.y = clamp(
                lastCompactY,
                screen.insetTopPx + dp(8),
                (screen.heightPx - screen.insetBottomPx - targetVideoH - dp(56))
                    .coerceAtLeast(screen.insetTopPx + dp(8))
            )
        }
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
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val screen = readScreenBounds()
                        val maxX = (screen.widthPx - params.width - dp(4)).coerceAtLeast(dp(4))
                        val rootH = root.height.takeIf { it > 0 } ?: dp(240)
                        val maxY = (screen.heightPx - screen.insetBottomPx - rootH - dp(4))
                            .coerceAtLeast(screen.insetTopPx + dp(4))
                        params.x = clamp((startX + dx).roundToInt(), dp(4), maxX)
                        params.y = clamp((startY + dy).roundToInt(), screen.insetTopPx + dp(4), maxY)
                        lastCompactX = params.x
                        lastCompactY = params.y
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    dragging
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragging
                    dragging = false
                    wasDragging
                }
                else -> false
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createHardenedYouTubeWebView(
        sessionId: String,
        videoId: String,
        preferredQuality: String
    ): WebView {
        val wv = WebView(appContext)
        wv.setBackgroundColor(Color.BLACK)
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
        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                // Bloqueia tela cheia nativa / PiP automático do WebView
                callback?.onCustomViewHidden()
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri: Uri = request?.url ?: return true
                val host = uri.host?.lowercase().orEmpty()
                val allowed = uri.scheme == "https" && (
                    host == "www.youtube.com" ||
                        host == "youtube.com" ||
                        host == "m.youtube.com" ||
                        host == "www.youtube-nocookie.com" ||
                        host == "youtube-nocookie.com"
                    )
                // Bloqueia navegação externa dentro do player
                return !allowed
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (view !== webView || activeSessionId != sessionId) return
                if (request?.isForMainFrame == true) {
                    currentListener?.onPlayerError(
                        "api_load_failed",
                        "Não foi possível carregar o player oficial do YouTube."
                    )
                }
            }
        }
        wv.addJavascriptInterface(YouTubeJsBridge(wv, sessionId), JS_BRIDGE_NAME)
        val html = buildOfficialIframeHtml(videoId, preferredQuality)
        wv.loadDataWithBaseURL("https://www.youtube.com", html, "text/html", "UTF-8", null)
        return wv
    }

    private inner class YouTubeJsBridge(
        private val ownerWebView: WebView,
        private val ownerSessionId: String
    ) {
        @JavascriptInterface
        fun onEvent(rawJson: String) {
            val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
            val event = json.optString("event")
            mainHandler.post {
                if (webView !== ownerWebView || activeSessionId != ownerSessionId) return@post
                val cb = currentListener ?: return@post
                when (event) {
                    "ready" -> cb.onPlayerReady(json.optString("quality").takeIf { it.isNotBlank() })
                    "play" -> cb.onLocalPlay(json.optDouble("positionSec", 0.0))
                    "pause" -> cb.onLocalPause(json.optDouble("positionSec", 0.0))
                    "progress" -> cb.onLocalProgress(json.optDouble("positionSec", 0.0))
                    "quality" -> cb.onLocalQuality(json.optString("quality").takeIf { it.isNotBlank() })
                    "error" -> {
                        val code = json.optInt("code", -1)
                        val mapped = if (code == -99) {
                            "api_load_failed" to json.optString(
                                "message",
                                "Não foi possível carregar a API oficial do YouTube."
                            )
                        } else {
                            YouTubeProtocol.mapIFrameError(code)
                        }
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

    private fun buildOfficialIframeHtml(videoId: String, preferredQuality: String): String {
        val safeId = videoId.trim().takeIf { YouTubeProtocol.isValidVideoId(it) } ?: ""
        val safeQuality = preferredQuality.trim().replace(Regex("[^a-zA-Z0-9_]"), "")
            .ifEmpty { YouTubeProtocol.PREFERRED_QUALITY }
        return """
<!DOCTYPE html>
<html lang="pt-BR">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
  <style>
    html, body, #player { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; overflow: hidden; }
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

      function emit(payload) {
        try {
          if (window.$JS_BRIDGE_NAME && window.$JS_BRIDGE_NAME.onEvent) {
            window.$JS_BRIDGE_NAME.onEvent(JSON.stringify(payload));
          }
        } catch (e) {}
      }

      window.__heYtCleanup = function() {
        try {
          if (progressTimer) {
            clearInterval(progressTimer);
            progressTimer = null;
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
          var drifted = Math.abs(localPos - posSec) > (driftThreshold || 1.5);
          if (kind === 'seek') {
            if (drifted) {
              suppressUntilMs = Date.now() + (suppressMs || 1200);
              player.seekTo(Math.max(0, posSec), true);
            }
            return;
          }
          if (drifted) {
            suppressUntilMs = Date.now() + (suppressMs || 900);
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

      window.onYouTubeIframeAPIReady = function() {
        try {
          player = new YT.Player('player', {
            videoId: '$safeId',
            playerVars: {
              autoplay: 0,
              controls: 1,
              playsinline: 1,
              rel: 0,
              modestbranding: 1,
              fs: 0,
              enablejsapi: 1,
              origin: 'https://www.youtube.com'
            },
            events: {
              onReady: function(ev) {
                try { ev.target.setPlaybackQuality(preferredQuality); } catch (e) {}
                var q = '';
                try { q = ev.target.getPlaybackQuality() || preferredQuality; } catch (e) { q = preferredQuality; }
                emit({ event: 'ready', quality: q });
                if (progressTimer) clearInterval(progressTimer);
                progressTimer = setInterval(function() {
                  if (!player || !player.getCurrentTime) return;
                  try {
                    var t = Number(player.getCurrentTime() || 0);
                    if (isFinite(t)) emit({ event: 'progress', positionSec: t });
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
                if (ev.data === 1) {
                  emit({ event: 'play', positionSec: pos });
                } else if (ev.data === 2) {
                  emit({ event: 'pause', positionSec: pos });
                }
              },
              onPlaybackQualityChange: function(ev) {
                if (ev && ev.data) emit({ event: 'quality', quality: ev.data });
              },
              onError: function(ev) {
                emit({ event: 'error', code: ev && typeof ev.data === 'number' ? ev.data : -1 });
              }
            }
          });
        } catch (err) {
          emit({ event: 'error', code: -99, message: 'Falha ao inicializar player oficial do YouTube.' });
        }
      };

      var tag = document.createElement('script');
      tag.src = 'https://www.youtube.com/iframe_api';
      tag.async = true;
      tag.onerror = function() {
        emit({ event: 'error', code: -99, message: 'Falha ao baixar a API oficial do YouTube.' });
      };
      document.head.appendChild(tag);
    })();
  </script>
</body>
</html>
        """.trimIndent()
    }

    private data class ScreenBounds(
        val widthPx: Int,
        val heightPx: Int,
        val insetTopPx: Int,
        val insetBottomPx: Int
    )

    private fun readScreenBounds(): ScreenBounds {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars()
            )
            ScreenBounds(
                widthPx = metrics.bounds.width(),
                heightPx = metrics.bounds.height(),
                insetTopPx = insets.top,
                insetBottomPx = insets.bottom
            )
        } else {
            val dm = appContext.resources.displayMetrics
            ScreenBounds(
                widthPx = dm.widthPixels,
                heightPx = dm.heightPixels,
                insetTopPx = 0,
                insetBottomPx = 0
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
    }
}
