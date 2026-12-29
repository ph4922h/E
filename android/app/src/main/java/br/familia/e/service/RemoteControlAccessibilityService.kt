package br.familia.e.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import br.familia.e.HeSessionCoordinator

class RemoteControlAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val homeLauncherPackage: String? by lazy {
        runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo
                ?.packageName
                ?.lowercase()
        }.getOrNull()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "RemoteControlAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (!HeSessionCoordinator.isYouTubeFullscreenExpanded()) return
        if (HeSessionCoordinator.isYouTubeWithinFullscreenSettleWindow()) return

        val pkg = event.packageName?.toString()?.lowercase().orEmpty()
        val cls = event.className?.toString()?.lowercase().orEmpty()
        if (pkg.isBlank() || pkg == packageName.lowercase()) return

        val homePkg = homeLauncherPackage
        val isHomeOrRecents = (!homePkg.isNullOrBlank() && pkg == homePkg && !cls.contains("dialog")) ||
            cls.contains("recents") ||
            cls.contains("overview")
        if (isHomeOrRecents) {
            mainHandler.post {
                HeSessionCoordinator.minimizeYouTubeIfExpanded()
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        Log.i(TAG, "RemoteControlAccessibilityService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun resolveRealScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Pair(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1))
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            Pair(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
        }
    }

    private fun toScreenPoint(normX: Double, normY: Double, w: Int, h: Int): Pair<Float, Float> {
        val cx = normX.coerceIn(0.0, 1.0)
        val cy = normY.coerceIn(0.0, 1.0)
        val px = (cx * w).toFloat().coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val py = (cy * h).toFloat().coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        return Pair(px, py)
    }

    private fun dispatchTapInternal(normX: Double, normY: Double, onDone: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            onDone(false)
            return
        }
        val (w, h) = resolveRealScreenSize()
        val (px, py) = toScreenPoint(normX, normY, w, h)
        val path = Path().apply { moveTo(px, py) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    onDone(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onDone(false)
                }
            },
            null
        )
        if (!accepted) {
            onDone(false)
        }
    }

    private fun dispatchSwipeInternal(
        normPoints: List<Pair<Double, Double>>,
        durationMs: Long,
        onDone: (Boolean) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || normPoints.size < 2) {
            onDone(false)
            return
        }
        val (w, h) = resolveRealScreenSize()
        val path = Path()
        val first = toScreenPoint(normPoints.first().first, normPoints.first().second, w, h)
        path.moveTo(first.first, first.second)
        for (i in 1 until normPoints.size) {
            val pt = toScreenPoint(normPoints[i].first, normPoints[i].second, w, h)
            path.lineTo(pt.first, pt.second)
        }
        val safeDuration = durationMs.coerceIn(80L, 1200L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    onDone(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onDone(false)
                }
            },
            null
        )
        if (!accepted) {
            onDone(false)
        }
    }

    companion object {
        private const val TAG = "HeRemoteControlA11y"

        @Volatile
        private var instance: RemoteControlAccessibilityService? = null

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabled = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull() ?: return false
            val target = ComponentName(context, RemoteControlAccessibilityService::class.java)
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                val raw = splitter.next()
                val cn = ComponentName.unflattenFromString(raw)
                if (cn != null && cn == target) {
                    return true
                }
            }
            return false
        }

        fun performTap(normX: Double, normY: Double, onDone: (Boolean) -> Unit) {
            val svc = instance
            if (svc == null) {
                onDone(false)
                return
            }
            runCatching { svc.dispatchTapInternal(normX, normY, onDone) }
                .onFailure {
                    Log.w(TAG, "performTap failed: ${it.message}")
                    onDone(false)
                }
        }

        fun performSwipe(
            normPoints: List<Pair<Double, Double>>,
            durationMs: Long,
            onDone: (Boolean) -> Unit
        ) {
            val svc = instance
            if (svc == null) {
                onDone(false)
                return
            }
            runCatching { svc.dispatchSwipeInternal(normPoints, durationMs, onDone) }
                .onFailure {
                    Log.w(TAG, "performSwipe failed: ${it.message}")
                    onDone(false)
                }
        }

        fun performGlobalNav(action: String, onDone: (Boolean) -> Unit) {
            val svc = instance
            if (svc == null) {
                onDone(false)
                return
            }
            val globalAction = when (action) {
                "back" -> GLOBAL_ACTION_BACK
                "home" -> GLOBAL_ACTION_HOME
                "recents" -> GLOBAL_ACTION_RECENTS
                else -> {
                    onDone(false)
                    return
                }
            }
            runCatching { svc.performGlobalAction(globalAction) }
                .onSuccess { ok -> onDone(ok) }
                .onFailure {
                    Log.w(TAG, "performGlobalNav($action) failed: ${it.message}")
                    onDone(false)
                }
        }
    }
}
