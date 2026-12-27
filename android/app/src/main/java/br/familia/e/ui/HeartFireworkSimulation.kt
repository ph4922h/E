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
 * Simulação determinística da explosão de corações (exatamente 3500 ms):
 * - 0..450 ms: campo de texto, background e scrim desaparecem suavemente.
 * - 0..950 ms: coração principal diminui em direção ao próprio centro até desaparecer.
 * - 80..3500 ms: partículas de coração saem ao redor do centro em 360°, alcançam
 *   grandes distâncias com desaceleração de fogos e desaparecem gradualmente.
 */
object HeartFireworkSimulation {
    const val TOTAL_DURATION_MS = 3500L
    const val PARTICLE_COUNT = 36

    private const val CARD_FADE_END = 450f / TOTAL_DURATION_MS          // ~0.129
    private const val MAIN_HEART_SHRINK_END = 950f / TOTAL_DURATION_MS  // ~0.271

    fun generateParticles(
        originRadiusPx: Float,
        minScreenDimPx: Float,
        count: Int = PARTICLE_COUNT,
        random: Random = Random.Default
    ): List<HeartParticleSpec> {
        val safeMinDim = minScreenDimPx.coerceAtLeast(320f)
        val safeOrigin = originRadiusPx.coerceAtLeast(16f)
        return List(count) { index ->
            // Ângulos estratificados garantem cobertura uniforme em todos os quadrantes
            // (esquerda, direita, cima, baixo e diagonais), com jitter natural.
            val sectorSize = (2.0 * PI) / count.coerceAtLeast(1)
            val jitter = (random.nextDouble() - 0.5) * sectorSize * 0.65
            val angle = (index * sectorSize + jitter).toFloat()

            // Duas ondas sutis de fogos para sensação de explosão expansiva
            val isOuterWave = index % 2 == 0
            val minDist = safeMinDim * if (isOuterWave) 0.44f else 0.28f
            val maxDist = safeMinDim * if (isOuterWave) 0.78f else 0.56f
            val distance = minDist + random.nextFloat() * (maxDist - minDist)

            val startOffset = safeOrigin * (0.28f + random.nextFloat() * 0.45f)
            val delayFraction = if (isOuterWave) {
                0.02f + random.nextFloat() * 0.08f
            } else {
                0.07f + random.nextFloat() * 0.14f
            }
            val maxLifetime = (1f - delayFraction).coerceAtLeast(0.1f)
            val lifetimeFraction = maxLifetime * (0.78f + random.nextFloat() * 0.22f)

            HeartParticleSpec(
                angleRad = angle,
                startOffsetPx = startOffset,
                maxDistancePx = distance,
                gravityPx = safeMinDim * (0.04f + random.nextFloat() * 0.08f),
                startDelayFraction = delayFraction,
                lifetimeFraction = lifetimeFraction,
                startScale = 0.28f + random.nextFloat() * 0.22f,
                endScale = 0.42f + random.nextFloat() * 0.34f,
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

        // 1. Card, texto e scrim somem suavemente no início
        val cardProgress = (t / CARD_FADE_END).coerceIn(0f, 1f)
        val cardEase = 1f - (1f - cardProgress).pow(2f)
        val cardAlpha = (1f - cardEase).coerceIn(0f, 1f)
        val cardScale = 1f - 0.05f * cardEase
        val scrimAlpha = (1f - cardEase).coerceIn(0f, 1f)

        // 2. Coração principal diminui em direção ao próprio centro até desaparecer completamente
        val heartProgress = (t / MAIN_HEART_SHRINK_END).coerceIn(0f, 1f)
        val heartShrinkEase = heartProgress.pow(1.45f)
        val mainHeartScale = if (heartProgress >= 1f) 0f else (1f - heartShrinkEase).coerceIn(0f, 1f)
        val mainHeartAlpha = if (heartProgress >= 1f) {
            0f
        } else {
            val fadeStart = 0.45f
            if (heartProgress < fadeStart) 1f else (1f - (heartProgress - fadeStart) / (1f - fadeStart)).coerceIn(0f, 1f)
        }

        // 3. Partículas saem do coração principal, se espalham longe e somem gradualmente
        val particles = specs.map { spec ->
            if (t < spec.startDelayFraction || t >= 1f) {
                HeartParticleFrame(0f, 0f, 0f, 0f, 0f, visible = false)
            } else {
                val localT = ((t - spec.startDelayFraction) / spec.lifetimeFraction).coerceIn(0f, 1f)
                if (localT >= 1f) {
                    HeartParticleFrame(0f, 0f, 0f, 0f, 0f, visible = false)
                } else {
                    // Saída rápida tipo rojão com desaceleração suave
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
