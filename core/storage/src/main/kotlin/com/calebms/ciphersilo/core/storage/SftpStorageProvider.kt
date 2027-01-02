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
import com.calebms.ciphersilo.core.model.SftpAuthMode
import com.calebms.ciphersilo.core.model.StorageOpType
import com.calebms.ciphersilo.core.model.StorageProvider
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.random.Random

/**
 * SSHJ-backed [StorageProvider] for SFTP / SSH servers (VPS, Synology/TrueNAS, OpenSSH, etc.).
 *
 * Security & interoperability invariants:
 * - Zero `PromiscuousVerifier` usage: connections strictly enforce TOFU SHA-256 host-key pinning
 *   via [PinnedSftpHostKeyVerifier], and first-contact discovery via [CapturingSftpHostKeyVerifier]
 *   always aborts before any credentials are transmitted.
 * - Passwords, private keys, and key passphrases are never written to disk, logged, or echoed into
 *   error messages.
 * - `putObject` creates parent directories idempotently, writes to a `.ciphersilo-*.tmp` sibling,
 *   and atomically renames into place (falling back to delete-then-rename only if the server rejects
 *   POSIX overwrite).
 * - `getObjectRange` seeks directly on [RemoteFile] without downloading the whole remote object.
 * - Vault layout (`vault.json`, `manifests/`, `blobs/`, `thumbs/`, `devices/`) matches S3/GCS/WebDAV.
 */
