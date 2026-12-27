package br.familia.e.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import br.familia.e.R
import br.familia.e.SessionUiState
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

@Composable
fun SessionOverlays(
    state: SessionUiState,
    eglBaseContext: () -> EglBase.Context,
    onAcknowledgeMessage: () -> Unit,
    onDismissNotice: () -> Unit
) {
    if (state.remoteVideoTrack != null) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            RemoteVideoPip(
                videoTrack = state.remoteVideoTrack,
                eglBaseContext = eglBaseContext
            )
        }
    }

    // Modal de mensagem na tela (signals/message)
    val msg = state.incomingMessage
    val msgText = msg?.messageText
    if (msg != null && !msgText.isNullOrBlank()) {
        var isAnimating by remember { mutableStateOf(false) }
        var isConfirmed by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { /* Exige toque no coração */ },
            containerColor = HeColors.Card,
            titleContentColor = HeColors.TextPrimary,
            textContentColor = HeColors.TextPrimary,
            shape = RoundedCornerShape(22.dp),
            title = null,
            text = {
                val scrollState = rememberScrollState()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .verticalScroll(scrollState)
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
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
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    HeartExplosionButton(
                        enabled = !isConfirmed,
                        onClick = {
                            if (!isConfirmed && !isAnimating) {
                                isAnimating = true
                                isConfirmed = true
                            }
                        },
                        onAnimationFinished = {
                            onAcknowledgeMessage()
                        }
                    )
                }
            }
        )
    }

    // Transmissão de tela usa diretamente o diálogo nativo oficial do Android (MediaProjection),
    // sem confirmação própria duplicada do E.

    // Aviso pontual apenas para eventos críticos reais (ex.: encerramento de vínculo por H)
    val notice = state.statusNotice
    if (!notice.isNullOrBlank() &&
        state.incomingMessage == null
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
private fun HeartExplosionButton(
    enabled: Boolean,
    onClick: () -> Unit,
    onAnimationFinished: () -> Unit
) {
    var animating by remember { mutableStateOf(false) }
    val progress = remember { Animatable(0f) }

    LaunchedEffect(animating) {
        if (animating) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 2000, easing = LinearOutSlowInEasing)
            )
            onAnimationFinished()
        }
    }

    Box(
        modifier = Modifier
            .size(72.dp)
            .clickable(enabled = enabled && !animating) {
                animating = true
                onClick()
            },
        contentAlignment = Alignment.Center
    ) {
        if (animating) {
            val p = progress.value
            val particles = remember {
                List(12) { i ->
                    val angle = i * (360f / 12f) + Random.nextFloat() * 15f
                    val distance = 60f + Random.nextFloat() * 40f
                    val scale = 0.3f + Random.nextFloat() * 0.4f
                    Triple(angle, distance, scale)
                }
            }
            particles.forEach { (angle, dist, baseScale) ->
                val rad = Math.toRadians(angle.toDouble())
                val currentDist = dist * p
                val x = (currentDist * cos(rad)).toFloat()
                val y = (currentDist * sin(rad)).toFloat()
                val alpha = (1f - p).coerceIn(0f, 1f)
                val scale = baseScale * (1f + p * 0.5f)

                Image(
                    painter = painterResource(id = R.drawable.ic_pixel_heart),
                    contentDescription = null,
                    modifier = Modifier
                        .size(24.dp)
                        .graphicsLayer(
                            translationX = x,
                            translationY = y,
                            scaleX = scale,
                            scaleY = scale
                        )
                        .alpha(alpha)
                )
            }
        }

        val mainScale = if (animating) 1f + 0.2f * kotlin.math.sin(progress.value * Math.PI.toFloat()) else 1f
        Image(
            painter = painterResource(id = R.drawable.ic_pixel_heart),
            contentDescription = "Confirmar",
            modifier = Modifier
                .size(48.dp)
                .graphicsLayer(scaleX = mainScale, scaleY = mainScale)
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
            onDismissRequest = { showPasswordDialog = false; passwordInput = ""; passwordError = false },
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
                        color = HeColors.TextPrimary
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
                        onClick = { showPasswordDialog = false; passwordInput = ""; passwordError = false },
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
                            if (passwordInput.trim() == "familia123") {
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
                    text = "Sala: ${roomCode.ifBlank { "—" }}",
                    fontSize = 15.sp,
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

@Composable
private fun RemoteVideoPip(
    videoTrack: VideoTrack,
    eglBaseContext: () -> EglBase.Context
) {
    val context = LocalContext.current
    val renderer = remember {
        SurfaceViewRenderer(context).apply {
            init(eglBaseContext(), null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setEnableHardwareScaler(true)
            setZOrderMediaOverlay(true)
        }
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
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopEnd
    ) {
        Box(
            modifier = Modifier
                .width(116.dp)
                .height(164.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.Black)
                .border(1.dp, HeColors.CardBorder, RoundedCornerShape(16.dp))
        ) {
            AndroidView(
                factory = { renderer },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}
