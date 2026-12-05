package com.example

import com.example.data.security.CryptoSaltedHasher
import com.example.domain.model.AiProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthAndOtpEngineTest {

    @Test
    fun `ai providers are strictly restricted to Gemini and Claude`() {
        assertEquals(listOf(AiProvider.GEMINI, AiProvider.CLAUDE), AiProvider.entries)
        assertEquals("Google Gemini", AiProvider.GEMINI.displayName)
        assertEquals("Anthropic Claude", AiProvider.CLAUDE.displayName)
    }

    @Test
    fun `aes256 gcm api_key_hash payload encrypts without salt column and binds to secret and email`() {
        val secret = "unit-test-32byte-encryption-secret"
        val owner = "alice@example.com"
        val keys = mapOf(
            AiProvider.GEMINI to "AIzaSyGeminiKey_1234567890",
            AiProvider.CLAUDE to "sk-ant-ClaudeKey_9876543210"
        )

        val encrypted1 = CryptoSaltedHasher.encryptApiKeysPayload(keys, secret, owner)
        val encrypted2 = CryptoSaltedHasher.encryptApiKeysPayload(keys, secret, owner)

        assertNotNull(encrypted1)
        assertNotNull(encrypted2)
        assertTrue(encrypted1!!.startsWith("v1:"))
        assertNotEquals("Random 12-byte GCM IV must vary every encryption", encrypted1, encrypted2)
        assertFalse(encrypted1.contains("AIzaSyGeminiKey"))
        assertFalse(encrypted1.contains("sk-ant-ClaudeKey"))

        val decrypted = CryptoSaltedHasher.decryptApiKeysPayload(encrypted1, secret, "  ALICE@EXAMPLE.COM ")
        assertEquals(keys, decrypted)

        // Wrong secret or different email must fail GCM authentication
        assertNull(CryptoSaltedHasher.decryptApiKeysPayload(encrypted1, "wrong-secret", owner))
        assertNull(CryptoSaltedHasher.decryptApiKeysPayload(encrypted1, secret, "bob@example.com"))

        // Tampering ciphertext must fail GCM tag verification
        val tampered = encrypted1.dropLast(4) + "AAAA"
        assertNull(CryptoSaltedHasher.decryptApiKeysPayload(tampered, secret, owner))
    }

    @Test
    fun `empty api key map produces null api_key_hash`() {
        assertNull(
            CryptoSaltedHasher.encryptApiKeysPayload(
                keys = mapOf(AiProvider.GEMINI to "   "),
                encryptionSecret = "secret",
                ownerEmail = "alice@example.com"
            )
        )
        assertNull(
            CryptoSaltedHasher.encryptApiKeysPayload(
                keys = emptyMap(),
                encryptionSecret = "secret",
                ownerEmail = "alice@example.com"
            )
        )
    }

    @Test
    fun `salted hasher and email normalization utilities behave deterministically`() {
        val first = CryptoSaltedHasher.hashWithNewSalt("SampleSecret#1")
        val second = CryptoSaltedHasher.hashWithNewSalt("SampleSecret#1")
        assertNotEquals(first.salt, second.salt)
        assertTrue(CryptoSaltedHasher.verifySecret("SampleSecret#1", first.salt, first.hash))
        assertFalse(CryptoSaltedHasher.verifySecret("WrongSecret", first.salt, first.hash))

        assertTrue(CryptoSaltedHasher.isValidEmail("jane.doe+jobs@example.io"))
        assertFalse(CryptoSaltedHasher.isValidEmail("not-an-email"))
        assertEquals("jane.doe@example.com", CryptoSaltedHasher.normalizeEmail("  Jane.Doe@EXAMPLE.com "))
    }
}
