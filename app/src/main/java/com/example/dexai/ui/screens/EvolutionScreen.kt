package com.example.dexai.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dexai.selfdev.AutoAuditSummary
import com.example.dexai.selfdev.BuildBridgeState
import com.example.dexai.selfdev.EvolutionProposal
import com.example.dexai.selfdev.ProposalStatus
import com.example.dexai.selfdev.WebSearchResult
import com.example.dexai.ui.tr
import com.example.ui.theme.DangerRed
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.WarningAmber

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EvolutionScreen(
    auditSummary: AutoAuditSummary,
    proposals: List<EvolutionProposal>,
    bridgeState: BuildBridgeState,
    researchResults: List<WebSearchResult>,
    isResearching: Boolean,
    onRunAutoAudit: () -> Unit,
    onSearchWeb: (String) -> Unit,
    onAddProposalFromResult: (WebSearchResult) -> Unit,
    onApproveAndBuildDev: (EvolutionProposal) -> Unit,
    onBuildDevOnly: (EvolutionProposal) -> Unit,
    onInstallDevApk: () -> Unit,
    onRejectProposal: (EvolutionProposal) -> Unit,
    modifier: Modifier = Modifier
) {
    var query by remember { mutableStateOf("") }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Auto-Audit Card
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(tr(R.string.evo_audit_title), style = MaterialTheme.typography.titleMedium)
                        }
                        Button(
                            onClick = onRunAutoAudit,
                            modifier = Modifier.testTag("evo_run_audit_btn")
                        ) {
                            Text(tr(R.string.evo_run_audit))
                        }
                    }
                    Text(
                        tr(R.string.evo_audit_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        StatBadge("Events: ${auditSummary.totalEvents}", MaterialTheme.colorScheme.primary)
                        StatBadge("Crashes: ${auditSummary.crashCount}", if (auditSummary.crashCount > 0) DangerRed else SuccessGreen)
                        StatBadge("Errors: ${auditSummary.errorCount}", if (auditSummary.errorCount > 0) WarningAmber else SuccessGreen)
                        StatBadge("Truncated: ${auditSummary.truncatedCount}", if (auditSummary.truncatedCount > 0) WarningAmber else SuccessGreen)
                        StatBadge(
                            if (bridgeState.isConnected) "Bridge: ON" else "Bridge: OFF",
                            if (bridgeState.isConnected) SuccessGreen else WarningAmber
                        )
                    }
                }
            }
        }

        // 2. Allowlisted Web Research Card
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Rounded.Public, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text(tr(R.string.evo_research_title), style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        tr(R.string.evo_research_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text(tr(R.string.evo_research_hint), style = MaterialTheme.typography.bodySmall) },
                            singleLine = true,
                            modifier = Modifier.weight(1f).testTag("evo_research_input")
                        )
                        Button(
                            onClick = { if (query.isNotBlank()) onSearchWeb(query) },
                            enabled = !isResearching && query.isNotBlank(),
                            modifier = Modifier.testTag("evo_research_btn")
                        ) {
                            if (isResearching) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        }
                    }

                    if (researchResults.isNotEmpty()) {
                        HorizontalDivider()
                        researchResults.forEach { res ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(res.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(res.url, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (res.snippet.isNotBlank()) {
                                    Text(res.snippet, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                                }
                                OutlinedButton(onClick = { onAddProposalFromResult(res) }) {
                                    Text(tr(R.string.evo_add_proposal))
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Proposal Queue
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(tr(R.string.evo_queue_title), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(
                    onClick = onInstallDevApk,
                    modifier = Modifier.testTag("evo_install_dev_btn")
                ) {
                    Text(tr(R.string.evo_install_dev))
                }
            }
        }

        if (proposals.isEmpty()) {
            item {
                Text(
                    tr(R.string.evo_queue_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(proposals, key = { it.id }) { prop ->
                ProposalCard(
                    proposal = prop,
                    onApprove = { onApproveAndBuildDev(prop) },
                    onBuildDev = { onBuildDevOnly(prop) },
                    onReject = { onRejectProposal(prop) }
                )
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProposalCard(
    proposal: EvolutionProposal,
    onApprove: () -> Unit,
    onBuildDev: () -> Unit,
    onReject: () -> Unit
) {
    val sevColor = when (proposal.severity) {
        "HIGH" -> DangerRed
        "MEDIUM" -> WarningAmber
        else -> MaterialTheme.colorScheme.primary
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (proposal.status == ProposalStatus.BUILT_DEV || proposal.status == ProposalStatus.INSTALLED_DEV) SuccessGreen.copy(alpha = 0.6f)
            else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    proposal.title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                StatBadge(proposal.severity, sevColor)
            }
            Text(proposal.rationale, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (proposal.targetFiles.isNotEmpty()) {
                Text(
                    "Files: ${proposal.targetFiles.joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (proposal.sourceUrl.isNotBlank()) {
                Text(
                    proposal.sourceUrl,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (proposal.lastBuildNote.isNotBlank()) {
                Text(proposal.lastBuildNote, style = MaterialTheme.typography.labelSmall, color = SuccessGreen)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                StatBadge(proposal.status.name, MaterialTheme.colorScheme.secondary)
                if (proposal.status != ProposalStatus.REJECTED) {
                    Button(
                        onClick = onApprove,
                        modifier = Modifier.testTag("evo_approve_${proposal.id}")
                    ) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(" ${tr(R.string.evo_approve_btn)}")
                    }
                    OutlinedButton(onClick = onBuildDev) {
                        Text(tr(R.string.evo_build_dev_btn))
                    }
                    OutlinedButton(onClick = onReject) {
                        Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(" ${tr(R.string.evo_reject_btn)}")
                    }
                }
            }
        }
    }
}

@Composable
private fun StatBadge(label: String, tint: androidx.compose.ui.graphics.Color) {
    AssistChip(
        onClick = {},
        label = { Text(label, style = MaterialTheme.typography.labelSmall, color = tint) }
    )
}
