package com.example.data.security

import com.example.data.remote.MongoWireConnection
import com.example.domain.model.AiProvider
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class SaltedHash(
    val hash: String,
    val salt: String
)

enum class PasswordStrengthLevel(val label: String, val score: Int) {
    WEAK("Weak", 1),
    FAIR("Fair", 2),
    STRONG("Strong", 3),
    VERY_STRONG("Very Strong", 4)
}

/**
 * Cryptographic security utilities for:
 * - AES-256-GCM authenticated encryption for API keys stored inside `user_details.api_key_hash`
 *   (no `api_key_salt` column in database; decryption secret sourced from environment/Secrets)
 * - Constant-time hash verification & PBKDF2-HMAC-SHA256 helpers
 * - Input validation helpers
 */
object CryptoSaltedHasher {
    private const val PBKDF2_ITERATIONS = 100_000
    private const val HASH_KEY_BYTES = 32
    private const val SALT_BYTES = 16
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val ENVELOPE_PREFIX = "v1:"
    private const val DEFAULT_SECRET_PLACEHOLDER = "replace-with-32-byte-encryption-secret"

    private val secureRandom = SecureRandom()
    private val emailRegex = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    private val digitsOnlyRegex = Regex("^[0-9]{7,15}$")

    fun generateSaltHex(): String {
        val bytes = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(bytes)
        return bytesToHex(bytes)
    }

    fun hashWithNewSalt(plainSecret: String): SaltedHash {
        val salt = generateSaltHex()
        val hash = hashWithSalt(plainSecret, salt)
        return SaltedHash(hash = hash, salt = salt)
    }

    fun hashWithSalt(plainSecret: String, saltHex: String): String {
        val derived = MongoWireConnection.pbkdf2HmacSha256(
            password = plainSecret.toByteArray(StandardCharsets.UTF_8),
            salt = saltHex.toByteArray(StandardCharsets.UTF_8),
            iterations = PBKDF2_ITERATIONS,
            keyLengthBytes = HASH_KEY_BYTES
        )
        return bytesToHex(derived)
    }

    fun verifySecret(plainSecret: String, saltHex: String, expectedHashHex: String): Boolean {
        if (saltHex.isBlank() || expectedHashHex.isBlank()) return false
        val actual = hashWithSalt(plainSecret, saltHex)
        return MessageDigest.isEqual(
            actual.toByteArray(StandardCharsets.UTF_8),
            expectedHashHex.toByteArray(StandardCharsets.UTF_8)
        )
    }

    fun generateSixDigitOtp(): String {
        val number = secureRandom.nextInt(900_000) + 100_000
        return number.toString()
    }

    fun resolveApiKeyEncryptionSecret(
        configuredSecret: String,
        applicationId: String,
        mongoUri: String
    ): String {
        val trimmed = configuredSecret.trim().removeSurrounding("\"").removeSurrounding("'").trim()
        if (trimmed.isNotBlank() && trimmed != DEFAULT_SECRET_PLACEHOLDER) {
            return trimmed
        }
        return "jobpulse_env_cipher_v1::$applicationId::${mongoUri.trim()}"
    }

