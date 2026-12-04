package com.assistant

import android.Manifest
import android.app.Application
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.assistant.data.ConversationHistoryStore
import com.assistant.data.SavedConversation
import com.assistant.data.SavedExchange
import com.assistant.intent.IntentResolver
import com.assistant.intent.registry.Catalog
import com.assistant.intent.routing.AssistantRules
import com.assistant.llm.AiCoreDownloadEvent
import com.assistant.llm.AiCoreStatus
import com.assistant.llm.LlmEngines
import com.assistant.llm.LocalAcceleratorPreference
import com.assistant.llm.RemoteApiPreset
import com.assistant.llm.benchmark.BenchmarkRunner
import com.assistant.llm.config.AiProvider
import com.assistant.llm.config.AiSettingsStore
import com.assistant.llm.config.AssistantSettings
import com.assistant.llm.model.InstalledModel
import com.assistant.llm.model.ModelArtifact
import com.assistant.llm.model.ModelManager
import com.assistant.llm.model.ModelTransferEvent
import com.assistant.model.RoutingTier
import com.assistant.platform.AndroidClock
import com.assistant.tools.IntentToolExecutor
import com.assistant.tools.QuickWebClient
import com.assistant.tools.ToolOutcome
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.CommandPipeline
import com.assistant.voiceinteraction.pipeline.CommandResult
import com.assistant.voiceinteraction.pipeline.PipelineEvent
import com.assistant.voiceinteraction.speech.NameMatcher
import com.assistant.voiceinteraction.speech.SentenceChunker
import com.assistant.voiceinteraction.speech.SpeechError
import com.assistant.voiceinteraction.speech.SpeechInput
import com.assistant.voiceinteraction.speech.SpeechOutput
import com.assistant.voiceinteraction.speech.VoiceOption
import com.assistant.voiceinteraction.ui.AssistantStatus
import com.assistant.voiceinteraction.ui.Exchange
import com.assistant.voiceinteraction.ui.OutcomeKind
import com.assistant.voiceinteraction.ui.PendingPermissionRequest
import com.assistant.voiceinteraction.ui.ToolCardMapper
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AppDestination { HOME, MODELS, SETTINGS }

data class PendingIntentLaunch(
    val intent: Intent,
    val id: Long,
)

data class TransferProgressUi(
    val label: String,
    val fraction: Float,
    val bytesDoneMiB: Long,
    val totalBytesMiB: Long,
)

