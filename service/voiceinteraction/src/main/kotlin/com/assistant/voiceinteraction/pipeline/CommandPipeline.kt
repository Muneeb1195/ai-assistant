package com.assistant.voiceinteraction.pipeline

import com.assistant.intent.ConversationContext
import com.assistant.intent.FollowUpOutcome
import com.assistant.intent.IntentResolver
import com.assistant.intent.PendingClarification
import com.assistant.intent.registry.Catalog
import com.assistant.llm.LlmEngine
import com.assistant.model.ResolvedIntent
import com.assistant.model.ToolCall
import com.assistant.tools.ToolExecutor
import com.assistant.tools.ToolOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import timber.log.Timber

sealed interface CommandResult {

    val utterance: String

    data class Handled(
        override val utterance: String,
        val intent: ResolvedIntent.Action,
        val outcome: ToolOutcome,
        val spoken: String,
    ) : CommandResult

    data class NeedsInput(
        override val utterance: String,
        val partial: ToolCall,
        val missing: List<String>,
        val prompt: String,
        val suggestions: List<String> = emptyList(),
    ) : CommandResult

    data class Chat(
        override val utterance: String,
        val text: String,
        val modelLabel: String = "",
    ) : CommandResult

    data class Escalated(
        override val utterance: String,
        val intent: ResolvedIntent.Escalate,
        val reason: String,
    ) : CommandResult

    data class Cancelled(override val utterance: String) : CommandResult

    data class Ignored(override val utterance: String) : CommandResult
}

/** Real-time progress events emitted by [CommandPipeline.handleStream]. */
sealed interface PipelineEvent {
    data class AiLoading(val message: String) : PipelineEvent
    data class ChatDelta(val utterance: String, val chunk: String, val accumulated: String) : PipelineEvent
    data class Finished(val result: CommandResult) : PipelineEvent
}

/**
 * Clean 2-Tier Command Pipeline:
 * 1. **Tier 0 Deterministic NLU** (with multi-turn follow-up slot filling) — solves ~90%+ instantaneously, 0 MB LLM RAM.
 * 2. **Single Unified AI Tier** (LiteRT-LM GPU/CPU, AICore Gemini Nano, or BYO API) — lazy-loaded on demand with live streaming.
 */
