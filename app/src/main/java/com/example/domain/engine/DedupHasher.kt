package com.example.domain.engine

import java.security.MessageDigest

object DedupHasher {

    fun computeDedupKey(title: String, company: String, location: String): String {
        val normalized = "${title.trim().lowercase()}|${company.trim().lowercase()}|${location.trim().lowercase()}"
        return sha256Hex(normalized)
    }

    fun computeContentHash(content: String): String {
        return sha256Hex(content.trim())
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return buildString(hashBytes.size * 2) {
            for (b in hashBytes) {
                val i = b.toInt() and 0xFF
                append(HEX_CHARS[i ushr 4])
                append(HEX_CHARS[i and 0x0F])
            }
        }
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
