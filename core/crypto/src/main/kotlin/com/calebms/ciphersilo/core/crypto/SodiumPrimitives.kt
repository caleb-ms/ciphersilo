package com.calebms.ciphersilo.core.crypto

/**
 * Minimal abstraction over Libsodium cryptographic primitives so `:core:crypto` uses
 * `lazysodium-android` in production and native desktop `libsodium` (via JNA) in JVM unit tests
 * without classpath collisions.
 */
interface SodiumPrimitives {
    fun randomBytes(size: Int): ByteArray

    /**
     * Derives an [outputLength]-byte key via Argon2id13 (`crypto_pwhash_ALG_ARGON2ID13`).
     */
    fun argon2idHash(
        passwordUtf8: ByteArray,
        salt: ByteArray,
        opsLimit: Long,
        memLimitBytes: Long,
        outputLength: Int
    ): ByteArray

    /**
     * Encrypts [plaintext] using `XChaCha20-Poly1305-IETF` and returns `ciphertext || 16-byte tag`.
     */
    fun xChaCha20Poly1305Encrypt(
        plaintext: ByteArray,
        associatedData: ByteArray?,
        nonce: ByteArray,
        key: ByteArray
    ): ByteArray

    /**
     * Decrypts and authenticates [ciphertextAndTag] using `XChaCha20-Poly1305-IETF`.
     * Returns `null` if authentication fails.
     */
    fun xChaCha20Poly1305Decrypt(
        ciphertextAndTag: ByteArray,
        associatedData: ByteArray?,
        nonce: ByteArray,
        key: ByteArray
    ): ByteArray?
}
