package br.familia.e.ui

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Cálculos puros de geometria do minivisor flutuante (testáveis sem Android).
 * Garante proporção preservada, limites mínimo/máximo e permanência dentro da tela
 * usando diretamente as dimensões e posição da janela compacta.
 */
object FloatingVideoGeometry {
    data class Bounds(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int
    )

    fun fingerSpan(x0: Float, y0: Float, x1: Float, y1: Float): Float =
        hypot(x1 - x0, y1 - y0)

    fun computeAspectRatio(videoWidth: Int, videoHeight: Int, fallback: Float): Float {
        if (videoWidth <= 0 || videoHeight <= 0) return fallback
        return (videoWidth.toFloat() / videoHeight.toFloat()).coerceIn(0.48f, 2.0f)
    }

    fun clampSizeForAspect(
        requestedWidthPx: Int,
        aspectRatio: Float,
        minWidthPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        maxWidthFraction: Float,
        maxHeightFraction: Float,
        minHeightPx: Int
    ): Pair<Int, Int> {
        val safeRatio = aspectRatio.coerceIn(0.48f, 2.0f)
        val safeMinW = minWidthPx.coerceAtLeast(1)
        val maxWByScreen = (screenWidthPx * maxWidthFraction).roundToInt().coerceAtLeast(safeMinW)
        val maxHByScreen = (screenHeightPx * maxHeightFraction).roundToInt().coerceAtLeast(minHeightPx)
        val maxWByHeight = (maxHByScreen * safeRatio).roundToInt().coerceAtLeast(safeMinW)
        val maxW = min(maxWByScreen, maxWByHeight).coerceAtLeast(safeMinW)

        val finalW = requestedWidthPx.coerceIn(safeMinW, maxW)
        val finalH = max(minHeightPx, (finalW / safeRatio).roundToInt()).coerceAtMost(maxHByScreen)
        return finalW to finalH
    }

    fun clampPosition(
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        insetTopPx: Int,
        insetBottomPx: Int
    ): Pair<Int, Int> {
        val maxLeft = (screenWidthPx - width).coerceAtLeast(0)
        val minTop = insetTopPx.coerceAtLeast(0)
        val maxTop = (screenHeightPx - height - insetBottomPx.coerceAtLeast(0)).coerceAtLeast(minTop)
        return left.coerceIn(0, maxLeft) to top.coerceIn(minTop, maxTop)
    }

    /**
     * Calcula diretamente os novos bounds físicos (left, top, width, height) da janela compacta
     * durante a pinça com dois dedos, mantendo o centro ancorado ao ponto inicial.
     * Sem troca para tela cheia, sem scaleX/scaleY e sem translationX/translationY de compensação.
     */
    fun computeCompactPinchBounds(
        baseWidthPx: Int,
        anchorCenterX: Float,
        anchorCenterY: Float,
        startSpanPx: Float,
        currentSpanPx: Float,
        aspectRatio: Float,
        minWidthPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        maxWidthFraction: Float,
        maxHeightFraction: Float,
        minHeightPx: Int,
        insetTopPx: Int,
        insetBottomPx: Int
    ): Bounds {
        val safeStartSpan = startSpanPx.coerceAtLeast(1f)
        val rawFactor = (currentSpanPx / safeStartSpan).coerceIn(0.25f, 4.0f)
        val requestedW = (baseWidthPx * rawFactor).roundToInt()
        val (finalW, finalH) = clampSizeForAspect(
            requestedWidthPx = requestedW,
            aspectRatio = aspectRatio,
            minWidthPx = minWidthPx,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            maxWidthFraction = maxWidthFraction,
            maxHeightFraction = maxHeightFraction,
            minHeightPx = minHeightPx
        )
        val targetLeft = (anchorCenterX - finalW / 2f).roundToInt()
        val targetTop = (anchorCenterY - finalH / 2f).roundToInt()
        val (clampedLeft, clampedTop) = clampPosition(
            left = targetLeft,
            top = targetTop,
            width = finalW,
            height = finalH,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            insetTopPx = insetTopPx,
            insetBottomPx = insetBottomPx
        )
        return Bounds(left = clampedLeft, top = clampedTop, width = finalW, height = finalH)
    }
}
