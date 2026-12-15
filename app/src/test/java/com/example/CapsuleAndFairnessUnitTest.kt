package com.example

import com.example.domain.capsule.CapsuleOptimizerEngine
import com.example.domain.capsule.CutTag
import com.example.domain.colorimetry.ColorSpaceConverter
import com.example.domain.colorimetry.IlluminantNormalizer
import com.example.domain.harmony.MatsudaHarmonyEngine
import com.example.domain.model.BodySilhouette
import com.example.domain.model.ColorSwatch
import com.example.domain.model.GarmentGender
import com.example.domain.model.Occasion
import com.example.domain.model.PaletteExporter
import com.example.domain.model.SeasonType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException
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

    @Test
    fun capsuleOptimizer_exhaustiveTwelveSeasonByFiveSilhouetteAndGenderMatrix() {
        // Validate baseline catalogue count (60 unisex + 10 women's dresses + 25 men's tailoring = 95)
        assertEquals(95, CapsuleOptimizerEngine.baselineCatalogue.size)

        for (season in SeasonType.entries) {
            for (silhouette in BodySilhouette.entries) {
                for (gender in GarmentGender.entries) {
                    val result = CapsuleOptimizerEngine.optimizeCapsule(
                        season = season,
                        silhouette = silhouette,
                        maxItems = 10,
                        gender = gender
                    )
                    assertEquals("Expected 10 capsule pieces for $season / $silhouette / $gender", 10, result.totalItems)
                    assertTrue(result.overallScore in 50f..100f)

                    if (gender == GarmentGender.MEN) {
                        assertTrue(
                            "Men capsule must never contain WOMEN-only pieces",
                            result.selectedItems.none { it.item.gender == GarmentGender.WOMEN }
                        )
                    } else if (gender == GarmentGender.WOMEN) {
                        assertTrue(
                            "Women capsule must never contain MEN-only pieces",
                            result.selectedItems.none { it.item.gender == GarmentGender.MEN }
                        )
                    }
                }
            }
        }
    }

    @Test
    fun matsudaHarmonyEngine_scoresAllSeasonsAndSupportsPairMatching() {
        for (season in SeasonType.entries) {
            val primaryPair = season.palette.primaryColors.take(2)
            val avoidPair = season.palette.colorsToAvoid.take(2)

            val aligned = MatsudaHarmonyEngine.evaluateOutfit(
                garmentColors = primaryPair,
                userSeason = season,
                occasion = Occasion.CASUAL_WEEKEND,
                silhouette = BodySilhouette.HOURGLASS
            )
            val mismatched = MatsudaHarmonyEngine.evaluateOutfit(
                garmentColors = avoidPair,
                userSeason = season,
                occasion = Occasion.CASUAL_WEEKEND,
                silhouette = BodySilhouette.HOURGLASS
            )

            assertTrue(aligned.overallScore in 25..100)
            assertTrue(mismatched.overallScore in 25..100)
            assertTrue(
                "Palette-aligned garments (${aligned.overallScore}) should match or outscore colors-to-avoid (${mismatched.overallScore}) for $season",
                aligned.overallScore >= mismatched.overallScore
            )
        }
    }

    @Test
    fun paletteExporter_buildsAnonymousJsonAndEncryptsRoundTripWithAes256Gcm() {
        val json = PaletteExporter.buildAnonymousPaletteJson(
            season = SeasonType.WARM_AUTUMN,
            silhouette = BodySilhouette.PEAR
        )
        assertTrue(json.contains("WARM_AUTUMN"))
        assertTrue(json.contains("UK_GDPR_ART9_ANONYMOUS_PALETTE_ONLY"))
        assertTrue(json.contains("PEAR"))
        assertFalse("Exported palette must never embed bitmap or image fields", json.contains("bitmap", ignoreCase = true))

        val passphrase = "stylesense-export-key".toCharArray()
        val encrypted = PaletteExporter.encryptPaletteJson(json, passphrase)
        assertFalse(encrypted.contains("WARM_AUTUMN"))

        val decrypted = PaletteExporter.decryptPalettePayload(encrypted, "stylesense-export-key".toCharArray())
        assertEquals(json, decrypted)

        var rejectedWrongKey = false
        try {
            PaletteExporter.decryptPalettePayload(encrypted, "wrong-passphrase".toCharArray())
        } catch (_: AEADBadTagException) {
            rejectedWrongKey = true
        }
        assertTrue("GCM authentication tag must reject wrong passphrases", rejectedWrongKey)
    }
}
