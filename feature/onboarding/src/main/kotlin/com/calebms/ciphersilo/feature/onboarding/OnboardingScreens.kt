package com.calebms.ciphersilo.feature.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.NetworkConstraint
import kotlinx.coroutines.launch

@Composable
fun OnboardingFlow(
    controller: OnboardingController,
    onOpenUrl: (String) -> Unit,
    onFinished: (enableAutoBackup: Boolean) -> Unit
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(state.step) {
        if (state.step == OnboardingStep.COMPLETE) {
            onFinished(state.enableAutoBackupOnNewDevice || state.backupCameraEnabled)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        state.errorMessage?.let { msg ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
        state.infoMessage?.let { msg ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        when (state.step) {
            OnboardingStep.WELCOME -> WelcomeStep(
                onGetStarted = { controller.startOnboarding() },
                onOpenUrl = onOpenUrl
            )
            OnboardingStep.CHOOSE_PROVIDER -> ChooseProviderStep(
                onSelect = { controller.selectProvider(it) },
                onBack = { controller.goBack() }
            )
            OnboardingStep.PROVIDER_GUIDE -> ProviderGuideStep(
                guide = ProviderGuides.forPreset(state.selectedPreset),
                onContinue = { controller.proceedToCredentials() },
                onBack = { controller.goBack() }
            )
            OnboardingStep.CREDENTIALS_PROBE -> CredentialsStep(
                state = state,
                controller = controller,
                onTestConnection = { scope.launch { controller.probeConnection() } }
            )
            OnboardingStep.NEW_VAULT_PASSPHRASE -> NewVaultPassphraseStep(
                state = state,
                controller = controller,
                onCreateVault = { scope.launch { controller.createNewVault() } }
            )
            OnboardingStep.NEW_VAULT_RECOVERY_WORDS -> RecoveryWordsDisplayStep(
                words = state.generatedMnemonicWords,
                onContinue = { controller.proceedToWordVerification() }
            )
            OnboardingStep.NEW_VAULT_VERIFY_WORDS -> RecoveryWordsVerifyStep(
                state = state,
                controller = controller
            )
            OnboardingStep.NEW_VAULT_DEFAULTS -> NewVaultDefaultsStep(
                state = state,
                controller = controller
            )
            OnboardingStep.EXISTING_VAULT_UNLOCK -> ExistingVaultUnlockStep(
                state = state,
                controller = controller,
                onUseSavedPassphrase = { scope.launch { controller.loadSavedPassphraseFromCredentialManager() } },
                onUnlock = { scope.launch { controller.unlockExistingVault() } }
            )
            OnboardingStep.EXISTING_VAULT_NEW_DEVICE_RULES -> ExistingVaultRulesConfirmStep(
                state = state,
                controller = controller
            )
            OnboardingStep.COMPLETE -> Unit
        }
    }
}

@Composable
private fun WelcomeStep(
    onGetStarted: () -> Unit,
    onOpenUrl: (String) -> Unit
) {
    Text("CipherSilo", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
    Text(
        "Zero-server, client-side encrypted Android backup straight to your own S3-compatible bucket.",
        style = MaterialTheme.typography.bodyLarge
    )
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = { onOpenUrl("https://ciphersilo.calebms.com") }) {
            Text("ciphersilo.calebms.com")
        }
        TextButton(onClick = { onOpenUrl("https://ciphersilo.calebms.com/privacy") }) {
            Text("Privacy Policy")
        }
    }
    Spacer(Modifier.height(12.dp))
    Button(onClick = onGetStarted, modifier = Modifier.fillMaxWidth()) {
        Text("Get Started")
    }
}

@Composable
private fun ChooseProviderStep(
    onSelect: (com.calebms.ciphersilo.core.model.ProviderPreset) -> Unit,
    onBack: () -> Unit
) {
    Text("Choose Storage Provider", style = MaterialTheme.typography.headlineMedium)
    ProviderGuides.all().forEach { guide ->
        Card(modifier = Modifier.fillMaxWidth(), onClick = { onSelect(guide.preset) }) {
            Column(modifier = Modifier.padding(16.dp)) {
                val badge = if (guide.recommended) " (Recommended)" else ""
                Text(guide.preset.displayName + badge, style = MaterialTheme.typography.titleMedium)
                Text(guide.subtitle, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    TextButton(onClick = onBack) { Text("Back") }
}

@Composable
private fun ProviderGuideStep(
    guide: ProviderSetupGuide,
    onContinue: () -> Unit,
    onBack: () -> Unit
) {
    Text("${guide.preset.displayName} Setup Checklist", style = MaterialTheme.typography.headlineMedium)
    guide.steps.forEachIndexed { idx, step ->
        Card(modifier = Modifier.fillMaxWidth()) {
            Text("${idx + 1}. $step", modifier = Modifier.padding(14.dp))
        }
    }
    Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text("Enter Credentials") }
    TextButton(onClick = onBack) { Text("Back") }
}

@Composable
private fun CredentialsStep(
    state: OnboardingUiState,
    controller: OnboardingController,
    onTestConnection: () -> Unit
) {
    Text("Bucket Credentials", style = MaterialTheme.typography.headlineMedium)
    OutlinedTextField(
        value = state.endpointUrl,
        onValueChange = { controller.updateCredentials(endpointUrl = it) },
        label = { Text("Endpoint URL") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true
    )
    OutlinedTextField(
        value = state.bucketName,
        onValueChange = { controller.updateCredentials(bucketName = it) },
        label = { Text("Bucket Name") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true
    )
    OutlinedTextField(
        value = state.region,
        onValueChange = { controller.updateCredentials(region = it) },
        label = { Text("Region") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = state.addressingStyle == AddressingStyle.PATH_STYLE,
            onClick = { controller.updateCredentials(addressingStyle = AddressingStyle.PATH_STYLE) },
            label = { Text("Path-style") }
        )
        FilterChip(
            selected = state.addressingStyle == AddressingStyle.VIRTUAL_HOSTED,
            onClick = { controller.updateCredentials(addressingStyle = AddressingStyle.VIRTUAL_HOSTED) },
            label = { Text("Virtual-hosted") }
        )
    }
    OutlinedTextField(
        value = state.accessKeyId,
        onValueChange = { controller.updateCredentials(accessKeyId = it) },
        label = { Text("Access Key ID") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true
    )
    OutlinedTextField(
        value = state.secretAccessKey,
        onValueChange = { controller.updateCredentials(secretAccessKey = it) },
        label = { Text("Secret Access Key") },
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
        singleLine = true
    )
    Button(onClick = onTestConnection, enabled = !state.isLoading, modifier = Modifier.fillMaxWidth()) {
        if (state.isLoading) CircularProgressIndicator(modifier = Modifier.height(18.dp))
        else Text("Test Connection")
    }
    TextButton(onClick = { controller.goBack() }) { Text("Back") }
}

@Composable
private fun NewVaultPassphraseStep(
    state: OnboardingUiState,
    controller: OnboardingController,
    onCreateVault: () -> Unit
) {
    val autofillManager = LocalAutofillManager.current
    Text("Create Vault Passphrase", style = MaterialTheme.typography.headlineMedium)
    Text(
        "No existing vault found. Your passphrase encrypts your Master Key locally on this device.",
        style = MaterialTheme.typography.bodyMedium
    )
    OutlinedTextField(
        value = state.credentialManagerId(),
        onValueChange = {},
        readOnly = true,
        label = { Text("Vault Identifier") },
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentType = ContentType.NewUsername }
    )
    OutlinedTextField(
        value = state.passphrase,
        onValueChange = { controller.updateNewPassphrase(it) },
        label = { Text("Vault Passphrase") },
        visualTransformation = PasswordVisualTransformation(),
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentType = ContentType.NewPassword }
    )
    Text("Strength: ${state.passphraseStrength.name}", style = MaterialTheme.typography.labelMedium)
    OutlinedTextField(
        value = state.confirmPassphrase,
        onValueChange = { controller.updateConfirmPassphrase(it) },
        label = { Text("Confirm Passphrase") },
        visualTransformation = PasswordVisualTransformation(),
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Button(
        onClick = {
            autofillManager?.commit()
            onCreateVault()
        },
        enabled = !state.isLoading,
        modifier = Modifier.fillMaxWidth()
    ) {
        if (state.isLoading) CircularProgressIndicator(modifier = Modifier.height(18.dp))
        else Text("Initialize Encrypted Vault")
    }
    TextButton(onClick = {
        autofillManager?.cancel()
        controller.goBack()
    }) { Text("Cancel") }
}

@Composable
private fun RecoveryWordsDisplayStep(
    words: List<String>,
    onContinue: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    Text("24-Word Recovery Key", style = MaterialTheme.typography.headlineMedium)
    Card(modifier = Modifier.fillMaxWidth()) {
        Text(
            "Write these 24 words on paper and store them offline. Do NOT save them in the same Google account as your passphrase.",
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodyMedium
        )
    }
    words.chunked(2).forEachIndexed { rowIdx, pair ->
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pair.forEachIndexed { colIdx, word ->
                val num = rowIdx * 2 + colIdx + 1
                Card(modifier = Modifier.weight(1f)) {
                    Text("$num. $word", modifier = Modifier.padding(10.dp))
                }
            }
        }
    }
    OutlinedButton(
        onClick = { clipboard.setText(AnnotatedString(words.joinToString(" "))) },
        modifier = Modifier.fillMaxWidth()
    ) { Text("Copy Recovery Phrase Manually") }
    Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
        Text("I Wrote It Down — Verify 3 Words")
    }
}

@Composable
private fun RecoveryWordsVerifyStep(
    state: OnboardingUiState,
    controller: OnboardingController
) {
    Text("Verify Recovery Key", style = MaterialTheme.typography.headlineMedium)
    state.verificationIndices.forEach { idx ->
        OutlinedTextField(
            value = state.verificationAnswers[idx].orEmpty(),
            onValueChange = { controller.updateVerificationAnswer(idx, it) },
            label = { Text("Word #${idx + 1}") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
    }
    Button(
        onClick = { controller.verifySelectedRecoveryWords() },
        modifier = Modifier.fillMaxWidth()
    ) { Text("Verify & Continue") }
    TextButton(onClick = { controller.goBack() }) { Text("Back to Recovery Words") }
}

@Composable
private fun NewVaultDefaultsStep(
    state: OnboardingUiState,
    controller: OnboardingController
) {
    Text("Backup & Sync Defaults", style = MaterialTheme.typography.headlineMedium)
    ToggleRow("Back up DCIM/Camera → Main", state.backupCameraEnabled) {
        controller.updateDefaults(backupCameraEnabled = it)
    }
    ToggleRow("Back up Screenshots", state.backupScreenshotsEnabled) {
        controller.updateDefaults(backupScreenshotsEnabled = it)
    }
    ToggleRow("Include Videos", state.includeVideos) {
        controller.updateDefaults(includeVideos = it)
    }
    ToggleRow("Wi-Fi only (recommended)", state.networkConstraint == NetworkConstraint.WIFI_ONLY) {
        controller.updateDefaults(
            networkConstraint = if (it) NetworkConstraint.WIFI_ONLY else NetworkConstraint.WIFI_AND_MOBILE
        )
    }
    ToggleRow("Enable Biometric App Lock", state.biometricLockEnabled) {
        controller.updateDefaults(biometricLockEnabled = it)
    }
    Button(
        onClick = { controller.finishNewVaultOnboarding() },
        modifier = Modifier.fillMaxWidth()
    ) { Text("Enter Dashboard") }
}

@Composable
private fun ExistingVaultUnlockStep(
    state: OnboardingUiState,
    controller: OnboardingController,
    onUseSavedPassphrase: () -> Unit,
    onUnlock: () -> Unit
) {
    Text("Existing Vault Detected", style = MaterialTheme.typography.headlineMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = state.unlockMode == UnlockMode.PASSPHRASE,
            onClick = { controller.setUnlockMode(UnlockMode.PASSPHRASE) },
            label = { Text("Passphrase") }
        )
        FilterChip(
            selected = state.unlockMode == UnlockMode.RECOVERY_KEY,
            onClick = { controller.setUnlockMode(UnlockMode.RECOVERY_KEY) },
            label = { Text("24-Word Recovery Key") }
        )
    }

    if (state.unlockMode == UnlockMode.PASSPHRASE) {
        OutlinedTextField(
            value = state.unlockPassphrase,
            onValueChange = { controller.updateUnlockPassphrase(it) },
            label = { Text("Vault Passphrase") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentType = ContentType.Password }
        )
        OutlinedButton(onClick = onUseSavedPassphrase, modifier = Modifier.fillMaxWidth()) {
            Text("Use Saved Passphrase")
        }
    } else {
        OutlinedTextField(
            value = state.unlockRecoveryInput,
            onValueChange = { controller.updateUnlockRecoveryInput(it) },
            label = { Text("Enter 24 words separated by spaces") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3
        )
    }

    Button(onClick = onUnlock, enabled = !state.isLoading, modifier = Modifier.fillMaxWidth()) {
        if (state.isLoading) CircularProgressIndicator(modifier = Modifier.height(18.dp))
        else Text("Unlock & Hydrate Vault")
    }
    TextButton(onClick = { controller.goBack() }) { Text("Back") }
}

@Composable
private fun ExistingVaultRulesConfirmStep(
    state: OnboardingUiState,
    controller: OnboardingController
) {
    Text("Vault Restored", style = MaterialTheme.typography.headlineMedium)
    Text("Hydrated ${state.restoredFileCount} files from your bucket.")
    ToggleRow("Enable automatic backups on this device?", state.enableAutoBackupOnNewDevice) {
        controller.updateDefaults(enableAutoBackupOnNewDevice = it)
    }
    Button(
        onClick = { controller.finishExistingVaultOnboarding() },
        modifier = Modifier.fillMaxWidth()
    ) { Text("Enter Dashboard") }
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
