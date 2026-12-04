package com.assistant.voiceinteraction.pipeline

import com.assistant.model.RoutingTier
import com.assistant.voiceinteraction.speech.SentenceChunker
import com.assistant.voiceinteraction.speech.SpeechOutputPort
import com.assistant.voiceinteraction.ui.Exchange
import com.assistant.voiceinteraction.ui.OutcomeKind
import kotlinx.coroutines.CancellationException

/**
 * Shared streaming-turn collector used by both [com.assistant.MainViewModel]
 * and [com.assistant.voiceinteraction.ui.AssistantSessionViewModel].
 *
 * Streams [CommandPipeline.handleStream] deltas into the UI, chunks AI prose
 * into sentences for live TTS playback, and delivers the final [CommandResult].
 */
object StreamingTurnRunner {

    suspend fun run(
        pipeline: CommandPipeline,
        speechOutput: SpeechOutputPort,
        utterance: String,
        exchangeId: Long,
        autoSpeak: Boolean,
        onLoading: (String) -> Unit,
        onReplaceExchange: (Long, (Exchange) -> Exchange) -> Unit,
        onReplying: () -> Unit,
        buildFinalExchange: (Long, String, CommandResult) -> Exchange,
        onFinished: (CommandResult, Exchange) -> Unit,
    ) {
        val chunker = SentenceChunker()
        var streamedAnySpeech = false
        try {
            pipeline.handleStream(utterance).collect { event ->
                when (event) {
                    is PipelineEvent.AiLoading -> onLoading(event.message)

                    is PipelineEvent.ChatDelta -> {
                        onReplaceExchange(exchangeId) { ex ->
                            ex.copy(
                                reply = event.accumulated,
                                outcomeKind = OutcomeKind.Chat,
                                tier = RoutingTier.CHAT_MODEL,
                                isStreaming = true,
                            )
                        }
                        onReplying()
                        if (autoSpeak) {
                            chunker.push(event.chunk).forEach { sentence ->
                                speechOutput.speakAppend(sentence)
                                streamedAnySpeech = true
                            }
                        }
                    }

                    is PipelineEvent.Finished -> {
                        val finalExchange = buildFinalExchange(exchangeId, utterance, event.result)
                        onReplaceExchange(exchangeId) { finalExchange }
                        onFinished(event.result, finalExchange)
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
            onReplaceExchange(exchangeId) { it.copy(isStreaming = false) }
            throw e
        }
    }
}
