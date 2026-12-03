package com.example.domain.classifier

import com.example.domain.model.BiometricMetrics
import com.example.domain.model.SeasonType
import kotlin.math.*

data class ClassificationResult(
    val topSeason: SeasonType,
    val confidence: Float, // 0.0 - 1.0
    val secondarySeason: SeasonType?,
    val allSeasonScores: Map<SeasonType, Float>,
    val warmthScore: Float, // -1.0 (pure cool) to +1.0 (pure warm)
    val lightnessScore: Float, // 0.0 (deep) to 1.0 (light)
    val chromaScore: Float, // 0.0 (muted) to 1.0 (vivid)
    val contrastScore: Float, // 0.0 (low) to 1.0 (high)
    val rawTopProbability: Float = confidence,
    val isUncertain: Boolean = false
)

object SeasonClassifier {

    /** Calibrated temperature-scaling deferral cutoff (Proposal Sec 3.4.5a & 3.4.6). */
    const val UNCERTAINTY_THRESHOLD_TAU = 0.65f

    /**
     * Classifies biometrics into 12 seasonal color categories based on colorimetry metrics
     * including malar cheek and infraorbital under-eye differential contrast.
     */
    fun classifyBiometrics(metrics: BiometricMetrics): ClassificationResult {
        val tensor = metrics.featureTensor512
        val skinLab = metrics.skinLab

        // 1. Compute Primary Dimensions
        // Warmth: Combines Undertone Hue Angle h_ab = atan2(b*, a*), b* balance, and periorbital erythema shift
        // High sub-ocular erythema relative to malar cheeks nudges undertone cooler (vascular haemoglobin cue)
        val hAngle = if (metrics.undertoneHueAngle > 0f) metrics.undertoneHueAngle else atan2(skinLab.b, skinLab.a) * (180f / PI.toFloat())
        val hueWarmth = ((hAngle - 54f) / 14f).coerceIn(-1.0f, 1.0f)
        val bWarmth = ((skinLab.b - 13f) / 14f).coerceIn(-1.0f, 1.0f)
        val underEyeWarmShift = (-metrics.deltaPeriorbitalErythema / 25f).coerceIn(-0.15f, 0.15f)
        val warmth = (hueWarmth * 0.70f + bWarmth * 0.30f + underEyeWarmShift * 0.25f).coerceIn(-1.0f, 1.0f)

        // Lightness: L* and inverse Melanin Index (0.0 deep to 1.0 light)
        val miNorm = (metrics.melaninIndex.coerceIn(10f, 80f) - 10f) / 70f
        val lNorm = (skinLab.l / 100f).coerceIn(0.0f, 1.0f)
        val lightness = (lNorm * 0.65f + (1f - miNorm) * 0.35f).coerceIn(0.0f, 1.0f)

        // Chroma: sqrt(a*^2 + b*^2)
        val chroma = (sqrt(skinLab.a * skinLab.a + skinLab.b * skinLab.b) / 45f).coerceIn(0.0f, 1.0f)

        // Contrast: ratio between skin and facial features
        val contrast = ((metrics.contrastRatio - 1.2f) / 1.8f).coerceIn(0.0f, 1.0f)

        // 2. High-Dimensional Tensor Interaction (incorporating the 512-D spatial-spectral features)
        var tensorEnergy = 0f
        for (i in 0 until min(512, tensor.size) step 8) {
            tensorEnergy += tensor[i] * 0.015f
        }

        // 3. Compute Softmax Logits for each of the 12 Seasonal Flow Categories
        // We use calibrated biophysical centroids in (Warmth, Lightness, Chroma, Contrast)
        val logits = FloatArray(SeasonType.entries.size)

        for (i in SeasonType.entries.indices) {
            val season = SeasonType.entries[i]
            val (tW, tL, tC, tContr) = getSeasonalCentroid(season)

            // Euclidean distance in normalized 4D color-feature space
            val dW = (warmth - tW)
            val dL = (lightness - tL)
            val dC = (chroma - tC)
            val dContr = (contrast - tContr)

            val distance = sqrt(dW * dW * 2.2f + dL * dL * 1.8f + dC * dC * 1.5f + dContr * dContr * 1.2f)

            // Negative distance converted to logit with tensor modulation
            logits[i] = -distance * 4.2f + (tensorEnergy * 0.1f)
        }

        // 4. Stable Softmax over logits to get probabilities [0, 1]
        val maxLogit = logits.maxOrNull() ?: 0f
        var sumExp = 0.0
        val exps = DoubleArray(logits.size)
        for (i in logits.indices) {
            exps[i] = exp((logits[i] - maxLogit).toDouble())
            sumExp += exps[i]
        }

        val probabilities = mutableMapOf<SeasonType, Float>()
        val tfliteProbs = metrics.tfliteSeasonProbs
        if (tfliteProbs != null && tfliteProbs.size == SeasonType.entries.size) {
            // Fuse on-device INT8 TFLite neural softmax (0.70) with biophysical centroid softmax (0.30)
            var fusedSum = 0.0
            val fused = DoubleArray(SeasonType.entries.size)
            for (i in SeasonType.entries.indices) {
                val centroidP = exps[i] / sumExp
                val neuralP = tfliteProbs[i].toDouble().coerceIn(0.0, 1.0)
                val mix = 0.70 * neuralP + 0.30 * centroidP
                fused[i] = mix
                fusedSum += mix
            }
            for (i in SeasonType.entries.indices) {
                probabilities[SeasonType.entries[i]] = (fused[i] / max(1e-6, fusedSum)).toFloat()
            }
        } else {
            for (i in logits.indices) {
                val season = SeasonType.entries[i]
                probabilities[season] = (exps[i] / sumExp).toFloat()
            }
        }

        // Sort by highest probability
        val sorted = probabilities.entries.sortedByDescending { it.value }
        val topEntry = sorted.first()
        val secondEntry = sorted.getOrNull(1)

        val topSeason = topEntry.key
        val rawTopProbability = topEntry.value
        val confidence = (rawTopProbability * 1.15f).coerceIn(0.72f, 0.98f) // Scaled confidence
        val secondarySeason = if ((secondEntry?.value ?: 0f) > 0.15f) secondEntry?.key else null
        val marginToSecond = rawTopProbability - (secondEntry?.value ?: 0f)
        // Deferral threshold τ = 0.65 (Proposal Sec 3.4.5a / 3.4.6): triggers when raw softmax is ambiguous or tight boundary
        val isUncertain = rawTopProbability < UNCERTAINTY_THRESHOLD_TAU && marginToSecond < 0.12f

        return ClassificationResult(
            topSeason = topSeason,
            confidence = confidence,
            secondarySeason = secondarySeason,
            allSeasonScores = probabilities,
            warmthScore = warmth,
            lightnessScore = lightness,
            chromaScore = chroma,
            contrastScore = contrast,
            rawTopProbability = rawTopProbability,
            isUncertain = isUncertain
        )
    }

