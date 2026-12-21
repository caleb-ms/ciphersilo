package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.OperationClass
import com.calebms.ciphersilo.core.model.StorageOpType
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class S3RequestMeta(
    val opType: StorageOpType,
    val opClass: OperationClass,
    val sourceTag: String
)

/**
 * OkHttp interceptor that:
 * 1. Enforces Hard Guardrail #2 on the wire: rejects any request containing `If-Match` or `If-None-Match`.
 * 2. Automatically emits exact Tier 1 [UsageLedgerEvent] records with bytes uploaded & downloaded.
 * 3. Never logs credentials, `Authorization` headers, or decrypted filenames.
 */
class UsageLedgerInterceptor(
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
    private val onEvent: (UsageLedgerEvent) -> Unit
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header("If-Match") != null || request.header("If-None-Match") != null) {
            throw IllegalStateException(
                "Forbidden conditional write header (If-Match / If-None-Match) detected on S3 request"
            )
        }

        val meta = request.tag(S3RequestMeta::class.java)
        val bytesUp = request.body?.contentLength()?.coerceAtLeast(0L) ?: 0L
        val response = chain.proceed(request)

        if (meta == null) {
            return response
        }

        val rawBody = response.body
        if (rawBody == null || request.method.equals("HEAD", ignoreCase = true)) {
            emit(meta, bytesUp, 0L)
            return response
        }

        val emitted = AtomicBoolean(false)
        val countingSource = object : ForwardingSource(rawBody.source()) {
            private var bytesDown = 0L

            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                if (read > 0L) {
                    bytesDown += read
                }
                return read
            }

            override fun close() {
                try {
                    super.close()
                } finally {
                    if (emitted.compareAndSet(false, true)) {
                        emit(meta, bytesUp, bytesDown)
                    }
                }
            }
        }

        val wrappedBody = object : ResponseBody() {
            private val buffered = countingSource.buffer()
            override fun contentType(): MediaType? = rawBody.contentType()
            override fun contentLength(): Long = rawBody.contentLength()
            override fun source(): BufferedSource = buffered
        }

        return response.newBuilder().body(wrappedBody).build()
    }

    private fun emit(meta: S3RequestMeta, bytesUp: Long, bytesDown: Long) {
        onEvent(
            UsageLedgerEvent(
                eventId = UUID.randomUUID().toString(),
                timestampEpochMs = clockEpochMs(),
                opType = meta.opType,
                opClass = meta.opClass,
                bytesUp = bytesUp,
                bytesDown = bytesDown,
                sourceTag = meta.sourceTag
            )
        )
    }
}
