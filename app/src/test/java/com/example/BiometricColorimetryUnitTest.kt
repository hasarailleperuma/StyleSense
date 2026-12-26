package com.example

import com.example.domain.classifier.SeasonClassifier
import com.example.domain.colorimetry.ColorSpaceConverter
import com.example.domain.colorimetry.IlluminantNormalizer
import com.example.domain.model.BiometricMetrics
import com.example.domain.model.LabColor
import com.example.domain.model.SeasonGroup
import com.example.domain.model.SeasonType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Pure JVM unit tests covering CIE L*a*b* colorimetry, Individual Typology Angle (ITA°)
 * classification boundaries, illuminant adaptation, and 12-season biophysical inference.
 */
class BiometricColorimetryUnitTest {

    @Before
    fun resetCalibrationState() {
        IlluminantNormalizer.customCalibrationGains = null
    }

    @After
    fun restoreCalibrationState() {
        IlluminantNormalizer.customCalibrationGains = null
    }

    private fun buildSyntheticMetrics(
        l: Float,
        a: Float,
        b: Float,
        melaninIndex: Float,
        erythemaIndex: Float = 26f,
        contrastRatio: Float = 1.8f,
        ambientKelvin: Int = 5500
    ): BiometricMetrics {
        val lab = LabColor(l, a, b)
        val ita = ColorSpaceConverter.calculateITA(l, b)
        val hue = ColorSpaceConverter.calculateHueAngle(a, b)
        return BiometricMetrics(
            itaDegrees = ita,
            melaninIndex = melaninIndex,
            erythemaIndex = erythemaIndex,
            ambientKelvin = ambientKelvin,
            deltaE00 = 0.5f,
            skinLab = lab,
            cheekLeftLab = lab,
            cheekRightLab = lab,
            underEyeLab = lab,
            undertoneHueAngle = hue,
            featureTensor512 = FloatArray(512) { 0.5f },
            itaClassification = ColorSpaceConverter.classifyITA(ita),
            undertoneDescription = if (hue > 58f) "Warm Golden" else "Cool Rosy",
            contrastRatio = contrastRatio
        )
    }

    // ── ITA° Formula & Boundary Verification ────────────────────────────────

    @Test
    fun calculateITA_matchesChardonDefinitionAndZeroBGuard() {
        // Formula: atan2((L* - 50.0), max(0.001, b*)) * 180 / PI
        val expectedPositive = (atan2(22.0, 14.0) * 180.0 / PI).toFloat()
        assertEquals(expectedPositive, ColorSpaceConverter.calculateITA(72f, 14f), 0.001f)

        val expectedDeep = (atan2(-20.0, 12.0) * 180.0 / PI).toFloat()
        assertEquals(expectedDeep, ColorSpaceConverter.calculateITA(30f, 12f), 0.001f)

        // When b* <= 0, b is clamped to 0.001 so ITA converges cleanly to +/-90 deg instead of flipping quadrants
        val clampedHigh = ColorSpaceConverter.calculateITA(70f, -5f)
        assertTrue("High L* with non-positive b* should stay near +90°", clampedHigh > 89.9f)

        val clampedLow = ColorSpaceConverter.calculateITA(30f, 0f)
        assertTrue("Low L* with zero b* should stay near -90°", clampedLow < -89.9f)
    }

    @Test
    fun classifyITA_enforcesExactThresholdsAcrossAllSixSkinBins() {
        val boundaryExpectations = listOf(
            72.0f to "Very Light",
            55.01f to "Very Light",
            55.00f to "Light",
            41.01f to "Light",
            41.00f to "Intermediate",
            28.01f to "Intermediate",
            28.00f to "Tan",
            10.01f to "Tan",
            10.00f to "Brown",
            -29.99f to "Brown",
            -30.00f to "Dark",
            -65.00f to "Dark"
        )

        for ((angle, expectedLabel) in boundaryExpectations) {
            assertEquals(
                "ITA angle $angle° mapped to wrong category",
                expectedLabel,
                ColorSpaceConverter.classifyITA(angle)
            )
        }
    }

    // ── Melanin, Erythema, Hue Angle & ΔE00 ─────────────────────────────────

    @Test
    fun melaninAndErythemaIndices_areMonotonicAndClamped() {
        // Darker skin reflects less red light -> higher Melanin Index
        val lightMi = ColorSpaceConverter.calculateMelaninIndex(0.75f)
        val mediumMi = ColorSpaceConverter.calculateMelaninIndex(0.45f)
        val deepMi = ColorSpaceConverter.calculateMelaninIndex(0.15f)
        assertTrue(lightMi < mediumMi && mediumMi < deepMi)

        // Boundary clamps to [0.01, 1.0] -> MI in [0.0, 200.0]
        assertEquals(0f, ColorSpaceConverter.calculateMelaninIndex(1.5f), 0.001f)
        assertEquals(200f, ColorSpaceConverter.calculateMelaninIndex(0.0f), 0.001f)

        val lowEi = ColorSpaceConverter.calculateErythemaIndex(0.70f)
        val highEi = ColorSpaceConverter.calculateErythemaIndex(0.25f)
        assertTrue(lowEi < highEi)
        assertEquals(0f, ColorSpaceConverter.calculateErythemaIndex(1.2f), 0.001f)
        assertEquals(200f, ColorSpaceConverter.calculateErythemaIndex(-0.3f), 0.001f)
    }

