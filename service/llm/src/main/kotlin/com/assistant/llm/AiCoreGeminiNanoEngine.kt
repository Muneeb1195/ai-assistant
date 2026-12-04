package com.assistant.llm

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import timber.log.Timber

enum class AiCoreStatus {
    AVAILABLE,
    DOWNLOADABLE,
    DOWNLOADING,
    UNAVAILABLE,
}

sealed interface AiCoreDownloadEvent {
    data class Started(val bytesToDownload: Long) : AiCoreDownloadEvent
    data class Progress(val bytesDownloaded: Long) : AiCoreDownloadEvent
    data object Completed : AiCoreDownloadEvent
    data class Failed(val message: String) : AiCoreDownloadEvent
}

/**
 * Built-in on-device AI backed by Google AICore / Gemini Nano via ML Kit GenAI Prompt API.
 *
 * Near-zero APK size overhead and zero model storage inside our app sandbox on supported
 * Android devices (Pixel, Galaxy S series, and other AICore-enabled phones).
 */
class AiCoreGeminiNanoEngine : LlmEngine {

    private val client: GenerativeModel? = runCatching { Generation.getClient() }
        .onFailure { Timber.w(it, "ML Kit GenAI Prompt client could not be constructed") }
        .getOrNull()

    @Volatile
    private var available: Boolean = false

    private val history = ArrayDeque<Pair<String, String>>()

    override val isReady: Boolean
        get() = client != null && available

    override val backendKind: EngineBackendKind = EngineBackendKind.AICORE_GEMINI_NANO

    override val modelLabel: String = "Gemini Nano"

    suspend fun refreshAvailability(): AiCoreStatus = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext AiCoreStatus.UNAVAILABLE
        val status = runCatching { c.checkStatus() }
            .onFailure { Timber.w(it, "AICore checkStatus failed") }
            .getOrNull()
        val mapped = when (status) {
            FeatureStatus.AVAILABLE -> AiCoreStatus.AVAILABLE
            FeatureStatus.DOWNLOADABLE -> AiCoreStatus.DOWNLOADABLE
            FeatureStatus.DOWNLOADING -> AiCoreStatus.DOWNLOADING
            else -> AiCoreStatus.UNAVAILABLE
        }
        available = mapped == AiCoreStatus.AVAILABLE
        mapped
    }

    fun downloadModel(): Flow<AiCoreDownloadEvent> = flow {
        val c = client
        if (c == null) {
            emit(AiCoreDownloadEvent.Failed("Gemini Nano is not supported on this device"))
            return@flow
        }
        try {
            c.download().collect { status ->
                when (status) {
                    is DownloadStatus.DownloadStarted ->
                        emit(AiCoreDownloadEvent.Started(status.bytesToDownload))
                    is DownloadStatus.DownloadProgress ->
                        emit(AiCoreDownloadEvent.Progress(status.totalBytesDownloaded))
                    is DownloadStatus.DownloadCompleted -> {
                        available = true
                        emit(AiCoreDownloadEvent.Completed)
                    }
                    is DownloadStatus.DownloadFailed ->
                        emit(AiCoreDownloadEvent.Failed(status.e.message ?: "Download failed"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            emit(AiCoreDownloadEvent.Failed(e.message ?: "Download failed"))
        }
    }.flowOn(Dispatchers.IO)

    override fun streamComplete(prompt: String, maxOutputTokens: Int): Flow<String> = flow {
        val c = client ?: return@flow
        if (!available) {
            refreshAvailability()
            if (!available) return@flow
        }
        val fullPrompt = buildContextualPrompt(prompt)
        val collected = StringBuilder()
        try {
            c.generateContentStream(fullPrompt).collect { response ->
                val chunk = response.candidates.firstOrNull()?.text.orEmpty()
                if (chunk.isNotEmpty()) {
                    collected.append(chunk)
                    emit(chunk)
                }
            }
            recordTurn(prompt, collected.toString().trim())
        } catch (e: CancellationException) {
            throw e
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun complete(prompt: String, maxOutputTokens: Int): String =
        withContext(Dispatchers.IO) {
            val out = StringBuilder()
            streamComplete(prompt, maxOutputTokens).collect { out.append(it) }
            out.toString().trim()
        }

    override fun resetConversation() {
        synchronized(history) { history.clear() }
    }

    override fun close() {
        resetConversation()
        runCatching { client?.close() }
    }

    private fun buildContextualPrompt(current: String): String {
        val turns = synchronized(history) { history.toList() }
        if (turns.isEmpty()) {
            return "Respond concisely and helpfully as an Android voice assistant.\n\nUser: $current"
        }
        return buildString {
            appendLine("Respond concisely and helpfully as an Android voice assistant.")
            turns.forEach { (u, a) ->
                appendLine("User: $u")
                appendLine("Assistant: $a")
            }
            append("User: ").append(current)
        }
    }

    private fun recordTurn(user: String, assistant: String) {
        if (assistant.isBlank()) return
        synchronized(history) {
            history.addLast(user to assistant)
            while (history.size > MAX_HISTORY_TURNS) history.removeFirst()
        }
    }

    private companion object {
        const val MAX_HISTORY_TURNS = 6
    }
}
