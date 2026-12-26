package br.familia.e.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Message
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import br.familia.e.SessionUiState
import br.familia.e.data.HeProtocol
import br.familia.e.data.PeerConnPhase
import br.familia.e.webrtc.WebRtcConfig
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

private fun phaseLabel(phase: PeerConnPhase): String {
    return when (phase) {
        PeerConnPhase.CONNECTING -> "Conectando…"
        PeerConnPhase.CONNECTED -> "Conectado"
        PeerConnPhase.RECONNECTING -> "Reconectando…"
        PeerConnPhase.FAILED -> "Falha P2P"
        PeerConnPhase.CLOSED -> "Encerrado"
        PeerConnPhase.IDLE -> "Ativo"
    }
}

@Composable
fun SessionOverlays(
    state: SessionUiState,
    eglBaseContext: () -> EglBase.Context,
    onAcknowledgeMessage: () -> Unit,
    onAcceptCall: () -> Unit,
    onRejectCall: () -> Unit,
    onStopCall: () -> Unit,
    onAcceptScreen: () -> Unit,
    onRejectScreen: () -> Unit,
    onStopScreen: () -> Unit,
    onDismissNotice: () -> Unit
) {
    // Banner persistente enquanto chamada ou tela estiverem ativas (consentimento e controle visíveis)
    val hasActiveCall = state.activeCallType != null
    if (hasActiveCall || state.screenActive) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (hasActiveCall) {
                val isVideo = state.activeCallType == HeProtocol.TYPE_VIDEO_CALL
                ActiveMediaPill(
                    title = if (isVideo) {
                        "Câmera e microfone ativos"
                    } else {
                        "Microfone ativo"
                    },
                    subtitle = buildString {
                        append(phaseLabel(state.callPhase))
                        if (state.activeCallTwoWay) append(" · Duas vias")
                        if (isVideo && state.torchEnabled) append(" · Lanterna")
                    },
                    showTorchBadge = isVideo && state.torchEnabled,
                    isVideo = isVideo,
                    isScreen = false,
                    onStop = onStopCall
                )
            }

            if (state.screenActive) {
                ActiveMediaPill(
                    title = "Tela compartilhada com ${state.hostName}",
                    subtitle = phaseLabel(state.screenPhase),
                    showTorchBadge = false,
                    isVideo = false,
                    isScreen = true,
                    onStop = onStopScreen
                )
            }

            if (state.remoteVideoTrack != null) {
                RemoteVideoPip(
                    videoTrack = state.remoteVideoTrack,
                    eglBaseContext = eglBaseContext
                )
            }
        }
    }

    // Modal de mensagem na tela (signals/message)
    val msg = state.incomingMessage
    val msgText = msg?.messageText
    if (msg != null && !msgText.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = { /* Exige toque explícito em OK */ },
            containerColor = HeColors.Card,
            titleContentColor = HeColors.TextPrimary,
            textContentColor = HeColors.TextPrimary,
            shape = RoundedCornerShape(22.dp),
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Message,
                    contentDescription = null,
                    tint = HeColors.AccentBlue,
                    modifier = Modifier.size(28.dp)
                )
            },
            title = {
                Text(
                    text = "Mensagem de ${state.hostName}",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = HeColors.TextPrimary
                )
            },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(HeColors.ControlBg)
                        .border(1.dp, HeColors.ControlBorder, RoundedCornerShape(14.dp))
                        .padding(14.dp)
                ) {
                    Text(
                        text = msgText,
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                        color = HeColors.TextPrimary
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = onAcknowledgeMessage,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.AccentBlue,
                        contentColor = HeColors.AccentBlueText
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("OK", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
            }
        )
    }

    // Diálogo de consentimento para chamada de microfone ou câmera (signals/call)
    val callReq = state.incomingCallRequest
    if (callReq != null && state.incomingMessage == null) {
        val isVideo = callReq.type == HeProtocol.TYPE_VIDEO_CALL
        val isTwoWay = WebRtcConfig.offerIsTwoWay(callReq.offerSdp)
        AlertDialog(
            onDismissRequest = onRejectCall,
            containerColor = HeColors.Card,
            titleContentColor = HeColors.TextPrimary,
            textContentColor = HeColors.TextMuted,
            shape = RoundedCornerShape(22.dp),
            icon = {
                Icon(
                    imageVector = if (isVideo) Icons.Rounded.Videocam else Icons.Rounded.Call,
                    contentDescription = null,
                    tint = HeColors.AccentBlue,
                    modifier = Modifier.size(28.dp)
                )
            },
            title = {
                Text(
                    text = if (isVideo) {
                        "${state.hostName} pediu câmera e microfone"
                    } else {
                        "${state.hostName} pediu o microfone"
                    },
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = HeColors.TextPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (isVideo) {
                            "Deseja permitir a transmissão da câmera e do microfone agora?"
                        } else {
                            "Deseja permitir a transmissão do microfone agora?"
                        },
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
                            text = if (isTwoWay) {
                                "Modo: Duas vias (você também receberá mídia de ${state.hostName})."
                            } else {
                                "Modo: Somente envio (você pode encerrar a qualquer momento)."
                            },
                            fontSize = 13.sp,
                            color = HeColors.AccentBlue
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onAcceptCall,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.ActiveGreen,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Permitir", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                Button(
                    onClick = onRejectCall,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.ControlBg,
                        contentColor = HeColors.TextPrimary
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Recusar")
                }
            }
        )
    }

    // Diálogo de consentimento para transmissão de tela (signals/screen)
    val screenReq = state.incomingScreenRequest
    if (screenReq != null && state.incomingMessage == null && state.incomingCallRequest == null) {
        AlertDialog(
            onDismissRequest = onRejectScreen,
            containerColor = HeColors.Card,
            titleContentColor = HeColors.TextPrimary,
            textContentColor = HeColors.TextMuted,
            shape = RoundedCornerShape(22.dp),
            icon = {
                Icon(
                    imageVector = Icons.Rounded.ScreenShare,
                    contentDescription = null,
                    tint = HeColors.AccentBlue,
                    modifier = Modifier.size(28.dp)
                )
            },
            title = {
                Text(
                    text = "${state.hostName} pediu a tela",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = HeColors.TextPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Ao permitir, o Android abrirá o aviso oficial de transmissão de tela.",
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
                            text = "No campo 'Escopo' da próxima janela, escolha:\n👉 'Compartilhar a tela inteira'\n(Não selecione 'um único app')",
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
                    onClick = onAcceptScreen,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.ActiveGreen,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Permitir", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                Button(
                    onClick = onRejectScreen,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.ControlBg,
                        contentColor = HeColors.TextPrimary
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Recusar")
                }
            }
        )
    }

    // Aviso honesto de status/erro (quando não há modal de maior prioridade aberto)
    val notice = state.statusNotice
    if (!notice.isNullOrBlank() &&
        state.incomingMessage == null &&
        state.incomingCallRequest == null &&
        state.incomingScreenRequest == null
    ) {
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
                    fontSize = 14.sp,
                    color = HeColors.TextPrimary,
                    lineHeight = 20.sp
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
                    Text("OK", fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

@Composable
private fun ActiveMediaPill(
    title: String,
    subtitle: String,
    showTorchBadge: Boolean,
    isVideo: Boolean,
    isScreen: Boolean,
    onStop: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xEE1A1F2B))
            .border(1.dp, HeColors.ActiveGreen.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(HeColors.ActiveGreen)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Icon(
                imageVector = when {
                    isScreen -> Icons.Rounded.ScreenShare
                    isVideo -> Icons.Rounded.Videocam
                    else -> Icons.Rounded.Call
                },
                contentDescription = null,
                tint = HeColors.TextPrimary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = HeColors.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = subtitle,
                        color = HeColors.TextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (showTorchBadge) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Rounded.FlashlightOn,
                            contentDescription = "Lanterna ligada",
                            tint = HeColors.ErrorAmber,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        Button(
            onClick = onStop,
            colors = ButtonDefaults.buttonColors(
                containerColor = HeColors.InactiveRed,
                contentColor = Color.White
            ),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.height(36.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Stop,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text("Parar", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun RemoteVideoPip(
    videoTrack: VideoTrack,
    eglBaseContext: () -> EglBase.Context
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val renderer = remember {
        SurfaceViewRenderer(ctx).apply {
            init(eglBaseContext(), null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setEnableHardwareScaler(true)
        }
    }

    DisposableEffect(renderer, videoTrack) {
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
            .size(width = 132.dp, height = 176.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .border(1.dp, HeColors.CardBorder, RoundedCornerShape(14.dp))
    ) {
        AndroidView(
            factory = { renderer },
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
fun ManageConnectionDialog(
    roomCode: String,
    hostName: String,
    notificationAccessEnabled: Boolean,
    onOpenNotificationAccess: () -> Unit,
    onOpenPermissions: () -> Unit,
    onUnpairConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = HeColors.Card,
        titleContentColor = HeColors.TextPrimary,
        textContentColor = HeColors.TextMuted,
        shape = RoundedCornerShape(22.dp),
        title = {
            Text(
                text = "Vínculo com $hostName",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = HeColors.TextPrimary
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(HeColors.ControlBg)
                        .border(1.dp, HeColors.ControlBorder, RoundedCornerShape(12.dp))
                        .padding(12.dp)
                ) {
                    Text(
                        text = "Sala: ${roomCode.ifBlank { "—" }}",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = HeColors.TextPrimary
                    )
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
                    onClick = onUnpairConfirm,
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
                    Text("Desvincular de $hostName", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
