package com.example.domain.colorimetry

import android.graphics.Bitmap
import android.graphics.Color
import com.example.domain.model.LabColor
import kotlin.math.*

object IlluminantNormalizer {

    /**
     * Estimates Correlated Color Temperature (CCT in Kelvin) using McCamy's approximation
     * from estimated ambient white balance (2700K to 6500K).
     */
    fun estimateKelvin(avgR: Float, avgG: Float, avgB: Float): Int {
        val sum = max(1e-5f, avgR + avgG + avgB)
        val x = avgR / sum
        val y = avgG / sum

        // McCamy's formula: CCT = 449n^3 + 3525n^2 + 6823.3n + 5520.33
        // where n = (x - 0.3320) / (0.1858 - y)
        val denom = 0.1858 - y
        if (abs(denom) < 1e-4) return 6500

        val n = (x - 0.3320) / denom
        val cct = 449.0 * n.pow(3.0) + 3525.0 * n.pow(2.0) + 6823.3 * n + 5520.33

        return cct.roundToInt().coerceIn(2700, 7500)
    }

    /**
     * Calibrates white point using a reference white surface.
     */
    @Volatile
    var customCalibrationGains: Triple<Float, Float, Float>? = null

    fun calibrateWithWhitePaper(bitmap: Bitmap): Triple<Float, Float, Float> {
        val w = bitmap.width
        val h = bitmap.height
        val startX = (w * 0.40f).toInt()
        val startY = (h * 0.40f).toInt()
        val sampleW = (w * 0.20f).toInt().coerceAtLeast(10)
        val sampleH = (h * 0.20f).toInt().coerceAtLeast(10)

        val pixels = IntArray(sampleW * sampleH)
        bitmap.getPixels(pixels, 0, sampleW, startX, startY, sampleW, sampleH)

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (p in pixels) {
            sumR += Color.red(p)
            sumG += Color.green(p)
            sumB += Color.blue(p)
        }
        val count = max(1, pixels.size)
        val avgR = (sumR.toFloat() / count).coerceAtLeast(1f)
        val avgG = (sumG.toFloat() / count).coerceAtLeast(1f)
        val avgB = (sumB.toFloat() / count).coerceAtLeast(1f)

        // Target D65 white point (255, 255, 255)
        val gainR = (255f / avgR).coerceIn(0.5f, 2.0f)
        val gainG = (255f / avgG).coerceIn(0.5f, 2.0f)
        val gainB = (255f / avgB).coerceIn(0.5f, 2.0f)

        val gains = Triple(gainR, gainG, gainB)
        customCalibrationGains = gains
        return gains
    }

    /**
     * CIE Bradford 3x3 chromatic adaptation to Standard Illuminant D65 (6504K) in linear sRGB/XYZ space.
     * Uses Kang et al. (2002) Planckian locus chromaticity for source illuminant white point estimation
     * and soft highlight compression to prevent 255-channel clipping under warm 2700K tungsten bulbs.
     */
    fun adaptToD65(r: Int, g: Int, b: Int, kelvin: Int): Triple<Int, Int, Int> {
        val custom = customCalibrationGains
        if (custom != null) {
            val normR = (r * custom.first).roundToInt().coerceIn(0, 255)
            val normG = (g * custom.second).roundToInt().coerceIn(0, 255)
            val normB = (b * custom.third).roundToInt().coerceIn(0, 255)
            return Triple(normR, normG, normB)
        }

        val t = kelvin.coerceIn(2700, 7500).toDouble()

        // 1. Inverse sRGB companding (gamma -> linear light [0..1])
        fun srgbToLinear(v: Int): Double {
            val c = v.coerceIn(0, 255) / 255.0
            return if (c > 0.04045) ((c + 0.055) / 1.055).pow(2.4) else c / 12.92
        }

        val rLin = srgbToLinear(r)
        val gLin = srgbToLinear(g)
        val bLin = srgbToLinear(b)

        // 2. Linear sRGB -> CIE XYZ (D65 reference matrix)
        val x = rLin * 0.4124564 + gLin * 0.3575761 + bLin * 0.1804375
        val y = rLin * 0.2126729 + gLin * 0.7151522 + bLin * 0.0721750
        val z = rLin * 0.0193339 + gLin * 0.1191920 + bLin * 0.9503041

        // 3. Source Planckian white point (Kang et al., 2002)
        val (xs, ys) = planckianChromaticity(t)
        val srcX = xs / ys
        val srcY = 1.0
        val srcZ = (1.0 - xs - ys) / ys

        // Target CIE D65 2-degree standard observer white point
        val dstX = 0.95047
        val dstY = 1.00000
        val dstZ = 1.08883

        // 4. Bradford cone response transform M_B
        val srcRho = 0.8951 * srcX + 0.2664 * srcY - 0.1614 * srcZ
        val srcGam = -0.7502 * srcX + 1.7135 * srcY + 0.0367 * srcZ
        val srcBet = 0.0389 * srcX - 0.0685 * srcY + 1.0296 * srcZ

        val dstRho = 0.8951 * dstX + 0.2664 * dstY - 0.1614 * dstZ
        val dstGam = -0.7502 * dstX + 1.7135 * dstY + 0.0367 * dstZ
        val dstBet = 0.0389 * dstX - 0.0685 * dstY + 1.0296 * dstZ

        val scaleRho = dstRho / max(1e-6, srcRho)
        val scaleGam = dstGam / max(1e-6, srcGam)
        val scaleBet = dstBet / max(1e-6, srcBet)

        // Transform pixel XYZ -> Bradford cone -> scale -> inverse Bradford M_B^-1
        val pRho = (0.8951 * x + 0.2664 * y - 0.1614 * z) * scaleRho
        val pGam = (-0.7502 * x + 1.7135 * y + 0.0367 * z) * scaleGam
        val pBet = (0.0389 * x - 0.0685 * y + 1.0296 * z) * scaleBet

        val adX = 0.9869929 * pRho - 0.1470543 * pGam + 0.1599627 * pBet
        val adY = 0.4323053 * pRho + 0.5183603 * pGam + 0.0492912 * pBet
        val adZ = -0.0085287 * pRho + 0.0400428 * pGam + 0.9684867 * pBet

        // 5. Adapted CIE XYZ -> Linear sRGB with soft highlight knee to avoid hard 255 clipping
        var outR = 3.2404542 * adX - 1.5371385 * adY - 0.4985314 * adZ
        var outG = -0.9692660 * adX + 1.8760108 * adY + 0.0415560 * adZ
        var outB = 0.0556434 * adX - 0.2040259 * adY + 1.0572252 * adZ

        // Preserve chromaticity ratio when any channel exceeds 1.0 (soft shoulder compression)
        val maxCh = max(outR, max(outG, outB))
        if (maxCh > 1.0) {
            val kneeScale = (1.0 - 0.05 * exp(-(maxCh - 1.0))) / maxCh
            outR *= kneeScale
            outG *= kneeScale
            outB *= kneeScale
        }

        fun linearToSrgb(c: Double): Int {
            val clamped = c.coerceIn(0.0, 1.0)
            val gamma = if (clamped <= 0.0031308) {
                12.92 * clamped
            } else {
                1.055 * clamped.pow(1.0 / 2.4) - 0.055
            }
            return (gamma * 255.0).roundToInt().coerceIn(0, 255)
        }

        return Triple(linearToSrgb(outR), linearToSrgb(outG), linearToSrgb(outB))
    }

