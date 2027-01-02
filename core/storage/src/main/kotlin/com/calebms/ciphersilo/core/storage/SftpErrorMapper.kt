package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.CipherSiloError
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Maps SSHJ / SFTP exceptions to typed [CipherSiloError] instances while scrubbing passwords,
 * private keys, and passphrases from every error message.
 */
internal object SftpErrorMapper {

    private val DISK_FULL_MARKERS = listOf(
        "no space",
        "disk full",
        "quota",
        "out of space",
        "filesystem full"
    )

    fun map(
        throwable: Throwable,
        secrets: List<String?> = emptyList(),
        remoteKey: String? = null,
        isBucketRootCheck: Boolean = false
    ): CipherSiloError {
        val safeMessage = SftpPathHelper.redactSecrets(throwable.message, secrets)
        return when (throwable) {
            is SftpUntrustedHostKeyException -> CipherSiloError.AuthError.UntrustedHostKey(
                host = throwable.host,
                port = throwable.port,
                keyAlgorithm = throwable.keyAlgorithm,
                fingerprintSha256 = throwable.fingerprintSha256
            )
            is SftpHostKeyMismatchException -> CipherSiloError.AuthError.HostKeyMismatch(
                host = throwable.host,
                port = throwable.port,
                expectedFingerprint = throwable.expectedFingerprint,
                actualFingerprint = throwable.actualFingerprint
            )
            is UserAuthException -> CipherSiloError.AuthError.InvalidCredentials(
                message = "SFTP authentication failed. Check your username, password, or SSH private key.",
                diagnosticCode = "SftpAuthFailed"
            )
            is SFTPException -> mapSftpStatus(
                statusCode = throwable.statusCode,
                safeMessage = safeMessage,
                cause = throwable,
                remoteKey = remoteKey,
                isBucketRootCheck = isBucketRootCheck
            )
            is SocketTimeoutException -> CipherSiloError.NetworkError.Timeout(
                message = "SFTP connection timed out.",
                cause = throwable
            )
            is UnknownHostException -> CipherSiloError.NetworkError.Offline(
                message = "Could not resolve SFTP hostname.",
                diagnosticCode = "UnknownHostException"
            )
            is ConnectException -> CipherSiloError.StorageError.IoFailure(
                message = "Could not connect to SFTP server: $safeMessage",
                cause = throwable
            )
            is SocketException, is EOFException -> CipherSiloError.StorageError.IoFailure(
                message = "SFTP connection dropped: $safeMessage",
                cause = throwable
            )
            is TransportException -> {
                val rootCause = throwable.cause
                if (rootCause is SftpUntrustedHostKeyException ||
                    rootCause is SftpHostKeyMismatchException ||
                    rootCause is SocketTimeoutException ||
                    rootCause is UnknownHostException
                ) {
                    map(rootCause, secrets, remoteKey, isBucketRootCheck)
                } else {
                    CipherSiloError.StorageError.IoFailure(
                        message = "SFTP transport error: $safeMessage",
                        cause = throwable
                    )
                }
            }
            is IllegalArgumentException -> CipherSiloError.StorageError.IoFailure(
                message = safeMessage,
                cause = throwable
            )
            else -> {
                val cause = throwable.cause
                if (cause != null && cause !== throwable &&
                    (cause is SftpUntrustedHostKeyException ||
                        cause is SftpHostKeyMismatchException ||
                        cause is SFTPException ||
                        cause is UserAuthException)
                ) {
                    map(cause, secrets, remoteKey, isBucketRootCheck)
                } else {
                    CipherSiloError.StorageError.IoFailure(
                        message = safeMessage,
                        cause = throwable
                    )
                }
            }
        }
    }

    internal fun mapSftpStatus(
        statusCode: Response.StatusCode,
        safeMessage: String,
        cause: Throwable? = null,
        remoteKey: String? = null,
        isBucketRootCheck: Boolean = false
    ): CipherSiloError {
        val lowerMsg = safeMessage.lowercase()
        val looksLikeDiskFull = DISK_FULL_MARKERS.any { lowerMsg.contains(it) }
        return when (statusCode) {
            Response.StatusCode.NO_SUCH_FILE,
            Response.StatusCode.NO_SUCH_PATH -> {
                if (isBucketRootCheck || remoteKey == null) {
                    CipherSiloError.StorageError.BucketNotFound(
                        message = "Remote SFTP folder not found.",
                        diagnosticCode = statusCode.name
                    )
                } else {
                    CipherSiloError.StorageError.ObjectNotFound(remoteKey)
                }
            }
            Response.StatusCode.PERMISSION_DENIED,
            Response.StatusCode.WRITE_PROTECT -> CipherSiloError.AuthError.AccessDenied(
                message = "SFTP permission denied for the configured vault path.",
                diagnosticCode = statusCode.name
            )
            Response.StatusCode.NO_SPACE_ON_FILESYSTEM,
            Response.StatusCode.QUOTA_EXCEEDED -> CipherSiloError.StorageError.InsufficientRemoteStorage(
                message = "Remote SFTP storage is full.",
                diagnosticCode = statusCode.name
            )
            Response.StatusCode.FAILURE -> {
                if (looksLikeDiskFull) {
                    CipherSiloError.StorageError.InsufficientRemoteStorage(
                        message = "Remote SFTP storage is full.",
                        diagnosticCode = "NO_SPACE"
                    )
                } else {
                    CipherSiloError.StorageError.IoFailure(
                        message = "SFTP error (${statusCode.name}): $safeMessage",
                        cause = cause
                    )
                }
            }
            Response.StatusCode.NO_CONNECTION,
            Response.StatusCode.CONNECITON_LOST -> CipherSiloError.StorageError.IoFailure(
                message = "SFTP connection lost: $safeMessage",
                cause = cause ?: SocketException(safeMessage)
            )
            Response.StatusCode.OP_UNSUPPORTED -> CipherSiloError.StorageError.IoFailure(
                message = "SFTP server does not support this operation: $safeMessage",
                cause = cause
            )
            else -> {
                val codeName = statusCode.name
                if (codeName.contains("SPACE") || codeName.contains("QUOTA") || looksLikeDiskFull) {
                    CipherSiloError.StorageError.InsufficientRemoteStorage(
                        message = "Remote SFTP storage is full.",
                        diagnosticCode = codeName
                    )
                } else {
                    CipherSiloError.StorageError.IoFailure(
                        message = "SFTP error ($codeName): $safeMessage",
                        cause = cause
                    )
                }
            }
        }
    }
}