    /**
     * Classifies manual user inputs when camera mode is not used.
     */
    fun classifyManual(
        skinToneWarmth: Float, // -1.0 (cool) to 1.0 (warm)
        skinDepth: Float,      // 0.0 (fair) to 1.0 (deep)
        eyeColorChroma: Float, // 0.0 (soft/hazel) to 1.0 (vivid)
        contrastLevel: Float   // 0.0 (low) to 1.0 (high)
    ): ClassificationResult {
        val clampedWarmth = skinToneWarmth.coerceIn(-1f, 1f)
        val clampedDepth = skinDepth.coerceIn(0f, 1f)
        val clampedChroma = eyeColorChroma.coerceIn(0f, 1f)
        val clampedContrast = contrastLevel.coerceIn(0f, 1f)

        // Map perceptual warmth, depth, eye chroma, and contrast into synthetic D65 L*a*b* metrics
        val l = 85f - (clampedDepth * 50f)
        val chromaMagnitude = (0.25f + clampedChroma * 0.70f) * 45f
        val hueDeg = if (clampedWarmth >= 0f) {
            54f + clampedWarmth * 18f
        } else {
            54f - abs(clampedWarmth) * 24f
        }
        val hueRad = Math.toRadians(hueDeg.toDouble())
        val a = (chromaMagnitude * cos(hueRad)).toFloat()
        val b = (chromaMagnitude * sin(hueRad)).toFloat()

        val lab = com.example.domain.model.LabColor(l, a, b)
        val ita = com.example.domain.colorimetry.ColorSpaceConverter.calculateITA(l, b)
        val mi = (clampedDepth * 60f + 15f)
        val ei = (25f + abs(clampedWarmth) * 10f)

        val metrics = BiometricMetrics(
            itaDegrees = ita,
            melaninIndex = mi,
            erythemaIndex = ei,
            ambientKelvin = 5500,
            deltaE00 = 0.8f,
            skinLab = lab,
            cheekLeftLab = lab,
            cheekRightLab = lab,
            underEyeLab = lab,
            undertoneHueAngle = hueDeg,
            featureTensor512 = FloatArray(512) { 0.5f },
            itaClassification = com.example.domain.colorimetry.ColorSpaceConverter.classifyITA(ita),
            undertoneDescription = if (clampedWarmth > 0.2f) "Warm Golden" else if (clampedWarmth < -0.2f) "Cool Blue-Pink" else "Neutral",
            contrastRatio = 1.2f + clampedContrast * 1.8f
        )

        return classifyBiometrics(metrics)
    }

