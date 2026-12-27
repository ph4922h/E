package br.familia.e.ui

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

data class HeartParticleSpec(
    val angleRad: Float,
    val startOffsetPx: Float,
    val maxDistancePx: Float,
    val gravityPx: Float,
    val startDelayFraction: Float,
    val lifetimeFraction: Float,
    val startScale: Float,
    val endScale: Float,
    val spinDeg: Float
)

data class HeartParticleFrame(
    val dx: Float,
    val dy: Float,
    val scale: Float,
    val alpha: Float,
    val rotationDeg: Float,
    val visible: Boolean
)

data class HeartFireworkFrame(
    val cardAlpha: Float,
    val cardScale: Float,
    val scrimAlpha: Float,
    val mainHeartScale: Float,
    val mainHeartAlpha: Float,
    val particles: List<HeartParticleFrame>,
    val isFinished: Boolean
)

/**
 * Simulação determinística estritamente sequencial da explosão de corações (exatamente 3500 ms):
 * - Fase 1 (0..600 ms): o campo de mensagem, fundo, scrim e botão desaparecem suavemente
 *   enquanto o coração principal encolhe em direção ao próprio centro até sumir completamente.
 *   NENHUMA partícula aparece durante a Fase 1.
 * - Fase 2 (600..3500 ms): somente APÓS o coração principal desaparecer por completo,
 *   os pequenos corações partem da posição central onde ele estava, espalham-se amplamente
 *   em 360° como fogos de artifício e desaparecem gradualmente até 3500 ms.
 */
object HeartFireworkSimulation {
    const val TOTAL_DURATION_MS = 3500L
    const val CARD_FADE_END_MS = 600L
    const val MAIN_HEART_SHRINK_END_MS = 600L
    const val PARTICLES_START_MS = MAIN_HEART_SHRINK_END_MS
    const val PARTICLE_COUNT = 36

    private const val CARD_FADE_END = CARD_FADE_END_MS.toFloat() / TOTAL_DURATION_MS
    private const val MAIN_HEART_SHRINK_END = MAIN_HEART_SHRINK_END_MS.toFloat() / TOTAL_DURATION_MS
    private const val PARTICLES_START = PARTICLES_START_MS.toFloat() / TOTAL_DURATION_MS

    fun generateParticles(
        originRadiusPx: Float,
        minScreenDimPx: Float,
        count: Int = PARTICLE_COUNT,
        random: Random = Random.Default
    ): List<HeartParticleSpec> {
        val safeMinDim = minScreenDimPx.coerceAtLeast(320f)
        val safeOrigin = originRadiusPx.coerceAtLeast(0f)
        val availablePhase = (1f - PARTICLES_START).coerceAtLeast(0.1f)
        return List(count) { index ->
            // Ângulos estratificados garantem cobertura uniforme em todos os quadrantes (360°)
            val sectorSize = (2.0 * PI) / count.coerceAtLeast(1)
            val jitter = (random.nextDouble() - 0.5) * sectorSize * 0.65
            val angle = (index * sectorSize + jitter).toFloat()

            // Duas ondas de expansão partindo exatamente da posição central do coração
            val isOuterWave = index % 2 == 0
            val minDist = safeMinDim * if (isOuterWave) 0.44f else 0.28f
            val maxDist = safeMinDim * if (isOuterWave) 0.78f else 0.56f
            val distance = minDist + random.nextFloat() * (maxDist - minDist)

            // Partem muito próximas ao centro onde o coração principal desapareceu
            val startOffset = safeOrigin * (0.04f + random.nextFloat() * 0.14f)
            val waveJitter = if (isOuterWave) {
                random.nextFloat() * 0.03f
            } else {
                0.04f + random.nextFloat() * 0.08f
            }
            val startDelayFraction = (PARTICLES_START + waveJitter).coerceAtMost(0.92f)
            val maxLifetime = (1f - startDelayFraction).coerceAtLeast(0.08f)
            val lifetimeFraction = maxLifetime * (0.80f + random.nextFloat() * 0.20f)

            HeartParticleSpec(
                angleRad = angle,
                startOffsetPx = startOffset,
                maxDistancePx = distance,
                gravityPx = safeMinDim * (0.04f + random.nextFloat() * 0.08f),
                startDelayFraction = startDelayFraction,
                lifetimeFraction = lifetimeFraction.coerceAtMost(availablePhase),
                startScale = 0.26f + random.nextFloat() * 0.20f,
                endScale = 0.46f + random.nextFloat() * 0.36f,
                spinDeg = (random.nextFloat() - 0.5f) * 70f
            )
        }
    }

