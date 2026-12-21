package com.calebms.ciphersilo.feature.onboarding

import android.app.Activity
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPasswordOption
import androidx.credentials.PasswordCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException

data class SavedPassphrase(
    val id: String,
    val passphrase: String
) {
    override fun toString(): String = "SavedPassphrase(id=$id, passphrase=<redacted>)"
}

/**
 * Credential Manager abstraction for saving/retrieving ONLY the Vault Passphrase
 * (never the 24-word BIP39 recovery phrase — Hard Guardrail #7).
 */
interface PassphraseCredentialBridge {
    suspend fun saveVaultPassphrase(bucketName: String, passphrase: String): Boolean
    suspend fun getSavedPassphrase(): SavedPassphrase?
}

/**
 * Safe Jetpack Credential Manager implementation that degrades gracefully on de-Googled / `foss`
 * devices without Play Services or installed credential providers.
 */
class AndroidCredentialManagerBridge(
    private val activity: Activity
) : PassphraseCredentialBridge {

    private val credentialManager: CredentialManager by lazy {
        CredentialManager.create(activity)
    }

    override suspend fun saveVaultPassphrase(bucketName: String, passphrase: String): Boolean = try {
        val request = CreatePasswordRequest(
            id = "ciphersilo:$bucketName",
            password = passphrase
        )
        credentialManager.createCredential(activity, request)
        true
    } catch (_: CreateCredentialUnsupportedException) {
        false
    } catch (_: CreateCredentialCancellationException) {
        false
    } catch (_: CreateCredentialException) {
        false
    } catch (_: Throwable) {
        false
    }

    override suspend fun getSavedPassphrase(): SavedPassphrase? = try {
        val request = GetCredentialRequest(listOf(GetPasswordOption()))
        val response = credentialManager.getCredential(activity, request)
        val credential = response.credential as? PasswordCredential ?: return null
        SavedPassphrase(id = credential.id, passphrase = credential.password)
    } catch (_: NoCredentialException) {
        null
    } catch (_: GetCredentialException) {
        null
    } catch (_: Throwable) {
        null
    }
}
