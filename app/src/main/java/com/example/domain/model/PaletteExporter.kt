package com.example.domain.model

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * FR-06: Privacy-Preserving Palette Serialization & AES-256-GCM Portable Export.
 *
 * Exports only anonymous hex swatches, seasonal classifications, silhouette metadata, and scalar
 * colorimetric summaries—never raw image bytes, facial bitmaps, or identifying templates.
 */
object PaletteExporter {

    private const val SCHEMA_VERSION = "stylesense-palette-v1"
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val PBKDF2_ITERATIONS = 10_000
    private val secureRandom = SecureRandom()

    fun buildAnonymousPaletteJson(
        season: SeasonType,
        silhouette: BodySilhouette?,
        metrics: BiometricMetrics? = null
    ): String {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"schema\": \"").append(escapeJson(SCHEMA_VERSION)).append("\",\n")
        sb.append("  \"privacyPolicy\": \"UK_GDPR_ART9_ANONYMOUS_PALETTE_ONLY\",\n")
        sb.append("  \"seasonId\": \"").append(escapeJson(season.name)).append("\",\n")
        sb.append("  \"seasonTitle\": \"").append(escapeJson(season.title)).append("\",\n")
        sb.append("  \"seasonGroup\": \"").append(escapeJson(season.group.displayName)).append("\",\n")
        sb.append("  \"undertoneSummary\": \"").append(escapeJson(season.group.undertone)).append("\",\n")
        if (silhouette != null) {
            sb.append("  \"silhouetteId\": \"").append(escapeJson(silhouette.name)).append("\",\n")
            sb.append("  \"silhouetteTitle\": \"").append(escapeJson(silhouette.title)).append("\",\n")
        }
        if (metrics != null) {
            sb.append("  \"biometricSummary\": {\n")
            sb.append("    \"itaDegrees\": ").append(String.format(Locale.US, "%.2f", metrics.itaDegrees)).append(",\n")
            sb.append("    \"itaClassification\": \"").append(escapeJson(metrics.itaClassification)).append("\",\n")
            sb.append("    \"melaninIndex\": ").append(String.format(Locale.US, "%.2f", metrics.melaninIndex)).append(",\n")
            sb.append("    \"erythemaIndex\": ").append(String.format(Locale.US, "%.2f", metrics.erythemaIndex)).append(",\n")
            sb.append("    \"ambientKelvin\": ").append(metrics.ambientKelvin).append(",\n")
            sb.append("    \"undertoneDescription\": \"").append(escapeJson(metrics.undertoneDescription)).append("\"\n")
            sb.append("  },\n")
        }
        sb.append("  \"bestMetals\": [")
        sb.append(season.palette.bestMetals.joinToString(", ") { "\"${escapeJson(it)}\"" })
        sb.append("],\n")
        appendSwatchArray(sb, "primaryColors", season.palette.primaryColors, trailingComma = true)
        appendSwatchArray(sb, "accentColors", season.palette.accentColors, trailingComma = true)
        appendSwatchArray(sb, "neutralColors", season.palette.neutralColors, trailingComma = true)
        appendSwatchArray(sb, "colorsToAvoid", season.palette.colorsToAvoid, trailingComma = false)
        sb.append("}")
        return sb.toString()
    }

    /**
     * Encrypts an exported anonymous palette JSON string with AES-256-GCM using a user passphrase.
     * Payload format (Base64): [16-byte salt || 12-byte GCM IV || ciphertext+tag].
     */
    fun encryptPaletteJson(json: String, passphrase: CharArray): String {
        require(passphrase.isNotEmpty()) { "Passphrase must not be empty" }
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val secretKey = deriveAesKey(passphrase, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(json.toByteArray(StandardCharsets.UTF_8))

        val combined = ByteArray(salt.size + iv.size + ciphertext.size)
        System.arraycopy(salt, 0, combined, 0, salt.size)
        System.arraycopy(iv, 0, combined, salt.size, iv.size)
        System.arraycopy(ciphertext, 0, combined, salt.size + iv.size, ciphertext.size)

        return Base64.getEncoder().encodeToString(combined)
    }

    /**
     * Decrypts an encrypted FR-06 palette payload produced by [encryptPaletteJson].
     */
    fun decryptPalettePayload(encodedPayload: String, passphrase: CharArray): String {
        require(passphrase.isNotEmpty()) { "Passphrase must not be empty" }
        val combined = Base64.getDecoder().decode(encodedPayload)
        require(combined.size > SALT_BYTES + IV_BYTES) { "Encrypted payload is malformed or truncated" }

        val salt = combined.copyOfRange(0, SALT_BYTES)
        val iv = combined.copyOfRange(SALT_BYTES, SALT_BYTES + IV_BYTES)
        val ciphertext = combined.copyOfRange(SALT_BYTES + IV_BYTES, combined.size)

        val secretKey = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        val plainBytes = cipher.doFinal(ciphertext)
        return String(plainBytes, StandardCharsets.UTF_8)
    }

    private fun deriveAesKey(passphrase: CharArray, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, KEY_BITS)
        val keyBytes = factory.generateSecret(spec).encoded
        return try {
            SecretKeySpec(keyBytes, "AES")
        } finally {
            keyBytes.fill(0)
            spec.clearPassword()
        }
    }

    private fun appendSwatchArray(
        sb: StringBuilder,
        key: String,
        swatches: List<ColorSwatch>,
        trailingComma: Boolean
    ) {
        sb.append("  \"").append(key).append("\": [\n")
        swatches.forEachIndexed { idx, swatch ->
            sb.append("    {\"name\": \"").append(escapeJson(swatch.name))
                .append("\", \"hex\": \"").append(escapeJson(swatch.hex)).append("\"}")
            if (idx < swatches.lastIndex) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ]")
        if (trailingComma) sb.append(",")
        sb.append("\n")
    }

    private fun escapeJson(value: String): String {
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
    }
}
