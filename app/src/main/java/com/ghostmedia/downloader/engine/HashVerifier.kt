package com.ghostmedia.downloader.engine

import java.io.File
import java.io.IOException
import java.security.MessageDigest

enum class HashAlgorithm(val jcaName: String, val label: String, val hexLength: Int) {
    MD5("MD5", "MD5", 32),
    SHA1("SHA-1", "SHA-1", 40),
    SHA256("SHA-256", "SHA-256", 64)
}

data class HashVerificationResult(
    val matched: Boolean,
    val algorithm: HashAlgorithm,
    val expected: String,
    val actual: String
)

object HashVerifier {

    fun resolveAlgorithm(expectedHash: String, explicitName: String? = null): HashAlgorithm? {
        val explicit = explicitName?.trim()?.uppercase()
        if (!explicit.isNullOrBlank() && explicit != "AUTO") {
            return when (explicit) {
                "MD5" -> HashAlgorithm.MD5
                "SHA1", "SHA-1" -> HashAlgorithm.SHA1
                "SHA256", "SHA-256" -> HashAlgorithm.SHA256
                else -> null
            }
        }
        val cleanLen = expectedHash.trim().length
        return HashAlgorithm.entries.firstOrNull { it.hexLength == cleanLen }
    }

    fun computeFileHash(file: File, algorithm: HashAlgorithm): String {
        if (!file.exists()) throw IOException("Cannot hash missing file: ${file.absolutePath}")
        val digest = MessageDigest.getInstance(algorithm.jcaName)
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { inp ->
            while (true) {
                val read = inp.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verify(
        file: File,
        expectedHash: String,
        explicitAlgorithm: String? = null
    ): HashVerificationResult {
        val cleanExpected = expectedHash.trim().lowercase()
        val algorithm = resolveAlgorithm(cleanExpected, explicitAlgorithm)
            ?: throw IOException(
                "Unrecognized hash format (expected 32-char MD5, 40-char SHA-1, or 64-char SHA-256)"
            )
        val actual = computeFileHash(file, algorithm)
        return HashVerificationResult(
            matched = actual.equals(cleanExpected, ignoreCase = true),
            algorithm = algorithm,
            expected = cleanExpected,
            actual = actual
        )
    }
}
