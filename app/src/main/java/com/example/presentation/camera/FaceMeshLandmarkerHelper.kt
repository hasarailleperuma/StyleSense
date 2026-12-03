package com.example.presentation.camera

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.example.domain.model.FacialMeshTelemetry
import com.example.domain.model.NormBox
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * MediaPipe 468-Point Facial Landmark Tracker (Proposal Sec 2.4.1, 3.4.2).
 *
 * Isolates malar cheeks, infraorbital periorbital under-eye strips (avoiding sclera/lashes),
 * forehead, and face oval strictly in volatile memory, while validating single-face presence
 * and head tilt (< 15 deg).
 */
@Singleton
class FaceMeshLandmarkerHelper @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "FaceMeshHelper"
        private const val MODEL_ASSET = "face_landmarker.task"
        const val MAX_TILT_DEGREES = 15f

        // Canonical MediaPipe 468 landmark indices
        private val LEFT_CHEEK_IDX = intArrayOf(116, 117, 118, 123, 147, 187, 205, 206, 207, 50)
        private val RIGHT_CHEEK_IDX = intArrayOf(345, 346, 347, 352, 376, 411, 425, 426, 427, 280)
        // Infraorbital under-eye rim (lower cheek crest beneath orbital hollow, excluding eye sclera)
        private val INFRAORBITAL_IDX = intArrayOf(
            111, 117, 118, 119, 120, 121, 128, 228, 229, 230, 231, 232, 233,
            340, 346, 347, 348, 349, 350, 357, 448, 449, 450, 451, 452, 453
        )
        private val FOREHEAD_IDX = intArrayOf(10, 67, 69, 104, 108, 109, 151, 297, 299, 333, 337, 338)
    }

    @Volatile
    private var landmarker: FaceLandmarker? = null

    @Volatile
    private var initializationFailed = false

    private fun ensureInitialized(): FaceLandmarker? {
        if (initializationFailed) return null
        landmarker?.let { return it }

        return synchronized(this) {
            if (initializationFailed) return null
            landmarker?.let { return it }
            try {
                val baseOptions = BaseOptions.builder()
                    .setModelAssetPath(MODEL_ASSET)
                    .build()
                val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                    .setBaseOptions(baseOptions)
                    .setRunningMode(RunningMode.IMAGE)
                    .setNumFaces(2)
                    .setMinFaceDetectionConfidence(0.45f)
                    .setMinFacePresenceConfidence(0.45f)
                    .setOutputFacialTransformationMatrixes(true)
                    .build()
                FaceLandmarker.createFromOptions(context, options).also {
                    landmarker = it
                    Log.i(TAG, "MediaPipe 468-point FaceLandmarker initialized from $MODEL_ASSET")
                }
            } catch (t: Throwable) {
                // Expected in headless Robolectric/JVM environments without native JNI libraries
                initializationFailed = true
                Log.w(TAG, "MediaPipe FaceLandmarker unavailable (${t.javaClass.simpleName}): using biometric fallback")
                null
            }
        }
    }

    /**
     * Detects facial landmarks on an immutable volatile RGB bitmap without touching storage.
     * Returns null cleanly if no face is detected or native runtime is unavailable.
     */
    fun detectLandmarks(bitmap: Bitmap): FacialMeshTelemetry? {
        val detector = ensureInitialized() ?: return null
        return try {
            val mpImage = BitmapImageBuilder(bitmap).build()
            val result = detector.detect(mpImage)
            val faces = result.faceLandmarks()
            if (faces.isEmpty()) return null

            val faceCount = faces.size
            val landmarks = faces[0]
            if (landmarks.size < 468) return null

            val leftCheekBox = boundsOf(landmarks, LEFT_CHEEK_IDX, pad = 0.015f)
            val rightCheekBox = boundsOf(landmarks, RIGHT_CHEEK_IDX, pad = 0.015f)
            val underEyeBox = boundsOf(landmarks, INFRAORBITAL_IDX, pad = 0.008f)
            val foreheadBox = boundsOf(landmarks, FOREHEAD_IDX, pad = 0.015f)

            var minX = 1f; var maxX = 0f; var minY = 1f; var maxY = 0f
            val meshSubset = ArrayList<Pair<Float, Float>>(120)
            for (i in landmarks.indices) {
                val lm = landmarks[i]
                val lx = lm.x().coerceIn(0f, 1f)
                val ly = lm.y().coerceIn(0f, 1f)
                if (lx < minX) minX = lx
                if (lx > maxX) maxX = lx
                if (ly < minY) minY = ly
                if (ly > maxY) maxY = ly
                if (i % 4 == 0) {
                    meshSubset.add(lx to ly)
                }
            }

            // Compute head tilt / yaw angle (< 15 deg per Proposal Sec 3.4.2)
            val tiltDeg = computeHeadTiltDegrees(result.facialTransformationMatrixes().orElse(null)?.firstOrNull(), landmarks)
            val poseValid = tiltDeg <= MAX_TILT_DEGREES && faceCount == 1

            FacialMeshTelemetry(
                landmarkPoints = meshSubset,
                faceOvalBox = NormBox(minX, minY, maxX, maxY),
                leftCheekBox = leftCheekBox,
                rightCheekBox = rightCheekBox,
                underEyeBox = underEyeBox,
                foreheadBox = foreheadBox,
                faceCount = faceCount,
                headTiltDegrees = tiltDeg,
                isPoseValid = poseValid,
                usedMediaPipe = true
            )
        } catch (t: Throwable) {
            Log.w(TAG, "FaceLandmarker inference skipped: ${String.format(Locale.US, "%s", t.message)}")
            null
        }
    }

    private fun boundsOf(
        landmarks: List<NormalizedLandmark>,
        indices: IntArray,
        pad: Float
    ): NormBox {
        var minX = 1f; var maxX = 0f; var minY = 1f; var maxY = 0f
        for (idx in indices) {
            val lm = landmarks[idx]
            val x = lm.x().coerceIn(0f, 1f)
            val y = lm.y().coerceIn(0f, 1f)
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        return NormBox(
            left = (minX - pad).coerceIn(0f, 0.96f),
            top = (minY - pad).coerceIn(0f, 0.96f),
            right = (maxX + pad).coerceIn(0.04f, 1f),
            bottom = (maxY + pad).coerceIn(0.04f, 1f)
        )
    }

    private fun computeHeadTiltDegrees(matrix: FloatArray?, landmarks: List<NormalizedLandmark>): Float {
        // Check roll from outer eye corners (landmarks 33 and 263)
        val eyeL = landmarks[33]
        val eyeR = landmarks[263]
        val rollDeg = abs(atan2((eyeR.y() - eyeL.y()).toDouble(), (eyeR.x() - eyeL.x()).toDouble()) * 180.0 / Math.PI).toFloat()

        if (matrix != null && matrix.size >= 11) {
            // Column-major 4x4 matrix: forward vector z-axis / rotation yaw estimate
            val sy = sqrt((matrix[0] * matrix[0] + matrix[1] * matrix[1]).toDouble()).coerceAtLeast(1e-5)
            val pitchDeg = abs(atan2(-matrix[2].toDouble(), sy) * 180.0 / Math.PI).toFloat()
            val yawDeg = abs(atan2(matrix[1].toDouble(), matrix[0].toDouble()) * 180.0 / Math.PI).toFloat()
            return maxOf(rollDeg, minOf(pitchDeg, 45f), minOf(yawDeg, 45f))
        }
        return rollDeg
    }

    fun close() {
        try {
            landmarker?.close()
            landmarker = null
        } catch (_: Throwable) {
        }
    }
}
