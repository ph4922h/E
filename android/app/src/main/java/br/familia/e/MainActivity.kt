package br.familia.e

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import br.familia.e.data.AppStage
import br.familia.e.data.DevicePermission
import br.familia.e.data.DeviceStateStore
import br.familia.e.data.HeProtocol
import br.familia.e.data.RoomRepository
import br.familia.e.service.RemoteControlAccessibilityService
import br.familia.e.ui.HeColors
import br.familia.e.ui.LockedScreen
import br.familia.e.ui.ManageConnectionDialog
import br.familia.e.ui.OnboardingScreen
import br.familia.e.ui.PermissionsScreen
import br.familia.e.ui.RemoteVideoView
import br.familia.e.ui.SessionOverlays
import br.familia.e.youtube.SadRejectAnchor
import br.familia.e.youtube.SadRejectBurstView
import br.familia.e.youtube.YouTubeAuthDialog
import br.familia.e.youtube.YouTubePhase
import kotlinx.coroutines.delay
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.auth.api.signin.GoogleSignInStatusCodes
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.GoogleAuthProvider

class MainActivity : ComponentActivity() {



    private lateinit var store: DeviceStateStore
    private lateinit var roomRepository: RoomRepository

    private var stage by mutableStateOf(AppStage.ONBOARDING)
    private var isSignedIn by mutableStateOf(false)
    private var isBusy by mutableStateOf(false)
    private var authError by mutableStateOf<String?>(null)
    private var grantedPermissions by mutableStateOf<Set<DevicePermission>>(emptySet())
    private var pendingRuntimePermission: DevicePermission? = null
    private var showLocationRationaleDialog by mutableStateOf(false)
    private var showScreenCaptureRationaleDialog by mutableStateOf(false)
    private var showRestrictedSettingsGuideDialog by mutableStateOf(false)
    private var showManageDialog by mutableStateOf(false)
    private var activeSadRejectAnchor by mutableStateOf<SadRejectAnchor?>(null)
    private var notificationAccessEnabled by mutableStateOf(false)
    private var isResumed by mutableStateOf(false)
    private var pendingOverlayCheck = false
    private var pendingAccessibilityCheck = false
    private var lastHandledUnpairSeq = 0L
    private var lastHandledScreenLaunchSeq = 0L
    private var screenPromptInFlight = false

    private val googleSignInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val intentData = result.data
        if (intentData == null) {
            isBusy = false
            if (result.resultCode == Activity.RESULT_CANCELED) {
                Log.i(TAG, "Google Sign-In canceled by user (resultCode=RESULT_CANCELED, no intent data)")
                authError = "Login cancelado."
            } else {
                Log.e(TAG, "Google Sign-In returned null data (resultCode=${result.resultCode})")
                authError = "Falha no retorno do Google Sign-In (código ${result.resultCode})."
            }
            return@registerForActivityResult
        }

