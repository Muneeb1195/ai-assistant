package com.assistant.llm

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import timber.log.Timber

enum class RemoteApiPreset(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
) {
    OPENAI_COMPATIBLE(
        displayName = "OpenAI-Compatible",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
    ),
    GEMINI(
        displayName = "Google Gemini API",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash",
    ),
    OLLAMA(
        displayName = "Local Ollama",
        defaultBaseUrl = "http://192.168.1.10:11434/v1",
        defaultModel = "gemma3:4b",
    ),
}

data class RemoteApiConfig(
    val preset: RemoteApiPreset = RemoteApiPreset.OPENAI_COMPATIBLE,
    val baseUrl: String = preset.defaultBaseUrl,
    val apiKey: String = "",
    val model: String = preset.defaultModel,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() &&
            (preset == RemoteApiPreset.OLLAMA || apiKey.isNotBlank())

    companion object {
        const val DEFAULT_SYSTEM_PROMPT =
            "You are a fast, helpful Android voice assistant. Keep answers clear, concise, and easy to read or hear."
    }
}

/**
 * BYO Cloud or LAN API [LlmEngine] built on platform [HttpURLConnection] + `kotlinx-serialization-json`.
 *
 * Supports SSE streaming for OpenAI-compatible endpoints (OpenAI, Groq, OpenRouter, DeepSeek,
 * LM Studio, Ollama `/v1`) and Google Gemini REST API (`streamGenerateContent?alt=sse`), with
 * zero extra HTTP client dependencies.
 */