    /**
     * Encrypts per-provider AI API keys (`GEMINI`, `CLAUDE`) into a single versioned AES-256-GCM
     * authenticated ciphertext string (`"v1:<base64(iv + cipher + tag)>"`) stored directly inside
     * `user_details.api_key_hash`, without any salt field in the database.
     */
    fun encryptApiKeysPayload(
        keys: Map<AiProvider, String>,
        encryptionSecret: String,
        ownerEmail: String
    ): String? {
        val cleanMap = keys.entries
            .mapNotNull { (provider, key) ->
                val clean = key.trim()
                if (clean.isBlank()) null else provider to clean
            }
            .toMap()
        if (cleanMap.isEmpty()) return null

        val json = JSONObject().apply {
            cleanMap.forEach { (provider, value) -> put(provider.name, value) }
        }.toString()

        val normalizedOwner = normalizeEmail(ownerEmail)
        val derivedKeyBytes = MessageDigest.getInstance("SHA-256")
            .digest("jobpulse_ak_gcm_v1::${encryptionSecret}::$normalizedOwner".toByteArray(StandardCharsets.UTF_8))

        val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(derivedKeyBytes, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv)
        )
        val cipherText = cipher.doFinal(json.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + cipherText.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherText, 0, combined, iv.size, cipherText.size)
        return ENVELOPE_PREFIX + MongoWireConnection.base64Encode(combined)
    }

    /**
     * Decrypts a versioned AES-256-GCM `api_key_hash` payload back into `(AiProvider -> String)`.
     * Returns null if ciphertext is malformed, tampered with, wrong secret, or owned by another email.
     */
    fun decryptApiKeysPayload(
        encryptedPayload: String,
        encryptionSecret: String,
        ownerEmail: String
    ): Map<AiProvider, String>? {
        val raw = encryptedPayload.trim()
        if (raw.isBlank()) return emptyMap()
        val encoded = if (raw.startsWith(ENVELOPE_PREFIX)) {
            raw.removePrefix(ENVELOPE_PREFIX)
        } else {
            return null
        }

        return runCatching {
            val combined = MongoWireConnection.base64Decode(encoded)
            if (combined.size <= GCM_IV_BYTES + 16) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val cipherText = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val normalizedOwner = normalizeEmail(ownerEmail)
            val derivedKeyBytes = MessageDigest.getInstance("SHA-256")
                .digest("jobpulse_ak_gcm_v1::${encryptionSecret}::$normalizedOwner".toByteArray(StandardCharsets.UTF_8))

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(derivedKeyBytes, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            val plainJson = String(cipher.doFinal(cipherText), StandardCharsets.UTF_8)
            val obj = JSONObject(plainJson)
            val out = LinkedHashMap<AiProvider, String>()
            AiProvider.entries.forEach { provider ->
                val v = obj.optString(provider.name, "").trim()
                if (v.isNotBlank()) out[provider] = v
            }
            out
        }.getOrNull()
    }

    /**
     * Encrypts string values using AES-256-GCM (used for legacy migration or session helpers).
     */
    fun encryptForSession(plainText: String, keyMaterial: String): String {
        val keyBytes = MessageDigest.getInstance("SHA-256")
            .digest(keyMaterial.toByteArray(StandardCharsets.UTF_8))
        val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        val cipherText = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + cipherText.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherText, 0, combined, iv.size, cipherText.size)
        return MongoWireConnection.base64Encode(combined)
    }

    fun decryptFromSession(encodedCipher: String, keyMaterial: String): String? {
        return runCatching {
            val combined = MongoWireConnection.base64Decode(encodedCipher)
            if (combined.size <= GCM_IV_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val cipherText = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val keyBytes = MessageDigest.getInstance("SHA-256")
                .digest(keyMaterial.toByteArray(StandardCharsets.UTF_8))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherText), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    fun isValidEmail(email: String): Boolean = emailRegex.matches(email.trim())

    fun normalizeEmail(email: String): String = email.trim().lowercase()

    fun normalizePhone(countryCode: String, rawNumber: String): String {
        val cleanCode = countryCode.trim().let { if (it.startsWith("+")) it else "+$it" }
        val digits = rawNumber.filter { it.isDigit() }
        return "$cleanCode$digits"
    }

    fun isValidPhoneDigits(rawNumber: String): Boolean {
        val digits = rawNumber.filter { it.isDigit() }
        return digitsOnlyRegex.matches(digits)
    }

    fun evaluatePasswordStrength(password: String): PasswordStrengthLevel {
        if (password.length < 8) return PasswordStrengthLevel.WEAK
        var points = 0
        if (password.length >= 8) points++
        if (password.length >= 12) points++
        if (password.any { it.isUpperCase() } && password.any { it.isLowerCase() }) points++
        if (password.any { it.isDigit() }) points++
        if (password.any { !it.isLetterOrDigit() }) points++
        return when {
            points >= 5 -> PasswordStrengthLevel.VERY_STRONG
            points >= 4 -> PasswordStrengthLevel.STRONG
            points >= 3 -> PasswordStrengthLevel.FAIR
            else -> PasswordStrengthLevel.WEAK
        }
    }

    fun validatePasswordRules(password: String): String? = when {
        password.length < 8 -> "Password must be at least 8 characters."
        !password.any { it.isUpperCase() } -> "Include at least one uppercase letter."
        !password.any { it.isLowerCase() } -> "Include at least one lowercase letter."
        !password.any { it.isDigit() } -> "Include at least one number."
        else -> null
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
