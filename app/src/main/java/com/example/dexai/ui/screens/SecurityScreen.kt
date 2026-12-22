package com.example.dexai.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.dexai.control.TierStatusSnapshot
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.PolicyAction
import com.example.dexai.core.security.RiskCategory
import com.example.dexai.data.AppPreferences
import com.example.dexai.data.AuditLogEntity
import com.example.dexai.diagnostics.DiagnosticEvent
import com.example.dexai.display.TargetDisplay
import com.example.dexai.selfdev.ApkBackupMeta
import com.example.dexai.selfdev.BuildBridgeState
import com.example.dexai.ui.components.SelfDevToolchainCard
import com.example.dexai.ui.tr
import com.example.ui.theme.DangerRed
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.WarningAmber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SecurityScreen(
    prefs: AppPreferences,
    displays: List<TargetDisplay>,
    selectedDisplayId: Int,
    tierStatus: TierStatusSnapshot,
    auditLogs: List<AuditLogEntity>,
    diagnosticEvents: List<DiagnosticEvent> = emptyList(),
    onRefreshDisplays: () -> Unit,
    onSelectDisplay: (Int) -> Unit,
    onToggleTheme: () -> Unit,
    onSetLanguage: (String) -> Unit,
    onSetRootEnabled: (Boolean) -> Unit,
    onSetUnrestrictedMode: (Boolean) -> Unit = {},
    onSetVolumeKill: (Boolean) -> Unit,
    onUpdatePolicy: (ControlTier, RiskCategory, PolicyAction) -> Unit,
    onClearAudit: () -> Unit,
    onClearDiagnostics: () -> Unit = {},
    onOpenSandbox: () -> Unit = {},
    buildBridgeState: BuildBridgeState = BuildBridgeState(),
    hasBuildBridgeToken: Boolean = false,
    backupMeta: ApkBackupMeta? = null,
    canInstallPackages: Boolean = false,
    onSaveBuildBridgeConfig: (String, String) -> Unit = { _, _ -> },
    onClearBuildBridgeToken: () -> Unit = {},
    onCheckBuildBridgeHealth: () -> Unit = {},
    onRunBuildCommand: (String) -> Unit = {},
    onCancelBuildCommand: () -> Unit = {},
    onWriteBuildServerScript: () -> Unit = {},
    onBackupApk: () -> Unit = {},
    onRollbackApk: () -> Unit = {},
    onOpenInstallPermissionSettings: () -> Unit = {},
    onNotify: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    val notifGrantedInitial = remember(context) {
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } else true
    }
    var notifGranted by remember { mutableStateOf(notifGrantedInitial) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notifGranted = granted
    }

    val safeOpenSettings: (String) -> Unit = { action ->
        runCatching {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure {
            onNotify("Settings screen unavailable on this device.")
        }
    }

    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Language & Theme
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.align(Alignment.CenterVertically)
                        ) {
                            Icon(Icons.Rounded.Language, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(tr(R.string.lang_label), style = MaterialTheme.typography.titleMedium)
                        }
                        FilterChip(
                            selected = prefs.languageTag == "en",
                            onClick = { onSetLanguage("en") },
                            label = { Text("EN") },
                            modifier = Modifier.testTag("lang_en_chip")
                        )
                        FilterChip(
                            selected = prefs.languageTag == "ka",
                            onClick = { onSetLanguage("ka") },
                            label = { Text("ქარ") },
                            modifier = Modifier.testTag("lang_ka_chip")
                        )
                    }
                    IconButton(onClick = onToggleTheme, modifier = Modifier.testTag("security_theme_toggle")) {
                        Icon(
                            if (prefs.darkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                            contentDescription = tr(if (prefs.darkTheme) R.string.theme_toggle_light else R.string.theme_toggle_dark)
                        )
                    }
                }
            }
        }

        // Displays & Samsung DeX
        item {
            SectionHeader(
                title = tr(R.string.security_displays_title),
                action = {
                    OutlinedButton(onClick = onRefreshDisplays) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(tr(R.string.security_refresh_displays))
                    }
                }
            )
        }
        items(displays.distinctBy { it.displayId }, key = { it.displayId }) { d ->
            Surface(
                onClick = { onSelectDisplay(d.displayId) },
                shape = RoundedCornerShape(14.dp),
                color = if (d.displayId == selectedDisplayId) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (d.displayId == selectedDisplayId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    RadioButton(selected = d.displayId == selectedDisplayId, onClick = { onSelectDisplay(d.displayId) })
                    Icon(
                        if (d.isDefaultPhone) Icons.Rounded.Smartphone else Icons.Rounded.DesktopWindows,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(d.shortLabel(), style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${d.densityDpi}dpi • ${d.refreshRateHz.toInt()}Hz • rot=${d.rotation * 90}° • ${d.stateLabel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Unified Full Access Mode
        item {
            SectionHeader(tr(R.string.security_tiers_title))
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(tr(R.string.security_unrestricted_title), style = MaterialTheme.typography.titleMedium)
                            Text(
                                tr(R.string.security_unrestricted_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = prefs.unrestrictedMode,
                            onCheckedChange = onSetUnrestrictedMode,
                            modifier = Modifier.testTag("unrestricted_mode_switch")
                        )
                    }
                    HorizontalDivider()
                    TierRow(
                        label = tr(R.string.security_tier1_desc),
                        status = if (tierStatus.accessibilityBound) "ACTIVE" else "NOT ENABLED",
                        ok = tierStatus.accessibilityBound
                    )
                    HorizontalDivider()
                    TierRow(
                        label = tr(R.string.security_tier2_desc),
                        status = when {
                            tierStatus.shizukuBinderReady -> "READY"
                            tierStatus.shizukuInstalled -> "INSTALLED"
                            else -> "NOT INSTALLED"
                        },
                        ok = tierStatus.shizukuBinderReady
                    )
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(tr(R.string.security_tier3_desc), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (tierStatus.rootBinaryDetected) "su detected: ${tierStatus.detectedSuPath}" else "No su binary detected on device",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (tierStatus.rootBinaryDetected) SuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = prefs.rootEnabled,
                            onCheckedChange = onSetRootEnabled,
                            modifier = Modifier.testTag("root_optin_switch")
                        )
                    }
                }
            }
        }

        item {
            SectionHeader(tr(R.string.security_kill_title))
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(tr(R.string.security_vol_kill_label), style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Press Volume Down 3× rapidly to stop all agent actions. Quick Settings tile \"Stop DexAI\" is also available.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = prefs.volumeKillSwitchEnabled, onCheckedChange = onSetVolumeKill)
                    }
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(tr(R.string.security_open_sandbox), style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Opens an isolated test window on display #$selectedDisplayId with temporary workspace and auto-cleanup.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenSandbox,
                            modifier = Modifier.testTag("security_open_sandbox_button")
                        ) {
                            Text(tr(R.string.agent_open_sandbox))
                        }
                    }
                }
            }
        }

        // Self-Development Toolchain (Build Bridge + APK Backup/Rollback)
        item {
            SectionHeader(tr(R.string.selfdev_section_title))
            Spacer(Modifier.height(6.dp))
            SelfDevToolchainCard(
                buildBridgeUrl = prefs.buildBridgeUrl,
                hasBuildBridgeToken = hasBuildBridgeToken,
                buildBridgeState = buildBridgeState,
                backupMeta = backupMeta,
                canInstallPackages = canInstallPackages,
                onSaveConfig = onSaveBuildBridgeConfig,
                onClearToken = onClearBuildBridgeToken,
                onCheckHealth = onCheckBuildBridgeHealth,
                onRunCommand = onRunBuildCommand,
                onCancelBuild = onCancelBuildCommand,
                onWriteServerScript = onWriteBuildServerScript,
                onBackupApk = onBackupApk,
                onRollbackApk = onRollbackApk,
                onOpenInstallSettings = onOpenInstallPermissionSettings
            )
        }

        // Unified Action Policy Matrix
        item {
            SectionHeader(
                title = tr(R.string.security_policy_title),
                action = {
                    OutlinedButton(
                        onClick = { onSetUnrestrictedMode(true) },
                        modifier = Modifier.testTag("allow_all_policy_button")
                    ) {
                        Text(tr(R.string.security_allow_all_btn))
                    }
                }
            )
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val effectiveMatrix = prefs.effectivePolicyMatrix()
                    val editableCategories = RiskCategory.entries.filter { it != RiskCategory.LOW_OBSERVE }
                    editableCategories.forEachIndexed { idx, cat ->
                        val current = effectiveMatrix.actionFor(ControlTier.TIER_1_ACCESSIBILITY, cat)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                cat.name.replace('_', ' '),
                                style = MaterialTheme.typography.labelLarge
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                PolicyAction.entries.forEach { action ->
                                    FilterChip(
                                        selected = current == action,
                                        onClick = { onUpdatePolicy(ControlTier.TIER_1_ACCESSIBILITY, cat, action) },
                                        label = { Text(action.name, style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                        }
                        if (idx < editableCategories.lastIndex) {
                            HorizontalDivider()
                        }
                    }
                }
            }
        }

        // Permissions Explained
        item {
            SectionHeader(tr(R.string.security_perms_title))
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PermissionRow(
                        name = "INTERNET (Outbound Only)",
                        reason = "Contacts only LLM providers and MCP servers you explicitly configure. Zero analytics, zero telemetry, zero inbound server.",
                        active = true,
                        onAction = null
                    )
                    HorizontalDivider()
                    PermissionRow(
                        name = "AccessibilityService (Tier 1)",
                        reason = "Reads UI trees per displayId, runs gestures, captures screenshots, and handles the triple-Volume-Down kill switch.",
                        active = tierStatus.accessibilityBound,
                        actionLabel = tr(R.string.perm_open_settings),
                        onAction = { safeOpenSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
                    )
                    HorizontalDivider()
                    PermissionRow(
                        name = "Notification Listener (Optional)",
                        reason = "Lets the agent read active notifications via list_notifications tool when you ask.",
                        active = tierStatus.notificationsBound,
                        actionLabel = tr(R.string.perm_open_settings),
                        onAction = { safeOpenSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }
                    )
                    if (Build.VERSION.SDK_INT >= 33) {
                        HorizontalDivider()
                        PermissionRow(
                            name = "POST_NOTIFICATIONS",
                            reason = "Shows the foreground task status notification with an emergency STOP action button.",
                            active = notifGranted,
                            actionLabel = tr(R.string.perm_request),
                            onAction = {
                                runCatching { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                                    .onFailure { onNotify("Could not open permission prompt.") }
                            }
                        )
                    }
                }
            }
        }

        // Local Audit Log
        item {
            SectionHeader(
                title = tr(R.string.security_audit_title),
                action = {
                    IconButton(
                        onClick = onClearAudit,
                        enabled = auditLogs.isNotEmpty(),
                        modifier = Modifier.testTag("clear_audit_button")
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = tr(R.string.security_audit_clear))
                    }
                }
            )
        }
        if (auditLogs.isEmpty()) {
            item {
                Text(
                    tr(R.string.security_audit_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(auditLogs.take(50), key = { it.id }) { log ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "${log.toolName} • ${log.outcome}",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (log.outcome == "OK") SuccessGreen else if (log.outcome == "DENIED" || log.outcome == "STOPPED") WarningAmber else DangerRed
                            )
                            Text(timeFmt.format(Date(log.timestamp)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            "displayId=${log.displayId} • ${log.tier} • risk=${log.riskCategory} (${log.policyAction})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(log.argsRedacted, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                    }
                }
            }
        }
        // Recent LLM / Tool / Crash Diagnostics
        item {
            SectionHeader(
                title = tr(R.string.security_diagnostics_title),
                action = {
                    IconButton(
                        onClick = onClearDiagnostics,
                        enabled = diagnosticEvents.isNotEmpty(),
                        modifier = Modifier.testTag("clear_diagnostics_button")
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = tr(R.string.security_audit_clear))
                    }
                }
            )
        }
        if (diagnosticEvents.isEmpty()) {
            item {
                Text(
                    tr(R.string.security_audit_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(diagnosticEvents.take(20), key = { it.id }) { ev ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, if (ev.error.isNotBlank() || ev.kind == "CRASH") DangerRed.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "${ev.kind}${if (ev.isSandbox) " [SBX]" else ""}${if (ev.toolName.isNotBlank()) " • ${ev.toolName}" else ""}${if (ev.httpStatus != null) " • HTTP ${ev.httpStatus}" else ""}",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (ev.error.isNotBlank() || ev.kind == "CRASH") DangerRed else SuccessGreen
                            )
                            Text(timeFmt.format(Date(ev.timestamp)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (ev.provider.isNotBlank() || ev.model.isNotBlank() || ev.finishReason.isNotBlank()) {
                            Text(
                                "${ev.provider} • ${ev.model} • finish=${ev.finishReason.ifBlank { "-" }} • tok=${ev.inputTokens}/${ev.outputTokens} • ${ev.latencyMs}ms",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (ev.error.isNotBlank()) {
                            Text(ev.error, style = MaterialTheme.typography.bodySmall, color = DangerRed, maxLines = 3)
                        } else if (ev.resultPreview.isNotBlank()) {
                            Text(ev.resultPreview, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SectionHeader(title: String, action: (@Composable () -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Rounded.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Text(title, style = MaterialTheme.typography.titleMedium)
        }
        action?.invoke()
    }
}

@Composable
private fun TierRow(label: String, status: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(end = 8.dp))
        Text(
            status,
            style = MaterialTheme.typography.labelSmall,
            color = if (ok) SuccessGreen else WarningAmber
        )
    }
}

@Composable
private fun PermissionRow(
    name: String,
    reason: String,
    active: Boolean,
    actionLabel: String? = null,
    onAction: (() -> Unit)?
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                tr(if (active) R.string.perm_granted else R.string.perm_needed),
                style = MaterialTheme.typography.labelSmall,
                color = if (active) SuccessGreen else WarningAmber
            )
        }
        if (onAction != null && actionLabel != null) {
            OutlinedButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}
