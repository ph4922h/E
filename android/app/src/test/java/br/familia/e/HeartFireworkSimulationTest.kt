package br.familia.e

import br.familia.e.data.HeProtocol
import br.familia.e.ui.HeartFireworkSimulation
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartFireworkSimulationTest {

    @Test
    fun totalDuration_isExactly3500ms_andPhase1Is600ms() {
        assertEquals(3500L, HeartFireworkSimulation.TOTAL_DURATION_MS)
        assertEquals(600L, HeartFireworkSimulation.CARD_FADE_END_MS)
        assertEquals(600L, HeartFireworkSimulation.MAIN_HEART_SHRINK_END_MS)
        assertEquals(600L, HeartFireworkSimulation.PARTICLES_START_MS)
    }

    @Test
    fun cardScrimAndMainHeart_disappearCompletelyBy600ms() {
        val specs = HeartFireworkSimulation.generateParticles(
            originRadiusPx = 27f,
            minScreenDimPx = 1080f,
            random = Random(42L)
        )
        val start = HeartFireworkSimulation.evaluate(0L, specs)
        val mid = HeartFireworkSimulation.evaluate(300L, specs)
        val endPhase1 = HeartFireworkSimulation.evaluate(600L, specs)

        assertEquals(1f, start.cardAlpha, 0.001f)
        assertEquals(1f, start.scrimAlpha, 0.001f)
        assertEquals(1f, start.mainHeartScale, 0.001f)
        assertTrue(mid.cardAlpha in 0.05f..0.95f)
        assertTrue(mid.mainHeartScale in 0.05f..0.95f)

        assertEquals(0f, endPhase1.cardAlpha, 0.001f)
        assertEquals(0f, endPhase1.scrimAlpha, 0.001f)
        assertEquals(0f, endPhase1.mainHeartScale, 0.001f)
        assertEquals(0f, endPhase1.mainHeartAlpha, 0.001f)
    }

    @Test
    fun particles_neverAppearBeforeMainHeartFullyDisappears() {
        val specs = HeartFireworkSimulation.generateParticles(
            originRadiusPx = 27f,
            minScreenDimPx = 1080f,
            random = Random(7L)
        )
        for (elapsed in listOf(0L, 100L, 300L, 450L, 590L, 599L)) {
            val frame = HeartFireworkSimulation.evaluate(elapsed, specs)
            assertTrue(
                "Particles must be hidden at ${elapsed}ms while main heart shrinks",
                frame.particles.none { it.visible }
            )
            assertTrue(frame.mainHeartScale > 0f || frame.mainHeartAlpha > 0f)
        }

        val afterPhase1 = HeartFireworkSimulation.evaluate(1100L, specs)
        assertEquals(0f, afterPhase1.mainHeartScale, 0.001f)
        assertEquals(0f, afterPhase1.mainHeartAlpha, 0.001f)
        assertFalse(afterPhase1.isFinished)
        assertTrue(afterPhase1.particles.any { it.visible && it.alpha > 0.1f })
    }

    @Test
    fun particles_scatterWidelyInAllFourDirections() {
        val minScreenDim = 1080f
        val specs = HeartFireworkSimulation.generateParticles(
            originRadiusPx = 27f,
            minScreenDimPx = minScreenDim,
            random = Random(123L)
        )
        assertEquals(HeartFireworkSimulation.PARTICLE_COUNT, specs.size)

        val frame = HeartFireworkSimulation.evaluate(3000L, specs)
        val maxLeft = frame.particles.minOf { it.dx }
        val maxRight = frame.particles.maxOf { it.dx }
        val maxUp = frame.particles.minOf { it.dy }
        val maxDown = frame.particles.maxOf { it.dy }

        val minSpread = minScreenDim * 0.30f
        assertTrue("Expected left scatter <= -$minSpread, got $maxLeft", maxLeft <= -minSpread)
        assertTrue("Expected right scatter >= $minSpread, got $maxRight", maxRight >= minSpread)
        assertTrue("Expected up scatter <= -$minSpread, got $maxUp", maxUp <= -minSpread)
        assertTrue("Expected down scatter >= $minSpread, got $maxDown", maxDown >= minSpread)
    }

    @Test
    fun simulation_isCompletelyFinishedAt3500ms() {
        val specs = HeartFireworkSimulation.generateParticles(
            originRadiusPx = 27f,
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

    @Test
    fun protocolMaxMessageLength_matchesHAndSupportsLongEmojiMessages() {
        assertEquals(4922, HeProtocol.MAX_MESSAGE_LENGTH)
        val longAscii = "a".repeat(HeProtocol.MAX_MESSAGE_LENGTH)
        val emojis = "😀🔥❤️🎉".repeat(600)
        val special = "Olá! @#$%&*()_+-=[]{}|;:',.<>?/\"\\ \n\t éãõç"
        assertEquals(4922, longAscii.take(HeProtocol.MAX_MESSAGE_LENGTH).length)
        assertTrue(emojis.length <= HeProtocol.MAX_MESSAGE_LENGTH)
        assertEquals(special, special.take(HeProtocol.MAX_MESSAGE_LENGTH))
    }
}
