package com.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.assistant.MainUiState
import com.assistant.designsystem.icons.AssistantIcons

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    onBack: () -> Unit,
    onEnableAssistant: () -> Unit,
    onTryOverlay: () -> Unit,
    onOpenModels: () -> Unit,
    onAutoSpeakChange: (Boolean) -> Unit,
    onSpeechRateChange: (Float) -> Unit,
    onAllowOnlineVoicesChange: (Boolean) -> Unit,
    onSelectVoice: (String?) -> Unit,
    onPreviewVoice: (String?) -> Unit,
    onDevTracesChange: (Boolean) -> Unit,
    onPrewarmChange: (Boolean) -> Unit,
    onWebGroundingChange: (Boolean) -> Unit,
    onBenchmark: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(AssistantIcons.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Default Assistant Role
            SettingsSectionCard(title = "Digital Assistant Role") {
                Text(
                    text = when {
                        state.roleGranted -> "Active — your assist gesture opens this assistant."
                        !state.roleAvailable -> "Not offered on this device."
                        else -> "Not set yet. Choose Assistant in Android's default digital assistant picker."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!state.roleGranted && state.roleAvailable) {
                        Button(
                            onClick = onEnableAssistant,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Set as Default")
                        }
                    }
                    OutlinedButton(
                        onClick = onTryOverlay,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Try Overlay")
                    }
                }
            }

            // Voice & Speech
            SettingsSectionCard(title = "Voice & Speech") {
                SettingToggleRow(
                    title = "Read replies aloud",
                    subtitle = "Stream answers sentence-by-sentence with Google TTS",
                    checked = state.settings.autoSpeakReplies,
                    onCheckedChange = onAutoSpeakChange,
                )
                SettingToggleRow(
                    title = "Prefer HD / neural voices",
                    subtitle = "Use Google's highest-quality voices when online, falling back to offline automatically",
                    checked = state.settings.allowOnlineVoices,
                    onCheckedChange = onAllowOnlineVoicesChange,
                )
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Speech rate", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "${"%.1f".format(state.settings.speechRate)}×",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    @Suppress("DEPRECATION")
                    Slider(
                        value = state.settings.speechRate,
                        onValueChange = onSpeechRateChange,
                        valueRange = 0.6f..1.8f,
                        steps = 5,
                    )
                }

                if (state.availableVoices.isNotEmpty()) {
                    Text(
                        text = "Voice (tap to select & preview)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Auto option
                    val autoSelected = state.settings.preferredVoiceName == null
                    Surface(
                        onClick = { onSelectVoice(null) },
                        color = if (autoSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        else MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = autoSelected, onClick = { onSelectVoice(null) })
                            Text(
                                "Auto (best available)",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = { onPreviewVoice(null) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    AssistantIcons.VolumeUp,
                                    contentDescription = "Preview",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }

                    state.availableVoices.take(8).forEach { voice ->
                        val selected = state.settings.preferredVoiceName == voice.name
                        Surface(
                            onClick = { onSelectVoice(voice.name) },
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected, onClick = { onSelectVoice(voice.name) })
                                Text(
                                    voice.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = { onPreviewVoice(voice.name) },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        AssistantIcons.VolumeUp,
                                        contentDescription = "Preview voice",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // AI & Performance
            SettingsSectionCard(title = "AI & Performance") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Active backend", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            state.activeEngineLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = onOpenModels, shapes = ButtonDefaults.shapes()) {
                        Text("Change")
                    }
                }

                SettingToggleRow(
                    title = "Web search grounding",
                    subtitle = "Search the web for up-to-date answers and summarize them with your AI model",
                    checked = state.settings.webGroundingEnabled,
                    onCheckedChange = onWebGroundingChange,
                )
                SettingToggleRow(
                    title = "Pre-warm AI on launch",
                    subtitle = "Off keeps startup instant and RAM near zero until needed",
                    checked = state.settings.prewarmModelOnLaunch,
                    onCheckedChange = onPrewarmChange,
                )
            }

            // Developer Diagnostics (tucked neatly out of main UX)
            SettingsSectionCard(title = "Developer Diagnostics") {
                Text(
                    text = "Tier 0 deterministic engine · ${state.ruleCount} rules · ${state.toolCount} tools",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SettingToggleRow(
                    title = "Show routing traces",
                    subtitle = "Display Tier 0 rule IDs and confidence beneath replies",
                    checked = state.settings.showDeveloperTraces,
                    onCheckedChange = onDevTracesChange,
                )
                OutlinedButton(
                    onClick = onBenchmark,
                    enabled = !state.benchBusy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.benchBusy) "Benchmarking GPU & CPU…" else "Benchmark local model (GPU vs CPU)")
                }
                if (state.benchBusy) {
                    LoadingIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (state.benchResult.isNotBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = state.benchResult,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
