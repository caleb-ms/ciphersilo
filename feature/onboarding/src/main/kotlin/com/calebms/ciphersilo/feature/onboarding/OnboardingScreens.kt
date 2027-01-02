package com.calebms.ciphersilo.feature.onboarding

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.SftpAuthMode
import kotlinx.coroutines.launch

@Composable
fun OnboardingFlow(
    controller: OnboardingController,
    onOpenUrl: (String) -> Unit,
    onFinished: (enableAutoBackup: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onShowSnackbar: (String) -> Unit = {}
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(state.step) {
        if (state.step == OnboardingStep.COMPLETE) {
            onFinished(state.enableAutoBackupOnNewDevice || state.backupCameraEnabled)
        }
    }

    val progress = stepProgress(state.step)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .then(modifier)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (progress != null) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stepProgressLabel(state.step),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            }
        }

        state.errorMessage?.let { msg ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f))
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = msg,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        state.errorActionHint?.let { hint ->
                            Text(
                                text = hint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f)
                            )
                        }
                        state.errorDiagnosticDetail?.let { diag ->
                            Text(
                                text = diag,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                }
            }
        }

        state.infoMessage?.let { msg ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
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
                onBack = { controller.goBack() },
                onShowSnackbar = onShowSnackbar
            )
            OnboardingStep.CREDENTIALS_PROBE -> CredentialsStep(
                state = state,
                controller = controller,
                onTestConnection = { scope.launch { controller.probeConnection() } },
                onShowSnackbar = onShowSnackbar
            )
            OnboardingStep.NEW_VAULT_PASSPHRASE -> NewVaultPassphraseStep(
                state = state,
                controller = controller,
                onCreateVault = { scope.launch { controller.createNewVault() } }
            )
            OnboardingStep.NEW_VAULT_RECOVERY_WORDS -> RecoveryWordsDisplayStep(
                words = state.generatedMnemonicWords,
                onContinue = { controller.proceedToWordVerification() },
                onShowSnackbar = onShowSnackbar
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
        Spacer(Modifier.height(16.dp))
    }
}

private fun stepProgress(step: OnboardingStep): Float? = when (step) {
    OnboardingStep.WELCOME, OnboardingStep.COMPLETE -> null
    OnboardingStep.CHOOSE_PROVIDER -> 0.2f
    OnboardingStep.PROVIDER_GUIDE -> 0.4f
    OnboardingStep.CREDENTIALS_PROBE -> 0.6f
    OnboardingStep.NEW_VAULT_PASSPHRASE, OnboardingStep.EXISTING_VAULT_UNLOCK -> 0.78f
    OnboardingStep.NEW_VAULT_RECOVERY_WORDS, OnboardingStep.NEW_VAULT_VERIFY_WORDS -> 0.9f
    OnboardingStep.NEW_VAULT_DEFAULTS, OnboardingStep.EXISTING_VAULT_NEW_DEVICE_RULES -> 1.0f
}

private fun stepProgressLabel(step: OnboardingStep): String = when (step) {
    OnboardingStep.CHOOSE_PROVIDER -> "Step 1 of 5 • Choose storage"
    OnboardingStep.PROVIDER_GUIDE -> "Step 2 of 5 • Setup guide"
    OnboardingStep.CREDENTIALS_PROBE -> "Step 3 of 5 • Connect bucket"
    OnboardingStep.NEW_VAULT_PASSPHRASE -> "Step 4 of 5 • Vault passphrase"
    OnboardingStep.NEW_VAULT_RECOVERY_WORDS -> "Step 4 of 5 • Save recovery key"
    OnboardingStep.NEW_VAULT_VERIFY_WORDS -> "Step 4 of 5 • Verify recovery key"
    OnboardingStep.NEW_VAULT_DEFAULTS -> "Step 5 of 5 • Backup defaults"
    OnboardingStep.EXISTING_VAULT_UNLOCK -> "Step 4 of 5 • Unlock existing vault"
    OnboardingStep.EXISTING_VAULT_NEW_DEVICE_RULES -> "Step 5 of 5 • Confirm device rules"
    OnboardingStep.WELCOME, OnboardingStep.COMPLETE -> ""
}

