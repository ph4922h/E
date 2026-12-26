package br.familia.e.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import br.familia.e.HeSessionCoordinator
import br.familia.e.data.DeviceStateStore
import br.familia.e.data.RoomRepository
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.util.concurrent.ConcurrentHashMap

class NotificationBridgeService : NotificationListenerService() {
    private val roomRepository = RoomRepository()
    private val recentKeys = ConcurrentHashMap<String, Long>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        HeSessionCoordinator.restoreSessionIfPaired(applicationContext, startService = true)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val notification = sbn.notification ?: return
        val flags = notification.flags
        // Ignora notificações persistentes/em andamento ou resumos de grupo
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        if (FirebaseApp.getApps(applicationContext).isEmpty()) {
            FirebaseApp.initializeApp(applicationContext)
        }
        val user = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull() ?: return
        val store = DeviceStateStore(applicationContext)
        val roomCode = store.getRoomId().trim()
        if (roomCode.isEmpty()) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val body = bigText.ifEmpty { text }

        if (title.isEmpty() && body.isEmpty()) return

        val dedupKey = "$pkg|$title|$body"
        val now = System.currentTimeMillis()
        val last = recentKeys[dedupKey]
        if (last != null && now - last < DEDUP_WINDOW_MS) return
        recentKeys[dedupKey] = now
        if (recentKeys.size > 100) {
            recentKeys.entries.removeIf { now - it.value > DEDUP_WINDOW_MS * 3 }
        }

        val appName = resolveAppLabel(pkg)
        runCatching {
            roomRepository.writeNotification(
                roomCode = roomCode,
                ownerUid = user.uid,
                appName = appName,
                title = title,
                body = body
            )
        }.onFailure { e ->
            Log.w(TAG, "Failed forwarding notification from $pkg", e)
        }
    }

    private fun resolveAppLabel(pkg: String): String {
        return runCatching {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString().trim().ifEmpty { pkg }
        }.getOrDefault(pkg)
    }

    companion object {
        private const val TAG = "HeNotifBridge"
        private const val DEDUP_WINDOW_MS = 10_000L
    }
}
