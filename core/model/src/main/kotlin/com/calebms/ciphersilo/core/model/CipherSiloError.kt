package com.calebms.ciphersilo.core.model

/**
 * Typed domain error hierarchy shared across all CipherSilo layers.
 * Messages must NEVER include passphrases, BIP39 words, API keys, auth headers,
 * or decrypted filenames.
 */
sealed class CipherSiloError(
    open val message: String,
    open val cause: Throwable? = null,
    open val diagnosticCode: String? = null
) {
    sealed class AuthError(
        message: String,
        cause: Throwable? = null,
        diagnosticCode: String? = null
    ) : CipherSiloError(message, cause, diagnosticCode) {
        data class InvalidCredentials(
            override val message: String = "Invalid bucket credentials",
            override val diagnosticCode: String? = null
        ) : AuthError(message, diagnosticCode = diagnosticCode)

        data class AccessDenied(
            override val message: String = "Bucket access denied",
            override val diagnosticCode: String? = "AccessDenied"
        ) : AuthError(message, diagnosticCode = diagnosticCode)

        data class RegionMismatch(
            override val message: String = "Region mismatch detected",
            override val diagnosticCode: String? = "AuthorizationHeaderMalformed"
        ) : AuthError(message, diagnosticCode = diagnosticCode)

        data class ClockSkew(
            override val message: String = "Check your phone's automatic date & time setting",
            override val diagnosticCode: String? = "RequestTimeTooSkewed"
        ) : AuthError(message, diagnosticCode = diagnosticCode)

        data class UntrustedHostKey(
            val host: String,
            val port: Int,
            val keyAlgorithm: String,
            val fingerprintSha256: String,
            override val message: String = "Server SSH host key requires verification",
            override val diagnosticCode: String? = "UntrustedHostKey"
        ) : AuthError(message, diagnosticCode = diagnosticCode)

        data class HostKeyMismatch(
            val host: String,
            val port: Int,
            val expectedFingerprint: String,
            val actualFingerprint: String,
            override val message: String = "Server SSH host key changed! Expected $expectedFingerprint but got $actualFingerprint. Connection blocked.",
            override val diagnosticCode: String? = "HostKeyMismatch"
        ) : AuthError(message, diagnosticCode = diagnosticCode)

        data object VaultLocked : AuthError("Vault is locked")
    }

    sealed class NetworkError(
        message: String,
        cause: Throwable? = null,
        diagnosticCode: String? = null
    ) : CipherSiloError(message, cause, diagnosticCode) {
        data class Offline(
            override val message: String = "No network connection",
            override val diagnosticCode: String? = null
        ) : NetworkError(message, diagnosticCode = diagnosticCode)

        data class Timeout(
            override val message: String = "Request timed out",
            override val cause: Throwable? = null
        ) : NetworkError(message, cause)

        data class TlsHandshakeFailure(
            override val message: String = "TLS handshake failed",
            override val cause: Throwable? = null,
            override val diagnosticCode: String? = "SSLHandshakeException"
        ) : NetworkError(message, cause, diagnosticCode)

        data class ConstraintNotMet(
            override val message: String,
            val canOverrideOnce: Boolean = false
        ) : NetworkError(message)

        data class HttpFailure(
            val statusCode: Int,
            val providerCode: String? = null,
            override val message: String
        ) : NetworkError(message) {
            override val diagnosticCode: String?
                get() = providerCode ?: "HTTP_$statusCode"
        }
    }

    sealed class CryptoError(message: String, cause: Throwable? = null) :
        CipherSiloError(message, cause) {
        data object WrongPassphraseOrKey : CryptoError("Incorrect passphrase or recovery key")
        data object InvalidMnemonic : CryptoError("Invalid 24-word BIP39 recovery key")
        data object AuthenticationFailed : CryptoError("Data integrity check failed")
        data object MalformedHeader : CryptoError("Invalid or unsupported CipherSilo header")
        data object UnexpectedTruncation : CryptoError("Encrypted stream ended unexpectedly")
        data class InternalFailure(
            override val message: String,
            override val cause: Throwable? = null
        ) : CryptoError(message, cause)
    }

    sealed class VaultError(
        message: String,
        cause: Throwable? = null,
        diagnosticCode: String? = null
    ) : CipherSiloError(message, cause, diagnosticCode) {
        data object AlreadyExists : VaultError("An existing vault was detected in this bucket")
        data object NotFound : VaultError("No vault.json found in this bucket")
        data class UnsupportedVersion(val foundVersion: Int) :
            VaultError("Unsupported vault format version: $foundVersion")

        data class FolderNotFound(val folderId: String) : VaultError("Folder not found")
        data class FileNotFound(val fileId: String) : VaultError("File not found")
        data object CannotDeleteMainRoot : VaultError("The Main root folder cannot be deleted")
        data object CannotMoveMainRoot : VaultError(
            "The Main root folder cannot be moved.",
            diagnosticCode = "VAULT_CANNOT_MOVE_MAIN_ROOT"
        )
        data object InvalidFolderMoveCycle : VaultError(
            "Cannot move a folder into itself or one of its subfolders.",
            diagnosticCode = "VAULT_INVALID_FOLDER_CYCLE"
        )
    }

    sealed class StorageError(message: String, cause: Throwable? = null) :
        CipherSiloError(message, cause) {
        data class BucketNotFound(
            override val message: String = "Bucket not found",
            override val diagnosticCode: String? = "NoSuchBucket"
        ) : StorageError(message)

        data class ObjectNotFound(val key: String) : StorageError("Object not found")
        data class InsufficientDiskSpace(val requiredBytes: Long, val availableBytes: Long) :
            StorageError("Insufficient local disk space")

        data class InsufficientRemoteStorage(
            override val message: String = "Remote storage is full",
            override val diagnosticCode: String? = "InsufficientStorage"
        ) : StorageError(message)

        data class MultipartPartTooSmall(override val message: String) : StorageError(message)
        data class IoFailure(
            override val message: String,
            override val cause: Throwable? = null
        ) : StorageError(message, cause)
    }

    sealed class SyncError(message: String, cause: Throwable? = null) :
        CipherSiloError(message, cause) {
        data object SyncAlreadyRunning : SyncError("A sync cycle is already in progress")
        data class JournalReplayFailed(
            override val message: String,
            override val cause: Throwable? = null
        ) : SyncError(message, cause)

        data class SourceUnavailable(override val message: String) : SyncError(message)
    }
}

sealed interface CipherSiloResult<out T> {
    data class Success<out T>(val value: T) : CipherSiloResult<T>
    data class Failure(val error: CipherSiloError) : CipherSiloResult<Nothing>

    fun getOrNull(): T? = when (this) {
        is Success -> value
        is Failure -> null
    }

    fun errorOrNull(): CipherSiloError? = when (this) {
        is Success -> null
        is Failure -> error
    }
}

inline fun <T, R> CipherSiloResult<T>.map(transform: (T) -> R): CipherSiloResult<R> = when (this) {
    is CipherSiloResult.Success -> CipherSiloResult.Success(transform(value))
    is CipherSiloResult.Failure -> this
}

inline fun <T, R> CipherSiloResult<T>.flatMap(
    transform: (T) -> CipherSiloResult<R>
): CipherSiloResult<R> = when (this) {
    is CipherSiloResult.Success -> transform(value)
    is CipherSiloResult.Failure -> this
}
