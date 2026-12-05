package com.assistant

import android.app.Application
import android.app.role.RoleManager
import android.content.Intent
import android.net.Uri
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
import com.assistant.tools.ContactResolver
import com.assistant.tools.IntentToolExecutor
import com.assistant.tools.QuickWebClient
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.CommandPipeline
import com.assistant.voiceinteraction.speech.NameMatcher
import com.assistant.voiceinteraction.speech.SpeechInput
import com.assistant.voiceinteraction.speech.SpeechOutput
import com.assistant.voiceinteraction.speech.VoiceOption
import com.assistant.voiceinteraction.ui.AssistantActivityDelegate
import com.assistant.voiceinteraction.ui.AssistantSessionCoordinator
import com.assistant.voiceinteraction.ui.AssistantStatus
import com.assistant.voiceinteraction.ui.Exchange
import com.assistant.voiceinteraction.ui.OutcomeKind
import com.assistant.voiceinteraction.ui.PendingIntentLaunch
import com.assistant.voiceinteraction.ui.PendingPermissionRequest
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AppDestination { HOME, MODELS, SETTINGS }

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
        quickAnswer = { query -> AssistantRuntime.quickAnswer?.invoke(query) },
        webGrounding = { query -> AssistantRuntime.webGrounding?.invoke(query) },
    )

    private var transferJob: Job? = null
    @Volatile
    private var contactNames: List<String> = emptyList()

    private val speechOutput = SpeechOutput(
        context = application,
        onReady = { ready ->
            coordinator.onTtsReady(ready)
            if (ready) refreshVoices()
        },
    )

    private val speechInput = SpeechInput(
        context = application,
        onPartial = { p -> coordinator.onPartial(p) },
        onFinal = ::submit,
        refine = { hypotheses ->
            val names = contactNames
            if (names.isEmpty()) null else NameMatcher(names).correct(hypotheses)
        },
        biasingStrings = { contactNames },
        onError = { err -> coordinator.onSpeechError(err) },
        onListeningChanged = { listening -> coordinator.onListeningChanged(listening) },
        onVoiceLevel = { level -> coordinator.onVoiceLevel(level) },
    )

    private val coordinator: AssistantSessionCoordinator by lazy {
        AssistantSessionCoordinator(
            scope = viewModelScope,
            pipeline = pipeline,
            speechInput = speechInput,
            speechOutput = speechOutput,
            autoSpeakProvider = { _state.value.settings.autoSpeakReplies },
            handlerLabelLookup = { intent -> AssistantActivityDelegate.handlerLabel(getApplication(), intent) },
            onTurnCompleted = ::persistCurrentThread,
        )
    }

    private val _state = MutableStateFlow(
        MainUiState(
            toolCount = Catalog.size,
            ruleCount = AssistantRules(AndroidClock).all().size,
        )
    )
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            coordinator.state.collect { s ->
                _state.value = _state.value.copy(
                    status = s.status,
                    partial = s.partial,
                    voiceLevel = s.voiceLevel,
                    loadingNotice = s.loadingNotice,
                    exchanges = s.exchanges,
                    listening = s.listening,
                    pendingIntent = s.pendingIntent,
                    pendingPermission = s.pendingPermission,
                )
            }
        }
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
        viewModelScope.launch(Dispatchers.IO) {
            com.assistant.tools.ContactIndex.warmAndRefresh(getApplication())
            contactNames = ContactResolver.listDisplayNames(getApplication(), maxCount = 100)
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

    fun hasMicPermission(): Boolean = coordinator.hasMicPermission()

    fun toggleMic() = coordinator.toggleMic()

    fun stopListening() = coordinator.stopListening()

    fun speak(text: String) = coordinator.speak(text)

    fun submit(raw: String) = coordinator.submit(raw)

    fun cancelGeneration() = coordinator.cancelGeneration()

    fun newConversation() {
        coordinator.resetConversation()
        _state.value = _state.value.copy(
            activeConversationId = UUID.randomUUID().toString(),
            backStack = listOf(AppDestination.HOME),
        )
    }

    fun openConversation(saved: SavedConversation) {
        val restored = saved.exchanges.map { s ->
            Exchange(
                id = coordinator.allocateExchangeId(),
                utterance = s.utterance,
                reply = s.reply,
                trace = s.trace,
                tier = if (s.isChat) RoutingTier.CHAT_MODEL else RoutingTier.DETERMINISTIC,
                outcomeKind = if (s.isChat) OutcomeKind.Chat else OutcomeKind.Handled,
                modelLabel = s.modelLabel,
            )
        }
        coordinator.restoreExchanges(restored)
        _state.value = _state.value.copy(
            activeConversationId = saved.id,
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

    fun setWebGrounding(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setWebGrounding(enabled) }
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

    fun consumePendingIntent() = coordinator.consumePendingIntent()

    fun consumePendingPermission(granted: Boolean, retryUtterance: String?) =
        coordinator.consumePendingPermission(granted, retryUtterance)

    fun reportLaunchFailure(what: String) = coordinator.reportLaunchFailure(what)

    fun markInitialPermissionsPrompted() {
        viewModelScope.launch { settingsStore.setHasPromptedPermissions(true) }
    }

    override fun onCleared() {
        transferJob?.cancel()
        coordinator.release()
        super.onCleared()
    }
}
