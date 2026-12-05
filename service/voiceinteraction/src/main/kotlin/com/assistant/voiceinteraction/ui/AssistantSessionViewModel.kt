package com.assistant.voiceinteraction.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.assistant.designsystem.components.ToolCardModel
import com.assistant.model.RoutingTier
import com.assistant.tools.ContactResolver
import com.assistant.tools.QuickWebClient
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.CommandPipeline
import com.assistant.voiceinteraction.speech.NameMatcher
import com.assistant.voiceinteraction.speech.SpeechInput
import com.assistant.voiceinteraction.speech.SpeechOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AssistantStatus { Idle, Listening, Thinking, Replying }

internal const val MAX_CONTACT_NAMES = 200

internal fun capContactNames(names: List<String>): List<String> =
    names.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct().take(MAX_CONTACT_NAMES)

data class Exchange(
    val id: Long = 0L,
    val utterance: String,
    val reply: String,
    val trace: String,
    val tier: RoutingTier?,
    val outcomeKind: OutcomeKind,
    val card: ToolCardModel? = null,
    val suggestions: List<String> = emptyList(),
    val modelLabel: String = "",
    val isStreaming: Boolean = false,
)

enum class OutcomeKind { Handled, NeedsInput, Chat, Escalated, Ignored }

data class PendingIntentLaunch(
    val intent: Intent,
    val id: Long,
)

data class PendingPermissionRequest(
    val permission: String,
    val retryUtterance: String,
    val id: Long,
)

data class AssistantUiState(
    val status: AssistantStatus = AssistantStatus.Idle,
    val partial: String = "",
    val voiceLevel: Float = 0f,
    val loadingNotice: String? = null,
    val exchanges: List<Exchange> = emptyList(),
    val listening: Boolean = false,
    val asrAvailable: Boolean = true,
    val ttsReady: Boolean = false,
    val pendingPrompt: String? = null,
    val heard: String = "",
    val activeEngineLabel: String = "Fast Offline",
    val showDeveloperTraces: Boolean = false,
    val pendingIntent: PendingIntentLaunch? = null,
    val pendingPermission: PendingPermissionRequest? = null,
) {
    val lastReply: String? get() = exchanges.lastOrNull()?.reply
}

/**
 * Overlay surface adapter over [AssistantSessionCoordinator].
 * Owns only overlay-specific settings/engine observation and contact-biasing refresh.
 */
class AssistantSessionViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(AssistantUiState())
    val state: StateFlow<AssistantUiState> = _state.asStateFlow()

    @Volatile
    private var autoSpeakReplies: Boolean = true

    @Volatile
    private var contactNames: List<String> = emptyList()

    private val speechOutput = SpeechOutput(
        context = application,
        onReady = { ready -> coordinator.onTtsReady(ready) },
    )

    private val speechInput = SpeechInput(
        context = application,
        onPartial = { partial -> coordinator.onPartial(partial) },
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

    private val pipeline = CommandPipeline(
        resolver = AssistantRuntime.resolver,
        executor = AssistantRuntime.executor,
        ai = { AssistantRuntime.ai },
        ensureAi = { AssistantRuntime.ensureAi() },
        quickAnswer = { query -> AssistantRuntime.quickAnswer?.invoke(query) },
        webGrounding = { query -> AssistantRuntime.webGrounding?.invoke(query) },
    )

    private val coordinator: AssistantSessionCoordinator by lazy {
        AssistantSessionCoordinator(
            scope = viewModelScope,
            pipeline = pipeline,
            speechInput = speechInput,
            speechOutput = speechOutput,
            autoSpeakProvider = { autoSpeakReplies },
            handlerLabelLookup = { intent -> AssistantActivityDelegate.handlerLabel(getApplication(), intent) },
        )
    }

    init {
        _state.value = _state.value.copy(asrAvailable = speechInput.isAvailable)
        refreshContacts()
        observeSessionAndSettings()
    }

    private fun observeSessionAndSettings() {
        viewModelScope.launch {
            coordinator.state.collect { s ->
                _state.value = _state.value.copy(
                    status = s.status,
                    partial = s.partial,
                    voiceLevel = s.voiceLevel,
                    loadingNotice = s.loadingNotice,
                    exchanges = s.exchanges,
                    listening = s.listening,
                    ttsReady = s.ttsReady,
                    pendingPrompt = s.pendingPrompt,
                    heard = s.heard,
                    pendingIntent = s.pendingIntent,
                    pendingPermission = s.pendingPermission,
                )
            }
        }
        viewModelScope.launch {
            AssistantRuntime.engineStatus.collect { status ->
                _state.value = _state.value.copy(activeEngineLabel = status.modelLabel)
            }
        }
        AssistantRuntime.settingsStore?.let { store ->
            viewModelScope.launch {
                store.settings.collect { cfg ->
                    autoSpeakReplies = cfg.autoSpeakReplies
                    speechOutput.setSpeechRate(cfg.speechRate)
                    speechOutput.applyVoicePreference(cfg.preferredVoiceName, cfg.allowOnlineVoices)
                    _state.value = _state.value.copy(showDeveloperTraces = cfg.showDeveloperTraces)
                }
            }
        }
    }

    fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            getApplication<Application>(),
            Manifest.permission.READ_CONTACTS,
        ) == PackageManager.PERMISSION_GRANTED

    fun refreshContacts() {
        if (!hasContactsPermission()) return
        viewModelScope.launch(Dispatchers.IO) {
            com.assistant.tools.ContactIndex.warmAndRefresh(getApplication())
            contactNames = capContactNames(
                ContactResolver.listDisplayNames(getApplication(), maxCount = MAX_CONTACT_NAMES),
            )
        }
    }

    fun hasMicPermission(): Boolean = coordinator.hasMicPermission()
    fun listen() = coordinator.listen()
    fun stopListening() = coordinator.stopListening()
    fun submit(text: String) = coordinator.submit(text)
    fun speak(text: String) = coordinator.speak(text)
    fun cancelGeneration() = coordinator.cancelGeneration()

    fun dismiss() {
        coordinator.cancelGeneration()
        speechOutput.stop()
    }

    fun consumePendingIntent() = coordinator.consumePendingIntent()

    fun consumePendingPermission(granted: Boolean, retryUtterance: String?) =
        coordinator.consumePendingPermission(granted, retryUtterance)

    fun reportLaunchFailure(what: String) = coordinator.reportLaunchFailure(what)

    override fun onCleared() {
        coordinator.release()
        super.onCleared()
    }
}
