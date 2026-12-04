package com.assistant.voiceinteraction.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.assistant.intent.registry.Catalog
import com.assistant.model.Arg
import com.assistant.model.RoutingTier
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.CommandPipeline
import com.assistant.voiceinteraction.pipeline.CommandResult
import com.assistant.voiceinteraction.speech.NameMatcher
import com.assistant.voiceinteraction.speech.SpeechError
import com.assistant.voiceinteraction.speech.SpeechInput
import com.assistant.voiceinteraction.speech.SpeechOutput
import com.assistant.tools.ToolOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the assistant is doing right now. */
enum class AssistantStatus { Idle, Listening, Thinking, Replying }

/**
 * How many contact names the assistant keeps for speech biasing and matching.
 *
 * The list is pushed into the recogniser as an intent extra on every listen,
 * so an uncapped address book risks a binder `TransactionTooLarge` — and the
 * matcher scans it per hypothesis, so cost grows with size. 200 covers every
 * realistic address book; beyond that the recogniser could not use them well
 * anyway.
 */
internal const val MAX_CONTACT_NAMES = 200

/** Distinct, non-blank, capped — the only shape contact names leave this file in. */
internal fun capContactNames(names: List<String>): List<String> =
    names.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct().take(MAX_CONTACT_NAMES)

/**
 * One exchange on the session screen: what the user said, what the assistant
 * understood, and what it did about it.
 *
 * Tracking rule/confidence/tier on the *result* rather than only in a log is the
 * point — when the assistant does the wrong thing, the answer has to be one
 * glance away on the phone, not an `adb logcat` away.
 */
data class Exchange(
    val utterance: String,
    val reply: String,
    val trace: String,
    val tier: RoutingTier?,
    val outcomeKind: OutcomeKind,
)

enum class OutcomeKind { Handled, NeedsInput, Chat, Escalated, Ignored }

/**
 * An intent the assistant built but cannot fire itself, waiting for an Activity
 * to start it.
 *
 * A ViewModel must not call `startActivity`: it survives configuration changes
 * and outlives the Activity, so an intent fired from one would either throw or,
 * worse, launch a Clock app out of a torn-down session. The ViewModel therefore
 * *publishes* the intent and the Activity collects it and launches.
 *
 * This is not an optimisation — it is the whole reason `ToolOutcome.Delegate`
 * exists. Before this, the pipeline returned the intent inside its result and
 * **both** consumers dropped it on the floor, so every delegated tool (alarms,
 * timers, calls, SMS, navigation) silently did nothing while the assistant said
 * it was doing it. The fix is a one-shot event, hence [id]: recomposition must
 * not relaunch the Clock app every time the list re-renders.
 */
data class PendingIntentLaunch(
    val intent: Intent,
    val id: Long,
)

data class AssistantUiState(
    val status: AssistantStatus = AssistantStatus.Idle,
    val partial: String = "",
    val exchanges: List<Exchange> = emptyList(),
    val listening: Boolean = false,
    val asrAvailable: Boolean = true,
    val ttsReady: Boolean = false,
    val pendingPrompt: String? = null,
    val heard: String = "",
    /** Set when a [ToolOutcome.Delegate] came back; cleared by [consumePendingIntent]. */
    val pendingIntent: PendingIntentLaunch? = null,
) {
    val lastReply: String? get() = exchanges.lastOrNull()?.reply
}

/**
 * Owns the whole command loop: microphone in, pipeline across, speech out.
 *
 * A ViewModel because rotation must not cost a session, and because
 * [SpeechRecognizer] holds a real system resource that has to outlive one
 * configuration change and be destroyed exactly once.
 */
class AssistantSessionViewModel(application: Application) : AndroidViewModel(application) {

    /**
     * The same cascade the typed playground drives, so a spoken command gets
     * Tier 1 too.
     *
     * Passing [AssistantRuntime.tier1] is not optional and it is easy to drop:
     * [CommandPipeline]'s third parameter defaults to `null`, so leaving it out
     * compiles clean and silently degrades every spoken escalation to
     * `Escalated`. That is exactly the bug this line used to have — the gesture
     * path was verified by voice only after the typed path had been, and the
     * spoken cascade logged "Tier 1 not installed" for a turn the typed path
     * answered with a tool call.
     */
    private val pipeline = CommandPipeline(
        AssistantRuntime.resolver,
        AssistantRuntime.executor,
        // Live reads, not snapshots: the app offloads both models in the
        // background and reloads them on return, so captured handlers would go
        // stale (closed engine) after one background cycle. Null until a chat
        // bundle is staged, in which case the pipeline keeps returning
        // Escalated exactly as it did before Tier 2 existed.
        { AssistantRuntime.tier1 },
        { AssistantRuntime.tier2 },
    )