    /**
     * Computes CIE 1931 (x, y) chromaticity coordinates for CCT T in Kelvin:
     * - T <= 4000K: Kang et al. (2002) Planckian blackbody locus (tungsten/warm indoor)
     * - T > 4000K: CIE 1931 Daylight locus (exact identity at CIE D65 = 6504K)
     */
    internal fun planckianChromaticity(kelvin: Double): Pair<Double, Double> {
        val invT = 1000.0 / kelvin
        val invT2 = invT * invT
        val invT3 = invT2 * invT
        return if (kelvin <= 4000.0) {
            val x = -0.2661239 * invT3 - 0.2343589 * invT2 + 0.8776956 * invT + 0.179910
            val x2 = x * x
            val x3 = x2 * x
            val y = if (kelvin <= 2222.0) {
                -1.1063814 * x3 - 1.34811020 * x2 + 2.18555832 * x - 0.20219683
            } else {
                -0.9549476 * x3 - 1.37418593 * x2 + 2.09137015 * x - 0.16748867
            }
            x to y
        } else {
            val x = -4.6070 * invT3 + 2.9678 * invT2 + 0.09911 * invT + 0.244063
            val y = -3.000 * x * x + 2.870 * x - 0.275
            x to y
        }
    }

    /**
     * Fast bilateral filter + highlight suppression on a target pixel sample region.
     * Separates skin illumination highlights (specular shine) from true biophysical pigments.
     */
    fun extractDiffusePigmentRgb(
        pixels: IntArray,
        width: Int,
        height: Int
    ): Triple<Int, Int, Int> {
        if (pixels.isEmpty()) return Triple(180, 140, 120)

        var totalR = 0.0
        var totalG = 0.0
        var totalB = 0.0
        var totalWeight = 0.0

        // 1. Identify luminance thresholds to discard specular gloss/highlights (L* > 92 ≈ lum > 232)
        val lumArray = DoubleArray(pixels.size)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            lumArray[i] = 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        // Calculate median luminance
        val sortedLum = lumArray.clone().apply { sort() }
        val medianLum = sortedLum[sortedLum.size / 2]
        val specularThreshold = min(232.0, medianLum * 1.35)
        val shadowThreshold = max(20.0, medianLum * 0.45)

        // 2. Bilateral spatial-range weighting to extract true diffuse pigment
        for (i in pixels.indices) {
            val lum = lumArray[i]
            // Skip specular highlights (L* > 92) and deep occlusion shadows
            if (lum > specularThreshold || lum < shadowThreshold) continue

            val p = pixels[i]
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)

            // Weight higher for pixels near the median skin reflectance
            val diff = abs(lum - medianLum)
            val weight = exp(-(diff * diff) / (2.0 * 25.0 * 25.0))

            totalR += r * weight
            totalG += g * weight
            totalB += b * weight
            totalWeight += weight
        }

        if (totalWeight <= 1e-6) {
            // Fallback to average
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (p in pixels) {
                sumR += Color.red(p)
                sumG += Color.green(p)
                sumB += Color.blue(p)
            }
            val count = max(1, pixels.size)
            return Triple(sumR / count, sumG / count, sumB / count)
        }

        val rFinal = (totalR / totalWeight).roundToInt().coerceIn(0, 255)
        val gFinal = (totalG / totalWeight).roundToInt().coerceIn(0, 255)
        val bFinal = (totalB / totalWeight).roundToInt().coerceIn(0, 255)

        return Triple(rFinal, gFinal, bFinal)
    }
}
