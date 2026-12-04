package com.assistant.ui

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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.assistant.MainUiState

/**
 * Launcher screen: role status first, playground second.
 *
 * The playground is not a toy. While there is no device — or when ASR is being
 * flaky — it is the fastest loop for "does the router still do the right thing",
 * and it shows the trace rather than hiding it so a failure is a two-second fix
 * rather than a logcat session.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MainScreen(
    state: MainUiState,
    onEnableAssistant: () -> Unit,
    onTryAssistant: () -> Unit,
    onRun: (String) -> Unit,
    onBenchmark: () -> Unit = {},
) {
    var draft by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Assistant") },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "On-device cascade · Tier 0 · FunctionGemma · Gemma 3",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            RoleCard(state = state, onEnableAssistant = onEnableAssistant, onTryAssistant = onTryAssistant)

            Card {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Try a command", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("set an alarm for 7am") },
                        maxLines = 3,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val text = draft
                            draft = ""
                            onRun(text)
                        }, shapes = ButtonDefaults.shapes()) { Text("Run") }                    }
                    if (state.lastTrace.isNotBlank()) {
                        Text(
                            text = state.lastTrace,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.lastReply.isNotBlank()) {
                        Text(state.lastReply, style = MaterialTheme.typography.titleMedium)
                    }
                }
            }

            Card {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Engine", style = MaterialTheme.typography.titleMedium)
                    Stat("Router", "deterministic · ${state.ruleCount} rules")
                    Stat("Tools", "${state.toolCount} dispatchable")
                    Stat(
                        "Model",
                        state.tier1Model ?: "no chat model — Tier 1 idle",
                    )
                    Stat("Resolver", if (state.resolverInstalled) "installed" else "installing")
                    Spacer(Modifier.height(8.dp))
                    // Backend selection is a measurement, not a preference. Published
                    // latency is all Snapdragon; this is the only way to learn what a
                    // Tensor G3 does with this file.
                    //
                    // This button used to sit directly under the Card with no
                    // padding of its own, so it ran edge to edge while everything
                    // above it had 16 dp. It now lives inside the padded content.
                    OutlinedButton(
                        onClick = onBenchmark,
                        enabled = !state.benchBusy,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(
                            if (state.benchBusy) "Benchmarking…" else "Benchmark model on device"
                        )
                    }
                    if (state.benchBusy) {
                        // A 36-second NPU run with only an ellipsis reads as a
                        // hung app. The expressive loading indicator is the
                        // honest signal that work is happening.
                        LoadingIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                if (state.benchResult.isNotBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium,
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
        }
    }
}

@Composable
private fun RoleCard(
    state: MainUiState,
    onEnableAssistant: () -> Unit,
    onTryAssistant: () -> Unit,
) {
    Card {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Assistant role", style = MaterialTheme.typography.titleMedium)
            Text(
                text = when {
                    state.roleGranted -> "Granted — the assist gesture opens this app."
                    !state.roleAvailable -> "Not offered by this device."
                    else -> "Not granted. Until it is, the gesture never reaches the app."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!state.roleGranted && state.roleAvailable) {
                Button(onClick = onEnableAssistant, modifier = Modifier.fillMaxWidth()) {
                    Text("Make Assistant your digital assistant")
                }
            } else if (state.roleGranted) {
                OutlinedButton(onClick = onTryAssistant, modifier = Modifier.fillMaxWidth()) {
                    Text("Open the assistant surface")
                }
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
