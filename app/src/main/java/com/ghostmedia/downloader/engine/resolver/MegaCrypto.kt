package com.ghostmedia.downloader.engine.resolver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class MegaFileKey(
    val aesKey: ByteArray, // 16 bytes
    val nonce: ByteArray   // 8 bytes
) {
    fun aesKeyHex(): String = aesKey.toHex()
    fun nonceHex(): String = nonce.toHex()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MegaFileKey) return false
        return aesKey.contentEquals(other.aesKey) && nonce.contentEquals(other.nonce)
    }

    override fun hashCode(): Int = 31 * aesKey.contentHashCode() + nonce.contentHashCode()
}

object MegaCrypto {

    private val json = Json { ignoreUnknownKeys = true }

    fun decodeBase64Url(input: String): ByteArray {
        val normalized = input.trim()
            .replace('-', '+')
            .replace('_', '/')
        val padding = (4 - normalized.length % 4) % 4
        val padded = normalized + "=".repeat(padding)
        return Base64.getDecoder().decode(padded)
    }

    /**
     * Parses a 32-byte Mega file key (base64url) into a 16-byte AES key and 8-byte CTR nonce.
     */
    fun parseFileKey(keyBase64Url: String): MegaFileKey {
        val raw = decodeBase64Url(keyBase64Url)
        require(raw.size >= 32) { "Invalid Mega key length: ${raw.size} bytes (expected 32)" }

        val aesKey = ByteArray(16)
        for (i in 0 until 16) {
            aesKey[i] = (raw[i].toInt() xor raw[i + 16].toInt()).toByte()
        }
        val nonce = raw.copyOfRange(16, 24)
        return MegaFileKey(aesKey = aesKey, nonce = nonce)
    }

    /**
     * Decrypts Mega file attributes (`at` field from API response) and extracts the filename.
     */
    fun decryptFileName(attributesBase64Url: String, aesKey: ByteArray): String? {
        val encrypted = decodeBase64Url(attributesBase64Url)
        if (encrypted.isEmpty() || encrypted.size % 16 != 0) return null

        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        val keySpec = SecretKeySpec(aesKey, "AES")
        val zeroIv = IvParameterSpec(ByteArray(16))
        cipher.init(Cipher.DECRYPT_MODE, keySpec, zeroIv)

        val decrypted = cipher.doFinal(encrypted)
        val rawText = String(decrypted, Charsets.UTF_8).trimEnd('\u0000', ' ')
        if (!rawText.startsWith("MEGA{")) return null

        val jsonPayload = rawText.removePrefix("MEGA")
        val obj = runCatching { json.parseToJsonElement(jsonPayload).jsonObject }.getOrNull()
        return obj?.get("n")?.jsonPrimitive?.content
    }

    /**
     * Builds the 16-byte AES-CTR IV for a given 16-byte block index:
     * [8-byte nonce] || [8-byte big-endian blockIndex]
     */
    fun counterBlockForOffset(nonce: ByteArray, byteOffset: Long): Pair<ByteArray, Int> {
        require(nonce.size == 8) { "Mega nonce must be 8 bytes" }
        val blockIndex = byteOffset ushr 4
        val intraBlockSkip = (byteOffset and 0x0FL).toInt()

        val iv = ByteArray(16)
        System.arraycopy(nonce, 0, iv, 0, 8)
        ByteBuffer.wrap(iv, 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(blockIndex)
        return iv to intraBlockSkip
    }

    /**
     * Creates a streaming AES-128-CTR decryptor positioned at an arbitrary [startByteOffset].
     */
    fun createStreamDecryptor(
        aesKey: ByteArray,
        nonce: ByteArray,
        startByteOffset: Long
    ): MegaStreamDecryptor {
        return MegaStreamDecryptor(aesKey, nonce, startByteOffset)
    }
}

class MegaStreamDecryptor(
    aesKey: ByteArray,
    nonce: ByteArray,
    startByteOffset: Long
) {
    private val cipher: Cipher = Cipher.getInstance("AES/CTR/NoPadding")
    private var discardRemaining: Int

    init {
        val (iv, skip) = MegaCrypto.counterBlockForOffset(nonce, startByteOffset)
        discardRemaining = skip
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
    }

    fun decryptInPlace(buffer: ByteArray, length: Int) {
        if (length <= 0) return
        if (discardRemaining > 0) {
            val dummy = ByteArray(discardRemaining)
            cipher.update(dummy)
            discardRemaining = 0
        }
        val out = cipher.update(buffer, 0, length) ?: return
        System.arraycopy(out, 0, buffer, 0, minOf(out.size, length))
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Hex string must have even length" }
    return ByteArray(length / 2) { idx ->
        substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
    }
}