class CommandPipeline(
    private val resolver: IntentResolver,
    private val executor: ToolExecutor,
    private val ai: () -> LlmEngine? = { null },
    private val ensureAi: (suspend () -> LlmEngine?)? = null,
    private val quickAnswer: (suspend (String) -> String?)? = null,
    private val webGrounding: (suspend (String) -> String?)? = null,
) {
    @Volatile
    private var pending: PendingClarification? = null

    @Volatile
    private var context: ConversationContext = ConversationContext.EMPTY

    fun clearPendingClarification() {
        pending = null
    }

    fun resetConversation() {
        pending = null
        context = ConversationContext.EMPTY
        ai()?.resetConversation()
    }

    fun cancelGeneration() {
        ai()?.cancelGeneration()
    }

    suspend fun handle(utterance: String): CommandResult {
        var finalResult: CommandResult = CommandResult.Ignored(utterance)
        handleStream(utterance).collect { event ->
            if (event is PipelineEvent.Finished) {
                finalResult = event.result
            }
        }
        return finalResult
    }

    fun handleStream(utterance: String): Flow<PipelineEvent> = flow {
        val text = utterance.trim()
        if (text.isEmpty()) {
            emit(PipelineEvent.Finished(CommandResult.Ignored(utterance)))
            return@flow
        }

        // 1. Check active clarification follow-up first.
        val activePending = pending
        if (activePending != null) {
            when (val followUp = resolver.resolveFollowUp(activePending, text)) {
                is FollowUpOutcome.Cancelled -> {
                    pending = null
                    emit(PipelineEvent.Finished(CommandResult.Cancelled(text)))
                    return@flow
                }
                is FollowUpOutcome.Resolved -> {
                    pending = null
                    emit(PipelineEvent.Finished(executeAction(text, followUp.action)))
                    return@flow
                }
                is FollowUpOutcome.StillNeedsInput -> {
                    val clarify = followUp.clarify
                    pending = PendingClarification(clarify.partial, clarify.missing, clarify.ruleId)
                    emit(
                        PipelineEvent.Finished(
                            CommandResult.NeedsInput(
                                utterance = text,
                                partial = clarify.partial,
                                missing = clarify.missing,
                                prompt = promptFor(clarify),
                                suggestions = suggestionsFor(clarify.missing.firstOrNull()),
                            )
                        )
                    )
                    return@flow
                }
                FollowUpOutcome.NotAFollowUp -> {
                    // User switched topics — clear pending and route freshly.
                    pending = null
                }
            }
        }

        // 2. Fresh Tier 0 deterministic routing (with multi-turn conversational context).
        when (val intent = resolver.resolveWithContext(text, context)) {
            is ResolvedIntent.Action -> {
                emit(PipelineEvent.Finished(executeAction(text, intent)))
            }

            is ResolvedIntent.Clarify -> {
                pending = PendingClarification(intent.partial, intent.missing, intent.ruleId)
                emit(
                    PipelineEvent.Finished(
                        CommandResult.NeedsInput(
                            utterance = text,
                            partial = intent.partial,
                            missing = intent.missing,
                            prompt = promptFor(intent),
                            suggestions = suggestionsFor(intent.missing.firstOrNull()),
                        )
                    )
                )
            }

            is ResolvedIntent.Escalate -> {
                var engine = ai()
                if (engine == null && ensureAi != null) {
                    emit(PipelineEvent.AiLoading("Preparing AI model…"))
                    engine = ensureAi.invoke()
                }
                if (engine != null && engine.isReady) {
                    val groundedPrompt = if (webGrounding != null) {
                        emit(PipelineEvent.AiLoading("Searching the web…"))
                        webGrounding.invoke(text)
                    } else null
                    val promptToSend = groundedPrompt ?: text
                    val modelBadge = if (groundedPrompt != null) "${engine.modelLabel} · Web" else engine.modelLabel

                    val accumulated = StringBuilder()
                    var declineReason: String? = null
                    try {
                        engine.streamComplete(promptToSend, DEFAULT_MAX_OUTPUT_TOKENS).collect { chunk ->
                            if (chunk.isNotEmpty()) {
                                accumulated.append(chunk)
                                emit(PipelineEvent.ChatDelta(text, chunk, accumulated.toString()))
                            }
                        }
                    } catch (e: CancellationException) {
                        engine.cancelGeneration()
                        throw e
                    } catch (e: Throwable) {
                        Timber.w(e, "AI stream failed")
                        declineReason = e.message ?: e::class.java.simpleName
                    }
                    val answer = accumulated.toString().trim().takeIf { it.isNotEmpty() && declineReason == null }
                    if (answer != null) {
                        emit(
                            PipelineEvent.Finished(
                                CommandResult.Chat(
                                    utterance = text,
                                    text = answer,
                                    modelLabel = modelBadge,
                                )
                            )
                        )
                    } else {
                        val reason = declineReason ?: "AI model returned nothing"
                        Timber.i("AI declined (%s)", reason)
                        emit(
                            PipelineEvent.Finished(
                                CommandResult.Escalated(
                                    utterance = text,
                                    intent = intent,
                                    reason = reason,
                                )
                            )
                        )
                    }
                } else {
                    val instant = quickAnswer?.invoke(text)
                    if (instant != null) {
                        emit(
                            PipelineEvent.Finished(
                                CommandResult.Chat(
                                    utterance = text,
                                    text = instant,
                                    modelLabel = "Instant Web Answer",
                                )
                            )
                        )
                    } else {
                        emit(
                            PipelineEvent.Finished(
                                CommandResult.Escalated(
                                    utterance = text,
                                    intent = intent,
                                    reason = intent.reason,
                                )
                            )
                        )
                    }
                }
            }

            is ResolvedIntent.Unhandled -> {
                emit(PipelineEvent.Finished(CommandResult.Ignored(text)))
            }
        }
    }

    private suspend fun executeAction(
        utterance: String,
        action: ResolvedIntent.Action,
    ): CommandResult {
        val outcome = executor.execute(action.call)
        if (outcome is ToolOutcome.Disambiguate) {
            val partial = action.call.copy(args = action.call.args - outcome.slotName)
            pending = PendingClarification(
                partial = partial,
                missing = listOf(outcome.slotName),
                ruleId = action.ruleId,
            )
            return CommandResult.NeedsInput(
                utterance = utterance,
                partial = partial,
                missing = listOf(outcome.slotName),
                prompt = outcome.prompt,
                suggestions = outcome.options,
            )
        }
        if (outcome is ToolOutcome.Done || outcome is ToolOutcome.Delegate) {
            context = context.withTurn(action.call)
        }
        return CommandResult.Handled(
            utterance = utterance,
            intent = action,
            outcome = outcome,
            spoken = spoken(action.call, outcome),
        )
    }

    private fun spoken(call: ToolCall, outcome: ToolOutcome): String = when (outcome) {
        is ToolOutcome.Done -> outcome.message
        is ToolOutcome.Delegate -> outcome.message
        is ToolOutcome.PermissionRequired -> outcome.message
        is ToolOutcome.Disambiguate -> outcome.prompt
        is ToolOutcome.Failed -> "I couldn't do that — ${outcome.reason}"
        is ToolOutcome.NotImplemented -> "I can't do that yet — ${outcome.reason}"
    }

    private fun promptFor(intent: ResolvedIntent.Clarify): String =
        Catalog.clarificationPrompt(intent.partial.toolId, intent.missing)

    private fun suggestionsFor(slot: String?): List<String> =
        Catalog.slotSuggestions(slot)

    private companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS = 512
    }
}
