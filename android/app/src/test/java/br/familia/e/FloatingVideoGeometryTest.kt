package br.familia.e

import br.familia.e.ui.FloatingVideoGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingVideoGeometryTest {

    private val screenW = 1080
    private val screenH = 2400
    private val minW = 288
    private val minH = 216
    private val insetTop = 96
    private val insetBottom = 120

    @Test
    fun pinchGrowAndShrink_preservesAspectAndClampsLimits() {
        val ratio = 9f / 16f
        val baseW = 396
        val baseH = 704
        val anchorX = 800f
        val anchorY = 600f

        // Aumentar 1.5x mantém proporção e permanece dentro da tela
        val grown = FloatingVideoGeometry.computePinchTransform(
            baseWidthPx = baseW,
            baseHeightPx = baseH,
            anchorCenterX = anchorX,
            anchorCenterY = anchorY,
            startSpanPx = 200f,
            currentSpanPx = 300f,
            aspectRatio = ratio,
            minWidthPx = minW,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            maxWidthFraction = 0.82f,
            maxHeightFraction = 0.65f,
            minHeightPx = minH,
            insetTopPx = insetTop,
            insetBottomPx = insetBottom
        )
        assertTrue(grown.scale > 1.4f && grown.scale < 1.6f)
        assertTrue(grown.clampedLeft >= 0f)
        assertTrue(grown.clampedLeft + grown.visualWidth <= screenW + 0.5f)
        assertTrue(grown.clampedTop >= insetTop.toFloat())
        assertTrue(grown.clampedTop + grown.visualHeight <= screenH - insetBottom + 0.5f)

        // Aumentar absurdamente trava no limite máximo permitido
        val maxed = FloatingVideoGeometry.computePinchTransform(
            baseWidthPx = baseW,
            baseHeightPx = baseH,
            anchorCenterX = anchorX,
            anchorCenterY = anchorY,
            startSpanPx = 100f,
            currentSpanPx = 1000f,
            aspectRatio = ratio,
            minWidthPx = minW,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            maxWidthFraction = 0.82f,
            maxHeightFraction = 0.65f,
            minHeightPx = minH,
            insetTopPx = insetTop,
            insetBottomPx = insetBottom
        )
        val maxFinal = FloatingVideoGeometry.finalizePinchBounds(
            transform = maxed,
            aspectRatio = ratio,
            minWidthPx = minW,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            maxWidthFraction = 0.82f,
            maxHeightFraction = 0.65f,
            minHeightPx = minH,
            insetTopPx = insetTop,
            insetBottomPx = insetBottom
        )
        assertTrue(maxFinal.width <= (screenW * 0.82f).toInt() + 1)
        assertTrue(maxFinal.height <= (screenH * 0.65f).toInt() + 1)
        assertTrue(maxFinal.left >= 0)
        assertTrue(maxFinal.left + maxFinal.width <= screenW)

        // Diminuir abaixo do mínimo trava exatamente em minW
        val shrunk = FloatingVideoGeometry.computePinchTransform(
            baseWidthPx = baseW,
            baseHeightPx = baseH,
            anchorCenterX = anchorX,
            anchorCenterY = anchorY,
            startSpanPx = 400f,
            currentSpanPx = 50f,
            aspectRatio = ratio,
            minWidthPx = minW,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            maxWidthFraction = 0.82f,
            maxHeightFraction = 0.65f,
            minHeightPx = minH,
            insetTopPx = insetTop,
            insetBottomPx = insetBottom
        )
        val minFinal = FloatingVideoGeometry.finalizePinchBounds(
            transform = shrunk,
            aspectRatio = ratio,
            minWidthPx = minW,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            maxWidthFraction = 0.82f,
            maxHeightFraction = 0.65f,
            minHeightPx = minH,
            insetTopPx = insetTop,
            insetBottomPx = insetBottom
        )
        assertEquals(minW, minFinal.width)
    }

    @Test
    fun dragClamp_keepsOverlayInsideSafeScreenBounds() {
        val (left1, top1) = FloatingVideoGeometry.clampPosition(
            left = -500,
            top = -200,
            width = 396,
            height = 704,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            insetTopPx = insetTop,
            insetBottomPx = insetBottom
        )
        assertEquals(0, left1)
        assertEquals(insetTop, top1)

        val (left2, top2) = FloatingVideoGeometry.clampPosition(
            left = 2000,
            top = 5000,
            width = 396,
            height = 704,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            insetTopPx = insetTop,
            insetBottomPx = insetBottom
        )
        assertEquals(screenW - 396, left2)
        assertEquals(screenH - 704 - insetBottom, top2)
    }

    @Test
    fun aspectRatio_handlesLandscapeAndInvalidInputsSafely() {
        assertEquals(16f / 9f, FloatingVideoGeometry.computeAspectRatio(1920, 1080, 0.56f), 0.001f)
        assertEquals(0.56f, FloatingVideoGeometry.computeAspectRatio(0, 0, 0.56f), 0.001f)
        assertEquals(2.0f, FloatingVideoGeometry.computeAspectRatio(4000, 1000, 0.56f), 0.001f)
        assertEquals(0.48f, FloatingVideoGeometry.computeAspectRatio(100, 4000, 0.56f), 0.001f)
    }
}
