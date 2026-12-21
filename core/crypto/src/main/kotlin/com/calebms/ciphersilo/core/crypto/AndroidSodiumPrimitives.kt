package com.calebms.ciphersilo.core.crypto

import com.calebms.ciphersilo.core.model.CryptoConstants
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import com.goterl.lazysodium.interfaces.PwHash
import com.sun.jna.NativeLong

/**
 * Production [SodiumPrimitives] backed by `lazysodium-android` (bundled native `libsodium`).
 */
class AndroidSodiumPrimitives(
    private val lazySodium: LazySodiumAndroid = LazySodiumAndroid(SodiumAndroid())
) : SodiumPrimitives {

    override fun randomBytes(size: Int): ByteArray {
        require(size >= 0) { "size must be >= 0" }
        val out = ByteArray(size)
        if (size > 0) {
            lazySodium.sodium.randombytes_buf(out, size)
        }
        return out
    }

    override fun argon2idHash(
        passwordUtf8: ByteArray,
        salt: ByteArray,
        opsLimit: Long,
        memLimitBytes: Long,
        outputLength: Int
    ): ByteArray {
        require(salt.size == CryptoConstants.ARGON2_SALT_SIZE_BYTES) {
            "Argon2id salt must be ${CryptoConstants.ARGON2_SALT_SIZE_BYTES} bytes"
        }
        require(outputLength > 0) { "outputLength must be > 0" }

        val out = ByteArray(outputLength)
        val safePassword = if (passwordUtf8.isEmpty()) ByteArray(1) else passwordUtf8
        val rc = lazySodium.sodium.crypto_pwhash(
            out,
            out.size.toLong(),
            safePassword,
            passwordUtf8.size.toLong(),
            salt,
            opsLimit,
            NativeLong(memLimitBytes),
            PwHash.Alg.PWHASH_ALG_ARGON2ID13.value
        )
        if (rc != 0) {
            out.fill(0)
            throw IllegalStateException("Argon2id key derivation failed (code=$rc)")
        }
        return out
    }

    override fun xChaCha20Poly1305Encrypt(
        plaintext: ByteArray,
        associatedData: ByteArray?,
        nonce: ByteArray,
        key: ByteArray
    ): ByteArray {
        require(nonce.size == CryptoConstants.NONCE_SIZE_BYTES) {
            "XChaCha20-Poly1305 nonce must be ${CryptoConstants.NONCE_SIZE_BYTES} bytes"
        }
        require(key.size == CryptoConstants.KEY_SIZE_BYTES) {
            "XChaCha20-Poly1305 key must be ${CryptoConstants.KEY_SIZE_BYTES} bytes"
        }

        val out = ByteArray(plaintext.size + CryptoConstants.POLY1305_TAG_SIZE_BYTES)
        val outLen = LongArray(1)
        val safePlain = if (plaintext.isEmpty()) ByteArray(1) else plaintext
        val safeAd = if (associatedData == null || associatedData.isEmpty()) null else associatedData
        val adLen = safeAd?.size?.toLong() ?: 0L

        val rc = lazySodium.sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
            out,
            outLen,
            safePlain,
            plaintext.size.toLong(),
            safeAd,
            adLen,
            null,
            nonce,
            key
        )
        if (rc != 0) {
            out.fill(0)
            throw IllegalStateException("XChaCha20-Poly1305 encryption failed (code=$rc)")
        }
        return if (outLen[0].toInt() == out.size) out else out.copyOf(outLen[0].toInt())
    }

    override fun xChaCha20Poly1305Decrypt(
        ciphertextAndTag: ByteArray,
        associatedData: ByteArray?,
        nonce: ByteArray,
        key: ByteArray
    ): ByteArray? {
        require(nonce.size == CryptoConstants.NONCE_SIZE_BYTES) {
            "XChaCha20-Poly1305 nonce must be ${CryptoConstants.NONCE_SIZE_BYTES} bytes"
        }
        require(key.size == CryptoConstants.KEY_SIZE_BYTES) {
            "XChaCha20-Poly1305 key must be ${CryptoConstants.KEY_SIZE_BYTES} bytes"
        }
        if (ciphertextAndTag.size < CryptoConstants.POLY1305_TAG_SIZE_BYTES) {
            return null
        }

        val plainLen = ciphertextAndTag.size - CryptoConstants.POLY1305_TAG_SIZE_BYTES
        val out = ByteArray(plainLen)
        val safeOut = if (plainLen == 0) ByteArray(1) else out
        val outLen = LongArray(1)
        val safeAd = if (associatedData == null || associatedData.isEmpty()) null else associatedData
        val adLen = safeAd?.size?.toLong() ?: 0L

        val rc = lazySodium.sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(
            safeOut,
            outLen,
            null,
            ciphertextAndTag,
            ciphertextAndTag.size.toLong(),
            safeAd,
            adLen,
            nonce,
            key
        )
        if (rc != 0) {
            safeOut.fill(0)
            return null
        }
        return if (plainLen == 0) ByteArray(0) else safeOut.copyOf(outLen[0].toInt())
    }
}
