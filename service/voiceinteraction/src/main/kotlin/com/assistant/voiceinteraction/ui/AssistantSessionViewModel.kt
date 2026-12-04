package com.assistant.voiceinteraction.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.assistant.designsystem.components.ToolCardModel
import com.assistant.intent.registry.Catalog
import com.assistant.model.Arg
import com.assistant.model.RoutingTier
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
 * Owns the overlay command loop: microphone in (with live RMS), streaming 2-tier pipeline,
 * rich action cards, and sentence-by-sentence TTS out.
 */
class AssistantSessionViewModel(application: Application) : AndroidViewModel(application) {

    private val pipeline = CommandPipeline(
        resolver = AssistantRuntime.resolver,
        executor = AssistantRuntime.executor,
        ai = { AssistantRuntime.ai },
        ensureAi = { AssistantRuntime.ensureAi() },
    )

    private val _state = MutableStateFlow(AssistantUiState())
    val state: StateFlow<AssistantUiState> = _state.asStateFlow()

    private var nextIntentId = 0L
    private var nextPermissionId = 0L
    private var nextExchangeId = 1L
    private var activeTurnJob: Job? = null

    @Volatile
    private var autoSpeakReplies: Boolean = true

    private val speechOutput = SpeechOutput(
        context = application,
        onReady = { ready ->
            _state.value = _state.value.copy(ttsReady = ready)
        },
    )

    @Volatile
    private var contactNames: List<String> = emptyList()

    private val speechInput = SpeechInput(
        context = application,
        onPartial = { partial ->
            _state.value = _state.value.copy(partial = partial)
        },
        onFinal = ::handleUtterance,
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
        onVoiceLevel = { level ->
            _state.value = _state.value.copy(voiceLevel = level)
        },
    )

    init {
        _state.value = _state.value.copy(asrAvailable = speechInput.isAvailable)
        refreshContacts()
        observeSettingsAndEngine()
    }

