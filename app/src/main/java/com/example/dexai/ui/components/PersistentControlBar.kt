package com.example.dexai.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dexai.core.security.ControlTier
import com.example.dexai.display.TargetDisplay
import com.example.ui.theme.DangerRed
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.WarningAmber

/**
 * Persistent top control bar visible on every tab:
 * - active phase status
 * - always-visible emergency STOP kill button
 * - per-session Control Tier switcher (T1 / T2 / T3)
 * - multi-display selector (Phone vs Samsung DeX / external displayId)
 */
@Composable
fun PersistentControlBar(
    isRunning: Boolean,
    phaseLabel: String,
    activeTier: ControlTier,
    displays: List<TargetDisplay>,
    selectedDisplayId: Int,
    rootEnabled: Boolean,
    onSelectTier: (ControlTier) -> Unit,
    onSelectDisplay: (Int) -> Unit,
    onEmergencyStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeDisplay = displays.firstOrNull { it.displayId == selectedDisplayId } ?: displays.firstOrNull()
    var displayMenuOpen by remember { mutableStateOf(false) }

    val statusDotColor = when {
        isRunning -> WarningAmber
        phaseLabel == "STOPPED" || phaseLabel == "ERROR" -> DangerRed
        else -> SuccessGreen
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 3.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = statusDotColor,
                        modifier = Modifier.size(10.dp)
                    ) {}
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = phaseLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isRunning) WarningAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            maxLines = 1
                        )
                    }
                }

                // Always-visible emergency Stop button
                FilledTonalButton(
                    onClick = onEmergencyStop,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (isRunning) DangerRed else MaterialTheme.colorScheme.errorContainer,
                        contentColor = if (isRunning) Color.White else MaterialTheme.colorScheme.onErrorContainer
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.testTag("emergency_stop_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = stringResource(R.string.kill_switch_desc),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.stop_button),
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ControlTier.entries.forEach { tier ->
                    val label = when (tier) {
                        ControlTier.TIER_1_ACCESSIBILITY -> stringResource(R.string.tier_1_short)
                        ControlTier.TIER_2_SHIZUKU_SHELL -> stringResource(R.string.tier_2_short)
                        ControlTier.TIER_3_ROOT -> stringResource(R.string.tier_3_short)
                    }
                    val locked = tier == ControlTier.TIER_3_ROOT && !rootEnabled
                    FilterChip(
                        selected = activeTier == tier,
                        onClick = { onSelectTier(tier) },
                        label = {
                            Text(
                                text = if (locked) "$label (OFF)" else label,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                        ),
                        modifier = Modifier.testTag("tier_chip_${tier.level}")
                    )
                }

                // Multi-display target selector
                Box {
                    Surface(
                        onClick = { displayMenuOpen = true },
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.testTag("display_selector_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (activeDisplay?.isDefaultPhone != false) Icons.Rounded.Smartphone else Icons.Rounded.DesktopWindows,
                                contentDescription = stringResource(R.string.target_display_desc),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = activeDisplay?.shortLabel() ?: "#0 Phone",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    DropdownMenu(
                        expanded = displayMenuOpen,
                        onDismissRequest = { displayMenuOpen = false }
                    ) {
                        displays.forEach { d ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(d.shortLabel(), style = MaterialTheme.typography.labelLarge)
                                        Text(
                                            "${d.densityDpi}dpi • ${d.refreshRateHz.toInt()}Hz • ${d.stateLabel}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                leadingIcon = {
                                    Icon(
                                        if (d.isDefaultPhone) Icons.Rounded.Smartphone else Icons.Rounded.DesktopWindows,
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    displayMenuOpen = false
                                    onSelectDisplay(d.displayId)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