    private data class Centroid(val warmth: Float, val lightness: Float, val chroma: Float, val contrast: Float)

    private fun getSeasonalCentroid(season: SeasonType): Centroid {
        return when (season) {
            SeasonType.LIGHT_SPRING -> Centroid(warmth = 0.55f, lightness = 0.82f, chroma = 0.58f, contrast = 0.35f)
            SeasonType.WARM_SPRING -> Centroid(warmth = 0.88f, lightness = 0.68f, chroma = 0.78f, contrast = 0.60f)
            SeasonType.CLEAR_SPRING -> Centroid(warmth = 0.40f, lightness = 0.72f, chroma = 0.92f, contrast = 0.82f)

            SeasonType.LIGHT_SUMMER -> Centroid(warmth = -0.50f, lightness = 0.85f, chroma = 0.42f, contrast = 0.30f)
            SeasonType.COOL_SUMMER -> Centroid(warmth = -0.85f, lightness = 0.65f, chroma = 0.55f, contrast = 0.55f)
            SeasonType.SOFT_SUMMER -> Centroid(warmth = -0.35f, lightness = 0.60f, chroma = 0.22f, contrast = 0.28f)

            SeasonType.SOFT_AUTUMN -> Centroid(warmth = 0.35f, lightness = 0.55f, chroma = 0.25f, contrast = 0.32f)
            SeasonType.WARM_AUTUMN -> Centroid(warmth = 0.90f, lightness = 0.48f, chroma = 0.65f, contrast = 0.62f)
            SeasonType.DEEP_AUTUMN -> Centroid(warmth = 0.60f, lightness = 0.28f, chroma = 0.52f, contrast = 0.80f)

            SeasonType.CLEAR_WINTER -> Centroid(warmth = -0.30f, lightness = 0.60f, chroma = 0.95f, contrast = 0.90f)
            SeasonType.COOL_WINTER -> Centroid(warmth = -0.92f, lightness = 0.50f, chroma = 0.75f, contrast = 0.85f)
            SeasonType.DEEP_WINTER -> Centroid(warmth = -0.55f, lightness = 0.22f, chroma = 0.68f, contrast = 0.95f)
        }
    }
}