        val task = GoogleSignIn.getSignedInAccountFromIntent(intentData)
        try {
            val account = task.getResult(ApiException::class.java)
            val idToken = account.idToken
            if (idToken.isNullOrBlank()) {
                isBusy = false
                Log.e(TAG, "Google Sign-In succeeded without ID token (check default_web_client_id / OAuth config)")
                authError = "Configuração OAuth incompleta: token ausente."
                return@registerForActivityResult
            }

            val credential = GoogleAuthProvider.getCredential(idToken, null)
            FirebaseAuth.getInstance().signInWithCredential(credential)
                .addOnCompleteListener { authTask ->
                    isBusy = false
                    if (authTask.isSuccessful) {
                        Log.i(TAG, "FirebaseAuth signInWithCredential succeeded")
                        isSignedIn = true
                        authError = null
                        val currentUser = FirebaseAuth.getInstance().currentUser
                        if (currentUser != null) {
                            val existingRoom = store.getRoomId().takeIf { it.isNotBlank() }
                            roomRepository.upsertUserProfile(
                                appAvailable = isFirebaseReady(),
                                user = currentUser,
                                roomId = existingRoom
                            )
                            if (existingRoom != null) {
                                HeSessionCoordinator.startSession(applicationContext, existingRoom, currentUser)
                            }
                        }
                    } else {
                        val ex = authTask.exception
                        val firebaseCode = (ex as? FirebaseAuthException)?.errorCode ?: "UNKNOWN"
                        Log.e(TAG, "FirebaseAuth signInWithCredential failed: code=$firebaseCode", ex)
                        authError = "Falha no Firebase Auth ($firebaseCode)."
                    }
                }
        } catch (e: ApiException) {
            isBusy = false
            val code = e.statusCode
            Log.e(TAG, "Google Sign-In ApiException: statusCode=$code", e)
            authError = when (code) {
                GoogleSignInStatusCodes.SIGN_IN_CANCELLED,
                CommonStatusCodes.CANCELED -> "Login cancelado pelo usuário."
                CommonStatusCodes.DEVELOPER_ERROR -> "Erro 10 (DEVELOPER_ERROR): verifique SHA-1, pacote e OAuth."
                GoogleSignInStatusCodes.SIGN_IN_FAILED -> "Erro 12500 (SIGN_IN_FAILED): verifique configuração OAuth no Firebase."
                GoogleSignInStatusCodes.SIGN_IN_CURRENTLY_IN_PROGRESS -> "Login já está em andamento (12502)."
                CommonStatusCodes.NETWORK_ERROR -> "Sem conexão para entrar com o Google (erro 7)."
                else -> "Erro Google Sign-In (código $code)."
            }
        } catch (e: Exception) {
            isBusy = false
            Log.e(TAG, "Unexpected error processing Google Sign-In result: ${e.javaClass.simpleName}", e)
            authError = "Erro inesperado no login Google."
        }
    }

    // Launcher exclusivo para o checklist inicial de permissões (não armazena token de captura)
    private val onboardingScreenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            grantedPermissions = store.markPermissionGranted(DevicePermission.SCREEN)
        }
    }

    // Launcher exclusivo para cada NOVA sessão de transmissão de tela solicitada por H
    private val activeScreenProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        screenPromptInFlight = false
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            HeSessionCoordinator.startScreenShareWithProjection(applicationContext, data)
        } else {
            HeSessionCoordinator.rejectIncomingScreen(applicationContext)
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
                    grantedPermissions = store.removePermission(DevicePermission.CAMERA)
                    openAppDetailsSettings()
                }
            }
            DevicePermission.MICROPHONE -> {
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.MICROPHONE)
                } else if (!anyGranted) {
                    grantedPermissions = store.removePermission(DevicePermission.MICROPHONE)
                    openAppDetailsSettings()
                }
            }
            DevicePermission.LOCATION -> {
                val requestedBackground = grants.containsKey(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                if (hasLocationPermission()) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.LOCATION)
                } else if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        !hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    ) {
                        if (requestedBackground) {
                            openAppDetailsSettings()
                        } else {
                            showLocationRationaleDialog = true
                        }
                    } else {
                        grantedPermissions = store.markPermissionGranted(DevicePermission.LOCATION)
                    }
                } else {
                    grantedPermissions = store.removePermission(DevicePermission.LOCATION)
                    openAppDetailsSettings()
                }
            }
            DevicePermission.NOTIFICATIONS -> {
                if (hasNotificationPermission()) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.NOTIFICATIONS)
                } else {
                    grantedPermissions = store.removePermission(DevicePermission.NOTIFICATIONS)
                    openNotificationSettings()
                }
            }
            else -> Unit
        }
        HeSessionCoordinator.onPermissionsChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        store = DeviceStateStore(this)
        roomRepository = RoomRepository()
        HeSessionCoordinator.ensureInitialized(applicationContext)

        stage = store.getStage()
        grantedPermissions = store.getGrantedPermissions()
        notificationAccessEnabled = isNotificationListenerEnabled()

        if (FirebaseApp.getApps(this).isEmpty()) {
            FirebaseApp.initializeApp(this)
        }
        if (isFirebaseReady()) {
            val currentUser = FirebaseAuth.getInstance().currentUser
            isSignedIn = currentUser != null
            if (currentUser != null) {
                val roomId = store.getRoomId().takeIf { it.isNotBlank() }
                roomRepository.upsertUserProfile(
                    appAvailable = true,
                    user = currentUser,
                    roomId = roomId
                )
                if (roomId != null) {
                    HeSessionCoordinator.startSession(applicationContext, roomId, currentUser)
                } else if (stage != AppStage.ONBOARDING) {
                    store.setStage(AppStage.ONBOARDING)
                    stage = AppStage.ONBOARDING
                }
            } else {
                clearCachedGoogleSignIn()
                if (stage != AppStage.ONBOARDING) {
                    store.setStage(AppStage.ONBOARDING)
                    stage = AppStage.ONBOARDING
                }
            }
        } else {
            Log.e(TAG, "FirebaseApp is not initialized in onCreate")
        }

        setContent {
            val sessionState by HeSessionCoordinator.uiState.collectAsState()
            val youTubeState by HeSessionCoordinator.youTubeState.collectAsState()
            val lifecycleOwner = LocalLifecycleOwner.current

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_RESUME -> {
                            isResumed = true
                            HeSessionCoordinator.setAppForeground(true)
                            notificationAccessEnabled = isNotificationListenerEnabled()
                            syncSystemPermissionsOnResume()
                            HeSessionCoordinator.restoreSessionIfPaired(applicationContext, startService = true)
                            val st = HeSessionCoordinator.uiState.value
                            if (st.incomingScreenRequest != null && !screenPromptInFlight && !st.screenActive) {
                                lastHandledScreenLaunchSeq = st.screenLaunchRequestSeq
                                handleAcceptIncomingScreen()
                            }
                        }
                        Lifecycle.Event.ON_PAUSE -> {
                            isResumed = false
                            HeSessionCoordinator.setAppForeground(false)
                        }
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            // Reage automaticamente quando H desvincula ou exclui a sala
            LaunchedEffect(sessionState.unpairEventSeq) {
                if (sessionState.unpairEventSeq > lastHandledUnpairSeq) {
                    lastHandledUnpairSeq = sessionState.unpairEventSeq
                    showManageDialog = false
                    stage = AppStage.ONBOARDING
                    authError = null
                }
            }

            // Quando H solicita transmissão de tela com o app E aberto, abre diretamente o diálogo oficial do Android
            LaunchedEffect(sessionState.screenLaunchRequestSeq, isResumed) {
                if (isResumed &&
                    sessionState.screenLaunchRequestSeq > lastHandledScreenLaunchSeq &&
                    sessionState.incomingScreenRequest != null &&
                    !screenPromptInFlight &&
                    !sessionState.screenActive
                ) {
                    lastHandledScreenLaunchSeq = sessionState.screenLaunchRequestSeq
                    handleAcceptIncomingScreen()
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
                when (stage) {
                    AppStage.LOCKED -> LockedScreen(
                        onManageClick = {
                            notificationAccessEnabled = isNotificationListenerEnabled()
                            showManageDialog = true
                        }
                    )
                    AppStage.PERMISSIONS -> {
                        PermissionsScreen(
                            grantedPermissions = grantedPermissions,
                            showRestrictedSettingsHelper = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                (DevicePermission.OVERLAY !in grantedPermissions ||
                                    DevicePermission.ACCESSIBILITY !in grantedPermissions),
                            onRequestPermission = { permission -> requestOrRedirectPermission(permission) },
                            onOpenRestrictedSettings = { openAppDetailsSettings() },
                            onContinueClick = {
                                if (grantedPermissions.size == DevicePermission.entries.size) {
                                    store.setStage(AppStage.LOCKED)
                                    stage = AppStage.LOCKED
                                }
                            }
                        )

                        if (showLocationRationaleDialog) {
                            AlertDialog(
                                onDismissRequest = { showLocationRationaleDialog = false },
                                containerColor = HeColors.Card,
                                titleContentColor = HeColors.TextPrimary,
                                textContentColor = HeColors.TextMuted,
                                shape = RoundedCornerShape(20.dp),
                                title = {
                                    Text(
                                        text = "Permitir o tempo todo",
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = HeColors.TextPrimary
                                    )
                                },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            text = "Para que a localização funcione em segundo plano com o aplicativo fechado, o Android exige que você selecione a opção de permissão contínua.",
                                            fontSize = 14.sp,
                                            color = HeColors.TextPrimary,
                                            lineHeight = 20.sp
                                        )
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(HeColors.ControlBg)
                                                .border(1.dp, HeColors.ControlBorder, RoundedCornerShape(12.dp))
                                                .padding(12.dp)
                                        ) {
                                            Text(
                                                text = "1. Toque em 'Continuar' abaixo.\n2. Na tela do sistema, selecione:\n   👉 'Permitir o tempo todo'",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = HeColors.AccentBlue,
                                                lineHeight = 18.sp
                                            )
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            showLocationRationaleDialog = false
                                            requestBackgroundLocationOrSettings()
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = HeColors.AccentBlue,
                                            contentColor = HeColors.AccentBlueText
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("Continuar", fontWeight = FontWeight.SemiBold)
                                    }
                                },
                                dismissButton = {
                                    Button(
                                        onClick = { showLocationRationaleDialog = false },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = HeColors.ControlBg,
                                            contentColor = HeColors.TextPrimary
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("Agora não")
                                    }
                                }
                            )
                        }

                        if (showScreenCaptureRationaleDialog) {
                            AlertDialog(
                                onDismissRequest = { showScreenCaptureRationaleDialog = false },
                                containerColor = HeColors.Card,
                                titleContentColor = HeColors.TextPrimary,
                                textContentColor = HeColors.TextMuted,
                                shape = RoundedCornerShape(20.dp),
                                title = {
                                    Text(
                                        text = "Transmissão da tela inteira",
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = HeColors.TextPrimary
                                    )
                                },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            text = "Para que a transmissão funcione perfeitamente, o aplicativo precisa capturar o dispositivo por completo.",
                                            fontSize = 14.sp,
                                            color = HeColors.TextPrimary,
                                            lineHeight = 20.sp
                                        )
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(HeColors.ControlBg)
                                                .border(1.dp, HeColors.ControlBorder, RoundedCornerShape(12.dp))
                                                .padding(12.dp)
                                        ) {
                                            Text(
                                                text = "Atenção na próxima tela do Android:\nNo campo 'Escopo', certifique-se de escolher:\n👉 'Compartilhar a tela inteira'\n(Não selecione 'um único app')",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = HeColors.AccentBlue,
                                                lineHeight = 18.sp
                                            )
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            showScreenCaptureRationaleDialog = false
                                            launchOnboardingScreenCaptureIntent()
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = HeColors.AccentBlue,
                                            contentColor = HeColors.AccentBlueText
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("Entendi, continuar", fontWeight = FontWeight.SemiBold)
                                    }
                                },
                                dismissButton = {
                                    Button(
                                        onClick = { showScreenCaptureRationaleDialog = false },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = HeColors.ControlBg,
                                            contentColor = HeColors.TextPrimary
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("Agora não")
                                    }
                                }
                            )
                        }
                        if (showRestrictedSettingsGuideDialog) {
                            AlertDialog(
                                onDismissRequest = { showRestrictedSettingsGuideDialog = false },
                                containerColor = HeColors.Card,
                                titleContentColor = HeColors.TextPrimary,
                                textContentColor = HeColors.TextMuted,
                                shape = RoundedCornerShape(20.dp),
                                title = {
                                    Text(
                                        text = "Permitir configurações restritas",
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = HeColors.TextPrimary
                                    )
                                },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            text = "No Android 13 ou superior, o botão 'Exibir sobre outros apps' pode ficar bloqueado para apps instalados fora da Play Store até liberar as configurações restritas.",
                                            fontSize = 14.sp,
                                            color = HeColors.TextPrimary,
                                            lineHeight = 20.sp
                                        )
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(HeColors.ControlBg)
                                                .border(1.dp, HeColors.ControlBorder, RoundedCornerShape(12.dp))
                                                .padding(12.dp)
                                        ) {
                                            Text(
                                                text = "1. Toque em 'Abrir Info do app' abaixo.\n2. Toque nos 3 pontinhos (⋮) no canto superior direito.\n3. Toque em 'Permitir configurações restritas'.\n4. Volte e ative 'Exibir sobre outros apps'.",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = HeColors.AccentBlue,
                                                lineHeight = 18.sp
                                            )
                                        }
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            showRestrictedSettingsGuideDialog = false
                                            openAppDetailsSettings()
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = HeColors.AccentBlue,
                                            contentColor = HeColors.AccentBlueText
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("Abrir Info do app", fontWeight = FontWeight.SemiBold)
                                    }
                                },
                                dismissButton = {
                                    Button(
                                        onClick = { showRestrictedSettingsGuideDialog = false },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = HeColors.ControlBg,
                                            contentColor = HeColors.TextPrimary
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("Fechar")
                                    }
                                }
                            )
                        }
                    }
                    AppStage.ONBOARDING -> OnboardingScreen(
                        isSignedIn = isSignedIn,
                        isBusy = isBusy,
                        errorMessage = authError,
                        onGoogleSignInClick = { startGoogleSignIn() },
                        onCodeSubmit = { code -> pairWithRoom(code) },
                        onSwitchAccountClick = { handleSwitchAccount() },
                        onCodeChanged = {
                            if (authError != null) {
                                authError = null
                            }
                        }
                    )
                }


                // Vídeo remoto de H dentro do app E (quando em primeiro plano).
                // Em segundo plano, o minivisor flutuante personalizado assume a exibição (sem PiP nativo).
                val remoteTrack = sessionState.remoteVideoTrack
                if (remoteTrack != null) {
                    RemoteVideoView(
                        videoTrack = remoteTrack,
                        eglBaseContext = { HeSessionCoordinator.getEglBaseContext(applicationContext) },
                        onManageClick = {
                            notificationAccessEnabled = isNotificationListenerEnabled()
                            showManageDialog = true
                        }
                    )
                }
                // Diálogo discreto de gerenciamento do vínculo (acessível na LockedScreen)
                if (showManageDialog) {
                    ManageConnectionDialog(
                        roomCode = sessionState.roomCode.ifBlank { store.getRoomId() },
                        hostName = sessionState.hostName,
                        notificationAccessEnabled = notificationAccessEnabled,
                        hasActiveCall = sessionState.activeCallType != null,
                        screenActive = sessionState.screenActive,
                        onStopCall = { HeSessionCoordinator.stopCallFromUser(applicationContext) },
                        onStopScreen = { HeSessionCoordinator.stopScreenFromUser(applicationContext) },
                        onOpenNotificationAccess = { openNotificationListenerSettings() },
                        onOpenPermissions = {
                            showManageDialog = false
                            store.setStage(AppStage.PERMISSIONS)
                            stage = AppStage.PERMISSIONS
                            syncSystemPermissionsOnResume()
                        },
                        onUnpairConfirm = {
                            showManageDialog = false
                            handleUnpairFromE()
                        },
                        onDismiss = { showManageDialog = false }
                    )
                }

                // Overlays globais (sobrepõem qualquer tela, inclusive LockedScreen)
                SessionOverlays(
                    state = sessionState,
                    messageKeyProvider = { HeSessionCoordinator.messageKey(it) },
                    onAcknowledgeMessageImmediate = { signal ->
                        HeSessionCoordinator.acknowledgeMessageImmediate(applicationContext, signal)
                    },
                    onMessageAnimationComplete = { key ->
                        HeSessionCoordinator.finishMessagePresentation(key)
                    },
                    onDismissNotice = { HeSessionCoordinator.clearStatusNotice() }
                )

                // Diálogo de autorização do YouTube em primeiro plano (30s, Sim/Não)
                if (isResumed && youTubeState.isAuthPromptVisible && sessionState.incomingMessage == null) {
                    YouTubeAuthDialog(
                        state = youTubeState,
                        onAccept = { HeSessionCoordinator.respondToYouTubeAuth(applicationContext, accept = true) },
                        onReject = { anchor ->
                            activeSadRejectAnchor = anchor
                            HeSessionCoordinator.respondToYouTubeAuth(applicationContext, accept = false)
                        }
                    )
                }

                // Feedback visível em primeiro plano se a sobreposição estiver indisponível
                if (isResumed &&
                    youTubeState.phase == YouTubePhase.ERROR &&
                    youTubeState.errorCode == "overlay_unavailable"
                ) {
                    AlertDialog(
                        onDismissRequest = { HeSessionCoordinator.dismissYouTubeError(applicationContext) },
                        title = { Text("Display do YouTube indisponível") },
                        text = {
                            Text(
                                youTubeState.errorMessage
                                    ?: "Ative a permissão de sobreposição para exibir o vídeo do YouTube."
                            )
                        },
                        confirmButton = {
                            Button(
                                onClick = { HeSessionCoordinator.dismissYouTubeError(applicationContext) }
                            ) {
                                Text("Fechar")
                            }
                        }
                    )
                }

                activeSadRejectAnchor?.let { anchor ->
                    key(anchor.id) {
                        AndroidView(
                            factory = { ctx ->
                                SadRejectBurstView(
                                    context = ctx,
                                    anchorScreenX = anchor.centerX,
                                    anchorScreenY = anchor.centerY,
                                    anchorWidthPx = anchor.widthPx,
                                    anchorHeightPx = anchor.heightPx
                                )
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    LaunchedEffect(anchor.id) {
                        delay(1700L)
                        if (activeSadRejectAnchor?.id == anchor.id) {
                            activeSadRejectAnchor = null
                        }
                    }
                }
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        HeSessionCoordinator.minimizeYouTubeIfExpanded()
    }

    private fun handleAcceptIncomingScreen() {
        if (screenPromptInFlight) return
        screenPromptInFlight = true
        // Fluxo oficial direto do Android (sem confirmação própria duplicada do E)
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        runCatching {
            activeScreenProjectionLauncher.launch(intent)
        }.onFailure { e ->
            screenPromptInFlight = false
            Log.w(TAG, "Failed launching MediaProjection intent: ${e.message}")
            HeSessionCoordinator.rejectIncomingScreen(applicationContext)
        }
    }

    private fun isFirebaseReady(): Boolean {
        if (FirebaseApp.getApps(this).isEmpty()) {
            FirebaseApp.initializeApp(this)
        }
        return FirebaseApp.getApps(this).isNotEmpty()
    }

    private fun pairWithRoom(code: String) {
        if (!isFirebaseReady()) {
            isBusy = false
            authError = "Firebase não configurado no aplicativo."
            return
        }

        val currentUser = FirebaseAuth.getInstance().currentUser
        if (currentUser == null) {
            isBusy = false
            isSignedIn = false
            authError = "Faça login com o Google novamente."
            return
        }

        isBusy = true
        authError = null

        roomRepository.pairWithRoom(
            appAvailable = true,
            rawCode = code,
            user = currentUser
        ) { result ->
            runOnUiThread {
                isBusy = false
                result
                    .onSuccess { pairedRoomCode ->
                        authError = null
                        store.setRoomId(pairedRoomCode)
                        store.setStage(AppStage.PERMISSIONS)
                        stage = AppStage.PERMISSIONS
                        syncSystemPermissionsOnResume()
                        HeSessionCoordinator.startSession(applicationContext, pairedRoomCode, currentUser)
                    }
                    .onFailure { error ->
                        authError = error.message ?: "Não foi possível parear com a sala."
                    }
            }
        }
    }

    private fun handleUnpairFromE() {
        val currentUser = if (isFirebaseReady()) FirebaseAuth.getInstance().currentUser else null
        if (currentUser == null) {
            HeSessionCoordinator.stopAllAndDetach(applicationContext)
            store.clearPairing()
            stage = AppStage.ONBOARDING
            return
        }
        isBusy = true
        HeSessionCoordinator.unpairFromE(applicationContext, currentUser) {
            runOnUiThread {
                isBusy = false
                stage = AppStage.ONBOARDING
                authError = null
            }
        }
    }

    private fun handleSwitchAccount() {
        val firebaseReady = isFirebaseReady()
        val currentUser = if (firebaseReady) FirebaseAuth.getInstance().currentUser else null

        if (firebaseReady && currentUser != null) {
            HeSessionCoordinator.unpairFromE(applicationContext, currentUser) {
                runOnUiThread {
                    FirebaseAuth.getInstance().signOut()
                    clearCachedGoogleSignIn()
                    isSignedIn = false
                    authError = null
                    stage = AppStage.ONBOARDING
                }
            }
            return
        }
        HeSessionCoordinator.stopAllAndDetach(applicationContext)
        store.clearPairing()
        clearCachedGoogleSignIn()
        isSignedIn = false
        authError = null
        stage = AppStage.ONBOARDING
    }

    private fun buildGoogleSignInOptions(webClientId: String): GoogleSignInOptions {
        return GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(webClientId)
            .requestEmail()
            .build()
    }

    private fun clearCachedGoogleSignIn() {
        val webClientIdRes = resources.getIdentifier("default_web_client_id", "string", packageName)
        if (webClientIdRes == 0) return
        runCatching {
            val client = GoogleSignIn.getClient(this, buildGoogleSignInOptions(getString(webClientIdRes)))
            client.signOut()
        }.onFailure { e ->
            Log.w(TAG, "Failed to clear cached GoogleSignIn session", e)
        }
    }

    private fun startGoogleSignIn() {
        if (FirebaseApp.getApps(this).isEmpty()) {
            FirebaseApp.initializeApp(this)
        }
        if (FirebaseApp.getApps(this).isEmpty()) {
            isBusy = false
            authError = "Firebase não configurado no aplicativo."
            return
        }

        val webClientIdRes = resources.getIdentifier("default_web_client_id", "string", packageName)
        if (webClientIdRes == 0) {
            isBusy = false
            authError = "Configuração OAuth ausente (default_web_client_id)."
            return
        }

        val playAvailability = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this)
        if (playAvailability != ConnectionResult.SUCCESS) {
            isBusy = false
            authError = "Google Play Services indisponível (código $playAvailability)."
            return
        }

        val webClientId = getString(webClientIdRes)
        if (webClientId.isBlank()) {
            isBusy = false
            authError = "Configuração OAuth inválida."
            return
        }

        isBusy = true
        authError = null

        try {
            val client = GoogleSignIn.getClient(this, buildGoogleSignInOptions(webClientId))
            googleSignInLauncher.launch(client.signInIntent)
        } catch (e: Exception) {
            isBusy = false
            Log.e(TAG, "Failed to launch Google Sign-In intent: ${e.javaClass.simpleName}", e)
            authError = "Erro ao abrir seletor de conta Google."
        }
    }

    private fun requestOrRedirectPermission(permission: DevicePermission) {
        when (permission) {
            DevicePermission.SCREEN -> {
                showScreenCaptureRationaleDialog = true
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
                    showLocationRationaleDialog = true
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
            DevicePermission.OVERLAY -> {
                if (Settings.canDrawOverlays(this)) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.OVERLAY)
                } else {
                    openOverlayPermissionSettings()
                }
            }
            DevicePermission.BACKGROUND -> {
                if (isIgnoringBatteryOptimizations()) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.BACKGROUND)
                } else {
                    openBatteryOptimizationSettings()
                }
            }
            DevicePermission.ACCESSIBILITY -> {
                if (RemoteControlAccessibilityService.isServiceEnabled(this)) {
                    grantedPermissions = store.markPermissionGranted(DevicePermission.ACCESSIBILITY)
                } else {
                    openAccessibilityPermissionSettings()
                }
            }
        }
    }

    /**
     * Sincroniza o estado real das permissões no Android, REMOVENDO do armazenamento local
     * qualquer permissão que o usuário tenha revogado nas configurações do sistema.
     */
    private fun syncSystemPermissionsOnResume() {
        val current = store.getGrantedPermissions().toMutableSet()

        if (hasPermission(Manifest.permission.CAMERA)) {
            current.add(DevicePermission.CAMERA)
        } else {
            current.remove(DevicePermission.CAMERA)
        }

        if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
            current.add(DevicePermission.MICROPHONE)
        } else {
            current.remove(DevicePermission.MICROPHONE)
        }

        if (hasLocationPermission()) {
            current.add(DevicePermission.LOCATION)
        } else {
            current.remove(DevicePermission.LOCATION)
        }

        if (hasNotificationPermission()) {
            current.add(DevicePermission.NOTIFICATIONS)
        } else {
            current.remove(DevicePermission.NOTIFICATIONS)
        }

        val overlayGranted = Settings.canDrawOverlays(this)
        if (overlayGranted) {
            current.add(DevicePermission.OVERLAY)
            pendingOverlayCheck = false
            showRestrictedSettingsGuideDialog = false
        } else {
            current.remove(DevicePermission.OVERLAY)
            if (pendingOverlayCheck) {
                pendingOverlayCheck = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    showRestrictedSettingsGuideDialog = true
                }
            }
        }

        if (isIgnoringBatteryOptimizations()) {
            current.add(DevicePermission.BACKGROUND)
        } else {
            current.remove(DevicePermission.BACKGROUND)
        }

        val accessibilityGranted = RemoteControlAccessibilityService.isServiceEnabled(this)
        if (accessibilityGranted) {
            current.add(DevicePermission.ACCESSIBILITY)
            pendingAccessibilityCheck = false
            if (overlayGranted) {
                showRestrictedSettingsGuideDialog = false
            }
        } else {
            current.remove(DevicePermission.ACCESSIBILITY)
            if (pendingAccessibilityCheck) {
                pendingAccessibilityCheck = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    showRestrictedSettingsGuideDialog = true
                }
            }
        }

        grantedPermissions = store.setGrantedPermissions(current)
        HeSessionCoordinator.onPermissionsChanged()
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

    private fun isNotificationListenerEnabled(): Boolean {
        return NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    }

    private fun launchOnboardingScreenCaptureIntent() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val config = MediaProjectionConfig.createConfigForDefaultDisplay()
            onboardingScreenCaptureLauncher.launch(manager.createScreenCaptureIntent(config))
        } else {
            onboardingScreenCaptureLauncher.launch(manager.createScreenCaptureIntent())
        }
    }

    private fun requestBackgroundLocationOrSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
                pendingRuntimePermission = DevicePermission.LOCATION
                try {
                    runtimePermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                } catch (e: Exception) {
                    Log.e(TAG, "Falha ao solicitar ACCESS_BACKGROUND_LOCATION via launcher, abrindo configurações", e)
                    openAppDetailsSettings()
                }
                return
            }
        }
        if (hasLocationPermission()) {
            grantedPermissions = store.markPermissionGranted(DevicePermission.LOCATION)
        } else {
            openAppDetailsSettings()
        }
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

    private fun openNotificationListenerSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }.onFailure {
            openAppDetailsSettings()
        }
    }

    private fun openOverlayPermissionSettings() {
        pendingOverlayCheck = true
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }.onFailure {
            openAppDetailsSettings()
        }
    }

    private fun openAccessibilityPermissionSettings() {
        pendingAccessibilityCheck = true
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            openAppDetailsSettings()
        }
    }

    private fun openBatteryOptimizationSettings() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    companion object {
        private const val TAG = "HeGoogleAuth"
    }
}
