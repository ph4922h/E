package br.familia.e

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Activity transparente auxiliar que dispara diretamente a janela nativa oficial
 * do Android (MediaProjection) sem abrir a interface principal do E e sem duplicar confirmações.
 */
class ScreenProjectionProxyActivity : ComponentActivity() {
    private var launched = false

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            HeSessionCoordinator.startScreenShareWithProjection(applicationContext, data) {
                if (!isFinishing && !isDestroyed) {
                    finish()
                    overridePendingTransition(0, 0)
                }
            }
        } else {
            HeSessionCoordinator.rejectIncomingScreen(applicationContext)
            finish()
            overridePendingTransition(0, 0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            launched = savedInstanceState.getBoolean(KEY_LAUNCHED, false)
        }
        if (!launched) {
            launched = true
            launchNativePrompt()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCHED, launched)
    }

    private fun launchNativePrompt() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        runCatching {
            projectionLauncher.launch(intent)
        }.onFailure { e ->
            Log.w(TAG, "Failed launching native MediaProjection prompt: ${e.message}")
            HeSessionCoordinator.rejectIncomingScreen(applicationContext)
            finish()
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val TAG = "HeScreenProxy"
        private const val KEY_LAUNCHED = "screen_prompt_launched"

        fun createIntent(context: Context): Intent {
            return Intent(context, ScreenProjectionProxyActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
        }
    }
}
