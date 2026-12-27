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
    fun sequentialPinches_keepCenterAnchorStableWithoutJumping() {
        val ratio = 9f / 16f
        var curW = 396
        var curH = 704
        val startCenterX = 540f
        val startCenterY = 1000f

        val factors = listOf(1.3f, 0.85f, 1.45f, 0.75f, 1.15f)
        for (factor in factors) {
            val t = FloatingVideoGeometry.computePinchTransform(
                baseWidthPx = curW,
                baseHeightPx = curH,
                anchorCenterX = startCenterX,
                anchorCenterY = startCenterY,
                startSpanPx = 200f,
                currentSpanPx = 200f * factor,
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
            val bounds = FloatingVideoGeometry.finalizePinchBounds(
                transform = t,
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
            val finalCenterX = bounds.left + bounds.width / 2f
            val finalCenterY = bounds.top + bounds.height / 2f
            assertEquals("Center X drifted on factor=$factor", startCenterX, finalCenterX, 2f)
            assertEquals("Center Y drifted on factor=$factor", startCenterY, finalCenterY, 2f)
            curW = bounds.width
            curH = bounds.height
        }
    }

    @Test
    fun pinchNearEdge_staysAnchoredWithoutShovingAwayOnStart() {
        val ratio = 9f / 16f
        val baseW = 360
        val baseH = 640
        // Card encostado próximo ao topo (y=40 < insetTop=96) e borda direita
        val startLeft = screenW - baseW - 12
        val startTop = 40
        val effectiveInsetTop = minOf(insetTop, startTop)
        val anchorX = startLeft + baseW / 2f
        val anchorY = startTop + baseH / 2f

        // Escala 1.0 (início do gesto) NÃO desloca o visor nem um pixel
        val startTransform = FloatingVideoGeometry.computePinchTransform(
            baseWidthPx = baseW,
            baseHeightPx = baseH,
            anchorCenterX = anchorX,
            anchorCenterY = anchorY,
            startSpanPx = 250f,
            currentSpanPx = 250f,
            aspectRatio = ratio,
            minWidthPx = minW,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            maxWidthFraction = 0.82f,
            maxHeightFraction = 0.65f,
            minHeightPx = minH,
            insetTopPx = effectiveInsetTop,
            insetBottomPx = insetBottom
        )
        assertEquals(startLeft.toFloat(), startTransform.clampedLeft, 0.5f)
        assertEquals(startTop.toFloat(), startTransform.clampedTop, 0.5f)

        // Crescer perto da borda direita respeita o limite físico da tela
        val grown = FloatingVideoGeometry.computePinchTransform(
            baseWidthPx = baseW,
            baseHeightPx = baseH,
            anchorCenterX = anchorX,
            anchorCenterY = anchorY,
            startSpanPx = 250f,
            currentSpanPx = 450f,
            aspectRatio = ratio,
            minWidthPx = minW,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            maxWidthFraction = 0.82f,
            maxHeightFraction = 0.65f,
            minHeightPx = minH,
            insetTopPx = effectiveInsetTop,
            insetBottomPx = insetBottom
        )
        assertTrue(grown.clampedLeft >= 0f)
        assertTrue(grown.clampedLeft + grown.visualWidth <= screenW + 0.5f)
        assertTrue(grown.clampedTop >= effectiveInsetTop.toFloat())
    }

    @Test
    fun pinchGrowAndShrink_preservesAspectAndClampsLimits() {
        val ratio = 9f / 16f
        val baseW = 396
        val baseH = 704
        val anchorX = 540f
        val anchorY = 1000f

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