    @Test
    fun calculateHueAngle_coversAllQuadrantsAndSeparatesUndertones() {
        val warmGoldenAngle = ColorSpaceConverter.calculateHueAngle(a = 8f, b = 22f)
        val coolRosyAngle = ColorSpaceConverter.calculateHueAngle(a = 14f, b = 6f)
        assertTrue("Golden skin should exceed 68° hue angle", warmGoldenAngle > 68f)
        assertTrue("Rosy skin should be under 35° hue angle", coolRosyAngle < 35f)

        // Wrap-around check for negative b* -> [0, 360)
        val q4 = ColorSpaceConverter.calculateHueAngle(a = 10f, b = -10f)
        assertEquals(315f, q4, 0.01f)
        assertTrue(q4 >= 0f && q4 < 360f)
    }

    @Test
    fun hexToLabAndDeltaE00_preserveSymmetryAndPerceptualOrdering() {
        val cobalt = ColorSpaceConverter.hexToLab("#0F4C81")
        val cobaltWithAlpha = ColorSpaceConverter.hexToLab("#FF0F4C81")
        val warmGold = ColorSpaceConverter.hexToLab("#D4AF37")
        val fallbackGrey = ColorSpaceConverter.hexToLab("invalid")

        assertEquals(0f, ColorSpaceConverter.calculateDeltaE00(cobalt, cobaltWithAlpha), 0.001f)

        val dForward = ColorSpaceConverter.calculateDeltaE00(cobalt, warmGold)
        val dReverse = ColorSpaceConverter.calculateDeltaE00(warmGold, cobalt)
        assertEquals("CIEDE2000 must be symmetric", dForward, dReverse, 0.001f)
        assertTrue("Cobalt and gold must be perceptually distant", dForward > 40f)
        assertEquals(53.59f, fallbackGrey.l, 0.5f)
    }

    // ── Illuminant Estimation & Chromatic Adaptation ────────────────────────

    @Test
    fun illuminantNormalizer_estimatesKelvinWithinBoundsAndAdaptsTowardD65() {
        val warmKelvin = IlluminantNormalizer.estimateKelvin(240f, 165f, 95f)
        val coolKelvin = IlluminantNormalizer.estimateKelvin(135f, 175f, 245f)
        val zeroFallback = IlluminantNormalizer.estimateKelvin(0f, 0f, 0f)

        assertTrue("Warm tungsten illuminant must be below 4500K", warmKelvin in 2700..4500)
        assertTrue("Cool overcast illuminant must be above 5500K", coolKelvin in 5501..7500)
        assertTrue("Zero-input guard must clamp cleanly inside [2700, 7500]", zeroFallback in 2700..7500)

        // Under 3000K warm cast: Von Kries adaptation suppresses inflated red and lifts deficient blue
        val (warmerR, _, warmerB) = IlluminantNormalizer.adaptToD65(180, 140, 110, kelvin = 3000)
        assertTrue(warmerR < 180)
        assertTrue(warmerB > 110)

        // Under 7400K cool cast: adaptation boosts red and attenuates excess blue
        val (coolerR, _, coolerB) = IlluminantNormalizer.adaptToD65(180, 140, 160, kelvin = 7400)
        assertTrue(coolerR > 180)
        assertTrue(coolerB < 160)

        // At D65 (6504K), Bradford 3x3 adaptation is near-identity (< 2.0 ΔE00)
        val refLab = ColorSpaceConverter.rgbToLab(196, 152, 128)
        val (d65R, d65G, d65B) = IlluminantNormalizer.adaptToD65(196, 152, 128, kelvin = 6504)
        val adaptedLab = ColorSpaceConverter.rgbToLab(d65R, d65G, d65B)
        assertTrue(
            "Bradford D65 self-adaptation should preserve skin color (< 2.0 ΔE00)",
            ColorSpaceConverter.calculateDeltaE00(refLab, adaptedLab) < 2.0f
        )
    }

    // ── 12-Season Biometric & Manual Classification Invariants ──────────────

