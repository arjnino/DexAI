package com.example.dexai.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AllInclusive
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dexai.control.TierStatusSnapshot
import com.example.dexai.core.security.ControlTier
import com.example.dexai.display.TargetDisplay
import com.example.dexai.ui.tr
import com.example.ui.theme.DangerRed
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.WarningAmber

/**
 * Compact persistent top control bar visible on every tab:
 * - active phase status (+ elapsed seconds when running)
 * - always-visible emergency STOP kill button
 * - single unified Full Access indicator pill (auto-resolves deepest access)
 * - multi-display selector (Phone vs Samsung DeX / external displayId)
 */
@Composable
fun PersistentControlBar(
    isRunning: Boolean,
    phaseLabel: String,
    elapsedSeconds: Int = 0,
    activeTier: ControlTier,
    displays: List<TargetDisplay>,
    selectedDisplayId: Int,
    rootEnabled: Boolean,
    tierStatus: TierStatusSnapshot? = null,
    unrestrictedMode: Boolean = true,
    onFullAccessClick: () -> Unit = {},
    onSelectTier: (ControlTier) -> Unit = {},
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
    val statusText = if (isRunning && elapsedSeconds > 0) "$phaseLabel ${elapsedSeconds}s" else phaseLabel
    val compactDisplayText = activeDisplay?.let {
        if (it.isDefaultPhone) "#${it.displayId} Phone" else "#${it.displayId} DeX"
    } ?: "#0 Phone"

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            // Row 1: App title + status pill + STOP button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = statusDotColor,
                        modifier = Modifier.size(8.dp)
                    ) {}
                    Text(
                        text = tr(R.string.app_name),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isRunning) WarningAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Compact always-visible emergency STOP pill with 48dp accessible hit box
                Surface(
                    onClick = onEmergencyStop,
                    color = if (isRunning) DangerRed else MaterialTheme.colorScheme.errorContainer,
                    contentColor = if (isRunning) Color.White else MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("emergency_stop_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Stop,
                            contentDescription = tr(R.string.kill_switch_desc),
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = tr(R.string.stop_button),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            maxLines = 1
                        )
                    }
                }
            }

            // Row 2: Unified Full Access pill + Display selector
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val accessSuffix = when {
                    tierStatus?.rootBinaryDetected == true && rootEnabled -> " • Root"
                    tierStatus?.accessibilityBound == true -> " • A11y"
                    else -> ""
                }
                val baseLabel = if (unrestrictedMode) tr(R.string.full_access_chip) else tr(R.string.guided_access_chip)
                Surface(
                    onClick = {
                        onFullAccessClick()
                        onSelectTier(activeTier)
                    },
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("full_access_chip")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AllInclusive,
                            contentDescription = baseLabel,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "$baseLabel$accessSuffix",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(Modifier.weight(1f))

                // Compact multi-display target selector
                Box {
                    Surface(
                        onClick = { displayMenuOpen = true },
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("display_selector_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = if (activeDisplay?.isDefaultPhone != false) Icons.Rounded.Smartphone else Icons.Rounded.DesktopWindows,
                                contentDescription = tr(R.string.target_display_desc),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = compactDisplayText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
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
