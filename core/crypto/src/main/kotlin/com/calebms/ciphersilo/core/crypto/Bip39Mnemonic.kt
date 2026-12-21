package com.calebms.ciphersilo.core.crypto

import com.calebms.ciphersilo.core.model.CryptoConstants
import java.security.MessageDigest
import java.util.Locale

/**
 * 24-word BIP39 English mnemonic encoder/decoder (256-bit entropy + 8-bit SHA-256 checksum).
 */
object Bip39Mnemonic {
    private const val WORD_LIST_RESOURCE =
        "/com/calebms/ciphersilo/core/crypto/bip39_english.txt"
    private const val WORD_LIST_SIZE = 2048
    private const val ENTROPY_BYTES = 32
    private const val BITS_PER_WORD = 11

    private val wordList: List<String> by lazy {
        val stream = Bip39Mnemonic::class.java.getResourceAsStream(WORD_LIST_RESOURCE)
            ?: error("Missing embedded BIP39 English wordlist at $WORD_LIST_RESOURCE")
        val words = stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }
        check(words.size == WORD_LIST_SIZE) {
            "Expected $WORD_LIST_SIZE BIP39 words, found ${words.size}"
        }
        check(words.toSet().size == WORD_LIST_SIZE) {
            "BIP39 wordlist contains duplicate entries"
        }
        words
    }

    private val wordToIndex: Map<String, Int> by lazy {
        wordList.withIndex().associate { (idx, word) -> word to idx }
    }

    fun loadedWordCount(): Int = wordList.size

    /** Encodes exactly 32 bytes of raw entropy into a 24-word BIP39 English mnemonic. */
    fun entropyToMnemonic(entropy: ByteArray): List<String> {
        require(entropy.size == ENTROPY_BYTES) {
            "BIP39 24-word mnemonic requires exactly $ENTROPY_BYTES bytes of entropy"
        }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(entropy)
        val combined = ByteArray(ENTROPY_BYTES + 1)
        try {
            System.arraycopy(entropy, 0, combined, 0, ENTROPY_BYTES)
            // First 8 bits of SHA-256(entropy) form the checksum for 256-bit entropy.
            combined[ENTROPY_BYTES] = sha256[0]

            val words = ArrayList<String>(CryptoConstants.BIP39_WORD_COUNT)
            var bitOffset = 0
            repeat(CryptoConstants.BIP39_WORD_COUNT) {
                var index = 0
                repeat(BITS_PER_WORD) {
                    val byteIdx = bitOffset / 8
                    val bitInByte = 7 - (bitOffset % 8)
                    val bit = (combined[byteIdx].toInt() ushr bitInByte) and 1
                    index = (index shl 1) or bit
                    bitOffset++
                }
                words.add(wordList[index])
            }
            return words
        } finally {
            sha256.fill(0)
            combined.fill(0)
        }
    }

    /**
     * Validates a 24-word BIP39 mnemonic and decodes it back to the raw 32-byte entropy.
     * Returns `null` if word count, vocabulary, or SHA-256 checksum is invalid.
     */
    fun mnemonicToEntropy(words: List<String>): ByteArray? {
        if (words.size != CryptoConstants.BIP39_WORD_COUNT) return null
        val combined = ByteArray(ENTROPY_BYTES + 1)
        val entropy = ByteArray(ENTROPY_BYTES)
        var sha256: ByteArray? = null
        var success = false

        try {
            var bitOffset = 0
            for (rawWord in words) {
                val normalized = rawWord.trim().lowercase(Locale.ROOT)
                val index = wordToIndex[normalized] ?: return null
                for (shift in (BITS_PER_WORD - 1) downTo 0) {
                    val bit = (index ushr shift) and 1
                    if (bit == 1) {
                        val byteIdx = bitOffset / 8
                        val bitInByte = 7 - (bitOffset % 8)
                        combined[byteIdx] = (combined[byteIdx].toInt() or (1 shl bitInByte)).toByte()
                    }
                    bitOffset++
                }
            }

            System.arraycopy(combined, 0, entropy, 0, ENTROPY_BYTES)
            val expectedChecksum = byteArrayOf(combined[ENTROPY_BYTES])
            sha256 = MessageDigest.getInstance("SHA-256").digest(entropy)
            val actualChecksum = byteArrayOf(sha256[0])
            if (!MessageDigest.isEqual(expectedChecksum, actualChecksum)) {
                return null
            }

            success = true
            return entropy
        } finally {
            combined.fill(0)
            sha256?.fill(0)
            if (!success) {
                entropy.fill(0)
            }
        }
    }

    fun isValid(words: List<String>): Boolean {
        val entropy = mnemonicToEntropy(words) ?: return false
        entropy.fill(0)
        return true
    }
}
