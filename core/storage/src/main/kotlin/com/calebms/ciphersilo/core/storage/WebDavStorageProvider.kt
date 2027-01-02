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
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * Pure OkHttp implementation of [StorageProvider] for standard WebDAV servers (Nextcloud, ownCloud,
 * Synology NAS, Hetzner Storage Box, rclone, Apache/nginx).
 *
 * Security & interoperability invariants:
 * - HTTPS is enforced in release builds; plain HTTP is permitted only on localhost/LAN in debug.
 * - HTTP Basic Auth header is never logged or echoed into error messages.
 * - Zero `If-Match` / `If-None-Match` headers (enforced on the wire by [UsageLedgerInterceptor]).
 * - Ranged `GET` sends `Accept-Encoding: identity` and validates HTTP 206.
 * - `putObject` creates parent directories via idempotent `MKCOL`, writes to a `.ciphersilo-*.tmp`
 *   sibling, and atomically `MOVE`s with `Overwrite: T` (falling back to direct `PUT` if the server
 *   rejects `MOVE`).
 * - Vault layout (`vault.json`, `manifests/`, `blobs/`, `thumbs/`, `devices/`) matches S3/GCS.
 */
class WebDavStorageProvider(
    private val config: BucketConfig,
    allowInsecureHttp: Boolean = false,
    baseHttpClient: OkHttpClient? = null,
    private val onUsageEvent: (UsageLedgerEvent) -> Unit = {},
    private val clock: () -> Instant = Instant::now,
    private val sourceTag: String = "webdav",
    private val retryPolicy: S3RetryPolicy = S3RetryPolicy(),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val randomUnit: () -> Double = { Random.nextDouble() }
) : StorageProvider {

    override val supportsMultipartUploads: Boolean = false

    private val baseUrl: String = WebDavUrlHelper.validateAndNormalizeBaseUrl(
        rawUrl = config.endpointUrl,
        allowInsecureHttp = allowInsecureHttp
    )
    private val subfolder: String = WebDavUrlHelper.normalizeSubfolder(config.bucketName)
    private val vaultRootPath: String = WebDavUrlHelper.vaultRootPath(baseUrl, subfolder)
    private val authHeader: String = WebDavUrlHelper.basicAuthHeader(
        username = config.credentials.accessKeyId,
        password = config.credentials.secretAccessKey
    )

    private val knownCollections = ConcurrentHashMap.newKeySet<String>()
    private val supportsAtomicMove = AtomicBoolean(true)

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
            val rootUrl = WebDavUrlHelper.buildRootUrl(baseUrl, subfolder, trailingSlash = true)
            val rootProbe = propfind(
                url = rootUrl,
                depth = "0",
                keyForError = null
            )
            when (rootProbe) {
                is CipherSiloResult.Success -> {
                    when (val head = headObject(CryptoConstants.VAULT_METADATA_KEY)) {
                        is CipherSiloResult.Success -> CipherSiloResult.Success(
                            ConnectionProbeResult(
                                bucketReachable = true,
                                existingVaultDetected = head.value != null
                            )
                        )
                        is CipherSiloResult.Failure -> head
                    }
                }
                is CipherSiloResult.Failure -> {
                    val err = rootProbe.error
                    if (subfolder.isNotEmpty() && err is CipherSiloError.StorageError.BucketNotFound) {
                        // Vault subfolder doesn't exist yet — verify parent baseUrl is reachable.
                        val baseProbe = propfind(
                            url = WebDavUrlHelper.buildCollectionUrl(baseUrl, ""),
                            depth = "0",
                            keyForError = null
                        )
                        return@withContext when (baseProbe) {
                            is CipherSiloResult.Success -> CipherSiloResult.Success(
                                ConnectionProbeResult(
                                    bucketReachable = true,
                                    existingVaultDetected = false
                                )
                            )
                            is CipherSiloResult.Failure -> baseProbe
                        }
                    }
                    rootProbe
                }
            }
        }

    override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> =
        withContext(Dispatchers.IO) {
            val cleanKey = WebDavUrlHelper.normalizeObjectKey(key)
            val url = WebDavUrlHelper.buildObjectUrl(baseUrl, subfolder, cleanKey)
            executeWithRetry {
                val request = baseRequestBuilder(
                    url = url,
                    meta = S3RequestMeta(StorageOpType.HEAD_OBJECT, OperationClass.CLASS_B, sourceTag)
                ).head().build()
                executeCallForRetry(request, cleanKey) { response ->
                    when {
                        response.code == 404 -> CipherSiloResult.Success(null)
                        !response.isSuccessful -> mapHttpError(response, cleanKey)
                        else -> CipherSiloResult.Success(
                            ObjectMetadata(
                                key = cleanKey,
                                contentLength = response.header("Content-Length")?.toLongOrNull() ?: 0L,
                                etag = response.header("ETag")?.removePrefix("W/")?.trim('"'),
                                lastModifiedEpochMs = response.header("Last-Modified")?.let(::parseHttpDate)
                            )
                        )
                    }
                }
            }
        }

    override suspend fun listObjects(
        prefix: String,
        maxKeys: Int,
        continuationToken: String?
    ): CipherSiloResult<ObjectListPage> = withContext(Dispatchers.IO) {
        val cleanPrefix = prefix.trim().trimStart('/')
        val startDir = if (cleanPrefix.endsWith('/')) {
            cleanPrefix.trimEnd('/')
        } else if (cleanPrefix.contains('/')) {
            cleanPrefix.substringBeforeLast('/')
        } else {
            ""
        }

        val queue = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        queue.add(startDir)
        val collected = mutableListOf<ObjectMetadata>()

        while (queue.isNotEmpty()) {
            val currentDir = queue.removeFirst()
            if (!visited.add(currentDir)) continue

            val dirUrl = WebDavUrlHelper.buildObjectUrl(
                baseUrl = baseUrl,
                subfolder = subfolder,
                key = currentDir,
                trailingSlash = true
            )
            val reqPath = if (currentDir.isEmpty()) {
                vaultRootPath
            } else {
                WebDavXmlParser.normalizeComparablePath("$vaultRootPath/$currentDir")
            }

            val xmlResult = propfind(url = dirUrl, depth = "1", keyForError = currentDir.ifEmpty { null })
            val xml = when (xmlResult) {
                is CipherSiloResult.Success -> xmlResult.value
                is CipherSiloResult.Failure -> {
                    val err = xmlResult.error
                    if (err is CipherSiloError.StorageError.ObjectNotFound ||
                        err is CipherSiloError.StorageError.BucketNotFound
                    ) {
                        // Missing prefix collection behaves like an empty S3 prefix listing.
                        continue
                    }
                    return@withContext xmlResult
                }
            }

            val entries = try {
                WebDavXmlParser.parsePropfindMultiStatus(xml, requestPath = reqPath)
            } catch (t: Throwable) {
                return@withContext CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure(
                        redact(t.message ?: "Failed to parse WebDAV directory listing"),
                        t
                    )
                )
            }

            for (entry in entries) {
                val relKey = WebDavXmlParser.resolveRelativeVaultKey(entry.decodedPath, vaultRootPath)
                    ?: continue
                if (isAtomicTempKey(relKey)) continue
                if (entry.isCollection) {
                    if (cleanPrefix.isEmpty() || relKey.startsWith(cleanPrefix) || cleanPrefix.startsWith("$relKey/")) {
                        queue.add(relKey)
                    }
                } else if (relKey.startsWith(cleanPrefix)) {
                    collected.add(
                        ObjectMetadata(
                            key = relKey,
                            contentLength = entry.contentLength,
                            etag = entry.etag,
                            lastModifiedEpochMs = entry.lastModifiedEpochMs
                        )
                    )
                }
            }
        }

        collected.sortBy { it.key }
        val limit = maxKeys.coerceIn(1, 1000)
        val startOffset = continuationToken?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (startOffset >= collected.size) {
            return@withContext CipherSiloResult.Success(
                ObjectListPage(objects = emptyList(), nextContinuationToken = null, isTruncated = false)
            )
        }
        val endOffset = minOf(startOffset + limit, collected.size)
        val isTruncated = endOffset < collected.size
        val nextToken = if (isTruncated) endOffset.toString() else null

        CipherSiloResult.Success(
            ObjectListPage(
                objects = collected.subList(startOffset, endOffset).toList(),
                nextContinuationToken = nextToken,
                isTruncated = isTruncated
            )
        )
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
        val cleanKey = WebDavUrlHelper.normalizeObjectKey(key)
        val url = WebDavUrlHelper.buildObjectUrl(baseUrl, subfolder, cleanKey)

        executeWithRetry {
            val builder = baseRequestBuilder(
                url = url,
                meta = S3RequestMeta(opType, OperationClass.CLASS_B, sourceTag)
            ).header("Accept-Encoding", "identity")
            if (range != null) {
                builder.header("Range", range.toHeaderValue())
            }
            val request = builder.get().build()

            try {
                val response = client.newCall(request).awaitCancellable()
                if (range != null && response.code != 206) {
                    val retryAfter = parseRetryAfterMs(response.header("Retry-After"))
                    response.use { resp ->
                        if (resp.code == 200 || resp.code == 416) {
                            return@executeWithRetry S3RetryAttempt(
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
                        return@executeWithRetry S3RetryAttempt(
                            mapHttpError(resp, cleanKey),
                            retryAfterMs = retryAfter
                        )
                    }
                }
                if (!response.isSuccessful) {
                    val retryAfter = parseRetryAfterMs(response.header("Retry-After"))
                    response.use { resp ->
                        return@executeWithRetry S3RetryAttempt(
                            mapHttpError(resp, cleanKey),
                            retryAfterMs = retryAfter
                        )
                    }
                }
                val body = response.body ?: run {
                    response.close()
                    return@executeWithRetry S3RetryAttempt(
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
        val cleanKey = WebDavUrlHelper.normalizeObjectKey(key)
        val mediaType = contentType.toMediaType()

        // Buffer small payloads once so retries and MOVE -> direct PUT fallback are always replayable.
        val bufferedBytes: ByteArray? = if (contentLength <= REPLAY_BUFFER_LIMIT_BYTES) {
            try {
                bodyProvider().use { readAllBytes(it, contentLength.toInt()) }
            } catch (t: Throwable) {
                return@withContext CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure(redact(t.message ?: "Failed to read upload body"), t)
                )
            }
        } else {
            null
        }

        val effectiveLength = bufferedBytes?.size?.toLong() ?: contentLength
        val replayProvider: () -> InputStream = if (bufferedBytes != null) {
            { bufferedBytes.inputStream() }
        } else {
            bodyProvider
        }

        try {
            when (val mkResult = ensureParentCollections(cleanKey)) {
                is CipherSiloResult.Failure -> return@withContext mkResult
                is CipherSiloResult.Success -> Unit
            }

            val targetUrl = WebDavUrlHelper.buildObjectUrl(baseUrl, subfolder, cleanKey)

            if (supportsAtomicMove.get()) {
                val tmpKey = "$cleanKey.ciphersilo-${UUID.randomUUID().toString().take(8)}.tmp"
                val tmpUrl = WebDavUrlHelper.buildObjectUrl(baseUrl, subfolder, tmpKey)

                val putTmpResult = performPut(
                    url = tmpUrl,
                    key = cleanKey,
                    mediaType = mediaType,
                    contentLength = effectiveLength,
                    bodyProvider = replayProvider,
                    allowMkcolRetry = true
                )
                if (putTmpResult is CipherSiloResult.Failure) {
                    return@withContext putTmpResult
                }

                when (val moveResult = moveObject(tmpUrl, targetUrl, cleanKey)) {
                    is CipherSiloResult.Success -> {
                        return@withContext CipherSiloResult.Success(
                            ObjectMetadata(
                                key = cleanKey,
                                contentLength = effectiveLength,
                                etag = moveResult.value ?: (putTmpResult as CipherSiloResult.Success).value.etag
                            )
                        )
                    }
                    is CipherSiloResult.Failure -> {
                        // Best-effort cleanup of temp sibling before deciding whether to fallback.
                        bestEffortDeleteUrl(tmpUrl)
                        val moveErr = moveResult.error
                        val moveUnsupported = moveErr is CipherSiloError.AuthError.AccessDenied ||
                            (moveErr is CipherSiloError.NetworkError.HttpFailure &&
                                moveErr.statusCode in MOVE_FALLBACK_STATUSES)
                        if (!moveUnsupported) {
                            return@withContext moveResult
                        }
                        supportsAtomicMove.set(false)
                    }
                }
            }

            // Direct PUT fallback when MOVE is rejected/unsupported by the WebDAV server.
            performPut(
                url = targetUrl,
                key = cleanKey,
                mediaType = mediaType,
                contentLength = effectiveLength,
                bodyProvider = replayProvider,
                allowMkcolRetry = true
            )
        } finally {
            bufferedBytes?.fill(0)
        }
    }

    override suspend fun initiateMultipartUpload(
        key: String,
        contentType: String
    ): CipherSiloResult<String> = CipherSiloResult.Failure(
        CipherSiloError.NetworkError.HttpFailure(
            statusCode = 501,
            providerCode = "NotImplemented",
            message = "WebDAV does not support S3 multipart uploads."
        )
    )

    override suspend fun uploadPart(
        key: String,
        uploadId: String,
        partNumber: Int,
        contentLength: Long,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<CompletedPart> = CipherSiloResult.Failure(
        CipherSiloError.NetworkError.HttpFailure(
            statusCode = 501,
            providerCode = "NotImplemented",
            message = "WebDAV does not support S3 multipart uploads."
        )
    )

    override suspend fun completeMultipartUpload(
        key: String,
        uploadId: String,
        parts: List<CompletedPart>
    ): CipherSiloResult<ObjectMetadata> = CipherSiloResult.Failure(
        CipherSiloError.NetworkError.HttpFailure(
            statusCode = 501,
            providerCode = "NotImplemented",
            message = "WebDAV does not support S3 multipart uploads."
        )
    )

    override suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit> =
        CipherSiloResult.Success(Unit)

    override suspend fun deleteObject(key: String): CipherSiloResult<Unit> =
        withContext(Dispatchers.IO) {
            val cleanKey = WebDavUrlHelper.normalizeObjectKey(key)
            val url = WebDavUrlHelper.buildObjectUrl(baseUrl, subfolder, cleanKey)
            executeWithRetry {
                val request = baseRequestBuilder(
                    url = url,
                    meta = S3RequestMeta(StorageOpType.DELETE_OBJECT, OperationClass.FREE, sourceTag)
                ).delete().build()
                executeCallForRetry(request, cleanKey) { response ->
                    when {
                        response.isSuccessful || response.code == 404 -> CipherSiloResult.Success(Unit)
                        else -> mapHttpError(response, cleanKey)
                    }
                }
            }
        }

    override suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>> =
        withContext(Dispatchers.IO) {
            if (keys.isEmpty()) return@withContext CipherSiloResult.Success(emptyList())
            val deleted = mutableListOf<String>()
            for (key in keys) {
                when (val res = deleteObject(key)) {
                    is CipherSiloResult.Success -> deleted.add(key)
                    is CipherSiloResult.Failure -> return@withContext res
                }
            }
            CipherSiloResult.Success(deleted)
        }

    private suspend fun performPut(
        url: String,
        key: String,
        mediaType: MediaType,
        contentLength: Long,
        bodyProvider: () -> InputStream,
        allowMkcolRetry: Boolean
    ): CipherSiloResult<ObjectMetadata> {
        var didRecreateParents = false
        return executeWithRetry {
            val body = streamingRequestBody(mediaType, contentLength, bodyProvider)
            val request = baseRequestBuilder(
                url = url,
                meta = S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag)
            ).put(body).build()

            val attempt = executeCallForRetry(request, key) { response ->
                if (!response.isSuccessful) {
                    mapHttpError(response, key)
                } else {
                    CipherSiloResult.Success(
                        ObjectMetadata(
                            key = key,
                            contentLength = contentLength,
                            etag = response.header("ETag")?.removePrefix("W/")?.trim('"')
                        )
                    )
                }
            }

            // If parent folder vanished externally (409 Conflict), recreate parents once and retry PUT.
            val err = attempt.result.errorOrNull()
            if (allowMkcolRetry &&
                !didRecreateParents &&
                err is CipherSiloError.NetworkError.HttpFailure &&
                err.statusCode == 409
            ) {
                didRecreateParents = true
                knownCollections.clear()
                val mkRes = ensureParentCollections(key)
                if (mkRes is CipherSiloResult.Failure) {
                    return@executeWithRetry S3RetryAttempt(mkRes)
                }
                val retryBody = streamingRequestBody(mediaType, contentLength, bodyProvider)
                val retryReq = baseRequestBuilder(
                    url = url,
                    meta = S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag)
                ).put(retryBody).build()
                return@executeWithRetry executeCallForRetry(retryReq, key) { response ->
                    if (!response.isSuccessful) {
                        mapHttpError(response, key)
                    } else {
                        CipherSiloResult.Success(
                            ObjectMetadata(
                                key = key,
                                contentLength = contentLength,
                                etag = response.header("ETag")?.removePrefix("W/")?.trim('"')
                            )
                        )
                    }
                }
            }

            attempt
        }
    }

    private suspend fun moveObject(
        sourceUrl: String,
        destUrl: String,
        key: String
    ): CipherSiloResult<String?> = executeWithRetry {
        val request = baseRequestBuilder(
            url = sourceUrl,
            meta = S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag)
        )
            .header("Destination", destUrl)
            .header("Overwrite", "T")
            .method("MOVE", null)
            .build()

        executeCallForRetry(request, key) { response ->
            if (!response.isSuccessful) {
                mapHttpError(response, key)
            } else {
                CipherSiloResult.Success(response.header("ETag")?.removePrefix("W/")?.trim('"'))
            }
        }
    }

    private suspend fun ensureParentCollections(key: String): CipherSiloResult<Unit> {
        val collections = WebDavUrlHelper.parentCollectionPaths(subfolder, key)
        for (relPath in collections) {
            if (relPath in knownCollections) continue
            val url = WebDavUrlHelper.buildCollectionUrl(baseUrl, relPath)
            val result = executeWithRetry {
                val request = baseRequestBuilder(
                    url = url,
                    meta = S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag)
                ).method("MKCOL", null).build()

                executeCallForRetry(request, relPath) { response ->
                    when (response.code) {
                        200, 201, 204, 301, 302, 405 -> CipherSiloResult.Success(Unit)
                        else -> mapHttpError(response, relPath)
                    }
                }
            }
            when (result) {
                is CipherSiloResult.Success -> knownCollections.add(relPath)
                is CipherSiloResult.Failure -> {
                    // Some servers return 409/403 when an ancestor already exists or isn't creatable
                    // at intermediate path; if it's 409 on an already-created parent, verify via PROPFIND.
                    val err = result.error
                    if (err is CipherSiloError.NetworkError.HttpFailure && err.statusCode == 409) {
                        val exists = propfind(url, depth = "0", keyForError = null)
                        if (exists is CipherSiloResult.Success) {
                            knownCollections.add(relPath)
                            continue
                        }
                    }
                    return result
                }
            }
        }
        return CipherSiloResult.Success(Unit)
    }

    private suspend fun propfind(
        url: String,
        depth: String,
        keyForError: String?
    ): CipherSiloResult<String> = executeWithRetry {
        val body = byteArrayRequestBody(APPLICATION_XML, PROPFIND_BODY)
        val request = baseRequestBuilder(
            url = url,
            meta = S3RequestMeta(StorageOpType.LIST_OBJECTS_V2, OperationClass.CLASS_A, sourceTag)
        )
            .header("Depth", depth)
            .method("PROPFIND", body)
            .build()

        executeCallForRetry(request, keyForError) { response ->
            if (response.code == 207 || response.isSuccessful) {
                CipherSiloResult.Success(response.body?.string().orEmpty())
            } else {
                mapHttpError(response, keyForError)
            }
        }
    }

    private suspend fun bestEffortDeleteUrl(url: String) {
        runCatching {
            val request = baseRequestBuilder(
                url = url,
                meta = S3RequestMeta(StorageOpType.DELETE_OBJECT, OperationClass.FREE, sourceTag)
            ).delete().build()
            client.newCall(request).awaitCancellable().close()
        }
    }

    private fun baseRequestBuilder(url: String, meta: S3RequestMeta): Request.Builder =
        Request.Builder()
            .url(url)
            .tag(S3RequestMeta::class.java, meta)
            .header("Authorization", authHeader)

    private suspend fun <T> executeWithRetry(
        block: suspend (attempt: Int) -> S3RetryAttempt<T>
    ): CipherSiloResult<T> = executeWithS3Retry(
        policy = retryPolicy,
        sleep = sleep,
        randomUnit = randomUnit,
        block = block
    )

    private suspend fun <T> executeCallForRetry(
        request: Request,
        key: String?,
        onResponse: (Response) -> CipherSiloResult<T>
    ): S3RetryAttempt<T> = try {
        client.newCall(request).awaitCancellable().use { response ->
            val retryAfterMs = parseRetryAfterMs(response.header("Retry-After"))
            S3RetryAttempt(onResponse(response), retryAfterMs = retryAfterMs)
        }
    } catch (io: IOException) {
        S3RetryAttempt(CipherSiloResult.Failure(mapIoException(io)))
    } catch (t: Throwable) {
        S3RetryAttempt(
            CipherSiloResult.Failure(
                CipherSiloError.StorageError.IoFailure(redact(t.message ?: "Unexpected WebDAV failure"), t)
            )
        )
    }

    private fun mapHttpError(response: Response, key: String?): CipherSiloResult.Failure {
        val cleanMsg = redact(response.message.ifBlank { "HTTP ${response.code}" })
        return CipherSiloResult.Failure(mapWebDavStatusCode(response.code, key, cleanMsg))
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
            message = "Could not reach the WebDAV server URL.",
            diagnosticCode = "UnknownHostException"
        )
        io is ConnectException -> CipherSiloError.NetworkError.Offline(
            message = "Could not connect to the WebDAV server URL.",
            diagnosticCode = "ConnectException"
        )
        else -> CipherSiloError.StorageError.IoFailure(redact(io.message ?: "Network I/O failure"), io)
    }

    private fun redact(message: String): String = WebDavUrlHelper.redactCredentials(
        message = message,
        username = config.credentials.accessKeyId,
        password = config.credentials.secretAccessKey
    )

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

    private fun readAllBytes(input: InputStream, expectedSizeHint: Int): ByteArray {
        val out = ByteArrayOutputStream(expectedSizeHint.coerceIn(0, 64 * 1024))
        val buf = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun parseHttpDate(header: String): Long? = try {
        DateTimeFormatter.RFC_1123_DATE_TIME.parse(header, Instant::from).toEpochMilli()
    } catch (_: Throwable) {
        null
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val REPLAY_BUFFER_LIMIT_BYTES = 2L * 1024L * 1024L
        private val APPLICATION_XML = "application/xml; charset=utf-8".toMediaType()
        private val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getetag/>
                <d:getlastmodified/>
              </d:prop>
            </d:propfind>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        private val MOVE_FALLBACK_STATUSES = setOf(400, 405, 501)
        private val ATOMIC_TMP_REGEX = Regex("""\.ciphersilo-[0-9a-f]{8}\.tmp$""")

        internal fun isAtomicTempKey(key: String): Boolean = ATOMIC_TMP_REGEX.containsMatchIn(key)

        /**
         * Pure HTTP status → [CipherSiloError] mapping for WebDAV operations (unit-testable).
         */
        fun mapWebDavStatusCode(
            statusCode: Int,
            key: String?,
            message: String = "HTTP $statusCode"
        ): CipherSiloError = when (statusCode) {
            401 -> CipherSiloError.AuthError.InvalidCredentials(
                message = "WebDAV authentication failed. Check your username and App Password.",
                diagnosticCode = "HTTP_401"
            )
            403 -> CipherSiloError.AuthError.AccessDenied(
                message = "WebDAV access denied for this path.",
                diagnosticCode = "HTTP_403"
            )
            404 -> if (key != null) {
                CipherSiloError.StorageError.ObjectNotFound(key)
            } else {
                CipherSiloError.StorageError.BucketNotFound(
                    message = "WebDAV path not found.",
                    diagnosticCode = "HTTP_404"
                )
            }
            405 -> CipherSiloError.NetworkError.HttpFailure(
                statusCode = 405,
                providerCode = "MethodNotAllowed",
                message = message
            )
            409 -> CipherSiloError.NetworkError.HttpFailure(
                statusCode = 409,
                providerCode = "Conflict",
                message = message
            )
            507 -> CipherSiloError.StorageError.InsufficientRemoteStorage(
                message = "WebDAV storage is full (HTTP 507 Insufficient Storage).",
                diagnosticCode = "HTTP_507"
            )
            else -> CipherSiloError.NetworkError.HttpFailure(
                statusCode = statusCode,
                providerCode = "HTTP_$statusCode",
                message = message
            )
        }

        private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