class SftpStorageProvider(
    private val config: BucketConfig,
    private val onUsageEvent: (UsageLedgerEvent) -> Unit = {},
    private val clock: () -> Instant = Instant::now,
    private val sourceTag: String = "sftp",
    private val retryPolicy: S3RetryPolicy = S3RetryPolicy(maxAttempts = 3),
    private val sleep: (suspend (Long) -> Unit)? = null,
    private val randomUnit: () -> Double = { Random.nextDouble() },
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val socketTimeoutMs: Int = DEFAULT_SOCKET_TIMEOUT_MS,
    private val keepAliveSeconds: Int = DEFAULT_KEEP_ALIVE_SECONDS
) : StorageProvider, Closeable {

    override val supportsMultipartUploads: Boolean = false

    private val endpoint: ParsedSftpEndpoint = SftpPathHelper.parseEndpointUrl(config.endpointUrl)
    private val rootPath: String = SftpPathHelper.normalizeRemoteRootPath(config.bucketName)
    private val username: String = config.credentials.accessKeyId.trim()
    private val secretList: List<String?> = listOf(
        config.credentials.secretAccessKey,
        config.credentials.sftpPrivateKeyPem,
        config.credentials.sftpPrivateKeyPassphrase
    )

    private val sessionLock = Any()
    private var sshClient: SSHClient? = null
    private var sftpClient: SFTPClient? = null
    private val knownDirs = ConcurrentHashMap.newKeySet<String>()

    override suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult> =
        withContext(Dispatchers.IO) {
            runWithRetry {
                val sftp = ensureSession()
                if (rootPath.isNotEmpty() && rootPath != "/") {
                    ensureDirectoryExists(sftp, rootPath)
                }
                val vaultPath = SftpPathHelper.resolveRemotePath(rootPath, CryptoConstants.VAULT_METADATA_KEY)
                val vaultAttrs = sftp.statExistence(vaultPath)
                recordUsage(StorageOpType.HEAD_OBJECT, OperationClass.CLASS_B, bytesUp = 0L, bytesDown = 0L)
                ConnectionProbeResult(
                    bucketReachable = true,
                    existingVaultDetected = vaultAttrs != null
                )
            }
        }

    override suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?> =
        withContext(Dispatchers.IO) {
            runWithRetry(remoteKey = key) {
                val remotePath = SftpPathHelper.resolveRemotePath(rootPath, key)
                val sftp = ensureSession()
                val attrs = sftp.statExistence(remotePath)
                recordUsage(StorageOpType.HEAD_OBJECT, OperationClass.CLASS_B, bytesUp = 0L, bytesDown = 0L)
                attrs?.let {
                    ObjectMetadata(
                        key = key,
                        contentLength = it.size,
                        etag = null,
                        lastModifiedEpochMs = it.mtime * 1_000L
                    )
                }
            }
        }

    override suspend fun listObjects(
        prefix: String,
        maxKeys: Int,
        continuationToken: String?
    ): CipherSiloResult<ObjectListPage> = withContext(Dispatchers.IO) {
        runWithRetry {
            val sftp = ensureSession()
            val cleanPrefix = prefix.trimStart('/')
            val rootToWalk = if (rootPath.isEmpty()) "." else rootPath
            val rootExists = sftp.statExistence(rootToWalk) != null
            val collected = mutableListOf<ObjectMetadata>()
            if (rootExists) {
                walkDirectoryRecursive(sftp, rootToWalk, collected)
            }
            recordUsage(StorageOpType.LIST_OBJECTS_V2, OperationClass.CLASS_B, bytesUp = 0L, bytesDown = 0L)

            val filtered = collected
                .filter { cleanPrefix.isEmpty() || it.key.startsWith(cleanPrefix) }
                .sortedBy { it.key }

            val startAfter = continuationToken?.takeIf { it.isNotEmpty() }
            val afterCursor = if (startAfter == null) {
                filtered
            } else {
                filtered.filter { it.key > startAfter }
            }
            val limit = maxKeys.coerceAtLeast(1)
            val page = afterCursor.take(limit)
            val truncated = afterCursor.size > limit
            val nextToken = if (truncated) page.lastOrNull()?.key else null
            ObjectListPage(
                objects = page,
                nextContinuationToken = nextToken,
                isTruncated = truncated
            )
        }
    }

    override suspend fun getObject(key: String): CipherSiloResult<InputStream> =
        withContext(Dispatchers.IO) {
            runWithRetry(remoteKey = key) {
                val remotePath = SftpPathHelper.resolveRemotePath(rootPath, key)
                val sftp = ensureSession()
                val remoteFile = sftp.open(remotePath, EnumSet.of(OpenMode.READ))
                val attrs = try {
                    remoteFile.fetchAttributes()
                } catch (t: Throwable) {
                    runCatching { remoteFile.close() }
                    throw t
                }
                SftpStreamingInputStream(
                    remoteFile = remoteFile,
                    startOffset = 0L,
                    maxBytes = attrs.size,
                    onClose = { bytesRead ->
                        recordUsage(
                            opType = StorageOpType.GET_OBJECT,
                            opClass = OperationClass.CLASS_B,
                            bytesUp = 0L,
                            bytesDown = bytesRead
                        )
                    }
                )
            }
        }

    override suspend fun getObjectRange(key: String, range: ByteRange): CipherSiloResult<InputStream> =
        withContext(Dispatchers.IO) {
            runWithRetry(remoteKey = key) {
                val remotePath = SftpPathHelper.resolveRemotePath(rootPath, key)
                val sftp = ensureSession()
                val remoteFile = sftp.open(remotePath, EnumSet.of(OpenMode.READ))
                val fileSize = try {
                    remoteFile.fetchAttributes().size
                } catch (t: Throwable) {
                    runCatching { remoteFile.close() }
                    throw t
                }
                val start = range.startInclusive
                if (start >= fileSize && fileSize > 0L) {
                    runCatching { remoteFile.close() }
                    throw EOFException("Requested range start $start exceeds file size $fileSize")
                }
                val available = (fileSize - start).coerceAtLeast(0L)
                val toRead = min(range.length, available)
                SftpStreamingInputStream(
                    remoteFile = remoteFile,
                    startOffset = start,
                    maxBytes = toRead,
                    onClose = { bytesRead ->
                        recordUsage(
                            opType = StorageOpType.GET_RANGE,
                            opClass = OperationClass.CLASS_B,
                            bytesUp = 0L,
                            bytesDown = bytesRead
                        )
                    }
                )
            }
        }

    override suspend fun putObject(
        key: String,
        contentLength: Long,
        contentType: String,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<ObjectMetadata> = withContext(Dispatchers.IO) {
        runWithRetry(remoteKey = key) {
            val remotePath = SftpPathHelper.resolveRemotePath(rootPath, key)
            val parentDir = SftpPathHelper.parentDirectoryOf(remotePath)
            val sftp = ensureSession()
            if (!parentDir.isNullOrEmpty() && parentDir != "/") {
                ensureDirectoryExists(sftp, parentDir)
            }

            val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
            val tmpPath = "$remotePath.ciphersilo-$suffix.tmp"
            var bytesWritten = 0L
            try {
                val openFlags = EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
                sftp.open(tmpPath, openFlags).use { remoteFile ->
                    bodyProvider().use { input ->
                        val buffer = ByteArray(IO_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            remoteFile.write(bytesWritten, buffer, 0, read)
                            bytesWritten += read
                        }
                    }
                }
                renameAtomicallyWithOverwriteFallback(sftp, tmpPath, remotePath)
            } catch (t: Throwable) {
                runCatching { sftp.rm(tmpPath) }
                throw t
            }

            recordUsage(
                opType = StorageOpType.PUT_OBJECT,
                opClass = OperationClass.CLASS_A,
                bytesUp = bytesWritten,
                bytesDown = 0L
            )
            ObjectMetadata(
                key = key,
                contentLength = bytesWritten,
                etag = null,
                lastModifiedEpochMs = clock().toEpochMilli()
            )
        }
    }

    override suspend fun initiateMultipartUpload(
        key: String,
        contentType: String
    ): CipherSiloResult<String> = CipherSiloResult.Failure(
        CipherSiloError.StorageError.IoFailure("Multipart uploads are not supported for SFTP")
    )

    override suspend fun uploadPart(
        key: String,
        uploadId: String,
        partNumber: Int,
        contentLength: Long,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<CompletedPart> = CipherSiloResult.Failure(
        CipherSiloError.StorageError.IoFailure("Multipart uploads are not supported for SFTP")
    )

    override suspend fun completeMultipartUpload(
        key: String,
        uploadId: String,
        parts: List<CompletedPart>
    ): CipherSiloResult<ObjectMetadata> = CipherSiloResult.Failure(
        CipherSiloError.StorageError.IoFailure("Multipart uploads are not supported for SFTP")
    )

    override suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit> =
        CipherSiloResult.Failure(
            CipherSiloError.StorageError.IoFailure("Multipart uploads are not supported for SFTP")
        )

    override suspend fun deleteObject(key: String): CipherSiloResult<Unit> =
        withContext(Dispatchers.IO) {
            runWithRetry(remoteKey = key) {
                val remotePath = SftpPathHelper.resolveRemotePath(rootPath, key)
                val sftp = ensureSession()
                try {
                    sftp.rm(remotePath)
                } catch (ex: SFTPException) {
                    if (ex.statusCode != Response.StatusCode.NO_SUCH_FILE) throw ex
                }
                recordUsage(StorageOpType.DELETE_OBJECT, OperationClass.FREE, bytesUp = 0L, bytesDown = 0L)
            }
        }

    override suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>> {
        val deleted = mutableListOf<String>()
        for (key in keys) {
            when (val res = deleteObject(key)) {
                is CipherSiloResult.Success -> deleted.add(key)
                is CipherSiloResult.Failure -> return res
            }
        }
        return CipherSiloResult.Success(deleted)
    }

    override fun close() {
        resetSession()
    }

    private suspend fun <T> runWithRetry(
        remoteKey: String? = null,
        block: () -> T
    ): CipherSiloResult<T> = executeWithS3Retry(
        policy = retryPolicy,
        sleep = { ms ->
            if (sleep != null) sleep(ms) else delay(ms)
        },
        randomUnit = randomUnit
    ) {
        try {
            S3RetryAttempt(CipherSiloResult.Success(block()))
        } catch (t: Throwable) {
            val mapped = SftpErrorMapper.map(
                throwable = t,
                secrets = secretList,
                remoteKey = remoteKey
            )
            if (isTransientRetryable(mapped)) {
                resetSession()
            }
            S3RetryAttempt(CipherSiloResult.Failure(mapped))
        }
    }

    private fun ensureSession(): SFTPClient = synchronized(sessionLock) {
        val existingSsh = sshClient
        val existingSftp = sftpClient
        if (existingSsh != null && existingSftp != null && existingSsh.isConnected && existingSsh.isAuthenticated) {
            return existingSftp
        }
        closeLocked()

        val pinnedRaw = config.credentials.sftpPinnedHostKeyFingerprint
        val ssh = SSHClient(DefaultConfig())
        ssh.connectTimeout = connectTimeoutMs
        ssh.timeout = socketTimeoutMs
        if (keepAliveSeconds > 0) {
            ssh.connection.keepAlive.keepAliveInterval = keepAliveSeconds
        }

        val capturingVerifier: CapturingSftpHostKeyVerifier?
        val pinningVerifier: PinnedSftpHostKeyVerifier?
        if (pinnedRaw.isNullOrBlank()) {
            capturingVerifier = CapturingSftpHostKeyVerifier()
            pinningVerifier = null
            ssh.addHostKeyVerifier(capturingVerifier)
        } else {
            capturingVerifier = null
            pinningVerifier = PinnedSftpHostKeyVerifier(pinnedRaw)
            ssh.addHostKeyVerifier(pinningVerifier)
        }

        try {
            try {
                ssh.connect(endpoint.host, endpoint.port)
            } catch (t: Throwable) {
                val capturedFp = capturingVerifier?.observedFingerprint
                if (capturedFp != null) {
                    throw SftpUntrustedHostKeyException(
                        host = endpoint.host,
                        port = endpoint.port,
                        keyAlgorithm = capturingVerifier.observedAlgorithm ?: "unknown",
                        fingerprintSha256 = capturedFp
                    )
                }
                if (pinningVerifier != null && pinningVerifier.mismatched) {
                    throw SftpHostKeyMismatchException(
                        host = endpoint.host,
                        port = endpoint.port,
                        expectedFingerprint = pinningVerifier.expected,
                        actualFingerprint = pinningVerifier.observedFingerprint ?: "unknown"
                    )
                }
                throw t
            }

            if (capturingVerifier != null) {
                throw SftpUntrustedHostKeyException(
                    host = endpoint.host,
                    port = endpoint.port,
                    keyAlgorithm = capturingVerifier.observedAlgorithm ?: "unknown",
                    fingerprintSha256 = capturingVerifier.observedFingerprint ?: "unknown"
                )
            }

            authenticate(ssh)
            val sftp = ssh.newSFTPClient()
            sshClient = ssh
            sftpClient = sftp
            sftp
        } catch (t: Throwable) {
            runCatching { ssh.disconnect() }
            runCatching { ssh.close() }
            throw t
        }
    }

    private fun authenticate(ssh: SSHClient) {
        when (config.credentials.sftpAuthMode) {
            SftpAuthMode.PASSWORD -> {
                ssh.authPassword(username, config.credentials.secretAccessKey)
            }
            SftpAuthMode.PRIVATE_KEY -> {
                val privateKey = config.credentials.sftpPrivateKeyPem
                    ?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("SSH private key is missing")
                val passphrase = config.credentials.sftpPrivateKeyPassphrase?.takeIf { it.isNotEmpty() }
                val passwordFinder = passphrase?.let { pass ->
                    object : PasswordFinder {
                        override fun reqPassword(resource: Resource<*>?): CharArray = pass.toCharArray()
                        override fun shouldRetry(resource: Resource<*>?): Boolean = false
                    }
                }
                val keyProvider = ssh.loadKeys(privateKey, null, passwordFinder)
                ssh.authPublickey(username, keyProvider)
            }
        }
    }

    private fun ensureDirectoryExists(sftp: SFTPClient, directoryPath: String) {
        val normalized = SftpPathHelper.normalizeRemoteRootPath(directoryPath)
        if (normalized.isEmpty() || normalized == "/" || knownDirs.contains(normalized)) return

        val isAbsolute = normalized.startsWith("/")
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        var current = if (isAbsolute) "" else ""
        for (segment in segments) {
            current = if (isAbsolute) "$current/$segment" else if (current.isEmpty()) segment else "$current/$segment"
            if (knownDirs.contains(current)) continue
            val existing = sftp.statExistence(current)
            if (existing != null) {
                if (existing.type != FileMode.Type.DIRECTORY) {
                    throw IOException("Remote path '$current' exists and is not a directory")
                }
                knownDirs.add(current)
            } else {
                try {
                    sftp.mkdir(current)
                    knownDirs.add(current)
                } catch (ex: SFTPException) {
                    val recheck = runCatching { sftp.statExistence(current) }.getOrNull()
                    if (recheck != null && recheck.type == FileMode.Type.DIRECTORY) {
                        knownDirs.add(current)
                    } else {
                        throw ex
                    }
                }
            }
        }
    }

    private fun renameAtomicallyWithOverwriteFallback(
        sftp: SFTPClient,
        tmpPath: String,
        targetPath: String
    ) {
        try {
            sftp.rename(tmpPath, targetPath)
        } catch (ex: SFTPException) {
            if (ex.statusCode == Response.StatusCode.FAILURE ||
                ex.statusCode == Response.StatusCode.OP_UNSUPPORTED
            ) {
                try {
                    sftp.rm(targetPath)
                } catch (rmEx: SFTPException) {
                    if (rmEx.statusCode != Response.StatusCode.NO_SUCH_FILE) throw ex
                }
                sftp.rename(tmpPath, targetPath)
            } else {
                throw ex
            }
        }
    }

    private fun walkDirectoryRecursive(
        sftp: SFTPClient,
        dirPath: String,
        out: MutableList<ObjectMetadata>
    ) {
        val entries = sftp.ls(dirPath)
        for (entry in entries) {
            val name = entry.name
            if (name == "." || name == "..") continue
            val fullPath = entry.path
            if (entry.isDirectory) {
                walkDirectoryRecursive(sftp, fullPath, out)
            } else if (entry.isRegularFile) {
                if (SftpPathHelper.isTemporaryArtifact(name)) continue
                val relativeKey = SftpPathHelper.toRelativeKey(rootPath, fullPath) ?: continue
                val attrs = entry.attributes
                out.add(
                    ObjectMetadata(
                        key = relativeKey,
                        contentLength = attrs.size,
                        etag = null,
                        lastModifiedEpochMs = attrs.mtime * 1_000L
                    )
                )
            }
        }
    }

    private fun resetSession() = synchronized(sessionLock) {
        closeLocked()
    }

    private fun closeLocked() {
        runCatching { sftpClient?.close() }
        sftpClient = null
        runCatching { sshClient?.disconnect() }
        runCatching { sshClient?.close() }
        sshClient = null
        knownDirs.clear()
    }

    private fun recordUsage(
        opType: StorageOpType,
        opClass: OperationClass,
        bytesUp: Long,
        bytesDown: Long
    ) {
        onUsageEvent(
            UsageLedgerEvent(
                eventId = UUID.randomUUID().toString(),
                timestampEpochMs = clock().toEpochMilli(),
                opType = opType,
                opClass = opClass,
                bytesUp = bytesUp,
                bytesDown = bytesDown,
                sourceTag = sourceTag
            )
        )
    }

    companion object {
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 20_000
        private const val DEFAULT_SOCKET_TIMEOUT_MS = 30_000
        private const val DEFAULT_KEEP_ALIVE_SECONDS = 30
        private const val IO_BUFFER_SIZE = 64 * 1024
    }
}

private class SftpStreamingInputStream(
    private val remoteFile: RemoteFile,
    startOffset: Long,
    private val maxBytes: Long,
    private val onClose: (bytesRead: Long) -> Unit
) : InputStream() {
    private var fileOffset: Long = startOffset
    private var remaining: Long = maxBytes
    private var totalRead: Long = 0L
    private var closed: Boolean = false
    private val singleByte = ByteArray(1)

    override fun read(): Int {
        val count = read(singleByte, 0, 1)
        return if (count <= 0) -1 else (singleByte[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw IOException("Stream is closed")
        if (len == 0) return 0
        if (remaining <= 0L) return -1
        val toRead = min(len.toLong(), remaining).toInt()
        val read = remoteFile.read(fileOffset, b, off, toRead)
        if (read <= 0) {
            remaining = 0L
            return -1
        }
        fileOffset += read
        remaining -= read
        totalRead += read
        return read
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            remoteFile.close()
        } finally {
            onClose(totalRead)
        }
    }
}
