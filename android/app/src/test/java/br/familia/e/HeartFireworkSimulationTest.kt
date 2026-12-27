package br.familia.e

import br.familia.e.ui.HeartFireworkSimulation
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartFireworkSimulationTest {

    @Test
    fun totalDuration_isExactly3500ms() {
        assertEquals(3500L, HeartFireworkSimulation.TOTAL_DURATION_MS)
    }

    @Test
    fun cardAndScrim_fadeOutCompletelyBy450ms() {
        val specs = HeartFireworkSimulation.generateParticles(
            originRadiusPx = 30f,
            minScreenDimPx = 1080f,
            random = Random(42L)
        )
        val start = HeartFireworkSimulation.evaluate(0L, specs)
        val endCard = HeartFireworkSimulation.evaluate(450L, specs)

        assertEquals(1f, start.cardAlpha, 0.001f)
        assertEquals(1f, start.scrimAlpha, 0.001f)
        assertEquals(0f, endCard.cardAlpha, 0.001f)
        assertEquals(0f, endCard.scrimAlpha, 0.001f)
    }

    @Test
    fun mainHeart_shrinksToZeroBeforeParticlesFinish() {
        val specs = HeartFireworkSimulation.generateParticles(
            originRadiusPx = 30f,
            minScreenDimPx = 1080f,
            random = Random(7L)
        )
        val start = HeartFireworkSimulation.evaluate(0L, specs)
        val midShrink = HeartFireworkSimulation.evaluate(475L, specs)
        val gone = HeartFireworkSimulation.evaluate(950L, specs)
        val afterMain = HeartFireworkSimulation.evaluate(1500L, specs)

        assertEquals(1f, start.mainHeartScale, 0.001f)
        assertTrue(midShrink.mainHeartScale in 0.05f..0.95f)
        assertEquals(0f, gone.mainHeartScale, 0.001f)
        assertEquals(0f, gone.mainHeartAlpha, 0.001f)
        assertFalse(afterMain.isFinished)
        assertTrue(afterMain.particles.any { it.visible && it.alpha > 0.1f })
    }

    @Test
    fun particles_scatterWidelyInAllFourDirections() {
        val minScreenDim = 1080f
        val specs = HeartFireworkSimulation.generateParticles(
            originRadiusPx = 28f,
            minScreenDimPx = minScreenDim,
            random = Random(123L)
        )
        assertEquals(HeartFireworkSimulation.PARTICLE_COUNT, specs.size)

        val endFrame = HeartFireworkSimulation.evaluate(3200L, specs)
        val maxLeft = endFrame.particles.minOf { it.dx }
        val maxRight = endFrame.particles.maxOf { it.dx }
        val maxUp = endFrame.particles.minOf { it.dy }
        val maxDown = endFrame.particles.maxOf { it.dy }

        // Devem alcançar pelo menos 30% da menor dimensão da tela em todas as direções
        val minSpread = minScreenDim * 0.30f
        assertTrue("Expected left scatter <= -$minSpread, got $maxLeft", maxLeft <= -minSpread)
        assertTrue("Expected right scatter >= $minSpread, got $maxRight", maxRight >= minSpread)
        assertTrue("Expected up scatter <= -$minSpread, got $maxUp", maxUp <= -minSpread)
        assertTrue("Expected down scatter >= $minSpread, got $maxDown", maxDown >= minSpread)
    }

    @Test
    fun simulation_isCompletelyFinishedAt3500ms() {
        val specs = HeartFireworkSimulation.generateParticles(
            originRadiusPx = 28f,
            minScreenDimPx = 1080f,
            random = Random(99L)
        )
        val done = HeartFireworkSimulation.evaluate(HeartFireworkSimulation.TOTAL_DURATION_MS, specs)
        assertTrue(done.isFinished)
        assertEquals(0f, done.cardAlpha, 0.001f)
        assertEquals(0f, done.scrimAlpha, 0.001f)
        assertEquals(0f, done.mainHeartAlpha, 0.001f)
        assertTrue(done.particles.none { it.visible })
    }
}
