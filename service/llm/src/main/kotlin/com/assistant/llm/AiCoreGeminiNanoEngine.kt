package com.assistant.llm

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

data class AiCoreDiagnostic(
    val status: AiCoreStatus,
    val detail: String? = null,
)

sealed interface AiCoreDownloadEvent {
    data class Started(val bytesToDownload: Long) : AiCoreDownloadEvent
    data class Progress(val bytesDownloaded: Long) : AiCoreDownloadEvent
    data object Completed : AiCoreDownloadEvent
    data class Failed(val message: String) : AiCoreDownloadEvent
}

/**
 * Built-in on-device AI backed by Google AICore / Gemini Nano via ML Kit GenAI Prompt API.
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

    suspend fun refreshAvailability(): AiCoreStatus = diagnoseAvailability().status

    suspend fun diagnoseAvailability(): AiCoreDiagnostic = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext AiCoreDiagnostic(
            AiCoreStatus.UNAVAILABLE,
            "ML Kit GenAI client could not initialize on this device.",
        )

        var lastError: Throwable? = null
        // Retry once after a short delay to avoid the cold AICore binder race on first call.
        for (attempt in 0..1) {
            try {
                val status = c.checkStatus()
                val mapped = when (status) {
                    FeatureStatus.AVAILABLE -> AiCoreStatus.AVAILABLE
                    FeatureStatus.DOWNLOADABLE -> AiCoreStatus.DOWNLOADABLE
                    FeatureStatus.DOWNLOADING -> AiCoreStatus.DOWNLOADING
                    else -> AiCoreStatus.UNAVAILABLE
                }
                available = mapped == AiCoreStatus.AVAILABLE
                val detail = when (mapped) {
                    AiCoreStatus.AVAILABLE -> "Gemini Nano is ready via Android AICore."
                    AiCoreStatus.DOWNLOADABLE -> "Gemini Nano is supported and ready to download via AICore."
                    AiCoreStatus.DOWNLOADING -> "AICore is currently downloading Gemini Nano…"
                    AiCoreStatus.UNAVAILABLE ->
                        "AICore reported FeatureStatus.UNAVAILABLE ($status). Ensure AICore & Play Services are updated, bootloader is locked, and the Prompt API feature is enabled for this build."
                }
                Timber.i("AICore status=%s (raw=%d)", mapped, status)
                return@withContext AiCoreDiagnostic(mapped, detail)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                Timber.w(e, "AICore checkStatus attempt %d failed", attempt + 1)
                if (attempt == 0) delay(250L)
            }
        }

        available = false
        val detail = when (val err = lastError) {
            is GenAiException -> "AICore error ${err.errorCode}: ${err.message ?: "unknown"}"
            null -> "AICore unavailable."
            else -> "${err::class.java.simpleName}: ${err.message ?: "unavailable"}"
        }
        AiCoreDiagnostic(AiCoreStatus.UNAVAILABLE, detail)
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
