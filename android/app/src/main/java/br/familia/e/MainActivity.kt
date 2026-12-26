package br.familia.e

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import br.familia.e.data.AppStage
import br.familia.e.data.DevicePermission
import br.familia.e.data.DeviceStateStore
import br.familia.e.ui.LockedScreen
import br.familia.e.ui.OnboardingScreen
import br.familia.e.ui.PermissionsScreen
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider

class MainActivity : ComponentActivity() {
    private lateinit var store: DeviceStateStore

    private var stage by mutableStateOf(AppStage.ONBOARDING)
    private var isSignedIn by mutableStateOf(false)
    private var isBusy by mutableStateOf(false)
    private var authError by mutableStateOf<String?>(null)
    private var grantedPermissions by mutableStateOf<Set<DevicePermission>>(emptySet())
    private var pendingRuntimePermission: DevicePermission? = null

    private val googleSignInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            isBusy = false
            authError = "Não foi possível entrar com a conta Google."
            return@registerForActivityResult
        }

        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(ApiException::class.java)
            val idToken = account.idToken
            if (idToken.isNullOrBlank()) {
                isBusy = false
                authError = "Não foi possível entrar com a conta Google."
                return@registerForActivityResult
            }
            val credential = GoogleAuthProvider.getCredential(idToken, null)
            FirebaseAuth.getInstance().signInWithCredential(credential)
                .addOnCompleteListener { authTask ->
                    isBusy = false
                    if (authTask.isSuccessful) {
                        isSignedIn = true
                        authError = null
                    } else {
                        authError = "Não foi possível entrar com a conta Google."
                    }
                }
        } catch (_: Exception) {
            isBusy = false
            authError = "Não foi possível entrar com a conta Google."
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            grantedPermissions = store.markPermissionGranted(DevicePermission.SCREEN)
        }
    }

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val target = pendingRuntimePermission ?: return@registerForActivityResult
        pendingRuntimePermission = null

        val anyGranted = grants.values.any { it }
        when (target) {
            DevicePermission.CAMERA -> {
                if (hasPermission(Manifest.permission.CAMERA)) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.CAMERA)
                } else if (!anyGranted) {
                    openAppDetailsSettings()
                }
            }
            DevicePermission.MICROPHONE -> {
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.MICROPHONE)
                } else if (!anyGranted) {
                    openAppDetailsSettings()
                }
            }
            DevicePermission.LOCATION -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) &&
                    !hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                ) {
                    openAppDetailsSettings()
                } else if (hasLocationPermission()) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.LOCATION)
                } else {
                    openAppDetailsSettings()
                }
            }
            DevicePermission.NOTIFICATIONS -> {
                if (hasNotificationPermission()) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.NOTIFICATIONS)
                } else {
                    openNotificationSettings()
                }
            }
            else -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        store = DeviceStateStore(this)
        stage = store.getStage()
        grantedPermissions = store.getGrantedPermissions()

        if (FirebaseApp.getApps(this).isNotEmpty()) {
            isSignedIn = FirebaseAuth.getInstance().currentUser != null
        }

        setContent {
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME && stage == AppStage.PERMISSIONS) {
                        syncSystemPermissionsOnResume()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            when (stage) {
                AppStage.LOCKED -> LockedScreen()
                AppStage.PERMISSIONS -> PermissionsScreen(
                    grantedPermissions = grantedPermissions,
                    onRequestPermission = { permission -> requestOrRedirectPermission(permission) },
                    onContinueClick = {
                        if (grantedPermissions.size == DevicePermission.entries.size) {
                            store.setStage(AppStage.LOCKED)
                            store.syncToFirestore(grantedPermissions, AppStage.LOCKED)
                            stage = AppStage.LOCKED
                        }
                    }
                )
                AppStage.ONBOARDING -> OnboardingScreen(
                    isSignedIn = isSignedIn,
                    isBusy = isBusy,
                    errorMessage = authError,
                    onGoogleSignInClick = { startGoogleSignIn() },
                    onCodeSubmit = { code ->
                        store.setPairingCode(code)
                        store.setStage(AppStage.PERMISSIONS)
                        store.syncToFirestore(grantedPermissions, AppStage.PERMISSIONS, code)
                        stage = AppStage.PERMISSIONS
                        syncSystemPermissionsOnResume()
                    },
                    onSwitchAccountClick = {
                        if (FirebaseApp.getApps(this).isNotEmpty()) {
                            FirebaseAuth.getInstance().signOut()
                        }
                        isSignedIn = false
                        authError = null
                    }
                )
            }
        }
    }

    private fun startGoogleSignIn() {
        if (FirebaseApp.getApps(this).isEmpty()) {
            authError = "Não foi possível entrar com a conta Google."
            return
        }

        val webClientIdRes = resources.getIdentifier("default_web_client_id", "string", packageName)
        if (webClientIdRes == 0) {
            authError = "Não foi possível entrar com a conta Google."
            return
        }

        isBusy = true
        authError = null

        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(getString(webClientIdRes))
            .requestEmail()
            .build()

        val client = GoogleSignIn.getClient(this, gso)
        client.signOut().addOnCompleteListener {
            googleSignInLauncher.launch(client.signInIntent)
        }
    }

    private fun requestOrRedirectPermission(permission: DevicePermission) {
        when (permission) {
            DevicePermission.SCREEN -> {
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
            }
            DevicePermission.CAMERA -> {
                if (hasPermission(Manifest.permission.CAMERA)) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.CAMERA)
                } else {
                    pendingRuntimePermission = DevicePermission.CAMERA
                    runtimePermissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                }
            }
            DevicePermission.MICROPHONE -> {
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.MICROPHONE)
                } else {
                    pendingRuntimePermission = DevicePermission.MICROPHONE
                    runtimePermissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                }
            }
            DevicePermission.LOCATION -> {
                if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    pendingRuntimePermission = DevicePermission.LOCATION
                    runtimePermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    !hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                ) {
                    openAppDetailsSettings()
                } else {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.LOCATION)
                }
            }
            DevicePermission.NOTIFICATIONS -> {
                if (hasNotificationPermission()) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.NOTIFICATIONS)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pendingRuntimePermission = DevicePermission.NOTIFICATIONS
                    runtimePermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                } else {
                    openNotificationSettings()
                }
            }
            DevicePermission.BACKGROUND -> {
                if (isIgnoringBatteryOptimizations()) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.BACKGROUND)
                } else {
                    openBatteryOptimizationSettings()
                }
            }
        }
    }

    private fun syncSystemPermissionsOnResume() {
        var updated = store.getGrantedPermissions()
        if (hasPermission(Manifest.permission.CAMERA)) {
            updated = store.markPermissionGranted(DevicePermission.CAMERA)
        }
        if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
            updated = store.markPermissionGranted(DevicePermission.MICROPHONE)
        }
        if (hasLocationPermission()) {
            updated = store.markPermissionGranted(DevicePermission.LOCATION)
        }
        if (hasNotificationPermission()) {
            updated = store.markPermissionGranted(DevicePermission.NOTIFICATIONS)
        }
        if (isIgnoringBatteryOptimizations()) {
            updated = store.markPermissionGranted(DevicePermission.BACKGROUND)
        }
        grantedPermissions = updated
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasLocationPermission(): Boolean {
        val fine = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            fine && hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else {
            fine
        }
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.areNotificationsEnabled()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun openAppDetailsSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        startActivity(intent)
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        startActivity(intent)
    }

    private fun openBatteryOptimizationSettings() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}
