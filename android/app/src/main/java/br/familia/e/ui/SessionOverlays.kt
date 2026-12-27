package br.familia.e.ui

import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import br.familia.e.SessionUiState
import br.familia.e.data.SignalDoc
import br.familia.e.data.UnpairPasswordVerifier
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

@Composable
fun SessionOverlays(
    state: SessionUiState,
    messageKeyProvider: (SignalDoc) -> String,
    onAcknowledgeMessageImmediate: (SignalDoc) -> Unit,
    onMessageAnimationComplete: (String) -> Unit,
    onDismissNotice: () -> Unit
) {
    // Modal de mensagem na tela (signals/message) — usa exatamente o mesmo
    // MessagePopupOverlayView exibido em segundo plano/sobre outros apps.
    val msg = state.incomingMessage
    val msgText = msg?.messageText
    if (msg != null && !msgText.isNullOrBlank() && !state.messagePopupInOverlay) {
        val messageKey = remember(msg) { messageKeyProvider(msg) }
        key(messageKey) {
            Dialog(
                onDismissRequest = { /* Exige toque no coração */ },
                properties = DialogProperties(
                    usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false
                )
            ) {
                val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
                SideEffect {
                    dialogWindow?.setDimAmount(0f)
                    dialogWindow?.setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
                    dialogWindow?.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }

                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        MessagePopupOverlayView(
                            context = ctx,
                            messageText = msgText,
                            onConfirmImmediate = {
                                onAcknowledgeMessageImmediate(msg)
                            },
                            onAnimationStarted = {
                                dialogWindow?.addFlags(
                                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                )
                            },
                            onAnimationComplete = {
                                onMessageAnimationComplete(messageKey)
                            }
                        )
                    }
                )
            }
        }
    }

    // Aviso pontual apenas para eventos críticos reais (ex.: encerramento de vínculo por H)
    val notice = state.statusNotice
    if (!notice.isNullOrBlank() && state.incomingMessage == null) {
        AlertDialog(
            onDismissRequest = onDismissNotice,
            containerColor = HeColors.Card,
            titleContentColor = HeColors.TextPrimary,
            textContentColor = HeColors.TextPrimary,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text(
                    text = "Aviso",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = HeColors.ErrorAmber
                )
            },
            text = {
                Text(
                    text = notice,
                    fontSize = 15.sp,
                    color = HeColors.TextPrimary,
                    lineHeight = 22.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = onDismissNotice,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.AccentBlue,
                        contentColor = HeColors.AccentBlueText
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Fechar", fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

@Composable
fun ManageConnectionDialog(
    roomCode: String,
    hostName: String,
    notificationAccessEnabled: Boolean,
    hasActiveCall: Boolean,
    screenActive: Boolean,
    onStopCall: () -> Unit,
    onStopScreen: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onOpenPermissions: () -> Unit,
    onUnpairConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    var showPasswordDialog by remember { mutableStateOf(false) }
    var passwordInput by remember { mutableStateOf("") }
    var passwordError by remember { mutableStateOf(false) }

    if (showPasswordDialog) {
        AlertDialog(
            onDismissRequest = {
                showPasswordDialog = false
                passwordInput = ""
                passwordError = false
            },
            containerColor = HeColors.Card,
            titleContentColor = HeColors.TextPrimary,
            textContentColor = HeColors.TextMuted,
            shape = RoundedCornerShape(22.dp),
            title = {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "Senha:",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = HeColors.TextPrimary,
                        textAlign = TextAlign.Center
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = {
                            passwordInput = it
                            passwordError = false
                        },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        placeholder = { Text("Digite a senha", color = HeColors.TextMuted) },
                        isError = passwordError,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = HeColors.AccentBlue,
                            unfocusedBorderColor = HeColors.ControlBorder,
                            errorBorderColor = HeColors.InactiveRed,
                            focusedTextColor = HeColors.TextPrimary,
                            unfocusedTextColor = HeColors.TextPrimary
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (passwordError) {
                        Text(
                            text = "Senha incorreta",
                            color = HeColors.InactiveRed,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            showPasswordDialog = false
                            passwordInput = ""
                            passwordError = false
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HeColors.ControlBg,
                            contentColor = HeColors.TextPrimary
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Cancelar", fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = {
                            if (UnpairPasswordVerifier.verify(passwordInput)) {
                                showPasswordDialog = false
                                passwordInput = ""
                                passwordError = false
                                onUnpairConfirm()
                            } else {
                                passwordError = true
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HeColors.AccentBlue,
                            contentColor = HeColors.AccentBlueText
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Confirmar", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = HeColors.Card,
        titleContentColor = HeColors.TextPrimary,
        textContentColor = HeColors.TextMuted,
        shape = RoundedCornerShape(22.dp),
        title = null,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = roomCode.ifBlank { "—" },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = HeColors.TextPrimary,
                    modifier = Modifier.padding(vertical = 4.dp)
                )

                if (hasActiveCall) {
                    Button(
                        onClick = onStopCall,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HeColors.InactiveRed,
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Stop,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Encerrar câmera/microfone", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                if (screenActive) {
                    Button(
                        onClick = onStopScreen,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = HeColors.InactiveRed,
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Stop,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Parar transmissão de tela", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                Button(
                    onClick = onOpenNotificationAccess,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.ControlBg,
                        contentColor = HeColors.TextPrimary
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Notifications,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (notificationAccessEnabled) {
                            "Acesso a notificações: Ativo"
                        } else {
                            "Ativar envio de notificações"
                        },
                        fontSize = 13.sp
                    )
                }

                Button(
                    onClick = onOpenPermissions,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.ControlBg,
                        contentColor = HeColors.TextPrimary
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Revisar permissões", fontSize = 13.sp)
                }

                Button(
                    onClick = { showPasswordDialog = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.InactiveRed,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LinkOff,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Desvincular", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(
                    containerColor = HeColors.AccentBlue,
                    contentColor = HeColors.AccentBlueText
                ),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Fechar", fontWeight = FontWeight.SemiBold)
            }
        }
    )
}

/**
 * Renderizador único do vídeo remoto recebido de H.
 * - Dentro do app E ([isInPipMode] = false): exibe o vídeo normalmente na tela inteira,
 *   sem mini visor fixo antigo, com acesso discreto às configurações.
 * - Em modo Picture-in-Picture nativo do Android ([isInPipMode] = true): exibe
 *   EXCLUSIVAMENTE o vídeo remoto de H ocupando 100% da janela do sistema.
 */
@Composable
fun RemoteVideoView(
    videoTrack: VideoTrack,
    eglBaseContext: () -> EglBase.Context,
    isInPipMode: Boolean,
    onManageClick: () -> Unit
) {
    val context = LocalContext.current
    val renderer = remember {
        SurfaceViewRenderer(context).apply {
            init(eglBaseContext(), null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            setEnableHardwareScaler(true)
            setMirror(false)
        }
    }

    SideEffect {
        renderer.setScalingType(
            if (isInPipMode) {
                RendererCommon.ScalingType.SCALE_ASPECT_FILL
            } else {
                RendererCommon.ScalingType.SCALE_ASPECT_FIT
            }
        )
    }

    DisposableEffect(videoTrack, renderer) {
        runCatching { videoTrack.addSink(renderer) }
        onDispose {
            runCatching { videoTrack.removeSink(renderer) }
        }
    }

    DisposableEffect(renderer) {
        onDispose {
            runCatching { renderer.release() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { renderer },
            modifier = Modifier.fillMaxSize()
        )
        if (!isInPipMode) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(12.dp),
                contentAlignment = Alignment.TopEnd
            ) {
                IconButton(
                    onClick = onManageClick,
                    modifier = Modifier
                        .size(48.dp)
                        .background(HeColors.Card.copy(alpha = 0.55f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Configurações do vínculo",
                        tint = HeColors.TextPrimary.copy(alpha = 0.85f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