data class MainUiState(
    val backStack: List<AppDestination> = listOf(AppDestination.HOME),
    val roleGranted: Boolean = false,
    val roleAvailable: Boolean = true,
    val toolCount: Int = 0,
    val ruleCount: Int = 0,
    val status: AssistantStatus = AssistantStatus.Idle,
    val listening: Boolean = false,
    val partial: String = "",
    val voiceLevel: Float = 0f,
    val loadingNotice: String? = null,
    val activeConversationId: String = UUID.randomUUID().toString(),
    val exchanges: List<Exchange> = emptyList(),
    val history: List<SavedConversation> = emptyList(),
    val settings: AssistantSettings = AssistantSettings(),
    val activeEngineLabel: String = "Fast Offline",
    val installedModels: List<InstalledModel> = emptyList(),
    val transfer: TransferProgressUi? = null,
    val statusBanner: String? = null,
    val aiCoreStatus: AiCoreStatus? = null,
    val aiCoreDetail: String? = null,
    val aiCoreDownloadMessage: String? = null,
    val availableVoices: List<VoiceOption> = emptyList(),
    val benchBusy: Boolean = false,
    val benchResult: String = "",
    val pendingIntent: PendingIntentLaunch? = null,
    val pendingPermission: PendingPermissionRequest? = null,
) {
    val destination: AppDestination get() = backStack.lastOrNull() ?: AppDestination.HOME
    val canNavigateBack: Boolean get() = backStack.size > 1 || exchanges.isNotEmpty()
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val resolver: IntentResolver = IntentResolver(clock = AndroidClock)
    private val executor = IntentToolExecutor(application, AndroidClock)
    private val settingsStore = AssistantRuntime.settingsStore ?: AiSettingsStore(application)
    private val modelManager = ModelManager(application)
    private val historyStore = ConversationHistoryStore(application)

    private val pipeline = CommandPipeline(
        resolver = resolver,
        executor = executor,
        ai = { AssistantRuntime.ai },
        ensureAi = { AssistantRuntime.ensureAi() },
        quickAnswer = { query ->
            withContext(Dispatchers.IO) { QuickWebClient.instantAnswer(query) }
        },
    )

    private var nextIntentId = 0L
    private var nextPermissionId = 0L
    private var nextExchangeId = 1L
    private var activeTurnJob: Job? = null
    private var transferJob: Job? = null
    @Volatile
    private var contactNames: List<String> = emptyList()

    private val speechOutput = SpeechOutput(
        context = application,
        onReady = { ready ->
            if (ready) refreshVoices()
        },
    )

    private val speechInput = SpeechInput(
        context = application,
        onPartial = { p -> _state.value = _state.value.copy(partial = p) },
        onFinal = ::submit,
        refine = { hypotheses ->
            val names = contactNames
            if (names.isEmpty()) null else NameMatcher(names).correct(hypotheses)
        },
        biasingStrings = { contactNames },
        onError = ::onSpeechError,
        onListeningChanged = { listening ->
            _state.value = _state.value.copy(
                listening = listening,
                status = if (listening) AssistantStatus.Listening
                else if (_state.value.status == AssistantStatus.Listening) AssistantStatus.Idle
                else _state.value.status,
            )
        },
        onVoiceLevel = { level -> _state.value = _state.value.copy(voiceLevel = level) },
    )

    private val _state = MutableStateFlow(
        MainUiState(
            toolCount = Catalog.size,
            ruleCount = AssistantRules(AndroidClock).all().size,
        )
    )
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            settingsStore.settings.collect { cfg ->
                speechOutput.setSpeechRate(cfg.speechRate)
                speechOutput.applyVoicePreference(cfg.preferredVoiceName, cfg.allowOnlineVoices)
                _state.value = _state.value.copy(settings = cfg)
            }
        }
        viewModelScope.launch {
            AssistantRuntime.engineStatus.collect { status ->
                _state.value = _state.value.copy(activeEngineLabel = status.modelLabel)
            }
        }
        refreshHistory()
        refreshInstalledModels()
        refreshContacts()
    }

    fun navigate(destination: AppDestination) {
        val current = _state.value.backStack
        val nextStack = when {
            destination == AppDestination.HOME -> listOf(AppDestination.HOME)
            current.lastOrNull() == destination -> current
            else -> current + destination
        }
        _state.value = _state.value.copy(backStack = nextStack, statusBanner = null)
        if (destination == AppDestination.MODELS) {
            refreshInstalledModels()
            refreshAiCoreStatus()
        }
        if (destination == AppDestination.SETTINGS) {
            refreshVoices()
        }
    }

    /**
     * Hierarchical back navigation:
     * 1. Pop sub-screens (Models / Settings) back to the previous destination.
     * 2. From an active chat on Home, return to the fresh Home hero screen.
     * 3. Return `false` on empty Home so the system exits the activity.
     */
    fun navigateBack(): Boolean {
        val current = _state.value.backStack
        if (current.size > 1) {
            val popped = current.dropLast(1)
            _state.value = _state.value.copy(backStack = popped, statusBanner = null)
            return true
        }
        if (_state.value.exchanges.isNotEmpty()) {
            newConversation()
            return true
        }
        return false
    }

    fun refreshContacts() {
        val app = getApplication<Application>()
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            contactNames = emptyList()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val names = LinkedHashSet<String>()
            val projection = arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
            try {
                app.contentResolver.query(
                    ContactsContract.Contacts.CONTENT_URI,
                    projection,
                    "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} IS NOT NULL",
                    null,
                    "${ContactsContract.Contacts.TIMES_CONTACTED} DESC",
                )?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                    if (nameIdx >= 0) {
                        while (cursor.moveToNext() && names.size < MAX_BIASED_CONTACTS) {
                            val name = cursor.getString(nameIdx)?.trim()
                            if (!name.isNullOrEmpty()) names += name
                        }
                    }
                }
            } catch (_: SecurityException) {
                // Permission revoked mid-query.
            }
            contactNames = names.toList()
        }
    }

    fun refreshVoices() {
        viewModelScope.launch(Dispatchers.Default) {
            val voices = speechOutput.availableVoices()
            _state.value = _state.value.copy(availableVoices = voices)
        }
    }

    fun selectVoice(voiceName: String?) {
        viewModelScope.launch {
            settingsStore.setPreferredVoice(voiceName)
            speechOutput.previewVoice(voiceName)
        }
    }

    fun previewVoice(voiceName: String?) {
        speechOutput.previewVoice(voiceName)
    }

    fun setAllowOnlineVoices(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setAllowOnlineVoices(enabled) }
    }

    fun refreshRole() {
        val roleManager = getApplication<Application>().getSystemService(RoleManager::class.java)
        _state.value = _state.value.copy(
            roleGranted = roleManager?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true,
            roleAvailable = roleManager?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true,
        )
    }

    fun hasMicPermission(): Boolean = speechInput.hasMicPermission()

    fun toggleMic() {
        if (_state.value.listening) {
            speechInput.stop()
        } else {
            cancelGeneration()
            speechOutput.stop()
            _state.value = _state.value.copy(status = AssistantStatus.Listening, partial = "")
            speechInput.start()
        }
    }

    fun stopListening() = speechInput.stop()

    fun speak(text: String) = speechOutput.speak(text)

    fun submit(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return

        activeTurnJob?.cancel()
        speechOutput.stop()
        speechInput.stop()

        val exchangeId = nextExchangeId++
        val placeholder = Exchange(
            id = exchangeId,
            utterance = text,
            reply = "",
            trace = "",
            tier = null,
            outcomeKind = OutcomeKind.Chat,
            isStreaming = true,
        )

        _state.value = _state.value.copy(
            status = AssistantStatus.Thinking,
            partial = "",
            voiceLevel = 0f,
            loadingNotice = null,
            pendingIntent = null,
            exchanges = _state.value.exchanges + placeholder,
        )

        activeTurnJob = viewModelScope.launch {
            val chunker = SentenceChunker()
            var streamedAnySpeech = false
            val autoSpeak = _state.value.settings.autoSpeakReplies
            try {
                pipeline.handleStream(text).collect { event ->
                    when (event) {
                        is PipelineEvent.AiLoading -> {
                            _state.value = _state.value.copy(loadingNotice = event.message)
                        }

                        is PipelineEvent.ChatDelta -> {
                            replaceExchange(exchangeId) { ex ->
                                ex.copy(
                                    reply = event.accumulated,
                                    outcomeKind = OutcomeKind.Chat,
                                    tier = RoutingTier.CHAT_MODEL,
                                    isStreaming = true,
                                )
                            }
                            _state.value = _state.value.copy(
                                status = AssistantStatus.Replying,
                                loadingNotice = null,
                            )
                            if (autoSpeak) {
                                chunker.push(event.chunk).forEach { sentence ->
                                    speechOutput.speakAppend(sentence)
                                    streamedAnySpeech = true
                                }
                            }
                        }

                        is PipelineEvent.Finished -> {
                            val finalExchange = exchangeFor(exchangeId, text, event.result)
                            replaceExchange(exchangeId) { finalExchange }
                            _state.value = _state.value.copy(
                                status = AssistantStatus.Idle,
                                loadingNotice = null,
                            )
                            persistCurrentThread()
                            if (autoSpeak) {
                                if (streamedAnySpeech) {
                                    chunker.flush()?.let { speechOutput.speakAppend(it) }
                                } else if (finalExchange.reply.isNotBlank()) {
                                    speechOutput.speak(finalExchange.reply)
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                replaceExchange(exchangeId) { it.copy(isStreaming = false) }
                throw e
            }
        }
    }

    fun cancelGeneration() {
        activeTurnJob?.cancel()
        activeTurnJob = null
        pipeline.cancelGeneration()
        speechOutput.stop()
        _state.value = _state.value.copy(
            status = AssistantStatus.Idle,
            loadingNotice = null,
            exchanges = _state.value.exchanges.map { if (it.isStreaming) it.copy(isStreaming = false) else it },
        )
    }

    fun newConversation() {
        cancelGeneration()
        pipeline.resetConversation()
        _state.value = _state.value.copy(
            activeConversationId = UUID.randomUUID().toString(),
            exchanges = emptyList(),
            backStack = listOf(AppDestination.HOME),
        )
    }

    fun openConversation(saved: SavedConversation) {
        cancelGeneration()
        pipeline.resetConversation()
        val restored = saved.exchanges.map { s ->
            Exchange(
                id = nextExchangeId++,
                utterance = s.utterance,
                reply = s.reply,
                trace = s.trace,
                tier = if (s.isChat) RoutingTier.CHAT_MODEL else RoutingTier.DETERMINISTIC,
                outcomeKind = if (s.isChat) OutcomeKind.Chat else OutcomeKind.Handled,
                modelLabel = s.modelLabel,
            )
        }
        _state.value = _state.value.copy(
            activeConversationId = saved.id,
            exchanges = restored,
            backStack = listOf(AppDestination.HOME),
        )
    }

    fun deleteConversation(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            historyStore.delete(id)
            refreshHistory()
        }
        if (_state.value.activeConversationId == id) {
            newConversation()
        }
    }

    private fun refreshHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            val items = historyStore.list()
            _state.value = _state.value.copy(history = items)
        }
    }

    private fun persistCurrentThread() {
        val current = _state.value
        val nonEmpty = current.exchanges.filter { it.utterance.isNotBlank() && it.reply.isNotBlank() }
        if (nonEmpty.isEmpty()) return
        val title = nonEmpty.first().utterance.take(42)
        val saved = SavedConversation(
            id = current.activeConversationId,
            title = title,
            updatedAtMs = System.currentTimeMillis(),
            exchanges = nonEmpty.map {
                SavedExchange(
                    utterance = it.utterance,
                    reply = it.reply,
                    trace = it.trace,
                    modelLabel = it.modelLabel,
                    isChat = it.outcomeKind == OutcomeKind.Chat,
                )
            },
        )
        viewModelScope.launch(Dispatchers.IO) {
            historyStore.upsert(saved)
            val updated = historyStore.list()
            _state.value = _state.value.copy(history = updated)
        }
    }

    // ---- Model & Settings Management ---------------------------------------

    fun selectProvider(provider: AiProvider) {
        viewModelScope.launch { settingsStore.setProvider(provider) }
    }

    fun selectLocalModel(path: String) {
        viewModelScope.launch {
            settingsStore.setLocalModel(path)
            settingsStore.setProvider(AiProvider.LOCAL_LITERT)
        }
    }

    fun setLocalAccelerator(pref: LocalAcceleratorPreference) {
        viewModelScope.launch { settingsStore.setLocalAccelerator(pref) }
    }

    fun saveRemoteConfig(preset: RemoteApiPreset, baseUrl: String, apiKey: String, model: String) {
        viewModelScope.launch {
            settingsStore.setRemoteConfig(preset, baseUrl, apiKey, model)
            settingsStore.setProvider(AiProvider.REMOTE_API)
            _state.value = _state.value.copy(statusBanner = "API configuration saved")
        }
    }

    fun refreshInstalledModels() {
        viewModelScope.launch {
            val models = modelManager.listInstalled()
            _state.value = _state.value.copy(installedModels = models)
        }
    }

    fun importLocalModel(uri: Uri) {
        transferJob?.cancel()
        transferJob = viewModelScope.launch {
            modelManager.importFromUri(uri).collect { event ->
                handleTransferEvent("Importing model…", event)
            }
        }
    }

    fun downloadCatalogModel(artifact: ModelArtifact) {
        transferJob?.cancel()
        transferJob = viewModelScope.launch {
            modelManager.download(artifact).collect { event ->
                handleTransferEvent("Downloading ${artifact.displayName}…", event)
            }
        }
    }

    fun cancelTransfer() {
        transferJob?.cancel()
        transferJob = null
        _state.value = _state.value.copy(transfer = null, statusBanner = "Transfer cancelled")
    }

    fun deleteLocalModel(file: File) {
        viewModelScope.launch {
            if (_state.value.settings.localModelPath == file.absolutePath) {
                AssistantRuntime.releaseModels()
                settingsStore.setLocalModel(null)
            }
            modelManager.deleteModel(file)
            refreshInstalledModels()
        }
    }

    private suspend fun handleTransferEvent(label: String, event: ModelTransferEvent) {
        when (event) {
            is ModelTransferEvent.Progress -> {
                _state.value = _state.value.copy(
                    transfer = TransferProgressUi(
                        label = label,
                        fraction = event.fraction,
                        bytesDoneMiB = event.bytesDone / (1024 * 1024),
                        totalBytesMiB = (event.totalBytes.coerceAtLeast(0L)) / (1024 * 1024),
                    ),
                    statusBanner = null,
                )
            }
            is ModelTransferEvent.Completed -> {
                _state.value = _state.value.copy(
                    transfer = null,
                    statusBanner = "Ready: ${event.model.displayName} (${event.model.sizeMiB} MiB)",
                )
                settingsStore.setLocalModel(event.model.file.absolutePath)
                settingsStore.setProvider(AiProvider.LOCAL_LITERT)
                refreshInstalledModels()
            }
            is ModelTransferEvent.Failed -> {
                _state.value = _state.value.copy(
                    transfer = null,
                    statusBanner = event.message,
                )
            }
        }
    }

    fun refreshAiCoreStatus() {
        viewModelScope.launch {
            val diag = LlmEngines.checkAiCoreDiagnostic()
            _state.value = _state.value.copy(
                aiCoreStatus = diag.status,
                aiCoreDetail = diag.detail,
            )
        }
    }

    fun downloadAiCore() {
        viewModelScope.launch {
            LlmEngines.downloadAiCore().collect { ev ->
                when (ev) {
                    is AiCoreDownloadEvent.Started ->
                        _state.value = _state.value.copy(aiCoreDownloadMessage = "Downloading Gemini Nano…")
                    is AiCoreDownloadEvent.Progress -> {
                        val mib = ev.bytesDownloaded / (1024 * 1024)
                        _state.value = _state.value.copy(aiCoreDownloadMessage = "Downloaded $mib MiB…")
                    }
                    AiCoreDownloadEvent.Completed -> {
                        _state.value = _state.value.copy(
                            aiCoreStatus = AiCoreStatus.AVAILABLE,
                            aiCoreDownloadMessage = "Gemini Nano is ready",
                        )
                        settingsStore.setProvider(AiProvider.AICORE_NANO)
                    }
                    is AiCoreDownloadEvent.Failed -> {
                        _state.value = _state.value.copy(aiCoreDownloadMessage = ev.message)
                    }
                }
            }
        }
    }

    fun setAutoSpeak(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setAutoSpeak(enabled) }
    }

    fun setSpeechRate(rate: Float) {
        viewModelScope.launch { settingsStore.setSpeechRate(rate) }
    }

    fun setShowDeveloperTraces(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setShowDeveloperTraces(enabled) }
    }

    fun setPrewarmModel(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setPrewarmModel(enabled) }
    }

    fun benchmarkModel() {
        if (_state.value.benchBusy) return
        val modelPath = _state.value.settings.localModelPath
            ?: _state.value.installedModels.firstOrNull()?.file?.absolutePath
        if (modelPath == null) {
            _state.value = _state.value.copy(benchResult = "Import or download a .litertlm model in Models first.")
            return
        }
        _state.value = _state.value.copy(benchBusy = true, benchResult = "Benchmarking GPU & CPU…")
        viewModelScope.launch {
            val res = runCatching {
                BenchmarkRunner().run(modelPath = modelPath).summary()
            }
            _state.value = _state.value.copy(
                benchBusy = false,
                benchResult = res.getOrElse { "Benchmark failed: ${it.message ?: it::class.java.simpleName}" },
            )
        }
    }

    fun consumePendingIntent() {
        _state.value = _state.value.copy(pendingIntent = null)
    }

    fun consumePendingPermission(granted: Boolean, retryUtterance: String?) {
        _state.value = _state.value.copy(pendingPermission = null)
        if (granted && !retryUtterance.isNullOrBlank()) {
            submit(retryUtterance)
        }
    }

    fun markInitialPermissionsPrompted() {
        viewModelScope.launch { settingsStore.setHasPromptedPermissions(true) }
    }

    private fun replaceExchange(id: Long, transform: (Exchange) -> Exchange) {
        val current = _state.value.exchanges
        val idx = current.indexOfLast { it.id == id }
        if (idx < 0) return
        val copy = current.toMutableList()
        copy[idx] = transform(copy[idx])
        _state.value = _state.value.copy(exchanges = copy)
    }

    private fun onSpeechError(error: SpeechError) {
        val exchange = Exchange(
            id = nextExchangeId++,
            utterance = "",
            reply = error.message,
            trace = "speech/${error.name.lowercase()}",
            tier = null,
            outcomeKind = OutcomeKind.Escalated,
        )
        _state.value = _state.value.copy(
            status = AssistantStatus.Idle,
            listening = false,
            voiceLevel = 0f,
            exchanges = _state.value.exchanges + exchange,
        )
    }

    private fun exchangeFor(id: Long, utterance: String, result: CommandResult): Exchange {
        _state.value = _state.value.copy(pendingIntent = null, pendingPermission = null)
        return when (result) {
            is CommandResult.Handled -> {
                (result.outcome as? ToolOutcome.Delegate)?.let { delegate ->
                    _state.value = _state.value.copy(
                        pendingIntent = PendingIntentLaunch(delegate.intent, nextIntentId++),
                    )
                }
                (result.outcome as? ToolOutcome.PermissionRequired)?.let { req ->
                    _state.value = _state.value.copy(
                        pendingPermission = PendingPermissionRequest(
                            permission = req.permission,
                            retryUtterance = utterance,
                            id = nextPermissionId++,
                        ),
                    )
                }
                val tool = Catalog.byId[result.intent.call.toolId]
                Exchange(
                    id = id,
                    utterance = utterance,
                    reply = result.spoken,
                    trace = "${tool?.title ?: "?"} · ${result.intent.ruleId} · ${"%.0f%%".format(result.intent.confidence * 100f)}",
                    tier = result.intent.tier,
                    outcomeKind = OutcomeKind.Handled,
                    card = ToolCardMapper.map(result.intent.call, result.outcome, result.spoken),
                )
            }
            is CommandResult.NeedsInput -> Exchange(
                id = id,
                utterance = utterance,
                reply = result.prompt,
                trace = "clarify · ${result.missing.joinToString(", ")}",
                tier = RoutingTier.DETERMINISTIC,
                outcomeKind = OutcomeKind.NeedsInput,
                suggestions = result.suggestions,
            )
            is CommandResult.Chat -> Exchange(
                id = id,
                utterance = utterance,
                reply = result.text,
                trace = "ai · ${result.modelLabel} · ${result.text.length} chars",
                tier = RoutingTier.CHAT_MODEL,
                outcomeKind = OutcomeKind.Chat,
                modelLabel = result.modelLabel,
            )
            is CommandResult.Cancelled -> Exchange(
                id = id,
                utterance = utterance,
                reply = "Cancelled.",
                trace = "cancelled",
                tier = RoutingTier.DETERMINISTIC,
                outcomeKind = OutcomeKind.Ignored,
            )
            is CommandResult.Escalated -> Exchange(
                id = id,
                utterance = utterance,
                reply = "No AI backend is active for open-ended questions. Tap the model pill above to enable On-Device GPU, Gemini Nano, or a custom API — or search Google below.",
                trace = "escalated · ${result.reason}",
                tier = null,
                outcomeKind = OutcomeKind.Escalated,
                suggestions = listOf("Google ${utterance.take(60)}"),
            )
            is CommandResult.Ignored -> Exchange(
                id = id,
                utterance = utterance,
                reply = "",
                trace = "ignored",
                tier = null,
                outcomeKind = OutcomeKind.Ignored,
            )
        }
    }

    override fun onCleared() {
        activeTurnJob?.cancel()
        transferJob?.cancel()
        speechInput.release()
        speechOutput.release()
        super.onCleared()
    }

    private companion object {
        const val MAX_BIASED_CONTACTS = 200
    }
}