    private val _state = MutableStateFlow(AssistantUiState())

    /**
     * Monotonic id for [PendingIntentLaunch]. Exists so the Activity can skip a
     * relaunch of the same intent after recomposition, without holding a
     * reference to the last-fired id across process death.
     */
    private var nextIntentId = 0L
    val state: StateFlow<AssistantUiState> = _state.asStateFlow()

    private var speakJob: Job? = null

    private val speechOutput = SpeechOutput(
        context = application,
        onReady = { ready ->
            _state.value = _state.value.copy(ttsReady = ready)
        },
    )

    /**
     * Display names from the address book, cached. Feeds both the recogniser's
     * biasing strings (spelling fixed at the source) and [NameMatcher] (a
     * lower-ranked hypothesis that names someone beats a top one that names
     * nobody). Empty until [refreshContacts] has run with the permission
     * granted — and every consumer treats empty as "no contacts", never as an
     * error, so the assistant works unchanged without the permission.
     */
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
            _state.value = _state.value.copy(listening = listening)
        },
    )

    init {
        _state.value = _state.value.copy(asrAvailable = speechInput.isAvailable)
        refreshContacts()
    }

    /** True when READ_CONTACTS is already granted. */
    fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            getApplication<Application>(),
            Manifest.permission.READ_CONTACTS,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Re-reads the address book on a background thread. Call after the user
     * grants READ_CONTACTS; safe to call without the permission (a no-op).
     */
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
            // Permission revoked between the check and the query: behave as if
            // there are no contacts rather than crashing the session.
            emptyList()
        }
    }

    /** True when RECORD_AUDIO is already granted. */
    fun hasMicPermission(): Boolean =
        speechInput.hasMicPermission()

    /** Start listening because the user did something deliberate. */
    fun listen() {
        speechOutput.stop()
        _state.value = _state.value.copy(
            status = AssistantStatus.Listening,
            partial = "",
            pendingPrompt = null,
        )
        if (!speechInput.isAvailable) {
            _state.value = _state.value.copy(asrAvailable = false)
            onSpeechError(SpeechError.Unavailable)
            return
        }
        speechInput.start()
    }

    fun stopListening() = speechInput.stop()

    /** Typed input takes the same path as spoken input, on purpose. */
    fun submit(text: String) {
        if (text.isBlank()) return
        handleUtterance(text)
    }

    fun dismiss() {
        speechOutput.stop()
    }

    private fun handleUtterance(utterance: String) {
        val spoken = utterance.trim()
        if (spoken.isEmpty()) return

        speechOutput.stop()
        speechInput.stop()
        _state.value = _state.value.copy(
            status = AssistantStatus.Thinking,
            partial = "",
            heard = spoken,
        )

        viewModelScope.launch {
            val result = pipeline.handle(spoken)
            val outcome = exchangeFor(spoken, result)

            _state.value = _state.value.copy(
                status = if (outcome.reply.isNotBlank()) AssistantStatus.Replying else AssistantStatus.Idle,
                exchanges = _state.value.exchanges + outcome,
                pendingPrompt = (result as? CommandResult.NeedsInput)?.prompt,
            )

            if (outcome.reply.isNotBlank()) {
                speechOutput.speak(outcome.reply)
            }
        }
    }

    private fun onSpeechError(error: SpeechError) {
        val exchange = Exchange(
            utterance = "",
            reply = error.message,
            trace = "speech/${error.name.lowercase()}",
            tier = null,
            outcomeKind = OutcomeKind.Escalated,
        )
        _state.value = _state.value.copy(
            status = AssistantStatus.Idle,
            listening = false,
            exchanges = _state.value.exchanges + exchange,
        )
    }

    /**
     * Human-readable label of the app that would handle [intent], or null.
     *
     * Goes through `queryIntentActivities` + `loadLabel` rather than
     * `resolveActivity`, which only yields a `ComponentName` and so cannot be
     * named for the user. Used in the trace so a delegate that silently went
     * nowhere shows *where* it was supposed to go.
     */
    private fun handlerLabel(intent: Intent): String? {
        val pm = getApplication<Application>().packageManager
        val resolve = pm.queryIntentActivities(intent, 0).firstOrNull() ?: return null
        return resolve.loadLabel(pm).toString()
    }

    /**
     * Turns a pipeline result into a spoken exchange, **and** parks any
     * [ToolOutcome.Delegate] intent on [AssistantUiState.pendingIntent] for an
     * Activity to launch.
     *
     * This is the method that was silently dropping delegated tools. The intent
     * now survives to the UI instead of dying here, which is what makes "set an
     * alarm for 7" actually set an alarm.
     */
    private fun exchangeFor(utterance: String, result: CommandResult): Exchange {
        // A stale intent must not survive into a new turn, or a tool that fails
        // to delegate would still launch the previous tool's screen.
        _state.value = _state.value.copy(pendingIntent = null)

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
                val tool = Catalog.byId[result.intent.call.toolId]
                Exchange(
                    utterance = utterance,
                    reply = result.spoken,
                    trace = buildString {
                        append(tool?.title ?: "?")
                        append(" · rule ")
                        append(result.intent.ruleId)
                        append(" · ")
                        append(
                            "%.0f%%".format(result.intent.confidence * 100f),
                        )
                        result.intent.call.args.forEach { (key, value) ->
                            append(" · $key=")
                            append(value.logLine())
                        }
                        // Distinguishes "the tool ran" from "the tool handed back
                        // an intent for another app", which look identical in the
                        // trace otherwise — and were indistinguishable in practice,
                        // which is how this went unnoticed.
                        if (result.outcome is ToolOutcome.Delegate) {
                            append(" · delegated to ")
                            append(handlerLabel(result.outcome.intent) ?: "no handler")
                        }
                    },
                    tier = result.intent.tier,
                    outcomeKind = OutcomeKind.Handled,
                )
        }

            is CommandResult.NeedsInput -> Exchange(
                utterance = utterance,
                reply = result.prompt,
                trace = "asked for ${result.missing.joinToString(", ")}",
                tier = null,
                outcomeKind = OutcomeKind.NeedsInput,
            )

            is CommandResult.Chat -> Exchange(
                utterance = utterance,
                // The model's own words. An empty reply would speak as silence,
                // so fall back to the same sentence Escalated uses — the handler
                // already declines on a blank answer, this is belt and braces.
                reply = result.text.ifBlank { "I don't know how to do that yet" },
                // No rule fired and no tool ran, so the trace says so rather than
                // inheriting Tier 0's rule id.
                trace = "tier 2 · chat · ${result.text.length} chars",
                tier = RoutingTier.CHAT_MODEL,
                outcomeKind = OutcomeKind.Chat,
            )

            is CommandResult.Escalated -> Exchange(
                utterance = utterance,
                reply = "I don't know how to do that yet",
                trace = "escalated · ${result.reason}",
                tier = null,
                outcomeKind = OutcomeKind.Escalated,
            )

            is CommandResult.Ignored -> Exchange(
                utterance = utterance,
                reply = "",
                trace = "ignored",
                tier = null,
                outcomeKind = OutcomeKind.Ignored,
            )
        }
    }

    /**
     * Clears [AssistantUiState.pendingIntent] once the Activity has launched it.
     *
     * Must be called *after* `startActivity`, not before, or a failed launch
     * would lose the intent and the tool would silently do nothing again — the
     * exact bug this state exists to fix.
     */
    fun consumePendingIntent() {
        _state.value = _state.value.copy(pendingIntent = null)
    }

    /**
     * Replaces the last exchange's spoken reply after a delegate failed to launch.
     *
     * The assistant already said "Setting an alarm for 7am" *before* the launch
     * was attempted, because speaking and launching are separate steps. If the
     * launch then fails, that claim is false and has to be retracted in the same
     * place the user reads it — otherwise the UI shows a success it did not have.
     */
    fun reportLaunchFailure(what: String) {
        val last = _state.value.exchanges.lastOrNull() ?: return
        _state.value = _state.value.copy(
            exchanges = _state.value.exchanges.dropLast(1) + last.copy(
                reply = "I couldn't open $what",
                trace = last.trace + " · no app handled it",
                outcomeKind = OutcomeKind.Escalated,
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
        speechInput.release()
        speechOutput.release()
        super.onCleared()
    }
}

