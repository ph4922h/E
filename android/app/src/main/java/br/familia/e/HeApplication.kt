package br.familia.e

import android.app.Application
import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.google.firebase.FirebaseApp

/**
 * Inicializa o Firebase e restaura automaticamente a conexão H <-> E
 * sempre que o processo for criado pelo Android (abertura, boot ou serviço).
 */
class HeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching {
            if (FirebaseApp.getApps(this).isEmpty()) {
                FirebaseApp.initializeApp(this)
            }
        }.onFailure { e ->
            Log.w(TAG, "Firebase init skipped in Application.onCreate: ${e.message}")
        }
        HeSessionCoordinator.ensureInitialized(this)
        val canStartFromBg = runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(packageName) == true
        }.getOrDefault(false)
        HeSessionCoordinator.restoreSessionIfPaired(this, startService = canStartFromBg)
    }

    companion object {
        private const val TAG = "HeApplication"
    }
}