@Composable
private fun TonalCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    val border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    if (onClick != null) {
        Card(modifier = modifier, onClick = onClick, shape = shape, colors = colors, border = border) {
            content()
        }
    } else {
        Card(modifier = modifier, shape = shape, colors = colors, border = border) {
            content()
        }
    }
}

@Composable
private fun ProviderLogoBadge(preset: ProviderPreset) {
    val (drawableRes, tintBg) = when (preset) {
        ProviderPreset.CLOUDFLARE_R2 -> R.drawable.ic_provider_cloudflare_r2 to Color(0xFFF38020).copy(alpha = 0.14f)
        ProviderPreset.AWS_S3 -> R.drawable.ic_provider_aws_s3 to Color(0xFFFF9900).copy(alpha = 0.14f)
        ProviderPreset.BACKBLAZE_B2 -> R.drawable.ic_provider_backblaze_b2 to Color(0xFFE21E29).copy(alpha = 0.14f)
        ProviderPreset.GCS -> R.drawable.ic_provider_gcs to Color(0xFF4285F4).copy(alpha = 0.14f)
        ProviderPreset.WEBDAV -> R.drawable.ic_provider_webdav to Color(0xFF0082C9).copy(alpha = 0.14f)
        ProviderPreset.SFTP -> R.drawable.ic_provider_sftp to Color(0xFF10B981).copy(alpha = 0.14f)
        ProviderPreset.CUSTOM_S3 -> R.drawable.ic_provider_custom_s3 to MaterialTheme.colorScheme.primaryContainer
    }
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(tintBg),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(drawableRes),
            contentDescription = preset.displayName,
            modifier = Modifier.size(26.dp)
        )
    }
}

@Composable
private fun WelcomeStep(
    onGetStarted: () -> Unit,
    onOpenUrl: (String) -> Unit
) {
    Spacer(Modifier.height(16.dp))
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(R.drawable.ic_ciphersilo_emblem),
            contentDescription = "CipherSilo logo",
            modifier = Modifier.size(52.dp)
        )
    }
    Text("CipherSilo", style = MaterialTheme.typography.headlineLarge)
    Text(
        "Zero-server, client-side encrypted Android backup straight to your own S3-compatible bucket.",
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    TonalCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            WelcomeHighlightRow(Icons.Rounded.Lock, "Encrypted on your device before upload (XChaCha20-Poly1305).")
            WelcomeHighlightRow(Icons.Rounded.Shield, "Zero developer servers, accounts, or telemetry.")
            WelcomeHighlightRow(Icons.Rounded.Key, "Bring your own storage: R2, B2, AWS S3, GCS, WebDAV, or MinIO.")
        }
    }

    Spacer(Modifier.height(4.dp))
    Button(
        onClick = onGetStarted,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        Text("Get Started", style = MaterialTheme.typography.labelLarge)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center
    ) {
        TextButton(onClick = { onOpenUrl("https://ciphersilo.calebms.com") }) {
            Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("Website")
        }
        TextButton(onClick = { onOpenUrl("https://ciphersilo.calebms.com/privacy") }) {
            Text("Privacy Policy")
        }
    }
}

