package com.calebms.ciphersilo.core.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure RFC 5869 HKDF-SHA256 implementation with zero external dependencies.
 */
object HkdfSha256 {
    private const val HASH_LEN = 32
    private const val HMAC_ALGORITHM = "HmacSHA256"

    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(HASH_LEN) else salt
        return hmacSha256(effectiveSalt, ikm)
    }

    fun expand(prk: ByteArray, info: ByteArray, outputLength: Int): ByteArray {
        require(outputLength > 0 && outputLength <= 255 * HASH_LEN) {
            "outputLength must be in 1..${255 * HASH_LEN}"
        }
        val n = (outputLength + HASH_LEN - 1) / HASH_LEN
        val okm = ByteArray(outputLength)
        var t = ByteArray(0)
        var offset = 0

        try {
            val mac = Mac.getInstance(HMAC_ALGORITHM)
            mac.init(SecretKeySpec(prk, HMAC_ALGORITHM))
            for (counter in 1..n) {
                mac.reset()
                if (t.isNotEmpty()) {
                    mac.update(t)
                }
                if (info.isNotEmpty()) {
                    mac.update(info)
                }
                mac.update(counter.toByte())
                val nextT = mac.doFinal()
                t.fill(0)
                t = nextT

                val copyLen = minOf(HASH_LEN, outputLength - offset)
                System.arraycopy(t, 0, okm, offset, copyLen)
                offset += copyLen
            }
            return okm
        } finally {
            t.fill(0)
        }
    }

    fun deriveKey(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        outputLength: Int
    ): ByteArray {
        val prk = extract(salt, ikm)
        return try {
            expand(prk, info, outputLength)
        } finally {
            prk.fill(0)
        }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_ALGORITHM))
        return mac.doFinal(data)
    }
}