    @Test
    fun classifyBiometrics_returnsNormalizedSoftmaxAndSeparatesPhenotypes() {
        val lightWarmMetrics = buildSyntheticMetrics(
            l = 76f, a = 10f, b = 22f, melaninIndex = 18f, contrastRatio = 1.45f
        )
        val deepCoolMetrics = buildSyntheticMetrics(
            l = 32f, a = 9f, b = 8f, melaninIndex = 70f, contrastRatio = 2.85f
        )

        val springResult = SeasonClassifier.classifyBiometrics(lightWarmMetrics)
        val winterResult = SeasonClassifier.classifyBiometrics(deepCoolMetrics)

        for (result in listOf(springResult, winterResult)) {
            assertEquals(SeasonType.entries.size, result.allSeasonScores.size)
            val probSum = result.allSeasonScores.values.sum()
            assertEquals("Softmax probabilities must sum to 1.0", 1.0f, probSum, 1e-4f)
            assertTrue(result.confidence in 0.72f..0.98f)
            assertTrue(result.allSeasonScores.values.all { it in 0.0f..1.0f })
        }

        assertNotEquals(springResult.topSeason, winterResult.topSeason)
        assertTrue("Light warm phenotype must have positive warmth", springResult.warmthScore > 0f)
        assertTrue("Deep cool phenotype must have negative warmth", winterResult.warmthScore < 0f)
        assertEquals(SeasonGroup.SPRING, springResult.topSeason.group)
        assertEquals(SeasonGroup.WINTER, winterResult.topSeason.group)
    }

    @Test
    fun classifyBiometrics_coversAllFourSeasonGroupsAcrossItaSpectrum() {
        val springMetrics = buildSyntheticMetrics(
            l = 76f, a = 10f, b = 22f, melaninIndex = 18f, contrastRatio = 1.45f
        )
        val summerMetrics = buildSyntheticMetrics(
            l = 74f, a = 11f, b = 7f, melaninIndex = 20f, contrastRatio = 1.38f
        )
        val autumnMetrics = buildSyntheticMetrics(
            l = 44f, a = 12f, b = 20f, melaninIndex = 60f, contrastRatio = 2.05f
        )
        val winterMetrics = buildSyntheticMetrics(
            l = 32f, a = 16f, b = 26f, melaninIndex = 70f, contrastRatio = 2.95f
        )
        // Ensure winter represents cool high-contrast chroma (low b*, high a*, high contrast)
        val coolWinterMetrics = winterMetrics.copy(
            skinLab = LabColor(32f, 24f, 16f),
            undertoneHueAngle = 34f
        )

        val springResult = SeasonClassifier.classifyBiometrics(springMetrics)
        val summerResult = SeasonClassifier.classifyBiometrics(summerMetrics)
        val autumnResult = SeasonClassifier.classifyBiometrics(autumnMetrics)
        val winterResult = SeasonClassifier.classifyBiometrics(coolWinterMetrics)

        assertEquals(SeasonGroup.SPRING, springResult.topSeason.group)
        assertEquals(SeasonGroup.SUMMER, summerResult.topSeason.group)
        assertEquals(SeasonGroup.AUTUMN, autumnResult.topSeason.group)
        assertEquals(SeasonGroup.WINTER, winterResult.topSeason.group)
    }

    @Test
    fun classifyManual_returnsNormalizedScoresAndValidGroupTransitions() {
        val spring = SeasonClassifier.classifyManual(0.75f, 0.15f, 0.75f, 0.45f)
        val summer = SeasonClassifier.classifyManual(-0.70f, 0.20f, 0.30f, 0.35f)
        val autumn = SeasonClassifier.classifyManual(0.80f, 0.72f, 0.50f, 0.70f)
        val winter = SeasonClassifier.classifyManual(-0.85f, 0.78f, 0.90f, 0.95f)

        assertEquals(SeasonGroup.SPRING, spring.topSeason.group)
        assertEquals(SeasonGroup.SUMMER, summer.topSeason.group)
        assertEquals(SeasonGroup.AUTUMN, autumn.topSeason.group)
        assertEquals(SeasonGroup.WINTER, winter.topSeason.group)
        assertTrue(winter.warmthScore < 0f)
        assertTrue(winter.confidence in 0.72f..0.98f)
        assertTrue(abs(autumn.warmthScore) > 0f)
    }

    @Test
    fun classifyBiometrics_fusesTfliteProbabilitiesAndExposesUncertaintyFlag() {
        val neuralProbs = FloatArray(SeasonType.entries.size) { 0.01f }
        neuralProbs[SeasonType.DEEP_AUTUMN.ordinal] = 0.89f
        val metrics = buildSyntheticMetrics(
            l = 42f, a = 14f, b = 18f, melaninIndex = 58f, contrastRatio = 2.1f
        ).copy(tfliteSeasonProbs = neuralProbs)

        val result = SeasonClassifier.classifyBiometrics(metrics)
        assertEquals(SeasonType.DEEP_AUTUMN, result.topSeason)
        assertEquals(false, result.isUncertain)
    }
}