@Composable
private fun WelcomeHighlightRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ChooseProviderStep(
    onSelect: (ProviderPreset) -> Unit,
    onBack: () -> Unit
) {
    Text("Choose Storage Provider", style = MaterialTheme.typography.headlineMedium)
    Text(
        "Connect any private S3-compatible bucket, WebDAV, or SFTP server you own.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    ProviderGuides.all().forEach { guide ->
        val compatibleNote = when (guide.preset) {
            ProviderPreset.CLOUDFLARE_R2 -> "Compatible with Cloudflare R2"
            ProviderPreset.AWS_S3 -> "Compatible with Amazon S3"
            ProviderPreset.BACKBLAZE_B2 -> "Compatible with Backblaze B2 S3 API"
            ProviderPreset.GCS -> "S3 Interoperability (HMAC keys, no GMS)"
            ProviderPreset.WEBDAV -> "Nextcloud, ownCloud, Synology, Hetzner"
            ProviderPreset.SFTP -> "VPS, NAS, or OpenSSH server (TOFU pinned)"
            ProviderPreset.CUSTOM_S3 -> "Self-hosted MinIO, Ceph, or custom S3"
        }
        TonalCard(
            modifier = Modifier.fillMaxWidth(),
            onClick = { onSelect(guide.preset) }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ProviderLogoBadge(guide.preset)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(guide.preset.displayName, style = MaterialTheme.typography.titleMedium)
                        if (guide.recommended) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Text(
                                    "Recommended",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        compatibleNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        guide.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
    TextButton(onClick = onBack) {
        Icon(Icons.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text("Back")
    }
}

@Composable
private fun ProviderGuideStep(
    guide: ProviderSetupGuide,
    onContinue: () -> Unit,
    onBack: () -> Unit,
    onShowSnackbar: (String) -> Unit
) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ProviderLogoBadge(guide.preset)
        Column {
            Text("${guide.preset.displayName} Setup", style = MaterialTheme.typography.headlineMedium)
            Text(
                guide.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    guide.cards.forEachIndexed { idx, card ->
        TonalCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            "${idx + 1}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                    Text(card.title, style = MaterialTheme.typography.titleMedium)
                }
                card.bullets.forEach { bullet ->
                    Text(
                        text = "• $bullet",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                card.warningNote?.let { warning ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = warning,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    }

    if (guide.optionalJsonSnippet != null) {
        TonalCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = guide.optionalJsonSnippetTitle ?: "Policy JSON",
                    style = MaterialTheme.typography.titleSmall
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest
                ) {
                    Text(
                        text = guide.optionalJsonSnippet,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(10.dp)
                    )
                }
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(guide.optionalJsonSnippet))
                        onShowSnackbar("IAM policy copied")
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy IAM Policy")
                }
            }
        }
    }

    Button(
        onClick = onContinue,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp)
    ) { Text("Enter Credentials") }
    TextButton(onClick = onBack) {
        Icon(Icons.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text("Back")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CredentialsStep(
    state: OnboardingUiState,
    controller: OnboardingController,
    onTestConnection: () -> Unit,
    onShowSnackbar: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showAdvanced by rememberSaveable(state.selectedPreset) {
        mutableStateOf(state.selectedPreset == ProviderPreset.CUSTOM_S3)
    }

    state.pendingSftpHostKey?.let { pending ->
        AlertDialog(
            onDismissRequest = { controller.dismissSftpHostKeyPrompt() },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Trust this server's fingerprint?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "First time connecting to ${pending.host}:${pending.port}. " +
                            "Verify this SHA-256 fingerprint matches your server before continuing:",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Algorithm: ${pending.keyAlgorithm}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = pending.fingerprintSha256,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Text(
                        "CipherSilo pins this fingerprint in Android Keystore and blocks future connections if it ever changes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = { scope.launch { controller.confirmSftpHostKeyAndProbe() } }) {
                    Text("Trust & Connect")
                }
            },
            dismissButton = {
                TextButton(onClick = { controller.dismissSftpHostKeyPrompt() }) {
                    Text("Cancel")
                }
            }
        )
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ProviderLogoBadge(state.selectedPreset)
        Text("${state.selectedPreset.displayName} Credentials", style = MaterialTheme.typography.headlineMedium)
    }

    when (state.selectedPreset) {
        ProviderPreset.BACKBLAZE_B2 -> {
            OutlinedTextField(
                value = state.endpointUrl,
                onValueChange = { controller.updateCredentials(endpointUrl = it) },
                label = { Text("S3 Endpoint URL") },
                supportingText = { Text("e.g., https://s3.eu-central-003.backblazeb2.com") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.bucketName,
                onValueChange = { controller.updateCredentials(bucketName = it) },
                label = { Text("Bucket Name") },
                supportingText = { Text("Exact name shown on your bucket card") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.region,
                onValueChange = {},
                readOnly = true,
                label = { Text("Region (Auto-detected)") },
                supportingText = {
                    Text(
                        if (state.region.isBlank()) "Auto-filled from your S3 Endpoint URL"
                        else "Detected automatically from endpoint URL"
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.accessKeyId,
                onValueChange = { controller.updateCredentials(accessKeyId = it) },
                label = { Text("keyID (Access Key ID)") },
                supportingText = { Text("Starts with 003... or 005... — ignore keyName") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.secretAccessKey,
                onValueChange = { controller.updateCredentials(secretAccessKey = it) },
                label = { Text("applicationKey (Secret Key)") },
                supportingText = { Text("Shown only once when creating the key") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
        }

        ProviderPreset.CLOUDFLARE_R2 -> {
            if (!state.useCustomEndpointOverride) {
                val r2IdHasWarning = state.r2AccountId.isNotBlank() &&
                    !OnboardingController.isValidR2AccountIdFormat(state.r2AccountId)
                OutlinedTextField(
                    value = state.r2AccountId,
                    onValueChange = { controller.updateR2AccountId(it) },
                    label = { Text("Account ID") },
                    isError = r2IdHasWarning,
                    supportingText = {
                        val message = when {
                            r2IdHasWarning ->
                                "Cloudflare Account IDs are 32 hex characters (0–9, a–f). Double-check for typos, or use Custom endpoint override for EU jurisdiction."
                            state.r2AccountId.isNotBlank() ->
                                "Endpoint: ${OnboardingController.buildR2Endpoint(state.r2AccountId)}"
                            else -> "Found in the R2 Overview right sidebar"
                        }
                        Text(message)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            } else {
                OutlinedTextField(
                    value = state.endpointUrl,
                    onValueChange = { controller.updateCredentials(endpointUrl = it) },
                    label = { Text("S3 Endpoint URL") },
                    supportingText = { Text("e.g., https://<accountId>.r2.cloudflarestorage.com") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }
            OutlinedTextField(
                value = state.bucketName,
                onValueChange = { controller.updateCredentials(bucketName = it) },
                label = { Text("Bucket Name") },
                supportingText = { Text("Exact lowercase bucket name") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Text(
                text = "Region: auto (locked for Cloudflare R2)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = state.accessKeyId,
                onValueChange = { controller.updateCredentials(accessKeyId = it) },
                label = { Text("Access Key ID") },
                supportingText = { Text("32-char hex string from API Token screen") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.secretAccessKey,
                onValueChange = { controller.updateCredentials(secretAccessKey = it) },
                label = { Text("Secret Access Key") },
                supportingText = { Text("Shown only once — do not paste the REST Token value") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
        }

        ProviderPreset.AWS_S3 -> {
            var regionExpanded by remember { mutableStateOf(false) }
            ExposedDropdownMenuBox(
                expanded = regionExpanded,
                onExpandedChange = { regionExpanded = !regionExpanded },
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedTextField(
                    value = state.region,
                    onValueChange = { controller.updateCredentials(region = it) },
                    label = { Text("AWS Region") },
                    supportingText = {
                        val endpointPreview = if (state.useCustomEndpointOverride) {
                            state.endpointUrl
                        } else {
                            OnboardingController.buildAwsEndpoint(state.region)
                        }
                        Text("Endpoint: $endpointPreview")
                    },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = regionExpanded) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable)
                )
                ExposedDropdownMenu(
                    expanded = regionExpanded,
                    onDismissRequest = { regionExpanded = false }
                ) {
                    ProviderGuides.AWS_REGIONS.forEach { regionOption ->
                        DropdownMenuItem(
                            text = { Text(regionOption) },
                            onClick = {
                                controller.updateCredentials(region = regionOption)
                                regionExpanded = false
                            }
                        )
                    }
                }
            }
            if (state.useCustomEndpointOverride) {
                OutlinedTextField(
                    value = state.endpointUrl,
                    onValueChange = { controller.updateCredentials(endpointUrl = it) },
                    label = { Text("Custom S3 Endpoint URL") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }
            OutlinedTextField(
                value = state.bucketName,
                onValueChange = { controller.updateCredentials(bucketName = it) },
                label = { Text("Bucket Name") },
                supportingText = { Text("Globally unique lowercase name") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.accessKeyId,
                onValueChange = { controller.updateCredentials(accessKeyId = it) },
                label = { Text("Access Key ID") },
                supportingText = { Text("Usually starts with AKIA...") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.secretAccessKey,
                onValueChange = { controller.updateCredentials(secretAccessKey = it) },
                label = { Text("Secret Access Key") },
                supportingText = { Text("Shown only once (or downloadable as CSV)") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
        }

        ProviderPreset.GCS -> {
            var regionExpanded by remember { mutableStateOf(false) }
            if (state.useCustomEndpointOverride) {
                OutlinedTextField(
                    value = state.endpointUrl,
                    onValueChange = { controller.updateCredentials(endpointUrl = it) },
                    label = { Text("GCS Endpoint URL") },
                    supportingText = { Text("Default: ${OnboardingController.GCS_DEFAULT_ENDPOINT}") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            } else {
                Text(
                    text = "Endpoint: ${OnboardingController.GCS_DEFAULT_ENDPOINT} (path-style)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedTextField(
                value = state.bucketName,
                onValueChange = { controller.updateCredentials(bucketName = it) },
                label = { Text("Bucket Name") },
                supportingText = { Text("Exact private GCS bucket name") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            ExposedDropdownMenuBox(
                expanded = regionExpanded,
                onExpandedChange = { regionExpanded = !regionExpanded },
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedTextField(
                    value = state.region,
                    onValueChange = { controller.updateCredentials(region = it) },
                    label = { Text("Bucket Location (optional)") },
                    supportingText = { Text("Default: auto (GCS XML API routes by bucket name)") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = regionExpanded) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable)
                )
                ExposedDropdownMenu(
                    expanded = regionExpanded,
                    onDismissRequest = { regionExpanded = false }
                ) {
                    ProviderGuides.GCS_REGIONS.forEach { regionOption ->
                        DropdownMenuItem(
                            text = { Text(regionOption) },
                            onClick = {
                                controller.updateCredentials(region = regionOption)
                                regionExpanded = false
                            }
                        )
                    }
                }
            }
            OutlinedTextField(
                value = state.accessKeyId,
                onValueChange = { controller.updateCredentials(accessKeyId = it) },
                label = { Text("HMAC Access Key") },
                supportingText = { Text("Service account HMAC Access ID (GOOG...)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.secretAccessKey,
                onValueChange = { controller.updateCredentials(secretAccessKey = it) },
                label = { Text("HMAC Secret") },
                supportingText = { Text("Shown only once when creating the HMAC key") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
        }

        ProviderPreset.WEBDAV -> {
            var showWebDavPassword by rememberSaveable { mutableStateOf(false) }
            OutlinedTextField(
                value = state.endpointUrl,
                onValueChange = { controller.updateCredentials(endpointUrl = it) },
                label = { Text("WebDAV Base URL") },
                supportingText = { Text("e.g., https://cloud.example.com/remote.php/dav/files/USER/") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.bucketName,
                onValueChange = { controller.updateCredentials(bucketName = it) },
                label = { Text("Vault Subfolder (optional)") },
                supportingText = { Text("e.g., CipherSilo (keeps vault isolated from other files)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.accessKeyId,
                onValueChange = { controller.updateCredentials(accessKeyId = it) },
                label = { Text("Username") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.secretAccessKey,
                onValueChange = { controller.updateCredentials(secretAccessKey = it) },
                label = { Text("Password / App Password") },
                supportingText = { Text("Stored encrypted in Android Keystore") },
                visualTransformation = if (showWebDavPassword) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { showWebDavPassword = !showWebDavPassword }) {
                        Icon(
                            imageVector = if (showWebDavPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showWebDavPassword) "Hide password" else "Show password"
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
        }

        ProviderPreset.SFTP -> {
            var showSftpPassword by rememberSaveable { mutableStateOf(false) }
            var showSftpKeyPassphrase by rememberSaveable { mutableStateOf(false) }
            val importKeyLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    val result = runCatching {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            val maxBytes = 64 * 1024
                            val out = java.io.ByteArrayOutputStream()
                            val chunk = ByteArray(4096)
                            while (true) {
                                val read = stream.read(chunk)
                                if (read < 0) break
                                if (out.size() + read > maxBytes) {
                                    error("Key file is too large (max 64 KiB).")
                                }
                                out.write(chunk, 0, read)
                            }
                            String(out.toByteArray(), Charsets.UTF_8)
                        } ?: error("Could not read key file.")
                    }
                    result.onSuccess { pem ->
                        controller.updateSftpPrivateKeyPem(pem)
                        onShowSnackbar("SSH private key loaded into memory.")
                    }.onFailure { err ->
                        onShowSnackbar(err.message ?: "Failed to read key file.")
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = state.sftpHost,
                    onValueChange = { controller.updateSftpHost(it) },
                    label = { Text("Host / IP") },
                    supportingText = { Text("e.g., nas.example.com") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                OutlinedTextField(
                    value = state.sftpPort,
                    onValueChange = { controller.updateSftpPort(it) },
                    label = { Text("Port") },
                    supportingText = { Text("22") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(92.dp),
                    singleLine = true
                )
            }
            OutlinedTextField(
                value = state.accessKeyId,
                onValueChange = { controller.updateCredentials(accessKeyId = it) },
                label = { Text("Username") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = state.bucketName,
                onValueChange = { controller.updateCredentials(bucketName = it) },
                label = { Text("Remote Vault Path") },
                supportingText = { Text("e.g., /CipherSilo or /home/user/vault") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = state.sftpAuthMode == SftpAuthMode.PASSWORD,
                    onClick = { controller.selectSftpAuthMode(SftpAuthMode.PASSWORD) },
                    label = { Text("Password") }
                )
                FilterChip(
                    selected = state.sftpAuthMode == SftpAuthMode.PRIVATE_KEY,
                    onClick = { controller.selectSftpAuthMode(SftpAuthMode.PRIVATE_KEY) },
                    label = { Text("SSH Private Key") }
                )
            }
            if (state.sftpAuthMode == SftpAuthMode.PASSWORD) {
                OutlinedTextField(
                    value = state.secretAccessKey,
                    onValueChange = { controller.updateCredentials(secretAccessKey = it) },
                    label = { Text("Password") },
                    supportingText = { Text("Stored encrypted in Android Keystore") },
                    visualTransformation = if (showSftpPassword) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { showSftpPassword = !showSftpPassword }) {
                            Icon(
                                imageVector = if (showSftpPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showSftpPassword) "Hide password" else "Show password"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            } else {
                OutlinedTextField(
                    value = state.sftpPrivateKeyPem,
                    onValueChange = { controller.updateSftpPrivateKeyPem(it) },
                    label = { Text("OpenSSH / PEM Private Key") },
                    supportingText = { Text("Ed25519 or RSA private key (stored in Keystore only)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 6,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
                OutlinedButton(
                    onClick = { importKeyLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Import Private Key File")
                }
                OutlinedTextField(
                    value = state.sftpPrivateKeyPassphrase,
                    onValueChange = { controller.updateSftpPrivateKeyPassphrase(it) },
                    label = { Text("Key Passphrase (optional)") },
                    supportingText = { Text("Leave blank if your key has no passphrase") },
                    visualTransformation = if (showSftpKeyPassphrase) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { showSftpKeyPassphrase = !showSftpKeyPassphrase }) {
                            Icon(
                                imageVector = if (showSftpKeyPassphrase) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showSftpKeyPassphrase) "Hide passphrase" else "Show passphrase"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }
            state.sftpPinnedHostKeyFingerprint?.let { pinned ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Host key pinned",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = pinned,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }
        }

        ProviderPreset.CUSTOM_S3 -> {
            OutlinedTextField(
                value = state.endpointUrl,
                onValueChange = { controller.updateCredentials(endpointUrl = it) },
                label = { Text("S3 Endpoint URL") },
                supportingText = { Text("e.g., http://127.0.0.1:9000 or https://s3.example.com") },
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
        }
    }

    when (state.selectedPreset) {
        ProviderPreset.WEBDAV, ProviderPreset.SFTP -> Unit
        ProviderPreset.CUSTOM_S3 -> AddressingStyleChips(state, controller)
        else -> {
            TextButton(onClick = { showAdvanced = !showAdvanced }) {
                Icon(
                    imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(if (showAdvanced) "Hide Advanced" else "Advanced")
            }
            if (showAdvanced) {
                TonalCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Addressing Style", style = MaterialTheme.typography.labelLarge)
                        AddressingStyleChips(state, controller)
                        if (state.selectedPreset == ProviderPreset.CLOUDFLARE_R2 ||
                            state.selectedPreset == ProviderPreset.AWS_S3 ||
                            state.selectedPreset == ProviderPreset.GCS
                        ) {
                            ToggleRow(
                                label = "Paste full endpoint URL override",
                                checked = state.useCustomEndpointOverride,
                                onCheckedChange = { controller.toggleCustomEndpointOverride(it) }
                            )
                        }
                    }
                }
            }
        }
    }

    Button(
        onClick = onTestConnection,
        enabled = !state.isLoading,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        if (state.isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary
            )
        } else {
            Text("Test Connection")
        }
    }
    TextButton(onClick = { controller.goBack() }) {
        Icon(Icons.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text("Back")
    }
}

@Composable
private fun AddressingStyleChips(
    state: OnboardingUiState,
    controller: OnboardingController
) {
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
}

@Composable
private fun NewVaultPassphraseStep(
    state: OnboardingUiState,
    controller: OnboardingController,
    onCreateVault: () -> Unit
) {
    val autofillManager = LocalAutofillManager.current
    var showPassphrase by rememberSaveable { mutableStateOf(false) }
    var showConfirmPassphrase by rememberSaveable { mutableStateOf(false) }
    Text("Create Vault Passphrase", style = MaterialTheme.typography.headlineMedium)
    Text(
        "No existing vault found. Your passphrase encrypts your Master Key locally on this device.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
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
        visualTransformation = if (showPassphrase) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        trailingIcon = {
            IconButton(onClick = { showPassphrase = !showPassphrase }) {
                Icon(
                    imageVector = if (showPassphrase) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (showPassphrase) "Hide passphrase" else "Show passphrase"
                )
            }
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Next
        ),
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentType = ContentType.NewPassword }
    )
    if (state.passphrase.isNotEmpty()) {
        Text("Strength: ${state.passphraseStrength.name}", style = MaterialTheme.typography.labelMedium)
    }
    OutlinedTextField(
        value = state.confirmPassphrase,
        onValueChange = { controller.updateConfirmPassphrase(it) },
        label = { Text("Confirm Passphrase") },
        visualTransformation = if (showConfirmPassphrase) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        trailingIcon = {
            IconButton(onClick = { showConfirmPassphrase = !showConfirmPassphrase }) {
                Icon(
                    imageVector = if (showConfirmPassphrase) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (showConfirmPassphrase) "Hide passphrase" else "Show passphrase"
                )
            }
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done
        ),
        keyboardActions = KeyboardActions(
            onDone = {
                if (!state.isLoading) {
                    autofillManager?.commit()
                    onCreateVault()
                }
            }
        ),
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Button(
        onClick = {
            autofillManager?.commit()
            onCreateVault()
        },
        enabled = !state.isLoading,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        if (state.isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary
            )
        } else {
            Text("Initialize Encrypted Vault")
        }
    }
    TextButton(onClick = {
        autofillManager?.cancel()
        controller.goBack()
    }) { Text("Cancel") }
}

@Composable
private fun RecoveryWordsDisplayStep(
    words: List<String>,
    onContinue: () -> Unit,
    onShowSnackbar: (String) -> Unit
) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    Text("24-Word Recovery Key", style = MaterialTheme.typography.headlineMedium)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.size(20.dp)
            )
            Text(
                "Write these 24 words on paper and store them offline. Do NOT save them in the same Google account as your passphrase.",
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
    words.chunked(2).forEachIndexed { rowIdx, pair ->
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pair.forEachIndexed { colIdx, word ->
                val num = rowIdx * 2 + colIdx + 1
                TonalCard(modifier = Modifier.weight(1f)) {
                    Text(
                        "$num. $word",
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
    OutlinedButton(
        onClick = {
            clipboard.setText(AnnotatedString(words.joinToString(" ")))
            onShowSnackbar("Recovery phrase copied")
        },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text("Copy Recovery Phrase Manually")
    }
    Button(
        onClick = onContinue,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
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
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp)
    ) { Text("Verify & Continue") }
    TextButton(onClick = { controller.goBack() }) { Text("Back to Recovery Words") }
}

@Composable
private fun NewVaultDefaultsStep(
    state: OnboardingUiState,
    controller: OnboardingController
) {
    Text("Backup & Sync Defaults", style = MaterialTheme.typography.headlineMedium)
    TonalCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
        }
    }
    Button(
        onClick = { controller.finishNewVaultOnboarding() },
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp)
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
        var showUnlockPassphrase by rememberSaveable { mutableStateOf(false) }
        OutlinedTextField(
            value = state.unlockPassphrase,
            onValueChange = { controller.updateUnlockPassphrase(it) },
            label = { Text("Vault Passphrase") },
            visualTransformation = if (showUnlockPassphrase) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(onClick = { showUnlockPassphrase = !showUnlockPassphrase }) {
                    Icon(
                        imageVector = if (showUnlockPassphrase) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = if (showUnlockPassphrase) "Hide passphrase" else "Show passphrase"
                    )
                }
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done
            ),
            keyboardActions = KeyboardActions(
                onDone = { if (!state.isLoading) onUnlock() }
            ),
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentType = ContentType.Password }
        )
        OutlinedButton(
            onClick = onUseSavedPassphrase,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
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

    Button(
        onClick = onUnlock,
        enabled = !state.isLoading,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        if (state.isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary
            )
        } else {
            Text("Unlock & Hydrate Vault")
        }
    }
    TextButton(onClick = { controller.goBack() }) {
        Icon(Icons.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text("Back")
    }
}

@Composable
private fun ExistingVaultRulesConfirmStep(
    state: OnboardingUiState,
    controller: OnboardingController
) {
    Text("Vault Restored", style = MaterialTheme.typography.headlineMedium)
    Text(
        "Hydrated ${state.restoredFileCount} files from your bucket.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    TonalCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            "Allow media access so CipherSilo can recognize photos already on this phone (auto-backup stays off until you enable it).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(14.dp)
        )
    }
    TonalCard(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.padding(14.dp)) {
            ToggleRow("Enable automatic backups on this device?", state.enableAutoBackupOnNewDevice) {
                controller.updateDefaults(enableAutoBackupOnNewDevice = it)
            }
        }
    }
    Button(
        onClick = { controller.finishExistingVaultOnboarding() },
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp)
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
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
