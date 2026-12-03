package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.domain.colorimetry.BiometricProcessor
import com.example.domain.colorimetry.IlluminantNormalizer
import com.example.presentation.camera.AmbientLuxSensor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/**
 * Robolectric telemetry tests validating on-device volatile bitmap biometric extraction,
 * specular highlight filtering, and ambient illuminance sensor threshold defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BiometricTelemetryRobolectricTest {

    private val allocatedBitmaps = mutableListOf<Bitmap>()

    @Before
    fun resetWhiteBalance() {
        IlluminantNormalizer.customCalibrationGains = null
    }

    @After
    fun recycleVolatileBitmaps() {
        IlluminantNormalizer.customCalibrationGains = null
        allocatedBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        allocatedBitmaps.clear()
    }

    private fun createSyntheticPortraitBitmap(skinColor: Int, bgColor: Int = Color.rgb(215, 218, 222)): Bitmap {
        val width = 240
        val height = 320
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        allocatedBitmaps.add(bitmap)

        // Populate pixel array directly so tests are deterministic regardless of native Canvas shadows
        val pixels = IntArray(width * height) { bgColor }
        val eyeColor = Color.rgb(42, 34, 30)
        val xStart = (width * 0.28f).toInt()
        val xEnd = (width * 0.72f).toInt()
        val yStart = (height * 0.20f).toInt()
        val yEnd = (height * 0.76f).toInt()
        val eyeXStart = (width * 0.45f).toInt()
        val eyeXEnd = (width * 0.55f).toInt()
        val eyeYStart = (height * 0.40f).toInt()
        val eyeYEnd = (height * 0.45f).toInt()

        for (y in yStart until yEnd) {
            val rowOffset = y * width
            for (x in xStart until xEnd) {
                val inEyeZone = y in eyeYStart until eyeYEnd && x in eyeXStart until eyeXEnd
                pixels[rowOffset + x] = if (inEyeZone) eyeColor else skinColor
            }
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    @Test
    fun extractFromVolatileBitmap_discriminatesSkinDepthsAcrossMonkSpectrum() {
        val processor = BiometricProcessor()

        val fairBitmap = createSyntheticPortraitBitmap(Color.rgb(232, 195, 172))
        val mediumBitmap = createSyntheticPortraitBitmap(Color.rgb(190, 146, 114))
        val deepBitmap = createSyntheticPortraitBitmap(Color.rgb(110, 76, 58))

        val fairMetrics = processor.processVolatileBitmap(fairBitmap)
        val mediumMetrics = processor.processVolatileBitmap(mediumBitmap)
        val deepMetrics = processor.processVolatileBitmap(deepBitmap)

        // Validate 512-D spectral-spatial tensor integrity
        for (metrics in listOf(fairMetrics, mediumMetrics, deepMetrics)) {
            assertEquals(512, metrics.featureTensor512.size)
            assertTrue(metrics.featureTensor512.all { it.isFinite() })
            assertTrue("Symmetric synthetic portrait should yield minimal cheek ΔE00", metrics.deltaE00 < 2.0f)
            assertTrue(metrics.contrastRatio >= 1.0f)
        }

        // Physical melanin & ITA monotonicity from fair to deep skin
        assertTrue(
            "ITA° must decrease from fair (${fairMetrics.itaDegrees}) to medium (${mediumMetrics.itaDegrees})",
            fairMetrics.itaDegrees > mediumMetrics.itaDegrees
        )
        assertTrue(
            "ITA° must decrease from medium (${mediumMetrics.itaDegrees}) to deep (${deepMetrics.itaDegrees})",
            mediumMetrics.itaDegrees > deepMetrics.itaDegrees
        )
        assertTrue(
            "Melanin Index must increase from fair (${fairMetrics.melaninIndex}) to deep (${deepMetrics.melaninIndex})",
            fairMetrics.melaninIndex < mediumMetrics.melaninIndex &&
                mediumMetrics.melaninIndex < deepMetrics.melaninIndex
        )
    }

    @Test
    fun extractDiffusePigmentRgb_rejectsSpecularGlareAndDeepShadows() {
        assertEquals(
            Triple(180, 140, 120),
            IlluminantNormalizer.extractDiffusePigmentRgb(IntArray(0), 0, 0)
        )

        val skinPixel = Color.rgb(192, 142, 112)
        val specularGlare = Color.rgb(255, 255, 255)
        val deepShadow = Color.rgb(6, 6, 6)

        // 80 median skin pixels + 10 specular pixels + 10 shadow pixels
        val patch = IntArray(100) { idx ->
            when {
                idx < 10 -> specularGlare
                idx < 20 -> deepShadow
                else -> skinPixel
            }
        }

        val (r, g, b) = IlluminantNormalizer.extractDiffusePigmentRgb(patch, 10, 10)
        assertTrue("Extracted red ($r) must track true diffuse pigment (~192)", abs(r - 192) <= 3)
        assertTrue("Extracted green ($g) must track true diffuse pigment (~142)", abs(g - 142) <= 3)
        assertTrue("Extracted blue ($b) must track true diffuse pigment (~112)", abs(b - 112) <= 3)

        // Verify weighted average divides by totalWeight rather than raw pixel count on non-uniform patches
        val variedPatch = IntArray(40) { idx ->
            if (idx < 20) Color.rgb(200, 150, 120) else Color.rgb(175, 130, 102)
        }
        val (vr, vg, vb) = IlluminantNormalizer.extractDiffusePigmentRgb(variedPatch, 10, 4)
        assertTrue("Weighted red ($vr) must stay within [175, 200]", vr in 175..200)
        assertTrue("Weighted green ($vg) must stay within [130, 150]", vg in 130..150)
        assertTrue("Weighted blue ($vb) must stay within [102, 120]", vb in 102..120)
    }

    @Test
    fun ambientLuxSensor_exposesRequiredThresholdAndSafeLifecycle() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val luxSensor = AmbientLuxSensor(context)

        assertEquals(150f, AmbientLuxSensor.MINIMUM_REQUIRED_LUX, 0.01f)
        assertEquals(450f, luxSensor.currentLux.value, 0.01f)
        assertTrue(luxSensor.isLuxAdequate.value)

        // Verify startListening / stopListening handle Robolectric sensor services safely
        luxSensor.startListening()
        luxSensor.stopListening()
        assertTrue(luxSensor.isLuxAdequate.value)
    }

    @Test
    fun bundledAssets_faceLandmarkerAndInt8Tflite_existWithinSizeBudget() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val faceMeshBytes = context.assets.open("face_landmarker.task").use { it.readBytes().size }
        val tfliteBytes = context.assets.open("stylesense_season_int8.tflite").use { it.readBytes().size }

        assertTrue("face_landmarker.task must be > 1 MB", faceMeshBytes > 1_000_000)
        assertTrue("stylesense_season_int8.tflite must be non-empty", tfliteBytes > 100_000)
        assertTrue("INT8 TFLite model must fit <= 4.2 MB budget", tfliteBytes <= 4.2 * 1024 * 1024)
    }
}
