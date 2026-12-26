package br.familia.e.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun LockedScreen(
    onManageClick: (() -> Unit)? = null
) {
    BackHandler(enabled = true) {
        // Bloqueia voltar após conclusão
    }

    val phrase = "Te amo muito Emily💗💗"
    val itemHeight = 64.dp

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(HeColors.Background)
            .clipToBounds()
    ) {
        val density = LocalDensity.current
        val screenHeight = maxHeight
        // Calcula a quantidade de itens por bloco para cobrir completamente a tela com ampla margem em qualquer resolução/tablet
        val itemsPerBlock = maxOf(((screenHeight / itemHeight).toInt() + 6), 24)
        val blockHeight = itemHeight * itemsPerBlock
        val blockHeightPx = with(density) { blockHeight.toPx() }

        // Duração proporcional à altura do bloco para manter velocidade uniforme (~45 dp/s) em qualquer tela
        val durationMillis = ((blockHeight.value / 45f) * 1000).toInt()

        val transition = rememberInfiniteTransition(label = "love_loop")
        val progress by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = durationMillis, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "love_scroll_progress"
        )

        // Dois blocos idênticos consecutivos (Block A e Block B).
        // A coluna se desloca de 0 até -blockHeightPx.
        // Como cada bloco sozinho é mais alto que a tela inteira, a tela NUNCA fica com espaço vazio.
        // No momento em que progress atinge 1.0 e volta para 0.0, a posição visual do Bloco B é exatamente idêntica à do Bloco A,
        // garantindo um loop 100% contínuo, sem saltos, sem pausas e sem tela vazia.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    translationY = -progress * blockHeightPx
                }
        ) {
            repeat(itemsPerBlock * 2) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(itemHeight)
                        .padding(horizontal = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = phrase,
                        color = HeColors.TextPrimary,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 1
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(80.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(HeColors.Background, Color.Transparent)
                    )
                )
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(80.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, HeColors.Background)
                    )
                )
        )

        if (onManageClick != null) {
            IconButton(
                onClick = onManageClick,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(12.dp)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(HeColors.Card.copy(alpha = 0.45f))
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = "Configurações do vínculo",
                    tint = HeColors.TextMuted.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
