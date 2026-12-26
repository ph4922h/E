package br.familia.e.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import br.familia.e.HeSessionCoordinator

/**
 * Restaura a conexão H <-> E automaticamente após reinicialização do aparelho
 * ou atualização do aplicativo, respeitando as restrições do Android.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        Log.i(TAG, "Restoring E background session on $action")
        HeSessionCoordinator.restoreSessionIfPaired(context.applicationContext, startService = true)
    }

    companion object {
        private const val TAG = "HeBootReceiver"
    }
}
