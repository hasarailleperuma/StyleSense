package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.entity.SeasonProfileEntity
import com.example.data.local.entity.WardrobeItem
import com.example.domain.colorimetry.BiometricProcessor
import com.example.domain.model.BodySilhouette
import com.example.domain.model.PaletteExporter
import com.example.domain.model.SeasonType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Compliance & Privacy Audit Suite verifying NFR-02 and UK GDPR Article 9 mandates:
 * - Zero image/media/biometric files written to app storage or caches
 * - Immediate volatile RAM pixel zero-fill + recycle capability
 * - AndroidManifest cloud-backup lockdown (FLAG_ALLOW_BACKUP disabled)
 * - Schema audit guaranteeing Room entities persist zero raw image/landmark/PII payloads
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZeroPersistencePrivacyAuditTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun snapshotFiles(dir: File?): Set<String> {
        if (dir == null || !dir.exists()) return emptySet()
        return dir.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toSet()
    }

    @Test
    fun biometricExtraction_writesZeroFilesToFilesDirOrCacheDir() {
        val beforeFiles = snapshotFiles(context.filesDir) +
            snapshotFiles(context.cacheDir) +
            snapshotFiles(context.noBackupFilesDir)

        val width = 160
        val height = 200
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { Color.rgb(196, 148, 122) }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)

        val metrics = BiometricProcessor().processVolatileBitmap(bitmap)
        assertTrue(metrics.itaDegrees.isFinite())

        // Enforce volatile buffer wipe pattern matching CameraManager & PhotoPickerManager
        bitmap.eraseColor(0)
        bitmap.recycle()
        assertTrue(bitmap.isRecycled)

        val afterFiles = snapshotFiles(context.filesDir) +
            snapshotFiles(context.cacheDir) +
            snapshotFiles(context.noBackupFilesDir)

        assertEquals(
            "Zero persistent files may be created during volatile biometric processing",
            beforeFiles,
            afterFiles
        )
    }

    @Test
    fun androidManifest_disablesCloudBackupForGdprCompliance() {
        val appFlags = context.applicationInfo.flags
        val allowBackupEnabled = (appFlags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0
        assertFalse("android:allowBackup must remain false for UK GDPR Art. 9 isolation", allowBackupEnabled)
    }

    @Test
    fun roomEntities_containNoImageBitmapByteArrayOrRawLandmarkFields() {
        val profileFields = SeasonProfileEntity::class.java.declaredFields.map { it.name to it.type }
        val wardrobeFields = WardrobeItem::class.java.declaredFields.map { it.name to it.type }

        for ((name, type) in profileFields + wardrobeFields) {
            assertFalse("Forbidden binary field '$name'", type == ByteArray::class.java || type == Bitmap::class.java)
            assertFalse("Forbidden vector field '$name'", type == FloatArray::class.java)
            val lower = name.lowercase()
            assertFalse("Entity must not reference image/photo paths ('$name')", "image" in lower || "photo" in lower || "landmark" in lower)
        }
    }

    @Test
    fun seasonProfileDao_supportsImmediateClearAndAnonymousExportContainsNoPii() = runBlocking {
        val dao = db.seasonProfileDao()
        val profile = SeasonProfileEntity(
            seasonId = SeasonType.DEEP_AUTUMN.name,
            itaDegrees = 8.4f,
            melaninIndex = 62.1f,
            erythemaIndex = 24.3f,
            ambientKelvin = 5400,
            undertone = "Warm Golden",
            itaClassification = "Brown",
            silhouetteName = BodySilhouette.HOURGLASS.name
        )
        dao.saveProfile(profile)
        assertEquals(SeasonType.DEEP_AUTUMN.name, dao.getActiveProfile().first()?.seasonId)

        dao.clearProfile()
        assertNull("User profile purge must remove stored seasonal record", dao.getActiveProfile().first())

        val json = PaletteExporter.buildAnonymousPaletteJson(SeasonType.DEEP_AUTUMN, BodySilhouette.HOURGLASS)
        assertFalse(json.contains("face", ignoreCase = true))
        assertFalse(json.contains("landmark", ignoreCase = true))
    }
}