class RemoteApiLlmEngine(
    private val config: RemoteApiConfig,
) : LlmEngine {

    private data class ChatTurn(val role: String, val content: String)

    private val history = ArrayDeque<ChatTurn>()

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    override val isReady: Boolean
        get() = config.isConfigured

    override val backendKind: EngineBackendKind = EngineBackendKind.CLOUD_API

    override val modelLabel: String = config.model.ifBlank { config.preset.displayName }

    override fun streamComplete(prompt: String, maxOutputTokens: Int): Flow<String> = flow {
        if (!isReady) return@flow
        val accumulated = StringBuilder()
        val conn = openStreamingConnection(prompt, maxOutputTokens)
        activeConnection = conn
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrNull().orEmpty()
                Timber.w("Remote API HTTP %d: %s", code, errBody.take(300))
                throw IllegalStateException("API error $code: ${extractErrorMessage(errBody) ?: "Request failed"}")
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    val delta = when (config.preset) {
                        RemoteApiPreset.GEMINI -> parseGeminiSseLine(line)
                        RemoteApiPreset.OPENAI_COMPATIBLE,
                        RemoteApiPreset.OLLAMA,
                        -> parseOpenAiSseLine(line)
                    }
                    if (!delta.isNullOrEmpty()) {
                        accumulated.append(delta)
                        emit(delta)
                    }
                }
            }
            recordTurn(prompt, accumulated.toString().trim())
        } catch (e: CancellationException) {
            runCatching { conn.disconnect() }
            throw e
        } finally {
            if (activeConnection === conn) activeConnection = null
            runCatching { conn.disconnect() }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun complete(prompt: String, maxOutputTokens: Int): String =
        withContext(Dispatchers.IO) {
            val sb = StringBuilder()
            streamComplete(prompt, maxOutputTokens).collect { sb.append(it) }
            sb.toString().trim()
        }

    override fun resetConversation() {
        synchronized(history) { history.clear() }
    }

    override fun cancelGeneration() {
        runCatching { activeConnection?.disconnect() }
        activeConnection = null
    }

    override fun close() {
        cancelGeneration()
        resetConversation()
    }

    private fun openStreamingConnection(prompt: String, maxOutputTokens: Int): HttpURLConnection {
        val trimmedBase = config.baseUrl.trimEnd('/')
        val (endpointUrl, payload) = when (config.preset) {
            RemoteApiPreset.GEMINI -> {
                val url = "$trimmedBase/models/${config.model}:streamGenerateContent?alt=sse&key=${config.apiKey.trim()}"
                url to buildGeminiPayload(prompt, maxOutputTokens)
            }
            RemoteApiPreset.OPENAI_COMPATIBLE,
            RemoteApiPreset.OLLAMA,
            -> {
                val url = if (trimmedBase.endsWith("/chat/completions")) {
                    trimmedBase
                } else {
                    "$trimmedBase/chat/completions"
                }
                url to buildOpenAiPayload(prompt, maxOutputTokens)
            }
        }

        return (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "text/event-stream")
            if (config.preset != RemoteApiPreset.GEMINI && config.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
            }
            outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        }
    }

    private fun buildOpenAiPayload(prompt: String, maxOutputTokens: Int): String {
        val turns = synchronized(history) { history.toList() }
        val json = buildJsonObject {
            put("model", config.model)
            put("stream", true)
            put("max_tokens", maxOutputTokens.coerceAtLeast(1))
            put("messages", buildJsonArray {
                if (config.systemPrompt.isNotBlank()) {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", config.systemPrompt)
                    })
                }
                turns.forEach { t ->
                    add(buildJsonObject {
                        put("role", t.role)
                        put("content", t.content)
                    })
                }
                add(buildJsonObject {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }
        return json.toString()
    }

    private fun buildGeminiPayload(prompt: String, maxOutputTokens: Int): String {
        val turns = synchronized(history) { history.toList() }
        val json = buildJsonObject {
            if (config.systemPrompt.isNotBlank()) {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", config.systemPrompt) })
                    })
                })
            }
            put("contents", buildJsonArray {
                turns.forEach { t ->
                    add(buildJsonObject {
                        put("role", if (t.role == "assistant") "model" else "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", t.content) })
                        })
                    })
                }
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", prompt) })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("maxOutputTokens", maxOutputTokens.coerceAtLeast(1))
            })
        }
        return json.toString()
    }

    private fun recordTurn(user: String, assistant: String) {
        if (assistant.isBlank()) return
        synchronized(history) {
            history.addLast(ChatTurn("user", user))
            history.addLast(ChatTurn("assistant", assistant))
            while (history.size > MAX_HISTORY_MESSAGES) {
                history.removeFirst()
            }
        }
    }

    companion object {
        private const val MAX_HISTORY_MESSAGES = 12
        private val lenientJson = Json { ignoreUnknownKeys = true }

        /** Parses a single SSE line from an OpenAI-compatible `/chat/completions` stream. */
        internal fun parseOpenAiSseLine(line: String): String? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return null
            val payload = trimmed.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") return null
            return runCatching {
                val obj = lenientJson.parseToJsonElement(payload).jsonObject
                val choices = obj["choices"] as? JsonArray ?: return null
                val first = choices.firstOrNull() as? JsonObject ?: return null
                val delta = first["delta"] as? JsonObject ?: return null
                (delta["content"] as? JsonPrimitive)?.contentOrNull
            }.getOrNull()
        }

        /** Parses a single SSE line from Google Gemini `streamGenerateContent?alt=sse`. */
        internal fun parseGeminiSseLine(line: String): String? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return null
            val payload = trimmed.removePrefix("data:").trim()
            if (payload.isEmpty()) return null
            return runCatching {
                val obj = lenientJson.parseToJsonElement(payload).jsonObject
                val candidates = obj["candidates"] as? JsonArray ?: return null
                val first = candidates.firstOrNull() as? JsonObject ?: return null
                val content = first["content"] as? JsonObject ?: return null
                val parts = content["parts"] as? JsonArray ?: return null
                parts.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }
                    .joinToString("")
                    .takeIf { it.isNotEmpty() }
            }.getOrNull()
        }

        internal fun extractErrorMessage(body: String): String? = runCatching {
            val obj = lenientJson.parseToJsonElement(body).jsonObject
            val err = obj["error"]
            when (err) {
                is JsonObject -> err["message"]?.jsonPrimitive?.contentOrNull
                is JsonPrimitive -> err.contentOrNull
                else -> null
            }
        }.getOrNull()
    }
}
