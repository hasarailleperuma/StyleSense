package com.example.domain.colorimetry

import android.graphics.Bitmap
import android.graphics.Color
import com.example.domain.model.BiometricMetrics
import com.example.domain.model.FacialMeshTelemetry
import com.example.domain.model.LabColor
import com.example.domain.model.NormBox
import com.example.presentation.camera.FaceMeshLandmarkerHelper
import com.example.presentation.ml.TfliteSeasonClassifier
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.*

@Singleton
class BiometricProcessor @Inject constructor(
    private val faceMeshHelper: FaceMeshLandmarkerHelper? = null,
    private val tfliteClassifier: TfliteSeasonClassifier? = null
) {

    // Zero-arg constructor for non-DI unit tests
    constructor() : this(null, null)

    fun processVolatileBitmap(bitmap: Bitmap): BiometricMetrics {
        return extractFromVolatileBitmap(bitmap, faceMeshHelper, tfliteClassifier)
    }

    companion object {

        /**
         * Extracts skin colorimetry metrics from an input bitmap in volatile RAM.
         */
        fun processVolatileBitmap(bitmap: Bitmap): BiometricMetrics =
            extractFromVolatileBitmap(bitmap, null, null)

        fun extractFromVolatileBitmap(
            bitmap: Bitmap,
            faceMeshHelper: FaceMeshLandmarkerHelper? = null,
            tfliteClassifier: TfliteSeasonClassifier? = null
        ): BiometricMetrics {
            val width = bitmap.width
            val height = bitmap.height

            // 1. Attempt MediaPipe 468-point facial landmark segmentation (Proposal Sec 2.4.1 / 3.4.2)
            val meshTelemetry: FacialMeshTelemetry? = faceMeshHelper?.detectLandmarks(bitmap)

            // 2. Estimate ambient illuminant from background pixels outside face oval (Proposal Sec 2.4.4)
            val ambientKelvin = estimateAmbientLighting(bitmap, width, height, meshTelemetry?.faceOvalBox)

            // 3. Determine cheek, infraorbital under-eye, and forehead ROI boxes
            val leftCheekBox: NormBox
            val rightCheekBox: NormBox
            val underEyeBox: NormBox
            val foreheadBox: NormBox
            val chinBox: NormBox

            if (meshTelemetry != null && meshTelemetry.usedMediaPipe) {
                leftCheekBox = meshTelemetry.leftCheekBox
                rightCheekBox = meshTelemetry.rightCheekBox
                underEyeBox = meshTelemetry.underEyeBox
                foreheadBox = meshTelemetry.foreheadBox
                val oval = meshTelemetry.faceOvalBox
                chinBox = NormBox(
                    left = (oval.left + oval.width * 0.35f).coerceIn(0f, 0.9f),
                    top = (oval.bottom - oval.height * 0.18f).coerceIn(0f, 0.9f),
                    right = (oval.right - oval.width * 0.35f).coerceIn(0.1f, 1f),
                    bottom = oval.bottom.coerceIn(0.1f, 1f)
                )
            } else {
                // Fallback skin-locus centroid localization (used in JVM/Robolectric tests or no-mesh frames)
                var skinSumX = 0L
                var skinSumY = 0L
                var skinCount = 0
                val stepX = max(1, width / 30)
                val stepY = max(1, height / 30)
                val minY = (height * 0.12f).toInt()
                val maxY = (height * 0.80f).toInt()

                for (x in 0 until width step stepX) {
                    for (y in minY until maxY step stepY) {
                        val p = bitmap.getPixel(x, y)
                        val r = Color.red(p)
                        val g = Color.green(p)
                        val b = Color.blue(p)
                        if (r > 35 && g > 25 && b > 15 && r > b && (r >= g || abs(r - g) < 25)) {
                            skinSumX += x
                            skinSumY += y
                            skinCount++
                        }
                    }
                }

                val cx = if (skinCount > 10) (skinSumX.toFloat() / (skinCount * width)).coerceIn(0.35f, 0.65f) else 0.50f
                val cy = if (skinCount > 10) (skinSumY.toFloat() / (skinCount * height)).coerceIn(0.35f, 0.65f) else 0.48f

                leftCheekBox = NormBox(cx - 0.11f, cy + 0.03f, cx - 0.02f, cy + 0.11f)
                rightCheekBox = NormBox(cx + 0.02f, cy + 0.03f, cx + 0.11f, cy + 0.11f)
                underEyeBox = NormBox(cx - 0.08f, cy - 0.03f, cx + 0.08f, cy + 0.03f)
                foreheadBox = NormBox(cx - 0.06f, cy - 0.12f, cx + 0.06f, cy - 0.05f)
                chinBox = NormBox(cx - 0.05f, cy + 0.18f, cx + 0.05f, cy + 0.25f)
            }

            val leftCheekPixels = extractRoiPixels(bitmap, leftCheekBox.left, leftCheekBox.top, leftCheekBox.width, leftCheekBox.height)
            val rightCheekPixels = extractRoiPixels(bitmap, rightCheekBox.left, rightCheekBox.top, rightCheekBox.width, rightCheekBox.height)
            val underEyePixels = extractRoiPixels(bitmap, underEyeBox.left, underEyeBox.top, underEyeBox.width, underEyeBox.height)
            val foreheadPixels = extractRoiPixels(bitmap, foreheadBox.left, foreheadBox.top, foreheadBox.width, foreheadBox.height)
            val chinPixels = extractRoiPixels(bitmap, chinBox.left, chinBox.top, chinBox.width, chinBox.height)

            // 4. Bilateral filter & L* > 92 specular highlight suppression on ROIs
            val leftCheekRgb = IlluminantNormalizer.extractDiffusePigmentRgb(
                leftCheekPixels, (width * leftCheekBox.width).toInt(), (height * leftCheekBox.height).toInt()
            )
            val rightCheekRgb = IlluminantNormalizer.extractDiffusePigmentRgb(
                rightCheekPixels, (width * rightCheekBox.width).toInt(), (height * rightCheekBox.height).toInt()
            )
            val underEyeRgb = IlluminantNormalizer.extractDiffusePigmentRgb(
                underEyePixels, (width * underEyeBox.width).toInt(), (height * underEyeBox.height).toInt()
            )
            val foreheadRgb = IlluminantNormalizer.extractDiffusePigmentRgb(
                foreheadPixels, (width * foreheadBox.width).toInt(), (height * foreheadBox.height).toInt()
            )

            // UK GDPR Art. 9: Zero-fill volatile ROI pixel arrays immediately after pigment extraction
            leftCheekPixels.fill(0)
            rightCheekPixels.fill(0)
            underEyePixels.fill(0)
            foreheadPixels.fill(0)
            chinPixels.fill(0)

            // 5. Adapt to standard CIE D65
            val (lR, lG, lB) = IlluminantNormalizer.adaptToD65(leftCheekRgb.first, leftCheekRgb.second, leftCheekRgb.third, ambientKelvin)
            val (rR, rG, rB) = IlluminantNormalizer.adaptToD65(rightCheekRgb.first, rightCheekRgb.second, rightCheekRgb.third, ambientKelvin)
            val (uR, uG, uB) = IlluminantNormalizer.adaptToD65(underEyeRgb.first, underEyeRgb.second, underEyeRgb.third, ambientKelvin)
            val (fR, fG, fB) = IlluminantNormalizer.adaptToD65(foreheadRgb.first, foreheadRgb.second, foreheadRgb.third, ambientKelvin)

            // 6. Convert to CIE L*a*b*
            val leftCheekLab = ColorSpaceConverter.rgbToLab(lR, lG, lB)
            val rightCheekLab = ColorSpaceConverter.rgbToLab(rR, rG, rB)
            val underEyeLab = ColorSpaceConverter.rgbToLab(uR, uG, uB)
            val foreheadLab = ColorSpaceConverter.rgbToLab(fR, fG, fB)

            // Composite representative skin Lab (weighted average across cheeks & forehead)
            val skinL = (leftCheekLab.l * 0.35f + rightCheekLab.l * 0.35f + foreheadLab.l * 0.30f)
            val skinA = (leftCheekLab.a * 0.35f + rightCheekLab.a * 0.35f + foreheadLab.a * 0.30f)
            val skinB = (leftCheekLab.b * 0.35f + rightCheekLab.b * 0.35f + foreheadLab.b * 0.30f)
            val skinLab = LabColor(skinL, skinA, skinB)

            // 7. Compute Biomarkers
            val ita = ColorSpaceConverter.calculateITA(skinLab.l, skinLab.b)
            val itaClass = ColorSpaceConverter.classifyITA(ita)

            val malarL = (leftCheekLab.l + rightCheekLab.l) * 0.5f
            val malarB = (leftCheekLab.b + rightCheekLab.b) * 0.5f
            val malarIta = ColorSpaceConverter.calculateITA(malarL, malarB)
            val underEyeIta = ColorSpaceConverter.calculateITA(underEyeLab.l, underEyeLab.b)
            val foreheadIta = ColorSpaceConverter.calculateITA(foreheadLab.l, foreheadLab.b)
            val deltaPeriorbitalIta = abs(malarIta - underEyeIta)

            // Melanin Index (MI): MI = 100 * log10(1 / R_red)
            val malarRNorm = ((lR + rR) / (2f * 255f)).coerceIn(0.01f, 1.0f)
            val underEyeRNorm = (uR / 255f).coerceIn(0.01f, 1.0f)
            val meanRNorm = ((lR + rR + fR) / (3f * 255f)).coerceIn(0.01f, 1.0f)
            val melaninIndex = ColorSpaceConverter.calculateMelaninIndex(meanRNorm)
            val cheekMelaninIndex = ColorSpaceConverter.calculateMelaninIndex(malarRNorm)
            val underEyeMelaninIndex = ColorSpaceConverter.calculateMelaninIndex(underEyeRNorm)

            // Erythema Index (EI): EI = 100 * [log10(1 / R_green) - log10(1 / R_red)] (Proposal Sec 2.4.3)
            val malarGNorm = ((lG + rG) / (2f * 255f)).coerceIn(0.01f, 1.0f)
            val underEyeGNorm = (uG / 255f).coerceIn(0.01f, 1.0f)
            val meanGNorm = ((lG + rG + uG) / (3f * 255f)).coerceIn(0.01f, 1.0f)
            val meanErythemaRNorm = ((lR + rR + uR) / (3f * 255f)).coerceIn(0.01f, 1.0f)
            val erythemaIndex = ColorSpaceConverter.calculateErythemaIndex(meanGNorm, meanErythemaRNorm)
            val cheekErythemaIndex = ColorSpaceConverter.calculateErythemaIndex(malarGNorm, malarRNorm)
            val underEyeErythemaIndex = ColorSpaceConverter.calculateErythemaIndex(underEyeGNorm, underEyeRNorm)
            val deltaPeriorbitalErythema = cheekErythemaIndex - underEyeErythemaIndex

            // Undertone Hue Angle h_ab = atan2(b*, a*)
            val undertoneAngle = ColorSpaceConverter.calculateHueAngle(skinLab.a, skinLab.b)
            val undertoneDescription = when {
                undertoneAngle > 68f -> "Warm Golden"
                undertoneAngle > 58f -> "Warm Peachy"
                undertoneAngle > 48f -> "Neutral"
                undertoneAngle > 38f -> "Cool Rosy"
                else -> "Cool Olive / Blue-Pink"
            }

            // Color difference Delta E00 between cheek symmetry
            val deltaE00 = ColorSpaceConverter.calculateDeltaE00(leftCheekLab, rightCheekLab)

            // Contrast ratio calculation (contrast between skin and eye/hair zone)
            val eyeZonePixels = extractRoiPixels(bitmap, 0.45f, 0.40f, 0.10f, 0.05f)
            var minLum = 255.0
            for (p in eyeZonePixels) {
                val lum = 0.2126 * Color.red(p) + 0.7152 * Color.green(p) + 0.0722 * Color.blue(p)
                if (lum < minLum) minLum = lum
            }
            eyeZonePixels.fill(0)
            val skinLum = 0.2126 * ((lR + rR) / 2.0) + 0.7152 * ((lG + rG) / 2.0) + 0.0722 * ((lB + rB) / 2.0)
            val contrastRatio = (max(skinLum, minLum) / max(1.0, min(skinLum, minLum))).toFloat()

            // 8. Build 12-D Photometric Vector (Proposal Sec 3.4.5) & run INT8 TFLite inference if loaded
            val cheekLabMean = LabColor(
                (leftCheekLab.l + rightCheekLab.l) * 0.5f,
                (leftCheekLab.a + rightCheekLab.a) * 0.5f,
                (leftCheekLab.b + rightCheekLab.b) * 0.5f
            )
            val vec12 = floatArrayOf(
                (cheekLabMean.l / 100f).coerceIn(0f, 1f),
                ((cheekLabMean.a + 128f) / 256f).coerceIn(0f, 1f),
                ((cheekLabMean.b + 128f) / 256f).coerceIn(0f, 1f),
                (underEyeLab.l / 100f).coerceIn(0f, 1f),
                ((underEyeLab.a + 128f) / 256f).coerceIn(0f, 1f),
                ((underEyeLab.b + 128f) / 256f).coerceIn(0f, 1f),
                (foreheadLab.l / 100f).coerceIn(0f, 1f),
                ((foreheadLab.b + 128f) / 256f).coerceIn(0f, 1f),
                ((malarIta + 90f) / 180f).coerceIn(0f, 1f),
                ((foreheadIta + 90f) / 180f).coerceIn(0f, 1f),
                (underEyeMelaninIndex / 100f).coerceIn(0f, 1f),
                (underEyeErythemaIndex / 100f).coerceIn(0f, 1f)
            )
            val tfliteOut = tfliteClassifier?.predict(bitmap, vec12)

            // 9. Generate 512-dimensional numerical feature tensor
            val tensor = generate512FeatureTensor(
                skinLab, leftCheekLab, rightCheekLab, underEyeLab, foreheadLab,
                ita, melaninIndex, erythemaIndex, undertoneAngle, ambientKelvin, contrastRatio
            )

            return BiometricMetrics(
                itaDegrees = ita,
                melaninIndex = melaninIndex,
                erythemaIndex = erythemaIndex,
                ambientKelvin = ambientKelvin,
                deltaE00 = deltaE00,
                skinLab = skinLab,
                cheekLeftLab = leftCheekLab,
                cheekRightLab = rightCheekLab,
                underEyeLab = underEyeLab,
                undertoneHueAngle = undertoneAngle,
                featureTensor512 = tensor,
                itaClassification = itaClass,
                undertoneDescription = undertoneDescription,
                contrastRatio = contrastRatio,
                foreheadLab = foreheadLab,
                cheekMelaninIndex = cheekMelaninIndex,
                underEyeMelaninIndex = underEyeMelaninIndex,
                cheekErythemaIndex = cheekErythemaIndex,
                underEyeErythemaIndex = underEyeErythemaIndex,
                deltaPeriorbitalIta = deltaPeriorbitalIta,
                deltaPeriorbitalErythema = deltaPeriorbitalErythema,
                meshTelemetry = meshTelemetry,
                tfliteSeasonProbs = tfliteOut?.probabilities,
                inferenceLatencyMs = tfliteOut?.inferenceLatencyMs ?: 0f,
                classifierBackend = if (tfliteOut != null) "TFLite INT8 (MobileNetV3 + 12D MLP)" else "Biophysical Centroid"
            )
        }

        private fun extractRoiPixels(
            bitmap: Bitmap,
            normX: Float,
            normY: Float,
            normW: Float,
            normH: Float
        ): IntArray {
            val startX = (normX * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
            val startY = (normY * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
            val w = (normW * bitmap.width).toInt().coerceIn(1, bitmap.width - startX)
            val h = (normH * bitmap.height).toInt().coerceIn(1, bitmap.height - startY)

            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, startX, startY, w, h)
            return pixels
        }

        private fun estimateAmbientLighting(
            bitmap: Bitmap,
            width: Int,
            height: Int,
            faceOvalBox: NormBox?
        ): Int {
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var count = 0

            val sampleStepX = max(1, width / 20)
            val sampleStepY = max(1, height / 20)
            for (x in 0 until width step sampleStepX) {
                for (y in 0 until height step sampleStepY) {
                    val nx = x.toFloat() / width
                    val ny = y.toFloat() / height
                    val inFace = if (faceOvalBox != null) {
                        nx in faceOvalBox.left..faceOvalBox.right && ny in faceOvalBox.top..faceOvalBox.bottom
                    } else {
                        ny >= 0.14f
                    }
                    if (inFace) continue

                    val p = bitmap.getPixel(x, y)
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    if (lum in 30f..240f) {
                        sumR += r
                        sumG += g
                        sumB += b
                        count++
                    }
                }
            }

            if (count < 8) return 5500
            val avgR = sumR.toFloat() / count
            val avgG = sumG.toFloat() / count
            val avgB = sumB.toFloat() / count

            return IlluminantNormalizer.estimateKelvin(avgR, avgG, avgB)
        }

        private fun generate512FeatureTensor(
            skinLab: LabColor,
            leftLab: LabColor,
            rightLab: LabColor,
            eyeLab: LabColor,
            foreheadLab: LabColor,
            ita: Float,
            mi: Float,
            ei: Float,
            undertone: Float,
            kelvin: Int,
            contrast: Float
        ): FloatArray {
            val tensor = FloatArray(512)

            tensor[0] = skinLab.l / 100f
            tensor[1] = (skinLab.a + 128f) / 256f
            tensor[2] = (skinLab.b + 128f) / 256f
            tensor[3] = leftLab.l / 100f
            tensor[4] = (leftLab.a + 128f) / 256f
            tensor[5] = (leftLab.b + 128f) / 256f
            tensor[6] = rightLab.l / 100f
            tensor[7] = (rightLab.a + 128f) / 256f
            tensor[8] = (rightLab.b + 128f) / 256f
            tensor[9] = eyeLab.l / 100f
            tensor[10] = (eyeLab.a + 128f) / 256f
            tensor[11] = (eyeLab.b + 128f) / 256f
            tensor[12] = foreheadLab.l / 100f
            tensor[13] = (foreheadLab.a + 128f) / 256f
            tensor[14] = (foreheadLab.b + 128f) / 256f
            tensor[15] = (ita + 90f) / 180f
            tensor[16] = mi / 100f
            tensor[17] = ei / 100f
            tensor[18] = undertone / 360f
            tensor[19] = (kelvin - 2700f) / 4800f
            tensor[20] = (contrast - 1f) / 5f

            for (i in 21..127) {
                val phase = (i - 20) * 0.15f
                tensor[i] = ((sin(phase * tensor[0] * PI) + cos(phase * tensor[2] * PI)) * 0.5f + 0.5f).toFloat()
            }

            for (i in 128 until 512) {
                val freq = (i - 128) * 0.04f
                val baseVal = tensor[i % 20]
                tensor[i] = (sin(freq * baseVal) * 0.5f + 0.5f).toFloat()
            }

            return tensor
        }
    }
}
