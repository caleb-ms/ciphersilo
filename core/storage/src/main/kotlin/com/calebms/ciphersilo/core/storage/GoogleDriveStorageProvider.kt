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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.coroutines.resume
import kotlin.random.Random

@Serializable
private data class DriveFileDto(
    val id: String = "",
    val name: String = "",
    val size: String? = null,
    val md5Checksum: String? = null,
    val modifiedTime: String? = null,
    val trashed: Boolean = false,
    val appProperties: Map<String, String>? = null
)

@Serializable
private data class DriveFileListDto(
    val files: List<DriveFileDto> = emptyList(),
    val nextPageToken: String? = null
)

@Serializable
private data class DriveUploadMetadataDto(
    val name: String,
    val parents: List<String>? = null,
    val appProperties: Map<String, String>? = null
)

@Serializable
private data class DriveErrorEnvelopeDto(
    val error: DriveErrorBodyDto? = null
)

@Serializable
private data class DriveErrorBodyDto(
    val code: Int? = null,
    val message: String? = null,
    val status: String? = null,
    val errors: List<DriveErrorDetailDto> = emptyList()
)

@Serializable
private data class DriveErrorDetailDto(
    val reason: String? = null,
    val message: String? = null
)

/**
 * Google Drive REST API v3 implementation of [StorageProvider] with zero Google Play Services.
 *
 * Security & protocol invariants:
 * - Uses hidden non-sensitive `drive.appdata` (`appDataFolder`) scope by default; switching to
 *   `drive.file` only requires providing a different [GoogleDriveSpaceConfig].
 * - Never logs access tokens, refresh tokens, or authorization codes.
 * - Zero `If-Match` / `If-None-Match` headers (enforced on the wire by [UsageLedgerInterceptor]).
 * - Caches `key → fileId` in memory and invalidates immediately on delete / 404 / trashed.
 * - Uses `multipart/related` uploads for files `<= 5 MiB` and `uploadType=resumable` for larger
 *   files; always upserts existing `fileId` so duplicate names never accumulate.
 * - Refreshes OAuth access tokens automatically once on `401`, invoking [onTokensUpdated] so
 *   callers persist rotated tokens in `KeystoreSecretStore`.
 */
