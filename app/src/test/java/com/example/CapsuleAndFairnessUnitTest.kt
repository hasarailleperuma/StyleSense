package com.example

import com.example.domain.capsule.CapsuleOptimizerEngine
import com.example.domain.capsule.CutTag
import com.example.domain.colorimetry.ColorSpaceConverter
import com.example.domain.colorimetry.IlluminantNormalizer
import com.example.domain.model.BodySilhouette
import com.example.domain.model.GarmentGender
import com.example.domain.model.SeasonType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10

/**
 * Unit tests verifying Appendix O (Table O.1) silhouette compatibility matrix,
 * greedy submodular capsule optimization (RO7 / FR-05), and proposal equations.
 */
class CapsuleAndFairnessUnitTest {

    @Test
    fun appendixO_tableO1_matchesExactProposalLookupValues() {
        // Hourglass row
        assertEquals(1.0f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.FITTED_WAIST, BodySilhouette.HOURGLASS), 0.001f)
        assertEquals(0.8f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.A_LINE_FLARE, BodySilhouette.HOURGLASS), 0.001f)
        assertEquals(0.5f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.STRAIGHT, BodySilhouette.HOURGLASS), 0.001f)
        assertEquals(0.6f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.STRUCTURED_SHOULDER, BodySilhouette.HOURGLASS), 0.001f)
        assertEquals(1.0f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.WRAP, BodySilhouette.HOURGLASS), 0.001f)
        assertEquals(0.7f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.WIDE_LEG, BodySilhouette.HOURGLASS), 0.001f)

        // Apple row
        assertEquals(0.4f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.FITTED_WAIST, BodySilhouette.APPLE), 0.001f)
        assertEquals(1.0f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.WRAP, BodySilhouette.APPLE), 0.001f)

        // Inverted Triangle row
        assertEquals(0.3f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.STRUCTURED_SHOULDER, BodySilhouette.INVERTED_TRIANGLE), 0.001f)
        assertEquals(1.0f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.WIDE_LEG, BodySilhouette.INVERTED_TRIANGLE), 0.001f)

        // Pear row
        assertEquals(1.0f, CapsuleOptimizerEngine.getSilhouetteCompatibility(CutTag.STRUCTURED_SHOULDER, BodySilhouette.PEAR), 0.001f)
    }

    @Test
    fun capsuleOptimizer_selectsUpTo10Items_acrossSeasonsAndSilhouettes_withinBudget() {
        // Warm up JIT & lazy catalogue initialization before latency check
        CapsuleOptimizerEngine.optimizeCapsule(SeasonType.CLEAR_WINTER, BodySilhouette.HOURGLASS)

        for (season in listOf(SeasonType.LIGHT_SPRING, SeasonType.COOL_SUMMER, SeasonType.WARM_AUTUMN, SeasonType.CLEAR_WINTER)) {
            for (silhouette in BodySilhouette.entries) {
                for (gender in GarmentGender.entries) {
                    val startNs = System.nanoTime()
                    val result = CapsuleOptimizerEngine.optimizeCapsule(
                        season = season,
                        silhouette = silhouette,
                        maxItems = 10,
                        gender = gender
                    )
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0

                    assertEquals("10-piece capsule must select 10 items ($season / $silhouette / $gender)", 10, result.totalItems)
                    assertTrue("Overall synergy score (${result.overallScore}) should be > 60%", result.overallScore > 60f)
                    assertTrue("Category diversity should span >= 4 categories", result.categoryCounts.keys.size >= 4)
                    assertTrue("Marginal gains list must match totalItems", result.selectedItems.size == result.totalItems)
                    assertTrue("Solver latency (${elapsedMs}ms) exceeded 25ms allowance", elapsedMs < 25.0)
                }
            }
        }
    }

    @Test
    fun differentialErythemaIndex_matchesYamamotoDawsonEquation() {
        val gNorm = 0.55f
        val rNorm = 0.72f
        val expected = (100.0 * (log10(1.0 / gNorm) - log10(1.0 / rNorm))).toFloat()
        assertEquals(expected, ColorSpaceConverter.calculateErythemaIndex(gNorm, rNorm), 0.001f)
    }
}
