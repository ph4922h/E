package br.familia.e

import android.app.Application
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
        HeSessionCoordinator.restoreSessionIfPaired(this, startService = false)
    }

    companion object {
        private const val TAG = "HeApplication"
    }
}
