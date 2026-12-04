package com.assistant.voiceinteraction.ui

import android.content.Intent
import com.assistant.intent.registry.Catalog
import com.assistant.model.Arg
import com.assistant.model.RoutingTier
import com.assistant.tools.ToolOutcome
import com.assistant.voiceinteraction.pipeline.CommandPipeline
import com.assistant.voiceinteraction.pipeline.CommandResult
import com.assistant.voiceinteraction.pipeline.StreamingTurnRunner
import com.assistant.voiceinteraction.speech.SpeechError
import com.assistant.voiceinteraction.speech.SpeechInputPort
import com.assistant.voiceinteraction.speech.SpeechOutputPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SessionState(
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
    val pendingIntent: PendingIntentLaunch? = null,
    val pendingPermission: PendingPermissionRequest? = null,
)

/**
 * Unified turn-loop coordinator shared by [com.assistant.MainViewModel] and
 * [AssistantSessionViewModel]. Owns speech I/O ports, [CommandPipeline],
 * streaming exchange state, delegated intent launches, and JIT permission retries.
 */
class AssistantSessionCoordinator(
    private val scope: CoroutineScope,
    private val pipeline: CommandPipeline,
    private val speechInput: SpeechInputPort,
    private val speechOutput: SpeechOutputPort,
    private val autoSpeakProvider: () -> Boolean = { true },
    private val handlerLabelLookup: (Intent) -> String? = { null },
    private val onTurnCompleted: () -> Unit = {},
) {
    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private var nextIntentId = 0L
    private var nextPermissionId = 0L
    private var nextExchangeId = 1L
    private var activeTurnJob: Job? = null

    fun hasMicPermission(): Boolean = speechInput.hasMicPermission()

    fun toggleMic() {
        if (_state.value.listening) stopListening() else listen()
    }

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

    fun speak(text: String) = speechOutput.speak(text)

    fun onPartial(partial: String) {
        _state.value = _state.value.copy(partial = partial)
    }

    fun onListeningChanged(listening: Boolean) {
        _state.value = _state.value.copy(
            listening = listening,
            status = if (listening) AssistantStatus.Listening
            else if (_state.value.status == AssistantStatus.Listening) AssistantStatus.Idle
            else _state.value.status,
        )
    }

    fun onVoiceLevel(level: Float) {
        _state.value = _state.value.copy(voiceLevel = level)
    }

    fun onTtsReady(ready: Boolean) {
        _state.value = _state.value.copy(ttsReady = ready)
    }

    fun onSpeechError(error: SpeechError) {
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
            heard = text,
            pendingIntent = null,
            exchanges = _state.value.exchanges + placeholder,
        )

        activeTurnJob = scope.launch {
            StreamingTurnRunner.run(
                pipeline = pipeline,
                speechOutput = speechOutput,
                utterance = text,
                exchangeId = exchangeId,
                autoSpeak = autoSpeakProvider(),
                onLoading = { msg -> _state.value = _state.value.copy(loadingNotice = msg) },
                onReplaceExchange = ::replaceExchange,
                onReplying = {
                    _state.value = _state.value.copy(status = AssistantStatus.Replying, loadingNotice = null)
                },
                buildFinalExchange = ::exchangeFor,
                onFinished = { result, _ ->
                    _state.value = _state.value.copy(
                        status = AssistantStatus.Idle,
                        loadingNotice = null,
                        pendingPrompt = (result as? CommandResult.NeedsInput)?.prompt,
                    )
                    onTurnCompleted()
                },
            )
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

    fun resetConversation() {
        cancelGeneration()
        pipeline.resetConversation()
        _state.value = _state.value.copy(
            exchanges = emptyList(),
            pendingPrompt = null,
            pendingIntent = null,
            pendingPermission = null,
        )
    }

    fun restoreExchanges(exchanges: List<Exchange>) {
        cancelGeneration()
        pipeline.resetConversation()
        val maxId = exchanges.maxOfOrNull { it.id } ?: 0L
        if (maxId >= nextExchangeId) nextExchangeId = maxId + 1
        _state.value = _state.value.copy(
            exchanges = exchanges,
            pendingPrompt = null,
            pendingIntent = null,
            pendingPermission = null,
        )
    }

    fun allocateExchangeId(): Long = nextExchangeId++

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
        val message = "I can't open $what — nothing on this phone handles it"
        val exchange = Exchange(
            id = nextExchangeId++,
            utterance = "",
            reply = message,
            trace = "launch/failed",
            tier = null,
            outcomeKind = OutcomeKind.Escalated,
        )
        _state.value = _state.value.copy(exchanges = _state.value.exchanges + exchange)
        if (autoSpeakProvider()) speechOutput.speak(message)
    }

    fun release() {
        activeTurnJob?.cancel()
        speechInput.release()
        speechOutput.release()
    }

    private fun replaceExchange(id: Long, transform: (Exchange) -> Exchange) {
        val current = _state.value.exchanges
        val idx = current.indexOfLast { it.id == id }
        if (idx < 0) return
        val copy = current.toMutableList()
        copy[idx] = transform(copy[idx])
        _state.value = _state.value.copy(exchanges = copy)
    }

    private fun exchangeFor(id: Long, utterance: String, result: CommandResult): Exchange {
        _state.value = _state.value.copy(pendingIntent = null, pendingPermission = null)
        return when (result) {
            is CommandResult.Handled -> {
                val label = (result.outcome as? ToolOutcome.Delegate)?.let { delegate ->
                    _state.value = _state.value.copy(
                        pendingIntent = PendingIntentLaunch(delegate.intent, nextIntentId++),
                    )
                    handlerLabelLookup(delegate.intent)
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
                        append(" · ")
                        append(result.intent.ruleId)
                        append(" · ")
                        append("%.0f%%".format(result.intent.confidence * 100f))
                        if (label != null) append(" → $label")
                        if (result.intent.call.args.isNotEmpty()) {
                            append(" · ")
                            append(
                                result.intent.call.args.entries.joinToString(", ") { (k, v) ->
                                    "$k=${renderArg(v)}"
                                },
                            )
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

    private fun renderArg(arg: Arg): String = when (arg) {
        is Arg.Text -> arg.value
        is Arg.Num -> arg.value.toString()
        is Arg.Bool -> arg.enabled.toString()
        is Arg.Time -> arg.value.toString()
        is Arg.Duration -> "${arg.millis}ms"
        is Arg.TextList -> arg.values.joinToString("|")
    }
}
