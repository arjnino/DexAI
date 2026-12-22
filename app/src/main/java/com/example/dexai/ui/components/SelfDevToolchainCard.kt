package com.example.dexai.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dexai.selfdev.ApkBackupMeta
import com.example.dexai.selfdev.BuildBridgeState
import com.example.dexai.ui.tr
import com.example.ui.theme.DangerRed
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.WarningAmber

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SelfDevToolchainCard(
    buildBridgeUrl: String,
    hasBuildBridgeToken: Boolean,
    buildBridgeState: BuildBridgeState,
    backupMeta: ApkBackupMeta?,
    canInstallPackages: Boolean,
    onSaveConfig: (url: String, token: String) -> Unit,
    onClearToken: () -> Unit,
    onCheckHealth: () -> Unit,
    onRunCommand: (String) -> Unit,
    onCancelBuild: () -> Unit,
    onWriteServerScript: () -> Unit,
    onBackupApk: () -> Unit,
    onRollbackApk: () -> Unit,
    onOpenInstallSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    var urlInput by remember { mutableStateOf(buildBridgeUrl) }
    var tokenInput by remember { mutableStateOf("") }

    LaunchedEffect(buildBridgeUrl) {
        if (urlInput.isBlank() || urlInput != buildBridgeUrl) {
            urlInput = buildBridgeUrl
        }
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(tr(R.string.selfdev_bridge_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    tr(if (buildBridgeState.isConnected) R.string.selfdev_connected else R.string.selfdev_offline),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (buildBridgeState.isConnected) SuccessGreen else WarningAmber
                )
            }

            Text(
                buildBridgeState.healthSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                label = { Text(tr(R.string.selfdev_bridge_url)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("selfdev_bridge_url_input")
            )

            OutlinedTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it },
                label = {
                    Text(
                        tr(
                            if (hasBuildBridgeToken) R.string.selfdev_bridge_token_saved
                            else R.string.selfdev_bridge_token
                        )
                    )
                },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("selfdev_bridge_token_input")
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = {
                        onSaveConfig(urlInput, tokenInput)
                        tokenInput = ""
                    },
                    modifier = Modifier.testTag("selfdev_save_bridge_btn")
                ) {
                    Text(tr(R.string.selfdev_save))
                }
                OutlinedButton(
                    onClick = onCheckHealth,
                    modifier = Modifier.testTag("selfdev_health_btn")
                ) {
                    Text(tr(R.string.selfdev_check_health))
                }
                if (hasBuildBridgeToken) {
                    OutlinedButton(onClick = onClearToken) {
                        Text(tr(R.string.selfdev_clear_token))
                    }
                }
                OutlinedButton(
                    onClick = onWriteServerScript,
                    modifier = Modifier.testTag("selfdev_write_script_btn")
                ) {
                    Text(tr(R.string.selfdev_write_script))
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    onClick = { onRunCommand("./gradlew test --console=plain") },
                    enabled = !buildBridgeState.isRunning,
                    modifier = Modifier.testTag("selfdev_run_tests_btn")
                ) {
                    Text(tr(R.string.selfdev_run_tests))
                }
                OutlinedButton(
                    onClick = { onRunCommand("./gradlew assembleDebug --console=plain") },
                    enabled = !buildBridgeState.isRunning,
                    modifier = Modifier.testTag("selfdev_build_apk_btn")
                ) {
                    Text(tr(R.string.selfdev_build_apk))
                }
                if (buildBridgeState.isRunning) {
                    Button(
                        onClick = onCancelBuild,
                        colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                        modifier = Modifier.testTag("selfdev_cancel_build_btn")
                    ) {
                        Text(tr(R.string.selfdev_cancel_build))
                    }
                }
            }

            if (buildBridgeState.lastErrorSummary.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = DangerRed.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, DangerRed.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        buildBridgeState.lastErrorSummary,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = DangerRed,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }

            if (buildBridgeState.outputLines.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        buildBridgeState.outputLines.takeLast(14).joinToString("\n"),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }

            HorizontalDivider()

            Text(tr(R.string.selfdev_apk_title), style = MaterialTheme.typography.titleMedium)
            Text(
                if (backupMeta != null) {
                    "Backup: v${backupMeta.versionName} (${backupMeta.versionCode}) • ${backupMeta.sizeBytes / 1024} KB • sha=${backupMeta.sha256}"
                } else {
                    tr(R.string.selfdev_backup_none)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                tr(if (canInstallPackages) R.string.selfdev_install_perm_ok else R.string.selfdev_install_perm_needed),
                style = MaterialTheme.typography.labelSmall,
                color = if (canInstallPackages) SuccessGreen else WarningAmber
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    onClick = onBackupApk,
                    modifier = Modifier.testTag("selfdev_backup_apk_btn")
                ) {
                    Text(tr(R.string.selfdev_backup_btn))
                }
                OutlinedButton(
                    onClick = onRollbackApk,
                    enabled = backupMeta != null,
                    modifier = Modifier.testTag("selfdev_rollback_apk_btn")
                ) {
                    Text(tr(R.string.selfdev_rollback_btn))
                }
                if (!canInstallPackages) {
                    OutlinedButton(
                        onClick = onOpenInstallSettings,
                        modifier = Modifier.testTag("selfdev_install_perm_btn")
                    ) {
                        Text(tr(R.string.perm_open_settings))
                    }
                }
            }
        }
    }
}
