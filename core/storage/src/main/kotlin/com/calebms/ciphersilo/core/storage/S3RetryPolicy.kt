package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

private val RETRYABLE_HTTP_STATUSES = setOf(408, 429, 500, 502, 503, 504)
private val RETRYABLE_PROVIDER_CODES = setOf(
    "RequestTimeout",
    "SlowDown",
    "ServiceUnavailable",
    "InternalError"
)
private val TRANSIENT_IO_MESSAGE_MARKERS = listOf(
    "connection reset",
    "broken pipe",
    "pipe closed",
    "unexpected end of stream",
    "software caused connection abort",
    "connection abort",
    "failed to connect"
)

/**
 * Classifies whether a storage/sync error is transient and safe to retry with backoff,
 * strictly separating temporary drops from permanent auth, quota (507), bucket, crypto, or 4xx errors.
 */
fun isTransientRetryable(error: CipherSiloError): Boolean = when (error) {
    is CipherSiloError.NetworkError.Timeout -> true
    is CipherSiloError.NetworkError.Offline -> true
    is CipherSiloError.NetworkError.HttpFailure ->
        error.statusCode in RETRYABLE_HTTP_STATUSES ||
            error.providerCode in RETRYABLE_PROVIDER_CODES
    is CipherSiloError.StorageError.IoFailure -> {
        val cause = error.cause
        val transientCause = cause is SocketException ||
            cause is EOFException ||
            cause is InterruptedIOException ||
            cause is SocketTimeoutException ||
            cause is UnknownHostException ||
            cause is ConnectException
        val msg = error.message.lowercase()
        val transientMsg = TRANSIENT_IO_MESSAGE_MARKERS.any { msg.contains(it) }
        transientCause || transientMsg
    }
    // Permanent errors — fail fast without burning requests or retries.
    is CipherSiloError.AuthError -> false
    is CipherSiloError.CryptoError -> false
    is CipherSiloError.VaultError -> false
    is CipherSiloError.NetworkError.ConstraintNotMet -> false
    is CipherSiloError.NetworkError.TlsHandshakeFailure -> false
    is CipherSiloError.StorageError.BucketNotFound -> false
    is CipherSiloError.StorageError.ObjectNotFound -> false
    is CipherSiloError.StorageError.InsufficientDiskSpace -> false
    is CipherSiloError.StorageError.InsufficientRemoteStorage -> false
    is CipherSiloError.StorageError.MultipartPartTooSmall -> false
    is CipherSiloError.SyncError -> false
}

/**
 * Parses an HTTP `Retry-After` header (integer seconds) into milliseconds.
 */
fun parseRetryAfterMs(headerValue: String?): Long? {
    val seconds = headerValue?.trim()?.toLongOrNull() ?: return null
    if (seconds <= 0L) return null
    return seconds * 1_000L
}

data class S3RetryPolicy(
    val maxAttempts: Int = 3,
    val baseDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 8_000L,
    val jitterFraction: Double = 0.25
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
        require(baseDelayMs >= 0L) { "baseDelayMs must be >= 0" }
        require(maxDelayMs >= baseDelayMs) { "maxDelayMs must be >= baseDelayMs" }
    }

    /**
     * Computes delay before retrying after failed [attemptIndex] (1-based).
     * Applies bounded exponential backoff with ±[jitterFraction] jitter, honoring
     * [retryAfterMs] clamped to `[baseDelayMs, maxDelayMs]` when provided.
     */
    fun computeDelayMs(
        attemptIndex: Int,
        retryAfterMs: Long? = null,
        randomUnit: Double = 0.5
    ): Long {
        if (maxDelayMs == 0L) return 0L
        if (retryAfterMs != null && retryAfterMs > 0L) {
            return retryAfterMs.coerceIn(baseDelayMs, maxDelayMs)
        }
        val exponent = (attemptIndex - 1).coerceAtLeast(0).toDouble()
        val raw = min(maxDelayMs.toDouble(), baseDelayMs.toDouble() * 2.0.pow(exponent))
        val clampedRand = randomUnit.coerceIn(0.0, 1.0)
        val factor = 1.0 + (clampedRand * 2.0 - 1.0) * jitterFraction.coerceIn(0.0, 1.0)
        return (raw * factor).toLong().coerceIn(0L, maxDelayMs)
    }
}

data class S3RetryAttempt<out T>(
    val result: CipherSiloResult<T>,
    val retryAfterMs: Long? = null
)

/**
 * Executes [block] up to `policy.maxAttempts` times with bounded exponential backoff + jitter
 * strictly for transient errors classified by [isTransientRetryable].
 * Coroutine cancellations are always rethrown immediately.
 */
suspend fun <T> executeWithS3Retry(
    policy: S3RetryPolicy,
    sleep: (suspend (Long) -> Unit)? = null,
    randomUnit: () -> Double = { Random.nextDouble() },
    block: suspend (attempt: Int) -> S3RetryAttempt<T>
): CipherSiloResult<T> {
    var lastFailure: CipherSiloResult.Failure? = null
    for (attempt in 1..policy.maxAttempts) {
        val outcome = try {
            block(attempt)
        } catch (ce: CancellationException) {
            throw ce
        }
        when (val res = outcome.result) {
            is CipherSiloResult.Success -> return res
            is CipherSiloResult.Failure -> {
                lastFailure = res
                val canRetry = attempt < policy.maxAttempts && isTransientRetryable(res.error)
                if (!canRetry) {
                    return res
                }
                val delayMs = policy.computeDelayMs(
                    attemptIndex = attempt,
                    retryAfterMs = outcome.retryAfterMs,
                    randomUnit = randomUnit()
                )
                if (delayMs > 0L) {
                    if (sleep != null) sleep(delayMs) else delay(delayMs)
                }
            }
        }
    }
    return lastFailure ?: CipherSiloResult.Failure(
        CipherSiloError.StorageError.IoFailure("Storage operation failed after retries")
    )
}
