package com.assistant.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.assistant.MainUiState
import com.assistant.designsystem.icons.AssistantIcons
import com.assistant.llm.AiCoreStatus
import com.assistant.llm.LocalAcceleratorPreference
import com.assistant.llm.RemoteApiPreset
import com.assistant.llm.config.AiProvider
import com.assistant.llm.model.ModelArtifact
import com.assistant.llm.model.ModelCatalog
import java.io.File

/**
 * Material 3 Expressive screen for managing the single flexible AI tier:
 * Tier 0 Only, On-Device GPU (LiteRT-LM + BYO .litertlm picker), Built-in Gemini Nano (AICore),
 * and Custom Cloud / Local Ollama API.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ModelsScreen(
    state: MainUiState,
    onBack: () -> Unit,
    onSelectProvider: (AiProvider) -> Unit,
    onImportModel: () -> Unit,
    onDownloadCatalog: (ModelArtifact) -> Unit,
    onCancelTransfer: () -> Unit,
    onSelectLocalModel: (String) -> Unit,
    onDeleteLocalModel: (File) -> Unit,
    onSetAccelerator: (LocalAcceleratorPreference) -> Unit,
    onRefreshAiCore: () -> Unit,
    onDownloadAiCore: () -> Unit,
    onSaveRemote: (RemoteApiPreset, String, String, String) -> Unit,
) {
    val active = state.settings.provider

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("AI Models & Backends") },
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
            Text(
                text = "Tier 0 handles everyday device commands instantly with 0 MB AI RAM. Choose how open-ended questions are answered:",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!state.statusBanner.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = state.statusBanner,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }

            state.transfer?.let { t ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(t.label, style = MaterialTheme.typography.titleMedium)
                            TextButton(onClick = onCancelTransfer) { Text("Cancel") }
                        }
                        if (t.fraction >= 0f) {
                            LinearProgressIndicator(
                                progress = { t.fraction },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                text = "${t.bytesDoneMiB} / ${t.totalBytesMiB} MiB (${(t.fraction * 100).toInt()}%)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                text = "${t.bytesDoneMiB} MiB copied…",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 1. Tier 0 Only
            ProviderCard(
                provider = AiProvider.TIER0_ONLY,
                selected = active == AiProvider.TIER0_ONLY,
                onSelect = { onSelectProvider(AiProvider.TIER0_ONLY) },
            )

            // 2. On-Device GPU (LiteRT-LM + BYO)
            ProviderCard(
                provider = AiProvider.LOCAL_LITERT,
                selected = active == AiProvider.LOCAL_LITERT,
                onSelect = { onSelectProvider(AiProvider.LOCAL_LITERT) },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocalAcceleratorPreference.entries.forEach { pref ->
                            FilterChip(
                                selected = state.settings.localAccelerator == pref,
                                onClick = { onSetAccelerator(pref) },
                                label = {
                                    Text(
                                        when (pref) {
                                            LocalAcceleratorPreference.AUTO_NPU -> "NPU (Auto)"
                                            LocalAcceleratorPreference.AUTO_GPU -> "GPU (Auto)"
                                            LocalAcceleratorPreference.CPU_ONLY -> "CPU Only"
                                        }
                                    )
                                },
                            )
                        }
                    }

                    Button(
                        onClick = onImportModel,
                        enabled = state.transfer == null,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(AssistantIcons.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Import your own .litertlm model")
                    }

                    if (state.installedModels.isNotEmpty()) {
                        Text(
                            text = "Installed models",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        state.installedModels.forEach { model ->
                            val isSelected = state.settings.localModelPath == model.file.absolutePath
                            Surface(
                                onClick = { onSelectLocalModel(model.file.absolutePath) },
                                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                else MaterialTheme.colorScheme.surfaceContainer,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = isSelected,
                                        onClick = { onSelectLocalModel(model.file.absolutePath) },
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(model.displayName, style = MaterialTheme.typography.bodyLarge)
                                        Text(
                                            "${model.sizeMiB} MiB · ${model.file.name}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(onClick = { onDeleteLocalModel(model.file) }) {
                                        Icon(
                                            AssistantIcons.Delete,
                                            contentDescription = "Delete model",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Text(
                        text = "Curated GPU models",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ModelCatalog.all.forEach { artifact ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "${artifact.displayName} (~${artifact.approxMiB.toInt()} MiB)",
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(
                                        artifact.description,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (!artifact.gated) {
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedButton(
                                        onClick = { onDownloadCatalog(artifact) },
                                        enabled = state.transfer == null,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Icon(AssistantIcons.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. Built-in Gemini Nano (AICore)
            ProviderCard(
                provider = AiProvider.AICORE_NANO,
                selected = active == AiProvider.AICORE_NANO,
                onSelect = { onSelectProvider(AiProvider.AICORE_NANO) },
            ) {
                val statusLabel = when (state.aiCoreStatus) {
                    AiCoreStatus.AVAILABLE -> "Available and ready on this device"
                    AiCoreStatus.DOWNLOADABLE -> "Supported — system model ready to download"
                    AiCoreStatus.DOWNLOADING -> "Downloading via Android AICore…"
                    AiCoreStatus.UNAVAILABLE -> "Not supported on this device (use GPU or Custom API)"
                    null -> "Checking device support…"
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!state.aiCoreDetail.isNullOrBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = state.aiCoreDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    }
                    if (!state.aiCoreDownloadMessage.isNullOrBlank()) {
                        Text(
                            text = state.aiCoreDownloadMessage,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (state.aiCoreStatus == AiCoreStatus.DOWNLOADABLE) {
                            Button(onClick = onDownloadAiCore, shapes = ButtonDefaults.shapes()) {
                                Text("Download Gemini Nano")
                            }
                        }
                        OutlinedButton(onClick = onRefreshAiCore, shapes = ButtonDefaults.shapes()) {
                            Text("Re-check")
                        }
                    }
                }
            }

            // 4. BYO Cloud / Local Ollama API
            ProviderCard(
                provider = AiProvider.REMOTE_API,
                selected = active == AiProvider.REMOTE_API,
                onSelect = { onSelectProvider(AiProvider.REMOTE_API) },
            ) {
                var preset by remember(state.settings.remotePreset) { mutableStateOf(state.settings.remotePreset) }
                var baseUrl by remember(state.settings.remoteBaseUrl) { mutableStateOf(state.settings.remoteBaseUrl) }
                var apiKey by remember(state.settings.remoteApiKey) { mutableStateOf(state.settings.remoteApiKey) }
                var model by remember(state.settings.remoteModel) { mutableStateOf(state.settings.remoteModel) }

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RemoteApiPreset.entries.forEach { p ->
                            FilterChip(
                                selected = preset == p,
                                onClick = {
                                    preset = p
                                    baseUrl = p.defaultBaseUrl
                                    model = p.defaultModel
                                },
                                label = {
                                    Text(
                                        when (p) {
                                            RemoteApiPreset.OPENAI_COMPATIBLE -> "OpenAI"
                                            RemoteApiPreset.GEMINI -> "Gemini"
                                            RemoteApiPreset.OLLAMA -> "Ollama"
                                        }
                                    )
                                },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text("Model name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (preset != RemoteApiPreset.OLLAMA) {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("API Key") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Button(
                        onClick = { onSaveRemote(preset, baseUrl, apiKey, model) },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Save & Activate API")
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ProviderCard(
    provider: AiProvider,
    selected: Boolean,
    onSelect: () -> Unit,
    expandedContent: (@Composable () -> Unit)? = null,
) {
    Surface(
        onClick = onSelect,
        color = if (selected) MaterialTheme.colorScheme.surfaceContainerHigh
        else MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(24.dp),
        border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected, onClick = onSelect)
                Spacer(Modifier.width(6.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = provider.displayName,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = provider.subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (selected && expandedContent != null) {
                expandedContent()
            }
        }
    }
}
