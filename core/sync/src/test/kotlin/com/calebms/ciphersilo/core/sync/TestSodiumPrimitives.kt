package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.crypto.SodiumPrimitives
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong

@Suppress("FunctionName")
private interface SyncLibSodiumC : Library {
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

class TestSodiumPrimitives : SodiumPrimitives {
    private val sodium: SyncLibSodiumC = loadSodium().also { check(it.sodium_init() >= 0) }

    override fun randomBytes(size: Int): ByteArray = ByteArray(size).also {
        if (size > 0) sodium.randombytes_buf(it, NativeLong(size.toLong()))
    }

    override fun argon2idHash(
        passwordUtf8: ByteArray,
        salt: ByteArray,
        opsLimit: Long,
        memLimitBytes: Long,
        outputLength: Int
    ): ByteArray {
        val out = ByteArray(outputLength)
        val safePw = if (passwordUtf8.isEmpty()) ByteArray(1) else passwordUtf8
        val rc = sodium.crypto_pwhash(
            out, out.size.toLong(), safePw, passwordUtf8.size.toLong(), salt, opsLimit, NativeLong(memLimitBytes), 2
        )
        check(rc == 0)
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
        val rc = sodium.crypto_aead_xchacha20poly1305_ietf_encrypt(
            out, outLen, safePlain, plaintext.size.toLong(), safeAd, safeAd?.size?.toLong() ?: 0L, null, nonce, key
        )
        check(rc == 0)
        return out.copyOf(outLen[0].toInt())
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
        val rc = sodium.crypto_aead_xchacha20poly1305_ietf_decrypt(
            safeOut, outLen, null, ciphertextAndTag, ciphertextAndTag.size.toLong(), safeAd, safeAd?.size?.toLong() ?: 0L, nonce, key
        )
        if (rc != 0) return null
        return if (plainLen == 0) ByteArray(0) else safeOut.copyOf(outLen[0].toInt())
    }

    private companion object {
        fun loadSodium(): SyncLibSodiumC {
            for (name in listOf("sodium", "libsodium.so.26", "libsodium.so.23")) {
                try {
                    return Native.load(name, SyncLibSodiumC::class.java)
                } catch (_: UnsatisfiedLinkError) {
                    // Try next soname.
                }
            }
            error("Native libsodium not found")
        }
    }
}