class GoogleDriveStorageProvider(
    private val config: BucketConfig,
    private val spaceConfig: GoogleDriveSpaceConfig = GoogleDriveSpaceConfig.forRegion(config.region),
    baseHttpClient: OkHttpClient? = null,
    tokenClient: GoogleDriveTokenClient? = null,
    private val onTokensUpdated: (accessToken: String, refreshToken: String?) -> Unit = { _, _ -> },
    private val onUsageEvent: (UsageLedgerEvent) -> Unit = {},
    private val clock: () -> Instant = Instant::now,
    private val sourceTag: String = "google_drive",
    private val retryPolicy: S3RetryPolicy = S3RetryPolicy(),
    private val sleep: (suspend (Long) -> Unit)? = null,
    private val randomUnit: () -> Double = { Random.nextDouble() }
) : StorageProvider {

    override val supportsMultipartUploads: Boolean = false

    private val apiBaseUrl: String = config.endpointUrl.trim().trimEnd('/')
    private val clientId: String = config.credentials.accessKeyId.trim()
    private val clientSecret: String? = config.credentials.oauthClientSecret?.trim()?.takeIf { it.isNotEmpty() }
    @Volatile
    private var refreshToken: String = config.credentials.secretAccessKey.trim()
    @Volatile
    private var accessToken: String = config.credentials.sessionToken?.trim().orEmpty()

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val tokenRefreshMutex = Mutex()
    private val keyToFileId = ConcurrentHashMap<String, String>()

    private val rawHttpClient: OkHttpClient = baseHttpClient ?: defaultOkHttpClient()
    private val tokenClient: GoogleDriveTokenClient = tokenClient ?: OkHttpGoogleDriveTokenClient(rawHttpClient)

    private val client: OkHttpClient = rawHttpClient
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
            val probeUrl = "$apiBaseUrl/drive/v3/files".toHttpUrl().newBuilder()
                .addQueryParameter("spaces", spaceConfig.space)
                .addQueryParameter("q", "'${escapeDriveQueryValue(spaceConfig.parentId)}' in parents and trashed = false")
                .addQueryParameter("pageSize", "1")
                .addQueryParameter("fields", "files(id,name)")
                .build()

            val probeRes = executeAuthorizedWithRetry(
                meta = S3RequestMeta(StorageOpType.LIST_OBJECTS_V2, OperationClass.CLASS_B, sourceTag),
                requestFactory = { token ->
                    Request.Builder()
                        .url(probeUrl)
                        .header("Authorization", "Bearer $token")
                        .tag(S3RequestMeta::class.java, S3RequestMeta(StorageOpType.LIST_OBJECTS_V2, OperationClass.CLASS_B, sourceTag))
                        .get()
                        .build()
                },
                onResponse = { response ->
                    if (!response.isSuccessful) {
                        mapDriveHttpError(response, key = null)
                    } else {
                        CipherSiloResult.Success(Unit)
                    }
                }
            )
            if (probeRes is CipherSiloResult.Failure) {
                return@withContext probeRes
            }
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

    override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> =
        withContext(Dispatchers.IO) {
            val cachedId = keyToFileId[key]
            if (cachedId != null) {
                val url = "$apiBaseUrl/drive/v3/files/$cachedId".toHttpUrl().newBuilder()
                    .addQueryParameter("fields", HEAD_FIELDS)
                    .build()
                val direct = executeAuthorizedWithRetry(
                    meta = S3RequestMeta(StorageOpType.HEAD_OBJECT, OperationClass.CLASS_B, sourceTag),
                    requestFactory = { token ->
                        Request.Builder()
                            .url(url)
                            .header("Authorization", "Bearer $token")
                            .tag(S3RequestMeta::class.java, S3RequestMeta(StorageOpType.HEAD_OBJECT, OperationClass.CLASS_B, sourceTag))
                            .get()
                            .build()
                    },
                    onResponse = { response ->
                        when {
                            response.code == 404 -> CipherSiloResult.Success(null)
                            !response.isSuccessful -> mapDriveHttpError(response, key)
                            else -> {
                                val dto = decodeFileDto(response.body?.string().orEmpty())
                                if (dto == null || dto.trashed) {
                                    CipherSiloResult.Success(null)
                                } else {
                                    CipherSiloResult.Success(dto.toMetadata(key))
                                }
                            }
                        }
                    }
                )
                when (direct) {
                    is CipherSiloResult.Success -> {
                        if (direct.value != null) {
                            return@withContext direct
                        }
                        // Cached ID was deleted or trashed externally — invalidate and re-query.
                        keyToFileId.remove(key, cachedId)
                    }
                    is CipherSiloResult.Failure -> return@withContext direct
                }
            }

            when (val found = queryFileByKey(key)) {
                is CipherSiloResult.Success -> CipherSiloResult.Success(found.value?.toMetadata(key))
                is CipherSiloResult.Failure -> found
            }
        }

    override suspend fun listObjects(
        prefix: String,
        maxKeys: Int,
        continuationToken: String?
    ): CipherSiloResult<ObjectListPage> = withContext(Dispatchers.IO) {
        val pageSize = maxKeys.coerceIn(1, 1000)
        var token = continuationToken?.takeIf { it.isNotBlank() }

        while (true) {
            val urlBuilder = "$apiBaseUrl/drive/v3/files".toHttpUrl().newBuilder()
                .addQueryParameter("spaces", spaceConfig.space)
                .addQueryParameter("q", "'${escapeDriveQueryValue(spaceConfig.parentId)}' in parents and trashed = false")
                .addQueryParameter("pageSize", pageSize.toString())
                .addQueryParameter("fields", LIST_FIELDS)
            if (token != null) {
                urlBuilder.addQueryParameter("pageToken", token)
            }
            val url = urlBuilder.build()

            val pageRes = executeAuthorizedWithRetry(
                meta = S3RequestMeta(StorageOpType.LIST_OBJECTS_V2, OperationClass.CLASS_B, sourceTag),
                requestFactory = { bearer ->
                    Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $bearer")
                        .tag(S3RequestMeta::class.java, S3RequestMeta(StorageOpType.LIST_OBJECTS_V2, OperationClass.CLASS_B, sourceTag))
                        .get()
                        .build()
                },
                onResponse = { response ->
                    if (!response.isSuccessful) {
                        mapDriveHttpError(response, key = null)
                    } else {
                        val raw = response.body?.string().orEmpty()
                        val dto = runCatching { json.decodeFromString<DriveFileListDto>(raw) }
                            .getOrElse {
                                return@executeAuthorizedWithRetry CipherSiloResult.Failure(
                                    CipherSiloError.StorageError.IoFailure(
                                        "Failed to parse Google Drive file list.",
                                        it
                                    )
                                )
                            }
                        CipherSiloResult.Success(dto)
                    }
                }
            )

            val listDto = when (pageRes) {
                is CipherSiloResult.Success -> pageRes.value
                is CipherSiloResult.Failure -> return@withContext pageRes
            }

            val matched = mutableListOf<ObjectMetadata>()
            for (file in listDto.files) {
                if (file.id.isBlank() || file.trashed) continue
                val key = file.appProperties?.get(APP_PROP_KEY)?.takeIf { it.isNotEmpty() } ?: file.name
                if (key.isEmpty()) continue
                keyToFileId[key] = file.id
                if (prefix.isEmpty() || key.startsWith(prefix)) {
                    matched.add(file.toMetadata(key))
                }
            }

            val nextToken = listDto.nextPageToken?.takeIf { it.isNotBlank() }
            if (matched.isNotEmpty() || nextToken == null || prefix.isEmpty()) {
                return@withContext CipherSiloResult.Success(
                    ObjectListPage(
                        objects = matched,
                        nextContinuationToken = nextToken,
                        isTruncated = nextToken != null
                    )
                )
            }
            // Keep scanning when filtering by prefix and this page contained only unrelated files.
            token = nextToken
        }
        @Suppress("UNREACHABLE_CODE")
        CipherSiloResult.Success(ObjectListPage(emptyList(), null, false))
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
        var didReResolve = false
        while (true) {
            val fileId = when (val resolved = resolveFileId(key)) {
                is CipherSiloResult.Success -> resolved.value
                    ?: return@withContext CipherSiloResult.Failure(
                        CipherSiloError.StorageError.ObjectNotFound(key)
                    )
                is CipherSiloResult.Failure -> return@withContext resolved
            }

            val url = "$apiBaseUrl/drive/v3/files/$fileId".toHttpUrl().newBuilder()
                .addQueryParameter("alt", "media")
                .build()

            var authRefreshed = false
            val streamOutcome = executeWithS3Retry(
                policy = retryPolicy,
                sleep = sleep,
                randomUnit = randomUnit
            ) {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept-Encoding", "identity")
                    .tag(S3RequestMeta::class.java, S3RequestMeta(opType, OperationClass.CLASS_B, sourceTag))
                if (range != null) {
                    reqBuilder.header("Range", range.toHeaderValue())
                }
                val request = reqBuilder.get().build()

                try {
                    val response = client.newCall(request).awaitCancellable()
                    if (response.code == 401 && !authRefreshed) {
                        val failedToken = accessToken
                        response.close()
                        authRefreshed = true
                        when (val refreshRes = refreshTokenOnce(failedToken)) {
                            is CipherSiloResult.Success -> {
                                // Retry immediately with the rotated token.
                                val retryReqBuilder = Request.Builder()
                                    .url(url)
                                    .header("Authorization", "Bearer $accessToken")
                                    .header("Accept-Encoding", "identity")
                                    .tag(S3RequestMeta::class.java, S3RequestMeta(opType, OperationClass.CLASS_B, sourceTag))
                                if (range != null) {
                                    retryReqBuilder.header("Range", range.toHeaderValue())
                                }
                                val retryResp = client.newCall(retryReqBuilder.build()).awaitCancellable()
                                handleMediaResponse(retryResp, key, range)
                            }
                            is CipherSiloResult.Failure -> S3RetryAttempt(refreshRes)
                        }
                    } else {
                        handleMediaResponse(response, key, range)
                    }
                } catch (io: IOException) {
                    S3RetryAttempt(CipherSiloResult.Failure(mapIoException(io)))
                }
            }

            if (streamOutcome is CipherSiloResult.Failure &&
                streamOutcome.error is CipherSiloError.StorageError.ObjectNotFound &&
                !didReResolve
            ) {
                keyToFileId.remove(key, fileId)
                didReResolve = true
                continue
            }
            return@withContext streamOutcome
        }
        @Suppress("UNREACHABLE_CODE")
        CipherSiloResult.Failure(CipherSiloError.StorageError.ObjectNotFound(key))
    }

    private fun handleMediaResponse(
        response: Response,
        key: String,
        range: ByteRange?
    ): S3RetryAttempt<InputStream> {
        val retryAfter = parseRetryAfterMs(response.header("Retry-After"))
        if (range != null && response.code != 206) {
            response.use { resp ->
                if (resp.code == 200 || resp.code == 416) {
                    return S3RetryAttempt(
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
                return S3RetryAttempt(mapDriveHttpError(resp, key), retryAfterMs = retryAfter)
            }
        }
        if (!response.isSuccessful) {
            response.use { resp ->
                return S3RetryAttempt(mapDriveHttpError(resp, key), retryAfterMs = retryAfter)
            }
        }
        val body = response.body ?: run {
            response.close()
            return S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure("Empty response body from Google Drive")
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
        return S3RetryAttempt(CipherSiloResult.Success(stream))
    }

    override suspend fun putObject(
        key: String,
        contentLength: Long,
        contentType: String,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<ObjectMetadata> = withContext(Dispatchers.IO) {
        require(contentLength >= 0L) { "contentLength must be >= 0" }
        val existingId = when (val resolved = resolveFileId(key)) {
            is CipherSiloResult.Success -> resolved.value
            is CipherSiloResult.Failure -> return@withContext resolved
        }

        if (contentLength <= MULTIPART_THRESHOLD_BYTES) {
            val payload = try {
                bodyProvider().use { readAllBytes(it, contentLength.toInt()) }
            } catch (t: Throwable) {
                return@withContext CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure(redact(t.message ?: "Failed to read upload body"), t)
                )
            }
            return@withContext try {
                val res = uploadMultipart(
                    key = key,
                    existingFileId = existingId,
                    contentType = contentType,
                    payload = payload
                )
                // If cached fileId vanished externally, clear cache and create fresh object.
                if (existingId != null &&
                    res is CipherSiloResult.Failure &&
                    res.error is CipherSiloError.StorageError.ObjectNotFound
                ) {
                    keyToFileId.remove(key, existingId)
                    uploadMultipart(key = key, existingFileId = null, contentType = contentType, payload = payload)
                } else {
                    res
                }
            } finally {
                payload.fill(0)
            }
        }

        // Large files (> 5 MiB): Drive resumable upload session.
        val res = uploadResumable(
            key = key,
            existingFileId = existingId,
            contentType = contentType,
            contentLength = contentLength,
            bodyProvider = bodyProvider
        )
        if (existingId != null &&
            res is CipherSiloResult.Failure &&
            res.error is CipherSiloError.StorageError.ObjectNotFound
        ) {
            keyToFileId.remove(key, existingId)
            uploadResumable(
                key = key,
                existingFileId = null,
                contentType = contentType,
                contentLength = contentLength,
                bodyProvider = bodyProvider
            )
        } else {
            res
        }
    }

    private suspend fun uploadMultipart(
        key: String,
        existingFileId: String?,
        contentType: String,
        payload: ByteArray
    ): CipherSiloResult<ObjectMetadata> {
        val boundary = "ciphersilo_${UUID.randomUUID().toString().replace("-", "")}"
        val metadataJson = encodeMetadataJson(key = key, includeParents = existingFileId == null)
        val multipartBytes = buildMultipartRelatedBody(
            boundary = boundary,
            metadataJson = metadataJson,
            contentType = contentType,
            payload = payload
        )
        val url = if (existingFileId != null) {
            "$apiBaseUrl/upload/drive/v3/files/$existingFileId".toHttpUrl().newBuilder()
                .addQueryParameter("uploadType", "multipart")
                .addQueryParameter("fields", UPLOAD_FIELDS)
                .build()
        } else {
            "$apiBaseUrl/upload/drive/v3/files".toHttpUrl().newBuilder()
                .addQueryParameter("uploadType", "multipart")
                .addQueryParameter("fields", UPLOAD_FIELDS)
                .build()
        }
        val mediaType = "multipart/related; boundary=$boundary".toMediaType()
        val method = if (existingFileId != null) "PATCH" else "POST"

        return try {
            executeAuthorizedWithRetry(
                meta = S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag),
                requestFactory = { token ->
                    Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $token")
                        .tag(S3RequestMeta::class.java, S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag))
                        .method(method, byteArrayRequestBody(mediaType, multipartBytes))
                        .build()
                },
                onResponse = { response ->
                    if (!response.isSuccessful) {
                        mapDriveHttpError(response, key)
                    } else {
                        val dto = decodeFileDto(response.body?.string().orEmpty())
                        val newId = dto?.id?.takeIf { it.isNotBlank() } ?: existingFileId
                        if (newId != null) {
                            keyToFileId[key] = newId
                        }
                        CipherSiloResult.Success(
                            ObjectMetadata(
                                key = key,
                                contentLength = dto?.size?.toLongOrNull() ?: payload.size.toLong(),
                                etag = dto?.md5Checksum,
                                lastModifiedEpochMs = dto?.modifiedTime?.let(::parseIsoInstant)
                            )
                        )
                    }
                }
            )
        } finally {
            multipartBytes.fill(0)
        }
    }

    private suspend fun uploadResumable(
        key: String,
        existingFileId: String?,
        contentType: String,
        contentLength: Long,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<ObjectMetadata> {
        val initUrl = if (existingFileId != null) {
            "$apiBaseUrl/upload/drive/v3/files/$existingFileId".toHttpUrl().newBuilder()
                .addQueryParameter("uploadType", "resumable")
                .addQueryParameter("fields", UPLOAD_FIELDS)
                .build()
        } else {
            "$apiBaseUrl/upload/drive/v3/files".toHttpUrl().newBuilder()
                .addQueryParameter("uploadType", "resumable")
                .addQueryParameter("fields", UPLOAD_FIELDS)
                .build()
        }
        val method = if (existingFileId != null) "PATCH" else "POST"
        val metadataBytes = encodeMetadataJson(key = key, includeParents = existingFileId == null)
            .toByteArray(StandardCharsets.UTF_8)

        val sessionUriResult = executeAuthorizedWithRetry(
            meta = S3RequestMeta(StorageOpType.INIT_MULTIPART, OperationClass.CLASS_A, sourceTag),
            requestFactory = { token ->
                Request.Builder()
                    .url(initUrl)
                    .header("Authorization", "Bearer $token")
                    .header("X-Upload-Content-Type", contentType)
                    .header("X-Upload-Content-Length", contentLength.toString())
                    .tag(S3RequestMeta::class.java, S3RequestMeta(StorageOpType.INIT_MULTIPART, OperationClass.CLASS_A, sourceTag))
                    .method(method, byteArrayRequestBody(APPLICATION_JSON, metadataBytes))
                    .build()
            },
            onResponse = { response ->
                if (!response.isSuccessful) {
                    mapDriveHttpError(response, key)
                } else {
                    val location = response.header("Location")?.takeIf { it.isNotBlank() }
                        ?: return@executeAuthorizedWithRetry CipherSiloResult.Failure(
                            CipherSiloError.StorageError.IoFailure("Missing Location header from Google Drive resumable upload")
                        )
                    CipherSiloResult.Success(location)
                }
            }
        )

        val sessionUri = when (sessionUriResult) {
            is CipherSiloResult.Success -> sessionUriResult.value
            is CipherSiloResult.Failure -> return sessionUriResult
        }

        val mediaType = contentType.toMediaType()
        return executeAuthorizedWithRetry(
            meta = S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag),
            requestFactory = { token ->
                Request.Builder()
                    .url(sessionUri)
                    .header("Authorization", "Bearer $token")
                    .tag(S3RequestMeta::class.java, S3RequestMeta(StorageOpType.PUT_OBJECT, OperationClass.CLASS_A, sourceTag))
                    .put(streamingRequestBody(mediaType, contentLength, bodyProvider))
                    .build()
            },
            onResponse = { response ->
                if (!response.isSuccessful) {
                    mapDriveHttpError(response, key)
                } else {
                    val dto = decodeFileDto(response.body?.string().orEmpty())
                    val newId = dto?.id?.takeIf { it.isNotBlank() } ?: existingFileId
                    if (newId != null) {
                        keyToFileId[key] = newId
                    }
                    CipherSiloResult.Success(
                        ObjectMetadata(
                            key = key,
                            contentLength = dto?.size?.toLongOrNull() ?: contentLength,
                            etag = dto?.md5Checksum,
                            lastModifiedEpochMs = dto?.modifiedTime?.let(::parseIsoInstant)
                        )
                    )
                }
            }
        )
    }

    override suspend fun deleteObject(key: String): CipherSiloResult<Unit> =
        withContext(Dispatchers.IO) {
            val fileId = when (val resolved = resolveFileId(key)) {
                is CipherSiloResult.Success -> resolved.value ?: return@withContext CipherSiloResult.Success(Unit)
                is CipherSiloResult.Failure -> return@withContext resolved
            }
            val url = "$apiBaseUrl/drive/v3/files/$fileId"
            val result = executeAuthorizedWithRetry(
                meta = S3RequestMeta(StorageOpType.DELETE_OBJECT, OperationClass.FREE, sourceTag),
                requestFactory = { token ->
                    Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $token")
                        .tag(S3RequestMeta::class.java, S3RequestMeta(StorageOpType.DELETE_OBJECT, OperationClass.FREE, sourceTag))
                        .delete()
                        .build()
                },
                onResponse = { response ->
                    when {
                        response.isSuccessful || response.code == 404 -> CipherSiloResult.Success(Unit)
                        else -> mapDriveHttpError(response, key)
                    }
                }
            )
            if (result is CipherSiloResult.Success) {
                keyToFileId.remove(key, fileId)
            }
            result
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

    override suspend fun initiateMultipartUpload(key: String, contentType: String): CipherSiloResult<String> =
        CipherSiloResult.Failure(
            CipherSiloError.NetworkError.HttpFailure(
                statusCode = 501,
                providerCode = "NotImplemented",
                message = "Google Drive uses resumable upload sessions instead of S3 multipart uploads."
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
            message = "Google Drive uses resumable upload sessions instead of S3 multipart uploads."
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
            message = "Google Drive uses resumable upload sessions instead of S3 multipart uploads."
        )
    )

    override suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit> =
        CipherSiloResult.Success(Unit)

    private suspend fun resolveFileId(key: String): CipherSiloResult<String?> {
        keyToFileId[key]?.let { return CipherSiloResult.Success(it) }
        return when (val found = queryFileByKey(key)) {
            is CipherSiloResult.Success -> CipherSiloResult.Success(found.value?.id?.takeIf { it.isNotBlank() })
            is CipherSiloResult.Failure -> found
        }
    }

    private suspend fun queryFileByKey(key: String): CipherSiloResult<DriveFileDto?> {
        val escapedParent = escapeDriveQueryValue(spaceConfig.parentId)
        val escapedName = escapeDriveQueryValue(key)
        val url = "$apiBaseUrl/drive/v3/files".toHttpUrl().newBuilder()
            .addQueryParameter("spaces", spaceConfig.space)
            .addQueryParameter("q", "'$escapedParent' in parents and trashed = false and name = '$escapedName'")
            .addQueryParameter("pageSize", "10")
            .addQueryParameter("fields", LIST_FIELDS)
            .build()

        return executeAuthorizedWithRetry(
            meta = S3RequestMeta(StorageOpType.HEAD_OBJECT, OperationClass.CLASS_B, sourceTag),
            requestFactory = { token ->
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .tag(S3RequestMeta::class.java, S3RequestMeta(StorageOpType.HEAD_OBJECT, OperationClass.CLASS_B, sourceTag))
                    .get()
                    .build()
            },
            onResponse = { response ->
                if (!response.isSuccessful) {
                    mapDriveHttpError(response, key)
                } else {
                    val dto = runCatching { json.decodeFromString<DriveFileListDto>(response.body?.string().orEmpty()) }
                        .getOrNull()
                    val match = dto?.files?.firstOrNull { file ->
                        !file.trashed &&
                            file.id.isNotBlank() &&
                            (file.appProperties?.get(APP_PROP_KEY) == key || file.name == key)
                    }
                    if (match != null) {
                        keyToFileId[key] = match.id
                    } else {
                        keyToFileId.remove(key)
                    }
                    CipherSiloResult.Success(match)
                }
            }
        )
    }

    private suspend fun <T> executeAuthorizedWithRetry(
        meta: S3RequestMeta,
        requestFactory: (bearerToken: String) -> Request,
        onResponse: (Response) -> CipherSiloResult<T>
    ): CipherSiloResult<T> {
        var authRefreshed = false
        return executeWithS3Retry(
            policy = retryPolicy,
            sleep = sleep,
            randomUnit = randomUnit
        ) {
            val tokenUsed = accessToken
            val req = requestFactory(tokenUsed)
            try {
                val attempt = client.newCall(req).awaitCancellable().use { response ->
                    if (response.code == 401 && !authRefreshed) {
                        return@use null
                    }
                    val retryAfterMs = parseRetryAfterMs(response.header("Retry-After"))
                    S3RetryAttempt(onResponse(response), retryAfterMs = retryAfterMs)
                }
                if (attempt != null) {
                    return@executeWithS3Retry attempt
                }
                // HTTP 401: attempt exactly ONE synchronized token refresh and retry immediately.
                authRefreshed = true
                when (val refreshed = refreshTokenOnce(tokenUsed)) {
                    is CipherSiloResult.Success -> {
                        val retryReq = requestFactory(accessToken)
                        client.newCall(retryReq).awaitCancellable().use { retryResp ->
                            val retryAfterMs = parseRetryAfterMs(retryResp.header("Retry-After"))
                            S3RetryAttempt(onResponse(retryResp), retryAfterMs = retryAfterMs)
                        }
                    }
                    is CipherSiloResult.Failure -> S3RetryAttempt(refreshed)
                }
            } catch (io: IOException) {
                S3RetryAttempt(CipherSiloResult.Failure(mapIoException(io)))
            } catch (t: Throwable) {
                S3RetryAttempt(
                    CipherSiloResult.Failure(
                        CipherSiloError.StorageError.IoFailure(redact(t.message ?: "Unexpected Google Drive failure"), t)
                    )
                )
            }
        }
    }

    private suspend fun refreshTokenOnce(failedAccessToken: String): CipherSiloResult<Unit> =
        tokenRefreshMutex.withLock {
            // Skip duplicate refresh if a sibling coroutine already rotated the token.
            if (accessToken.isNotBlank() && accessToken != failedAccessToken) {
                return@withLock CipherSiloResult.Success(Unit)
            }
            if (refreshToken.isBlank()) {
                return@withLock CipherSiloResult.Failure(
                    CipherSiloError.AuthError.InvalidCredentials(
                        message = "Google Drive session expired. Please reconnect Google Drive.",
                        diagnosticCode = "NO_REFRESH_TOKEN"
                    )
                )
            }
            when (
                val res = tokenClient.refreshAccessToken(
                    clientId = clientId,
                    refreshToken = refreshToken,
                    clientSecret = clientSecret
                )
            ) {
                is CipherSiloResult.Success -> {
                    accessToken = res.value.accessToken
                    val updatedRefresh = res.value.refreshToken?.takeIf { it.isNotBlank() }
                    if (updatedRefresh != null) {
                        refreshToken = updatedRefresh
                    }
                    onTokensUpdated(accessToken, refreshToken)
                    CipherSiloResult.Success(Unit)
                }
                is CipherSiloResult.Failure -> res
            }
        }

    private fun mapDriveHttpError(response: Response, key: String?): CipherSiloResult.Failure {
        val rawBody = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
        val parsed = parseDriveError(response.code, rawBody, key, response.message)
        val redactedMsg = redact(parsed.message)
        val sanitized = when (parsed) {
            is CipherSiloError.AuthError.InvalidCredentials -> parsed.copy(message = redactedMsg)
            is CipherSiloError.AuthError.AccessDenied -> parsed.copy(message = redactedMsg)
            is CipherSiloError.StorageError.InsufficientRemoteStorage -> parsed.copy(message = redactedMsg)
            is CipherSiloError.StorageError.BucketNotFound -> parsed.copy(message = redactedMsg)
            is CipherSiloError.NetworkError.HttpFailure -> parsed.copy(message = redactedMsg)
            else -> parsed
        }
        return CipherSiloResult.Failure(sanitized)
    }

    private fun mapIoException(io: IOException): CipherSiloError = when {
        io is SocketTimeoutException -> CipherSiloError.NetworkError.Timeout(cause = io)
        io is SSLHandshakeException || io is SSLException ->
            CipherSiloError.NetworkError.TlsHandshakeFailure(
                message = "TLS handshake failed (${io.javaClass.simpleName})",
                cause = io,
                diagnosticCode = io.javaClass.simpleName
            )
        io is UnknownHostException -> CipherSiloError.NetworkError.Offline(
            message = "Could not reach Google Drive.",
            diagnosticCode = "UnknownHostException"
        )
        io is ConnectException -> CipherSiloError.NetworkError.Offline(
            message = "Could not connect to Google Drive.",
            diagnosticCode = "ConnectException"
        )
        else -> CipherSiloError.StorageError.IoFailure(redact(io.message ?: "Network I/O failure"), io)
    }

    private fun encodeMetadataJson(key: String, includeParents: Boolean): String {
        val appProps = if (APP_PROP_KEY.length + key.toByteArray(StandardCharsets.UTF_8).size <= APP_PROP_MAX_BYTES) {
            mapOf(APP_PROP_KEY to key)
        } else {
            null
        }
        return json.encodeToString(
            DriveUploadMetadataDto(
                name = key,
                parents = if (includeParents) listOf(spaceConfig.parentId) else null,
                appProperties = appProps
            )
        )
    }

    private fun decodeFileDto(raw: String): DriveFileDto? =
        if (raw.isBlank()) null else runCatching { json.decodeFromString<DriveFileDto>(raw) }.getOrNull()

    private fun DriveFileDto.toMetadata(key: String): ObjectMetadata = ObjectMetadata(
        key = key,
        contentLength = size?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
        etag = md5Checksum,
        lastModifiedEpochMs = modifiedTime?.let(::parseIsoInstant)
    )

    private fun redact(message: String): String = GoogleDriveOAuthHelper.redactTokens(
        message,
        accessToken,
        refreshToken,
        clientSecret
    )

    private suspend fun Call.awaitCancellable(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWith(Result.failure(e))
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

    private fun readAllBytes(input: InputStream, hint: Int): ByteArray {
        val out = ByteArrayOutputStream(hint.coerceIn(0, 64 * 1024))
        val buf = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun parseIsoInstant(raw: String): Long? = runCatching {
        Instant.parse(raw).toEpochMilli()
    }.getOrNull()

    companion object {
        const val MULTIPART_THRESHOLD_BYTES = 5L * 1024L * 1024L
        const val APP_PROP_KEY = "ciphersiloKey"
        private const val APP_PROP_MAX_BYTES = 124
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val HEAD_FIELDS = "id,name,size,md5Checksum,modifiedTime,appProperties,trashed"
        private const val LIST_FIELDS = "nextPageToken,files(id,name,size,md5Checksum,modifiedTime,appProperties,trashed)"
        private const val UPLOAD_FIELDS = "id,name,size,md5Checksum,modifiedTime"
        private val APPLICATION_JSON = "application/json; charset=utf-8".toMediaType()
        private val QUOTA_REASONS = setOf(
            "storageQuotaExceeded",
            "quotaExceeded",
            "dailyLimitExceeded",
            "userRateLimitExceeded"
        )
        private val parserJson = Json { ignoreUnknownKeys = true }

        internal fun escapeDriveQueryValue(value: String): String =
            value.replace("\\", "\\\\").replace("'", "\\'")

        internal fun buildMultipartRelatedBody(
            boundary: String,
            metadataJson: String,
            contentType: String,
            payload: ByteArray
        ): ByteArray {
            val out = ByteArrayOutputStream(metadataJson.length + payload.size + 256)
            val header = buildString {
                append("--").append(boundary).append("\r\n")
                append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                append(metadataJson).append("\r\n")
                append("--").append(boundary).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n\r\n")
            }
            val footer = "\r\n--$boundary--\r\n"
            out.write(header.toByteArray(StandardCharsets.UTF_8))
            out.write(payload)
            out.write(footer.toByteArray(StandardCharsets.UTF_8))
            return out.toByteArray()
        }

        /**
         * Pure HTTP status + Drive v3 JSON error body mapping (unit-testable).
         */
        fun parseDriveError(
            statusCode: Int,
            rawBody: String,
            key: String?,
            httpMessage: String = "HTTP $statusCode"
        ): CipherSiloError {
            val env = if (rawBody.isNotBlank()) {
                runCatching { parserJson.decodeFromString<DriveErrorEnvelopeDto>(rawBody) }.getOrNull()
            } else {
                null
            }
            val reason = env?.error?.errors?.firstOrNull()?.reason
            val message = env?.error?.message?.takeIf { it.isNotBlank() }
                ?: httpMessage.ifBlank { "HTTP $statusCode" }

            return when (statusCode) {
                401 -> CipherSiloError.AuthError.InvalidCredentials(
                    message = "Google Drive session expired or invalid. Please sign in again.",
                    diagnosticCode = reason ?: "HTTP_401"
                )
                403 -> if (reason == "storageQuotaExceeded" || reason == "quotaExceeded") {
                    CipherSiloError.StorageError.InsufficientRemoteStorage(
                        message = "Google Drive storage quota exceeded.",
                        diagnosticCode = reason
                    )
                } else if (reason in QUOTA_REASONS) {
                    CipherSiloError.NetworkError.HttpFailure(
                        statusCode = 403,
                        providerCode = reason,
                        message = message
                    )
                } else {
                    CipherSiloError.AuthError.AccessDenied(
                        message = message,
                        diagnosticCode = reason ?: "HTTP_403"
                    )
                }
                404 -> if (key != null) {
                    CipherSiloError.StorageError.ObjectNotFound(key)
                } else {
                    CipherSiloError.StorageError.BucketNotFound(
                        message = "Google Drive app data folder not accessible.",
                        diagnosticCode = reason ?: "HTTP_404"
                    )
                }
                507 -> CipherSiloError.StorageError.InsufficientRemoteStorage(
                    message = "Google Drive storage quota exceeded.",
                    diagnosticCode = reason ?: "HTTP_507"
                )
                else -> CipherSiloError.NetworkError.HttpFailure(
                    statusCode = statusCode,
                    providerCode = reason ?: "HTTP_$statusCode",
                    message = message
                )
            }
        }

        private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
