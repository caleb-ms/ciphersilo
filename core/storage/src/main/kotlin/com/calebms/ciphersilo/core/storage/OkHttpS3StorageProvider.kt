package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.ObjectListPage
import com.calebms.ciphersilo.core.model.ObjectMetadata
import com.calebms.ciphersilo.core.model.OperationClass
import com.calebms.ciphersilo.core.model.StorageOpType
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * OkHttp + pure-Kotlin AWS SigV4 implementation of [StorageProvider].
 *
 * Protocol invariants:
 * - Zero `If-Match` / `If-None-Match` headers (Backblaze B2 compatible).
 * - `Range` header is always left unsigned in SigV4.
 * - `Accept-Encoding: identity` is always sent on ranged GET requests.
 * - Streaming `PUT` / `UploadPart` use `UNSIGNED-PAYLOAD` without buffering full objects in RAM.
 * - Batch `deleteObjects` sends Base64 `Content-MD5` and falls back to individual deletes if rejected.
 */
class OkHttpS3StorageProvider(
    private val config: BucketConfig,
    baseHttpClient: OkHttpClient? = null,
    private val onUsageEvent: (UsageLedgerEvent) -> Unit = {},
    private val clock: () -> Instant = Instant::now,
    private val sourceTag: String = "storage",
    private val retryPolicy: S3RetryPolicy = S3RetryPolicy(),
    private val sleepFn: suspend (Long) -> Unit = { delay(it) }
) : StorageProvider {

    private val client: OkHttpClient = (baseHttpClient ?: defaultOkHttpClient())
        .newBuilder()
        .addInterceptor(
            UsageLedgerInterceptor(
                clockEpochMs = { clock().toEpochMilli() },
                onEvent = onUsageEvent
            )
        )
        .build()

    override suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult> =
        withContext(Dispatchers.IO) {
            when (val listResult = listObjects(prefix = "", maxKeys = 1)) {
                is CipherSiloResult.Failure -> return@withContext listResult
                is CipherSiloResult.Success -> Unit
            }
            when (val headResult = headObject(CryptoConstants.VAULT_METADATA_KEY)) {
                is CipherSiloResult.Failure -> headResult
                is CipherSiloResult.Success -> CipherSiloResult.Success(
                    ConnectionProbeResult(
                        bucketReachable = true,
                        existingVaultDetected = headResult.value != null
                    )
                )
            }
        }

    override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> =
        withContext(Dispatchers.IO) {
            executeRequestWithRetry(
                requestBuilder = {
                    buildSignedRequest(
                        method = "HEAD",
                        key = key,
                        queryParams = emptyList(),
                        extraHeadersToSign = emptyMap(),
                        payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
                        body = null,
                        meta = S3RequestMeta(StorageOpType.HEAD_OBJECT, OperationClass.CLASS_B, sourceTag)
                    )
                },
                key = key
            ) { response ->
                if (response.code == 404) {
                    return@executeRequestWithRetry CipherSiloResult.Success(null)
                }
                if (!response.isSuccessful) {
                    return@executeRequestWithRetry mapHttpError(response, key)
                }
                CipherSiloResult.Success(
                    ObjectMetadata(
                        key = key,
                        contentLength = response.header("Content-Length")?.toLongOrNull() ?: 0L,
                        etag = response.header("ETag")?.trim('"'),
                        lastModifiedEpochMs = response.header("Last-Modified")?.let(::parseHttpDate)
                    )
                )
            }
        }

    override suspend fun listObjects(
        prefix: String,
        maxKeys: Int,
        continuationToken: String?
    ): CipherSiloResult<ObjectListPage> = withContext(Dispatchers.IO) {
        val params = mutableListOf(
            "list-type" to "2",
            "max-keys" to maxKeys.coerceIn(1, 1000).toString()
        )
        if (prefix.isNotEmpty()) {
            params.add("prefix" to prefix)
        }
        if (!continuationToken.isNullOrEmpty()) {
            params.add("continuation-token" to continuationToken)
        }

        executeRequestWithRetry(
            requestBuilder = {
                buildSignedRequest(
                    method = "GET",
                    key = null,
                    queryParams = params,
                    extraHeadersToSign = emptyMap(),
                    payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
                    body = null,
                    meta = S3RequestMeta(StorageOpType.LIST_OBJECTS_V2, OperationClass.CLASS_A, sourceTag)
                )
            },
            key = null
        ) { response ->
            if (!response.isSuccessful) {
                return@executeRequestWithRetry mapHttpError(response, null)
            }
            val xml = response.body?.string().orEmpty()
            CipherSiloResult.Success(S3XmlParser.parseListObjectsV2(xml))
        }
    }

    override suspend fun getObject(key: String): CipherSiloResult<InputStream> =
        openGetStream(key = key, range = null, opType = StorageOpType.GET_OBJECT)

    override suspend fun getObjectRange(key: String, range: ByteRange): CipherSiloResult<InputStream> =
        openGetStream(key = key, range = range, opType = StorageOpType.GET_RANGE)

    private suspend fun openGetStream(
        key: String,
        range: ByteRange?,
        opType: StorageOpType
    ): CipherSiloResult<InputStream> = withContext(Dispatchers.IO) {
        val unsignedHeaders = if (range != null) {
            mapOf(
                "Range" to range.toHeaderValue(),
                "Accept-Encoding" to "identity"
            )
        } else {
            emptyMap()
        }
        executeWithS3Retry(policy = retryPolicy, sleep = sleepFn) {
            val request = buildSignedRequest(
                method = "GET",
                key = key,
                queryParams = emptyList(),
                extraHeadersToSign = emptyMap(),
                unsignedHeaders = unsignedHeaders,
                payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
                body = null,
                meta = S3RequestMeta(opType, OperationClass.CLASS_B, sourceTag)
            )
            try {
                val response = client.newCall(request).awaitCancellable()
                if (range != null && response.code != 206) {
                    val retryAfter = parseRetryAfterMs(response.header("Retry-After"))
                    response.use { resp ->
                        if (resp.code == 200 || resp.code == 416) {
                            return@executeWithS3Retry S3RetryAttempt(
                                CipherSiloResult.Failure(
                                    CipherSiloError.NetworkError.HttpFailure(
                                        statusCode = resp.code,
                                        providerCode = "RangeNotSupported",
                                        message = "Server rejected byte-range streaming (HTTP ${resp.code})"
                                    )
                                ),
                                retryAfterMs = retryAfter
                            )
                        }
                        return@executeWithS3Retry S3RetryAttempt(mapHttpError(resp, key), retryAfterMs = retryAfter)
                    }
                }
                if (!response.isSuccessful) {
                    val retryAfter = parseRetryAfterMs(response.header("Retry-After"))
                    return@executeWithS3Retry response.use {
                        S3RetryAttempt(mapHttpError(it, key), retryAfterMs = retryAfter)
                    }
                }
                val body = response.body ?: run {
                    response.close()
                    return@executeWithS3Retry S3RetryAttempt(
                        CipherSiloResult.Failure(
                            CipherSiloError.StorageError.IoFailure("Empty response body for GET")
                        )
                    )
                }
                val stream = object : FilterInputStream(body.byteStream()) {
                    override fun close() {
                        try {
                            super.close()
                        } finally {
                            response.close()
                        }
                    }
                }
                S3RetryAttempt(CipherSiloResult.Success(stream))
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                S3RetryAttempt(CipherSiloResult.Failure(mapIoException(io)))
            }
        }
    }

    override suspend fun putObject(
        key: String,
        contentLength: Long,
        contentType: String,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<ObjectMetadata> = withContext(Dispatchers.IO) {
        require(contentLength >= 0L) { "contentLength must be >= 0" }
        val mediaType = contentType.toMediaType()
        executeRequestWithRetry(
            requestBuilder = {
                val requestBody = streamingRequestBody(mediaType, contentLength, bodyProvider)
                buildSignedRequest(
                    method = "PUT",
                    key = key,
                    queryParams = emptyList(),
                    extraHeadersToSign = mapOf("content-type" to contentType),
                    payloadHashHex = AwsSigV4Signer.UNSIGNED_PAYLOAD,
                    body = requestBody,
                    meta = S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag)
                )
            },
            key = key
        ) { response ->
            if (!response.isSuccessful) {
                return@executeRequestWithRetry mapHttpError(response, key)
            }
            CipherSiloResult.Success(
                ObjectMetadata(
                    key = key,
                    contentLength = contentLength,
                    etag = response.header("ETag")?.trim('"')
                )
            )
        }
    }

    override suspend fun initiateMultipartUpload(
        key: String,
        contentType: String
    ): CipherSiloResult<String> = withContext(Dispatchers.IO) {
        val mediaType = contentType.toMediaType()
        executeRequestWithRetry(
            requestBuilder = {
                buildSignedRequest(
                    method = "POST",
                    key = key,
                    queryParams = listOf("uploads" to ""),
                    extraHeadersToSign = mapOf("content-type" to contentType),
                    payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
                    body = emptyRequestBody(mediaType),
                    meta = S3RequestMeta(StorageOpType.INIT_MULTIPART, OperationClass.CLASS_A, sourceTag)
                )
            },
            key = key
        ) { response ->
            if (!response.isSuccessful) {
                return@executeRequestWithRetry mapHttpError(response, key)
            }
            val xml = response.body?.string().orEmpty()
            CipherSiloResult.Success(S3XmlParser.parseInitiateMultipartUpload(xml))
        }
    }

    override suspend fun uploadPart(
        key: String,
        uploadId: String,
        partNumber: Int,
        contentLength: Long,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<CompletedPart> = withContext(Dispatchers.IO) {
        require(partNumber in 1..10_000) { "partNumber must be in 1..10000" }
        require(contentLength >= 0L) { "contentLength must be >= 0" }
        executeRequestWithRetry(
            requestBuilder = {
                val requestBody = streamingRequestBody(OCTET_STREAM, contentLength, bodyProvider)
                buildSignedRequest(
                    method = "PUT",
                    key = key,
                    queryParams = listOf(
                        "partNumber" to partNumber.toString(),
                        "uploadId" to uploadId
                    ),
                    extraHeadersToSign = emptyMap(),
                    payloadHashHex = AwsSigV4Signer.UNSIGNED_PAYLOAD,
                    body = requestBody,
                    meta = S3RequestMeta(StorageOpType.UPLOAD_PART, OperationClass.CLASS_A, sourceTag)
                )
            },
            key = key
        ) { response ->
            if (!response.isSuccessful) {
                return@executeRequestWithRetry mapHttpError(response, key)
            }
            val etag = response.header("ETag")?.trim('"')
                ?: return@executeRequestWithRetry CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure("Missing ETag header in UploadPart response")
                )
            CipherSiloResult.Success(CompletedPart(partNumber = partNumber, etag = etag))
        }
    }

    override suspend fun completeMultipartUpload(
        key: String,
        uploadId: String,
        parts: List<CompletedPart>
    ): CipherSiloResult<ObjectMetadata> = withContext(Dispatchers.IO) {
        val xmlBytes = S3XmlParser.buildCompleteMultipartUploadXml(parts)
        val payloadHash = AwsSigV4Signer.sha256Hex(xmlBytes)
        executeRequestWithRetry(
            requestBuilder = {
                buildSignedRequest(
                    method = "POST",
                    key = key,
                    queryParams = listOf("uploadId" to uploadId),
                    extraHeadersToSign = mapOf("content-type" to APPLICATION_XML_VALUE),
                    payloadHashHex = payloadHash,
                    body = byteArrayRequestBody(APPLICATION_XML, xmlBytes),
                    meta = S3RequestMeta(StorageOpType.COMPLETE_MULTIPART, OperationClass.CLASS_A, sourceTag)
                )
            },
            key = key
        ) { response ->
            if (!response.isSuccessful) {
                return@executeRequestWithRetry mapHttpError(response, key)
            }
            val responseXml = response.body?.string().orEmpty()
            // S3 can return HTTP 200 with an embedded <Error> body on CompleteMultipartUpload.
            if (responseXml.contains("<Error>")) {
                val (code, message) = S3XmlParser.parseError(responseXml)
                return@executeRequestWithRetry CipherSiloResult.Failure(
                    CipherSiloError.NetworkError.HttpFailure(
                        statusCode = 200,
                        providerCode = code,
                        message = message ?: "CompleteMultipartUpload failed"
                    )
                )
            }
            val etag = S3XmlParser.parseCompleteMultipartUpload(responseXml)
                ?: response.header("ETag")?.trim('"')
            CipherSiloResult.Success(
                ObjectMetadata(
                    key = key,
                    contentLength = 0L,
                    etag = etag
                )
            )
        }
    }

    override suspend fun abortMultipartUpload(
        key: String,
        uploadId: String
    ): CipherSiloResult<Unit> = withContext(Dispatchers.IO) {
        executeRequestWithRetry(
            requestBuilder = {
                buildSignedRequest(
                    method = "DELETE",
                    key = key,
                    queryParams = listOf("uploadId" to uploadId),
                    extraHeadersToSign = emptyMap(),
                    payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
                    body = null,
                    meta = S3RequestMeta(StorageOpType.ABORT_MULTIPART, OperationClass.FREE, sourceTag)
                )
            },
            key = key
        ) { response ->
            if (!response.isSuccessful && response.code != 404) {
                return@executeRequestWithRetry mapHttpError(response, key)
            }
            CipherSiloResult.Success(Unit)
        }
    }

    override suspend fun deleteObject(key: String): CipherSiloResult<Unit> =
        withContext(Dispatchers.IO) {
            executeRequestWithRetry(
                requestBuilder = {
                    buildSignedRequest(
                        method = "DELETE",
                        key = key,
                        queryParams = emptyList(),
                        extraHeadersToSign = emptyMap(),
                        payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
                        body = null,
                        meta = S3RequestMeta(StorageOpType.DELETE_OBJECT, OperationClass.FREE, sourceTag)
                    )
                },
                key = key
            ) { response ->
                if (!response.isSuccessful && response.code != 404) {
                    return@executeRequestWithRetry mapHttpError(response, key)
                }
                CipherSiloResult.Success(Unit)
            }
        }

    override suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>> =
        withContext(Dispatchers.IO) {
            if (keys.isEmpty()) return@withContext CipherSiloResult.Success(emptyList())
            val allDeleted = mutableListOf<String>()
            for (batch in keys.chunked(1000)) {
                val xmlBytes = S3XmlParser.buildDeleteObjectsXml(batch)
                val payloadHash = AwsSigV4Signer.sha256Hex(xmlBytes)
                val contentMd5 = AwsSigV4Signer.md5Base64(xmlBytes)
                val batchResult = executeRequestWithRetry(
                    requestBuilder = {
                        buildSignedRequest(
                            method = "POST",
                            key = null,
                            queryParams = listOf("delete" to ""),
                            extraHeadersToSign = mapOf(
                                "content-type" to APPLICATION_XML_VALUE,
                                "content-md5" to contentMd5
                            ),
                            payloadHashHex = payloadHash,
                            body = byteArrayRequestBody(APPLICATION_XML, xmlBytes),
                            meta = S3RequestMeta(
                                StorageOpType.DELETE_OBJECTS_BATCH,
                                OperationClass.FREE,
                                sourceTag
                            )
                        )
                    },
                    key = null
                ) { response ->
                    if (!response.isSuccessful) {
                        return@executeRequestWithRetry mapHttpError(response, null)
                    }
                    val xml = response.body?.string().orEmpty()
                    val deleted = S3XmlParser.parseDeleteResult(xml)
                    CipherSiloResult.Success(deleted.ifEmpty { batch })
                }

                when (batchResult) {
                    is CipherSiloResult.Success -> allDeleted.addAll(batchResult.value)
                    is CipherSiloResult.Failure -> {
                        val err = batchResult.error
                        val shouldFallback = err is CipherSiloError.NetworkError.HttpFailure &&
                            (err.statusCode in setOf(400, 405, 501) ||
                                err.providerCode in setOf("NotImplemented", "InvalidRequest"))
                        if (!shouldFallback) {
                            return@withContext batchResult
                        }
                        // Fallback to individual DELETE calls when custom S3 server rejects batch delete.
                        for (singleKey in batch) {
                            when (val singleResult = deleteObject(singleKey)) {
                                is CipherSiloResult.Success -> allDeleted.add(singleKey)
                                is CipherSiloResult.Failure -> return@withContext singleResult
                            }
                        }
                    }
                }
            }
            CipherSiloResult.Success(allDeleted)
        }

    private fun buildSignedRequest(
        method: String,
        key: String?,
        queryParams: List<Pair<String, String>>,
        extraHeadersToSign: Map<String, String>,
        payloadHashHex: String,
        body: RequestBody?,
        meta: S3RequestMeta,
        unsignedHeaders: Map<String, String> = emptyMap()
    ): Request {
        val built = S3UrlBuilder.buildUrl(config, key, queryParams)
        val headersToSign = linkedMapOf("host" to built.hostHeader)
        headersToSign.putAll(extraHeadersToSign)

        val signed = AwsSigV4Signer.sign(
            method = method,
            canonicalUriPath = built.canonicalPath,
            queryParams = queryParams,
            headersToSign = headersToSign,
            payloadHashHex = payloadHashHex,
            credentials = config.credentials,
            region = config.region,
            service = AwsSigV4Signer.SERVICE_S3,
            timestampUtc = clock()
        )

        val builder = Request.Builder()
            .url(built.fullUrl)
            .tag(S3RequestMeta::class.java, meta)
            .header("Host", built.hostHeader)
            .header("x-amz-date", signed.amzDate)
            .header("x-amz-content-sha256", signed.contentSha256)
            .header("Authorization", signed.authorization)

        if (config.credentials.sessionToken != null) {
            builder.header("x-amz-security-token", config.credentials.sessionToken!!)
        }
        for ((name, value) in extraHeadersToSign) {
            builder.header(name, value)
        }
        for ((name, value) in unsignedHeaders) {
            builder.header(name, value)
        }

        return builder.method(method, body).build()
    }

    private suspend inline fun <T> executeRequestWithRetry(
        crossinline requestBuilder: () -> Request,
        key: String?,
        crossinline onResponse: (Response) -> CipherSiloResult<T>
    ): CipherSiloResult<T> = executeWithS3Retry(
        policy = retryPolicy,
        sleep = sleepFn
    ) {
        try {
            val request = requestBuilder()
            client.newCall(request).awaitCancellable().use { response ->
                val retryAfter = if (response.code == 429 || response.code == 503) {
                    parseRetryAfterMs(response.header("Retry-After"))
                } else {
                    null
                }
                S3RetryAttempt(onResponse(response), retryAfterMs = retryAfter)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            S3RetryAttempt(CipherSiloResult.Failure(mapIoException(io)))
        } catch (t: Throwable) {
            S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure(t.message ?: "Unexpected storage failure", t)
                )
            )
        }
    }

    private fun mapHttpError(response: Response, key: String?): CipherSiloResult.Failure {
        val rawBody = try {
            response.body?.string().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val (xmlCode, xmlMessage) = if (rawBody.isNotBlank()) S3XmlParser.parseError(rawBody) else (null to null)
        val code = xmlCode ?: response.header("x-amz-error-code")
        val message = xmlMessage ?: response.message.ifBlank { "HTTP ${response.code}" }

        val error: CipherSiloError = when {
            code == "RequestTimeTooSkewed" ->
                CipherSiloError.AuthError.ClockSkew(diagnosticCode = code)
            code == "AuthorizationHeaderMalformed" ->
                CipherSiloError.AuthError.RegionMismatch(message = message, diagnosticCode = code)
            code in setOf("InvalidAccessKeyId", "SignatureDoesNotMatch", "InvalidSecurity") ->
                CipherSiloError.AuthError.InvalidCredentials(message = message, diagnosticCode = code)
            response.code == 403 ->
                CipherSiloError.AuthError.AccessDenied(
                    message = message,
                    diagnosticCode = code ?: "AccessDenied"
                )
            response.code == 404 && code == "NoSuchBucket" ->
                CipherSiloError.StorageError.BucketNotFound(message = message, diagnosticCode = code)
            response.code == 404 && key != null ->
                CipherSiloError.StorageError.ObjectNotFound(key)
            response.code == 400 && code == "EntityTooSmall" ->
                CipherSiloError.StorageError.MultipartPartTooSmall(message)
            else ->
                CipherSiloError.NetworkError.HttpFailure(
                    statusCode = response.code,
                    providerCode = code,
                    message = message
                )
        }
        return CipherSiloResult.Failure(error)
    }

    private suspend fun Call.awaitCancellable(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWith(Result.failure(e))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (!cont.isActive) {
                    response.close()
                    return
                }
                cont.resume(response)
            }
        })
    }

    private fun mapIoException(io: IOException): CipherSiloError = when {
        io is SocketTimeoutException -> CipherSiloError.NetworkError.Timeout(cause = io)
        io is SSLHandshakeException ||
            io is SSLException ||
            io.message?.contains("HANDSHAKE_FAILURE", ignoreCase = true) == true ||
            io.message?.contains("CIPHER_MISMATCH", ignoreCase = true) == true ->
            CipherSiloError.NetworkError.TlsHandshakeFailure(
                message = "TLS handshake failed (${io.javaClass.simpleName})",
                cause = io,
                diagnosticCode = io.javaClass.simpleName
            )
        io is UnknownHostException -> CipherSiloError.NetworkError.Offline(
            message = "Could not reach the endpoint URL.",
            diagnosticCode = "UnknownHostException"
        )
        io is ConnectException -> CipherSiloError.NetworkError.Offline(
            message = "Could not connect to the endpoint URL.",
            diagnosticCode = "ConnectException"
        )
        io is SocketException || io is EOFException || io is InterruptedIOException ->
            CipherSiloError.StorageError.IoFailure(
                message = io.message?.takeIf { it.isNotBlank() } ?: "Connection interrupted (${io.javaClass.simpleName})",
                cause = io
            )
        else -> CipherSiloError.StorageError.IoFailure(io.message ?: "Network I/O failure", io)
    }

    private fun streamingRequestBody(
        mediaType: MediaType,
        contentLength: Long,
        bodyProvider: () -> InputStream
    ): RequestBody = object : RequestBody() {
        override fun contentType(): MediaType = mediaType
        override fun contentLength(): Long = contentLength
        override fun isOneShot(): Boolean = false

        override fun writeTo(sink: BufferedSink) {
            bodyProvider().use { input ->
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    sink.write(buffer, 0, read)
                }
            }
        }
    }

    private fun byteArrayRequestBody(mediaType: MediaType, bytes: ByteArray): RequestBody =
        object : RequestBody() {
            override fun contentType(): MediaType = mediaType
            override fun contentLength(): Long = bytes.size.toLong()
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes)
            }
        }

    private fun emptyRequestBody(mediaType: MediaType): RequestBody =
        byteArrayRequestBody(mediaType, ByteArray(0))

    private fun parseHttpDate(header: String): Long? = try {
        DateTimeFormatter.RFC_1123_DATE_TIME.parse(header, Instant::from).toEpochMilli()
    } catch (_: Throwable) {
        null
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val APPLICATION_XML_VALUE = "application/xml"
        private val APPLICATION_XML = APPLICATION_XML_VALUE.toMediaType()
        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
