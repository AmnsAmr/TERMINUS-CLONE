package com.necroware.terminusplayer.ui.screens.gapfinder

import com.necroware.terminusplayer.ui.components.TerminalActionText
import com.necroware.terminusplayer.ui.components.TerminalButton
import com.necroware.terminusplayer.ui.components.TerminalButtonVariant
import com.necroware.terminusplayer.ui.components.TerminalToggleButton

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.necroware.terminusplayer.ui.components.TerminalHeader
import com.necroware.terminusplayer.ui.components.TerminalBorder

@Composable
fun GapFinderScreen(
    viewModel: GapFinderViewModel = hiltViewModel(),
    onBack: () -> Unit = {}
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val error by viewModel.errorMessage.collectAsStateWithLifecycle()

    var thresholdStr by remember { mutableStateOf(settings?.threshold?.toString() ?: "0.0") }
    LaunchedEffect(settings?.threshold) {
        settings?.threshold?.let { thresholdStr = it.toString() }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        TerminalHeader(title = "GAPFINDER")
        
        Text(
            text = "< BACK",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clickable { onBack() }
        )

        val currentSettings = settings
        if (currentSettings != null) {
            val s = currentSettings
            TerminalBorder(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("SETTINGS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { viewModel.updateSettings(!s.enabled, s.threshold) }
                    ) {
                        Text(
                            text = "Enabled",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f).padding(end = 12.dp)
                        )
                        TerminalToggleButton(checked = s.enabled)
                    }
                    OutlinedTextField(
                        value = thresholdStr,
                        onValueChange = { thresholdStr = it },
                        label = { Text("Threshold") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    TerminalButton(
                        text = "SAVE SETTINGS",
                        onClick = { viewModel.updateSettings(s.enabled, thresholdStr.toFloatOrNull() ?: s.threshold) },
                        variant = TerminalButtonVariant.PRIMARY
                    )
                }
            }
        } else {
            TerminalBorder(modifier = Modifier.fillMaxWidth()) {
                Text("Loading settings or unavailable...", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        TerminalBorder(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("STATUS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                status?.let { st ->
                    Text("Running: ${st.running}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    Text("Progress: ${st.progress}%", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    Text("Track: ${st.currentTrack ?: "None"}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                }
                TerminalButton(
                    text = "RUN GAPFINDER",
                    onClick = { viewModel.runGapFinder() },
                    variant = TerminalButtonVariant.PRIMARY
                )
            }
        }

        if (error.isNotBlank()) {
            Text(error, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}
