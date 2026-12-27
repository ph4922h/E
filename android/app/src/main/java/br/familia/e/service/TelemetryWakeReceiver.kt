package br.familia.e.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import br.familia.e.HeSessionCoordinator
import br.familia.e.telemetry.ShortWakeLockRunner

/**
 * Receiver interno para manter o heartbeat periódico durante deep sleep
 * (Android 12–15 compatível via setAndAllowWhileIdle sem exigir SCHEDULE_EXACT_ALARM)
 * e restaurar o serviço caso a tarefa seja removida dos aplicativos recentes.
 */
class TelemetryWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext

        when (action) {
            ACTION_HEARTBEAT_ALARM -> {
                val pendingResult = goAsync()
                val lease = ShortWakeLockRunner.acquire(appContext, timeoutMs = 10_000L)
                val safetyHandler = Handler(Looper.getMainLooper())
                val finishGuard = Runnable {
                    lease.releaseOnce()
                    runCatching { pendingResult.finish() }
                }
                safetyHandler.postDelayed(finishGuard, 9_000L)

                HeSessionCoordinator.onHeartbeatAlarm(appContext) {
                    safetyHandler.removeCallbacks(finishGuard)
                    lease.releaseOnce()
                    runCatching { pendingResult.finish() }
                }
            }

            ACTION_TASK_RECOVERY -> {
                Log.i(TAG, "Recovering paired E session after task removal")
                HeSessionCoordinator.restoreSessionIfPaired(appContext, startService = true)
            }
        }
    }

    companion object {
        private const val TAG = "HeTelemetryWake"
        const val ACTION_HEARTBEAT_ALARM = "br.familia.e.action.HEARTBEAT_ALARM"
        const val ACTION_TASK_RECOVERY = "br.familia.e.action.TASK_RECOVERY"
        private const val REQ_HEARTBEAT = 5101
        private const val REQ_TASK_RECOVERY = 5102

        private fun buildPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context.applicationContext, TelemetryWakeReceiver::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context.applicationContext,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        fun scheduleHeartbeatAlarm(context: Context, delayMs: Long) {
            val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildPendingIntent(context, ACTION_HEARTBEAT_ALARM, REQ_HEARTBEAT)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(5_000L)
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }.onFailure { e ->
                Log.w(TAG, "Unable to schedule heartbeat alarm: ${e.message}")
            }
        }

        fun cancelHeartbeatAlarm(context: Context) {
            val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildPendingIntent(context, ACTION_HEARTBEAT_ALARM, REQ_HEARTBEAT)
            runCatching { am.cancel(pi) }
        }

        fun scheduleTaskRecoveryAlarm(context: Context, delayMs: Long = 2_000L) {
            val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildPendingIntent(context, ACTION_TASK_RECOVERY, REQ_TASK_RECOVERY)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1_000L)
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }.onFailure { e ->
                Log.w(TAG, "Unable to schedule task recovery alarm: ${e.message}")
            }
        }

        fun cancelTaskRecoveryAlarm(context: Context) {
            val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildPendingIntent(context, ACTION_TASK_RECOVERY, REQ_TASK_RECOVERY)
            runCatching { am.cancel(pi) }
        }
    }
}
