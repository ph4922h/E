package br.familia.e.ui

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Cálculos puros de geometria do minivisor flutuante (testáveis sem Android).
 * Garante proporção preservada, limites mínimo/máximo e permanência dentro da tela.
 */
object FloatingVideoGeometry {
    data class Bounds(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int
    )

    data class ScaleTransform(
        val scale: Float,
        val visualWidth: Float,
        val visualHeight: Float,
        val clampedLeft: Float,
        val clampedTop: Float,
        val translationX: Float,
        val translationY: Float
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
     * Calcula a transformação de GPU (scaleX/scaleY/translationX/translationY) durante a pinça.
     * Mantém o centro ancorado ao ponto inicial, sem alterar LayoutParams ou superfície EGL.
     */
    fun computePinchTransform(
        baseWidthPx: Int,
        baseHeightPx: Int,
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
    ): ScaleTransform {
        val safeStartSpan = startSpanPx.coerceAtLeast(1f)
        val rawFactor = (currentSpanPx / safeStartSpan).coerceIn(0.25f, 4.0f)
        val requestedW = (baseWidthPx * rawFactor).roundToInt()
        val (clampedW, clampedH) = clampSizeForAspect(
            requestedWidthPx = requestedW,
            aspectRatio = aspectRatio,
            minWidthPx = minWidthPx,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            maxWidthFraction = maxWidthFraction,
            maxHeightFraction = maxHeightFraction,
            minHeightPx = minHeightPx
        )
        val safeBaseW = baseWidthPx.coerceAtLeast(1).toFloat()
        val safeBaseH = baseHeightPx.coerceAtLeast(1).toFloat()
        // Escala uniforme preserva a proporção exata do vídeo durante o gesto
        val scale = (clampedW.toFloat() / safeBaseW).coerceAtLeast(0.1f)
        val visualW = safeBaseW * scale
        val visualH = safeBaseH * scale

        val maxLeft = (screenWidthPx - visualW).coerceAtLeast(0f)
        val minTop = insetTopPx.coerceAtLeast(0).toFloat()
        val maxTop = (screenHeightPx - visualH - insetBottomPx.coerceAtLeast(0)).coerceAtLeast(minTop)

        val clampedLeft = (anchorCenterX - visualW / 2f).coerceIn(0f, maxLeft)
        val clampedTop = (anchorCenterY - visualH / 2f).coerceIn(minTop, maxTop)
        val clampedCenterX = clampedLeft + visualW / 2f
        val clampedCenterY = clampedTop + visualH / 2f

        return ScaleTransform(
            scale = scale,
            visualWidth = visualW,
            visualHeight = visualH,
            clampedLeft = clampedLeft,
            clampedTop = clampedTop,
            translationX = clampedCenterX - safeBaseW / 2f,
            translationY = clampedCenterY - safeBaseH / 2f
        )
    }

    fun finalizePinchBounds(
        transform: ScaleTransform,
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
        val (finalW, finalH) = clampSizeForAspect(
            requestedWidthPx = transform.visualWidth.roundToInt(),
            aspectRatio = aspectRatio,
            minWidthPx = minWidthPx,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            maxWidthFraction = maxWidthFraction,
            maxHeightFraction = maxHeightFraction,
            minHeightPx = minHeightPx
        )
        val (finalLeft, finalTop) = clampPosition(
            left = transform.clampedLeft.roundToInt(),
            top = transform.clampedTop.roundToInt(),
            width = finalW,
            height = finalH,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            insetTopPx = insetTopPx,
            insetBottomPx = insetBottomPx
        )
        return Bounds(left = finalLeft, top = finalTop, width = finalW, height = finalH)
    }
}