    fun evaluate(
        elapsedMs: Long,
        specs: List<HeartParticleSpec>
    ): HeartFireworkFrame {
        val clampedMs = elapsedMs.coerceIn(0L, TOTAL_DURATION_MS)
        val t = clampedMs.toFloat() / TOTAL_DURATION_MS.toFloat()

        // Fase 1A (0..600 ms): campo de mensagem, fundo e scrim somem suavemente
        val cardProgress = (t / CARD_FADE_END).coerceIn(0f, 1f)
        val cardEase = 1f - (1f - cardProgress).pow(2f)
        val cardAlpha = if (clampedMs >= CARD_FADE_END_MS) 0f else (1f - cardEase).coerceIn(0f, 1f)
        val cardScale = 1f - 0.06f * cardEase
        val scrimAlpha = if (clampedMs >= CARD_FADE_END_MS) 0f else (1f - cardEase).coerceIn(0f, 1f)

        // Fase 1B (0..600 ms): coração principal encolhe até o próprio centro e desaparece por completo
        val heartProgress = (t / MAIN_HEART_SHRINK_END).coerceIn(0f, 1f)
        val heartShrinkEase = heartProgress.pow(1.45f)
        val mainHeartScale = if (clampedMs >= MAIN_HEART_SHRINK_END_MS) {
            0f
        } else {
            (1f - heartShrinkEase).coerceIn(0f, 1f)
        }
        val mainHeartAlpha = if (clampedMs >= MAIN_HEART_SHRINK_END_MS) {
            0f
        } else {
            val fadeStart = 0.55f
            if (heartProgress < fadeStart) {
                1f
            } else {
                (1f - (heartProgress - fadeStart) / (1f - fadeStart)).coerceIn(0f, 1f)
            }
        }

        // Fase 2 (estritamente >= PARTICLES_START_MS até 3500 ms): explosão das partículas
        val particlesActive = clampedMs >= PARTICLES_START_MS && clampedMs < TOTAL_DURATION_MS
        val particles = specs.map { spec ->
            if (!particlesActive || t < spec.startDelayFraction) {
                HeartParticleFrame(0f, 0f, 0f, 0f, 0f, visible = false)
            } else {
                val localT = ((t - spec.startDelayFraction) / spec.lifetimeFraction).coerceIn(0f, 1f)
                if (localT >= 1f) {
                    HeartParticleFrame(0f, 0f, 0f, 0f, 0f, visible = false)
                } else {
                    val travelEase = 1f - (1f - localT).pow(2.4f)
                    val radialDist = spec.startOffsetPx + spec.maxDistancePx * travelEase
                    val gravityDrop = spec.gravityPx * localT * localT
                    val dx = cos(spec.angleRad.toDouble()).toFloat() * radialDist
                    val dy = sin(spec.angleRad.toDouble()).toFloat() * radialDist + gravityDrop

                    val scale = spec.startScale + (spec.endScale - spec.startScale) * travelEase
                    val alpha = when {
                        localT < 0.08f -> localT / 0.08f
                        localT < 0.45f -> 1f
                        else -> {
                            val fadeT = (localT - 0.45f) / 0.55f
                            (1f - fadeT).pow(1.35f)
                        }
                    }.coerceIn(0f, 1f)

                    HeartParticleFrame(
                        dx = dx,
                        dy = dy,
                        scale = scale,
                        alpha = alpha,
                        rotationDeg = spec.spinDeg * travelEase,
                        visible = alpha > 0.005f
                    )
                }
            }
        }

        val finished = clampedMs >= TOTAL_DURATION_MS
        return HeartFireworkFrame(
            cardAlpha = if (finished) 0f else cardAlpha,
            cardScale = cardScale,
            scrimAlpha = if (finished) 0f else scrimAlpha,
            mainHeartScale = if (finished) 0f else mainHeartScale,
            mainHeartAlpha = if (finished) 0f else mainHeartAlpha,
            particles = particles,
            isFinished = finished
        )
    }
}
