package com.example.presentation.ml

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.util.Log
import com.example.domain.model.SeasonType
import dagger.hilt.android.qualifiers.ApplicationContext
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import javax.inject.Inject
import javax.inject.Singleton

data class TfliteSeasonOutput(
    val probabilities: FloatArray,
    val inferenceLatencyMs: Float
)

/**
 * On-Device INT8 TFLite Dual-Branch Neural Classifier (Proposal Sec 3.4.5, RO4, FR-04, NFR-01).
 *
 * Loads `stylesense_season_int8.tflite` into read-only memory, uses Android NNAPI hardware
 * acceleration when supported (with 4-thread CPU fallback), and runs multi-input inference
 * fusing the MobileNetV3-Small face patch with the 12-D spectrophotometric vector.
 */
@Singleton
class TfliteSeasonClassifier @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "TfliteSeasonClassifier"
        private const val MODEL_ASSET = "stylesense_season_int8.tflite"
        private const val PATCH_SIZE = 128
    }

    @Volatile
    private var interpreter: Interpreter? = null

    @Volatile
    private var nnApiDelegate: Delegate? = null

    @Volatile
    private var initializationFailed = false

    private var imgInputIdx = 0
    private var vecInputIdx = 1
    private var outIdx = 0

    private fun ensureInitialized(): Interpreter? {
        if (initializationFailed) return null
        interpreter?.let { return it }

        return synchronized(this) {
            if (initializationFailed) return null
            interpreter?.let { return it }

            try {
                val modelBuffer = loadModelFile(MODEL_ASSET)
                val options = Interpreter.Options().apply {
                    setNumThreads(4)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        try {
                            val delegate = NnApiDelegate()
                            addDelegate(delegate)
                            nnApiDelegate = delegate
                        } catch (t: Throwable) {
                            Log.w(TAG, "NNAPI delegate unavailable, using CPU XNNPACK: ${t.message}")
                        }
                    }
                }

                val interp = Interpreter(modelBuffer, options)
                // Detect input slot positions robustly by tensor rank (4D image vs 2D 12-D vector)
                val count = interp.inputTensorCount
                for (i in 0 until count) {
                    val shape = interp.getInputTensor(i).shape()
                    if (shape.size == 4) imgInputIdx = i
                    else if (shape.size == 2) vecInputIdx = i
                }
                outIdx = 0
                interpreter = interp
                Log.i(TAG, "Loaded INT8 TFLite model ($MODEL_ASSET); inputs=$count (img=$imgInputIdx, vec=$vecInputIdx)")
                interp
            } catch (t: Throwable) {
                initializationFailed = true
                Log.w(TAG, "TFLite runtime unavailable (${t.javaClass.simpleName}): using biophysical centroid classifier")
                null
            }
        }
    }

    /**
     * Executes multi-input INT8 TFLite inference in volatile RAM.
     * Returns null safely in host unit-test environments without native libtensorflowlite_jni.so.
     */
    fun predict(volatileBitmap: Bitmap, photometricVec12: FloatArray): TfliteSeasonOutput? {
        val interp = ensureInitialized() ?: return null
        require(photometricVec12.size == 12) { "Expected 12-D photometric vector" }

        val startNs = System.nanoTime()
        val patch = Bitmap.createScaledBitmap(volatileBitmap, PATCH_SIZE, PATCH_SIZE, true)
        return try {
            val imgBuffer = ByteBuffer.allocateDirect(4 * PATCH_SIZE * PATCH_SIZE * 3)
                .order(ByteOrder.nativeOrder())
            val pixels = IntArray(PATCH_SIZE * PATCH_SIZE)
            patch.getPixels(pixels, 0, PATCH_SIZE, 0, 0, PATCH_SIZE, PATCH_SIZE)
            for (p in pixels) {
                imgBuffer.putFloat(Color.red(p).toFloat())
                imgBuffer.putFloat(Color.green(p).toFloat())
                imgBuffer.putFloat(Color.blue(p).toFloat())
            }
            pixels.fill(0)
            imgBuffer.rewind()

            val vecBuffer = ByteBuffer.allocateDirect(4 * 12).order(ByteOrder.nativeOrder())
            for (v in photometricVec12) {
                vecBuffer.putFloat(v)
            }
            vecBuffer.rewind()

            val inputs = arrayOfNulls<Any>(2)
            inputs[imgInputIdx] = imgBuffer
            inputs[vecInputIdx] = vecBuffer

            val outArray = Array(1) { FloatArray(SeasonType.entries.size) }
            val outputs = hashMapOf<Int, Any>(outIdx to outArray)

            synchronized(this) {
                interp.runForMultipleInputsOutputs(inputs, outputs)
            }

            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000.0).toFloat()
            TfliteSeasonOutput(probabilities = outArray[0], inferenceLatencyMs = elapsedMs)
        } catch (t: Throwable) {
            Log.w(TAG, "TFLite inference fallback: ${t.message}")
            null
        } finally {
            if (patch != volatileBitmap && !patch.isRecycled) {
                patch.eraseColor(0)
                patch.recycle()
            }
        }
    }

    private fun loadModelFile(assetName: String): MappedByteBuffer {
        val afd: AssetFileDescriptor = context.assets.openFd(assetName)
        FileInputStream(afd.fileDescriptor).use { fis ->
            val channel = fis.channel
            return channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.length)
        }
    }

    fun close() {
        try {
            interpreter?.close()
            interpreter = null
            nnApiDelegate?.close()
            nnApiDelegate = null
        } catch (_: Throwable) {
        }
    }
}
