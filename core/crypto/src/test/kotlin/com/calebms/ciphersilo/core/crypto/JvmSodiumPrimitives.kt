package com.calebms.ciphersilo.core.crypto

import com.calebms.ciphersilo.core.model.CryptoConstants
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong

/**
 * Real native `libsodium` bindings loaded via JNA for JVM unit tests.
 * Uses the exact same C ABI as `lazysodium-android` on device without classpath collisions.
 */
@Suppress("FunctionName")
interface LibSodiumC : Library {
    fun sodium_init(): Int

    fun randombytes_buf(buf: ByteArray, size: NativeLong)

    fun crypto_pwhash(
        out: ByteArray,
        outLen: Long,
        passwd: ByteArray,
        passwdLen: Long,
        salt: ByteArray,
        opsLimit: Long,
        memLimit: NativeLong,
        alg: Int
    ): Int

    fun crypto_aead_xchacha20poly1305_ietf_encrypt(
        c: ByteArray,
        clenP: LongArray,
        m: ByteArray,
        mlen: Long,
        ad: ByteArray?,
        adlen: Long,
        nsec: ByteArray?,
        npub: ByteArray,
        k: ByteArray
    ): Int

    fun crypto_aead_xchacha20poly1305_ietf_decrypt(
        m: ByteArray,
        mlenP: LongArray,
        nsec: ByteArray?,
        c: ByteArray,
        clen: Long,
        ad: ByteArray?,
        adlen: Long,
        npub: ByteArray,
        k: ByteArray
    ): Int
}

class JvmSodiumPrimitives : SodiumPrimitives {
    private val sodium: LibSodiumC = loadNativeSodium().also {
        val initResult = it.sodium_init()
        check(initResult >= 0) { "sodium_init() failed with code $initResult" }
    }

    override fun randomBytes(size: Int): ByteArray {
        val out = ByteArray(size)
        if (size > 0) {
            sodium.randombytes_buf(out, NativeLong(size.toLong()))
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
        val out = ByteArray(outputLength)
        val safePassword = if (passwordUtf8.isEmpty()) ByteArray(1) else passwordUtf8
        val rc = sodium.crypto_pwhash(
            out,
            out.size.toLong(),
            safePassword,
            passwordUtf8.size.toLong(),
            salt,
            opsLimit,
            NativeLong(memLimitBytes),
            CRYPTO_PWHASH_ALG_ARGON2ID13
        )
        check(rc == 0) { "crypto_pwhash failed with code $rc" }
        return out
    }

    override fun xChaCha20Poly1305Encrypt(
        plaintext: ByteArray,
        associatedData: ByteArray?,
        nonce: ByteArray,
        key: ByteArray
    ): ByteArray {
        val out = ByteArray(plaintext.size + CryptoConstants.POLY1305_TAG_SIZE_BYTES)
        val outLen = LongArray(1)
        val safePlain = if (plaintext.isEmpty()) ByteArray(1) else plaintext
        val safeAd = if (associatedData == null || associatedData.isEmpty()) null else associatedData
        val adLen = safeAd?.size?.toLong() ?: 0L
        val rc = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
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
        check(rc == 0) { "xchacha20poly1305 encrypt failed with code $rc" }
        return if (outLen[0].toInt() == out.size) out else out.copyOf(outLen[0].toInt())
    }

    override fun xChaCha20Poly1305Decrypt(
        ciphertextAndTag: ByteArray,
        associatedData: ByteArray?,
        nonce: ByteArray,
        key: ByteArray
    ): ByteArray? {
        if (ciphertextAndTag.size < CryptoConstants.POLY1305_TAG_SIZE_BYTES) return null
        val plainLen = ciphertextAndTag.size - CryptoConstants.POLY1305_TAG_SIZE_BYTES
        val safeOut = if (plainLen == 0) ByteArray(1) else ByteArray(plainLen)
        val outLen = LongArray(1)
        val safeAd = if (associatedData == null || associatedData.isEmpty()) null else associatedData
        val adLen = safeAd?.size?.toLong() ?: 0L
        val rc = sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(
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

    companion object {
        private const val CRYPTO_PWHASH_ALG_ARGON2ID13 = 2

        private fun loadNativeSodium(): LibSodiumC {
            val candidates = listOf("sodium", "libsodium.so.26", "libsodium.so.23")
            var lastError: Throwable? = null
            for (name in candidates) {
                try {
                    return Native.load(name, LibSodiumC::class.java)
                } catch (t: UnsatisfiedLinkError) {
                    lastError = t
                }
            }
            throw IllegalStateException("Could not load native libsodium ($candidates)", lastError)
        }
    }
}