    private fun observeSettingsAndEngine() {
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
            contactNames = queryContactNames()
        }
    }

    private fun queryContactNames(): List<String> {
        return try {
            val names = mutableListOf<String>()
            getApplication<Application>().contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                if (idx >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(idx)?.let(names::add)
                    }
                }
            }
            capContactNames(names)
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    fun hasMicPermission(): Boolean = speechInput.hasMicPermission()

    fun listen() {
        cancelGeneration()
        speechOutput.stop()
        _state.value = _state.value.copy(
            status = AssistantStatus.Listening,
            partial = "",
            pendingPrompt = null,
            loadingNotice = null,
        )
        if (!speechInput.isAvailable) {
            _state.value = _state.value.copy(asrAvailable = false)
            onSpeechError(SpeechError.Unavailable)
            return
        }
        speechInput.start()
    }

    fun stopListening() = speechInput.stop()

    fun submit(text: String) {
        if (text.isBlank()) return
        handleUtterance(text)
    }

    fun speak(text: String) {
        speechOutput.speak(text)
    }

    fun cancelGeneration() {
        activeTurnJob?.cancel()
        activeTurnJob = null
        pipeline.cancelGeneration()
        speechOutput.stop()
        val updated = _state.value.exchanges.map { ex ->
            if (ex.isStreaming) ex.copy(isStreaming = false) else ex
        }
        _state.value = _state.value.copy(
            status = AssistantStatus.Idle,
            loadingNotice = null,
            exchanges = updated,
        )
    }

    fun dismiss() {
        cancelGeneration()
        speechOutput.stop()
    }

    private fun handleUtterance(utterance: String) {
        val spoken = utterance.trim()
        if (spoken.isEmpty()) return

        activeTurnJob?.cancel()
        speechOutput.stop()
        speechInput.stop()

        val exchangeId = nextExchangeId++
        val placeholder = Exchange(
            id = exchangeId,
            utterance = spoken,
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
            heard = spoken,
            pendingIntent = null,
            exchanges = _state.value.exchanges + placeholder,
        )

        activeTurnJob = viewModelScope.launch {
            val chunker = SentenceChunker()
            var streamedAnySpeech = false
            try {
                pipeline.handleStream(spoken).collect { event ->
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
                            if (autoSpeakReplies) {
                                chunker.push(event.chunk).forEach { sentence ->
                                    speechOutput.speakAppend(sentence)
                                    streamedAnySpeech = true
                                }
                            }
                        }

                        is PipelineEvent.Finished -> {
                            val finalExchange = exchangeFor(exchangeId, spoken, event.result)
                            replaceExchange(exchangeId) { finalExchange }
                            _state.value = _state.value.copy(
                                status = AssistantStatus.Idle,
                                loadingNotice = null,
                                pendingPrompt = (event.result as? CommandResult.NeedsInput)?.prompt,
                            )
                            if (autoSpeakReplies) {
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

    private fun handlerLabel(intent: Intent): String? {
        val pm = getApplication<Application>().packageManager
        val resolve = pm.queryIntentActivities(intent, 0).firstOrNull() ?: return null
        return resolve.loadLabel(pm).toString()
    }

    private fun exchangeFor(id: Long, utterance: String, result: CommandResult): Exchange {
        _state.value = _state.value.copy(pendingIntent = null, pendingPermission = null)

        return when (result) {
            is CommandResult.Handled -> {
                (result.outcome as? ToolOutcome.Delegate)?.let { delegate ->
                    _state.value = _state.value.copy(
                        pendingIntent = PendingIntentLaunch(
                            intent = delegate.intent,
                            id = nextIntentId++,
                        ),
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
                    trace = buildString {
                        append(tool?.title ?: "?")
                        append(" · rule ")
                        append(result.intent.ruleId)
                        append(" · ")
                        append("%.0f%%".format(result.intent.confidence * 100f))
                        result.intent.call.args.forEach { (key, value) ->
                            append(" · $key=")
                            append(value.logLine())
                        }
                        if (result.outcome is ToolOutcome.Delegate) {
                            append(" · delegated to ")
                            append(handlerLabel(result.outcome.intent) ?: "no handler")
                        }
                    },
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
                reply = result.text.ifBlank { "I didn't get a response from the AI model." },
                trace = "ai · ${result.modelLabel.ifBlank { "chat" }} · ${result.text.length} chars",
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
                reply = "No AI model is configured for open-ended questions yet. Open Models in the app to enable GPU, Gemini Nano, or a custom API.",
                trace = "escalated · ${result.reason}",
                tier = null,
                outcomeKind = OutcomeKind.Escalated,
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

    fun consumePendingIntent() {
        _state.value = _state.value.copy(pendingIntent = null)
    }

    fun consumePendingPermission(granted: Boolean, retryUtterance: String?) {
        _state.value = _state.value.copy(pendingPermission = null)
        if (granted && !retryUtterance.isNullOrBlank()) {
            submit(retryUtterance)
        }
    }

    fun reportLaunchFailure(what: String) {
        val last = _state.value.exchanges.lastOrNull() ?: return
        _state.value = _state.value.copy(
            exchanges = _state.value.exchanges.dropLast(1) + last.copy(
                reply = "I couldn't open $what",
                trace = last.trace + " · no app handled it",
                outcomeKind = OutcomeKind.Escalated,
                card = null,
            ),
        )
    }

    private fun Arg.logLine(): String = when (this) {
        is Arg.Text -> value
        is Arg.Num -> value.toString()
        is Arg.Bool -> enabled.toString()
        is Arg.Time -> "%02d:%02d".format(value.hour, value.minute)
        is Arg.Duration -> "${millis / 1000}s"
        is Arg.TextList -> values.joinToString(",")
    }

    override fun onCleared() {
        activeTurnJob?.cancel()
        speechInput.release()
        speechOutput.release()
        super.onCleared()
    }
}
