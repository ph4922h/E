package br.familia.e.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

@Composable
fun LockedScreen(
    onManageClick: (() -> Unit)? = null
) {
    BackHandler(enabled = true) {
        // Bloqueia voltar após conclusão
    }

    val phrase = "Te amo muito Emily💗💗"
    var containerSizePx by remember { mutableStateOf(IntSize.Zero) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(HeColors.Background)
            .clipToBounds()
            .onSizeChanged { containerSizePx = it }
    ) {
        val density = LocalDensity.current
        val widthDp = maxWidth.value
        val heightDp = maxHeight.value

        val actualWidthPx = if (containerSizePx.width > 0) {
            containerSizePx.width.toFloat()
        } else {
            with(density) { maxWidth.toPx() }
        }
        val actualHeightPx = if (containerSizePx.height > 0) {
            containerSizePx.height.toFloat()
        } else {
            with(density) { maxHeight.toPx() }
        }

        // Identifica a proporção e dimensões reais de cada dispositivo (celular compacto, alto, largo ou tablet)
        val aspectRatio = (heightDp / widthDp.coerceAtLeast(1f)).coerceIn(0.5f, 3.0f)
        val targetRowDp = when {
            aspectRatio >= 1.9f -> (heightDp / 12.5f).coerceIn(54f, 84f)
            aspectRatio >= 1.4f -> (heightDp / 11.0f).coerceIn(54f, 86f)
            else -> (heightDp / 8.5f).coerceIn(52f, 88f)
        }
        val targetRowPx = with(density) { targetRowDp.dp.toPx() }.coerceAtLeast(1f)
        val visibleRows = (actualHeightPx / targetRowPx).roundToInt().coerceIn(6, 24)
        val itemHeightPx = (actualHeightPx / visibleRows).coerceAtLeast(1f)
        val itemHeightDp = with(density) { itemHeightPx.toDp() }

        val horizontalPaddingDp = (widthDp * 0.05f).coerceIn(12f, 32f)
        val availableTextWidthDp = (widthDp - horizontalPaddingDp * 2f).coerceAtLeast(120f)
        val responsiveFontSp = minOf(
            availableTextWidthDp / 13.5f,
            itemHeightDp.value * 0.42f
        ).coerceIn(15f, 34f)

        // +1 linha fora da tela garante que assim que a primeira frase sumir 100% no topo,
        // ela entra imediatamente na base sem nenhum espaço vazio.
        val slotCount = visibleRows + 1
        val trackHeightPx = slotCount * itemHeightPx
        val speedPxPerSec = itemHeightPx * 0.82f

        var scrollOffsetPx by remember { mutableFloatStateOf(0f) }

        LaunchedEffect(trackHeightPx, speedPxPerSec) {
            if (trackHeightPx <= 0f) return@LaunchedEffect
            scrollOffsetPx %= trackHeightPx
            var lastNanos = 0L
            while (isActive) {
                withFrameNanos { frameNanos ->
                    if (lastNanos != 0L) {
                        val deltaSec = ((frameNanos - lastNanos).coerceIn(0L, 100_000_000L)) / 1_000_000_000f
                        scrollOffsetPx = (scrollOffsetPx + speedPxPerSec * deltaSec) % trackHeightPx
                    }
                    lastNanos = frameNanos
                }
            }
        }

        // Loop infinito contínuo por posicionamento modular de cada item (sem limitação de altura de Column)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
        ) {
            repeat(slotCount) { index ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(itemHeightDp)
                        .graphicsLayer {
                            val rawY = (index * itemHeightPx) - scrollOffsetPx
                            val wrappedY = (((rawY % trackHeightPx) + trackHeightPx) % trackHeightPx) - itemHeightPx
                            translationY = wrappedY
                        }
                        .padding(horizontal = horizontalPaddingDp.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = phrase,
                        color = HeColors.TextPrimary,
                        fontSize = responsiveFontSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        val edgeFadeHeight = (itemHeightDp * 1.1f).coerceIn(56.dp, 96.dp)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(edgeFadeHeight)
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
                .height(edgeFadeHeight)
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
