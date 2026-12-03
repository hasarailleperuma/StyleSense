package com.example.di

import android.content.Context
import com.example.domain.colorimetry.BiometricProcessor
import com.example.presentation.camera.AmbientLuxSensor
import com.example.presentation.camera.CameraManager
import com.example.presentation.camera.FaceMeshLandmarkerHelper
import com.example.presentation.ml.TfliteSeasonClassifier
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Hilt DI module managing life-cycle dependencies for MediaPipe 468-point FaceLandmarker,
 * INT8 TFLite NNAPI classifier, CameraManager, BiometricProcessor, and AmbientLuxSensor.
 */
@Module
@InstallIn(SingletonComponent::class)
object BiometricModule {

    @Provides
    @Singleton
    fun provideFaceMeshLandmarkerHelper(
        @ApplicationContext context: Context
    ): FaceMeshLandmarkerHelper {
        return FaceMeshLandmarkerHelper(context)
    }

    @Provides
    @Singleton
    fun provideTfliteSeasonClassifier(
        @ApplicationContext context: Context
    ): TfliteSeasonClassifier {
        return TfliteSeasonClassifier(context)
    }

    @Provides
    @Singleton
    fun provideBiometricProcessor(
        faceMeshHelper: FaceMeshLandmarkerHelper,
        tfliteClassifier: TfliteSeasonClassifier
    ): BiometricProcessor {
        return BiometricProcessor(faceMeshHelper, tfliteClassifier)
    }

    @Provides
    @Singleton
    fun provideCameraManager(
        @ApplicationContext context: Context,
        biometricProcessor: BiometricProcessor
    ): CameraManager {
        return CameraManager(context, biometricProcessor)
    }

    @Provides
    @Singleton
    fun provideAmbientLuxSensor(
        @ApplicationContext context: Context
    ): AmbientLuxSensor {
        return AmbientLuxSensor(context)
    }
}
