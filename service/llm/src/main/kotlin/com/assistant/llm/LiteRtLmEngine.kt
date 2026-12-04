package com.assistant.llm

import com.assistant.intent.registry.ToolDefinition
import com.assistant.llm.tools.OpenApiToolBridge
import com.assistant.tools.ToolExecutor
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.tool
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Universal on-device [LlmEngine] backed by official Maven `litertlm-android`
 * targeting GPU (OpenCL/OpenGL) with CPU fallback — no vendor NPU libraries required.
 */
class LiteRtLmEngine(
    private val modelPath: String,
    backend: Backend = Backend.GPU(),
    override val backendKind: EngineBackendKind = EngineBackendKind.GPU,
    private val executor: ToolExecutor? = null,
    cacheDir: String? = null,
    maxNumTokens: Int? = DEFAULT_MAX_NUM_TOKENS,
) : LlmEngine {

    private val engine: Engine = Engine(
        EngineConfig(
            modelPath = modelPath,
            backend = backend,
            cacheDir = cacheDir,
            maxNumTokens = maxNumTokens,
        )
    )

    override val modelLabel: String = File(modelPath).nameWithoutExtension
        .replace('_', ' ')
        .take(28)

    @Volatile
    private var chatConversation: Conversation? = null

    @Volatile
    private var toolConversation: Conversation? = null

    init {
        runCatching { engine.initialize() }
            .onFailure { Timber.w(it, "LiteRT-LM failed to initialize on %s: %s", backendKind, modelPath) }
    }

    override val isReady: Boolean
        get() = runCatching { engine.isInitialized() }.getOrDefault(false)

    private fun ensureChatConversation(maxOutputTokens: Int): Conversation {
        chatConversation?.let { return it }
        val created = engine.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(CHAT_SYSTEM_INSTRUCTION),
                maxOutputToken = maxOutputTokens.coerceAtLeast(1),
            )
        )
        chatConversation = created
        return created
    }

    override fun streamComplete(prompt: String, maxOutputTokens: Int): Flow<String> = flow {
        if (!isReady) return@flow
        val conv = ensureChatConversation(maxOutputTokens)
        try {
            conv.sendMessageAsync(prompt).collect { message ->
                val chunk = message.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("") { it.text }
                if (chunk.isNotEmpty()) emit(chunk)
            }
        } catch (e: CancellationException) {
            runCatching { conv.cancelProcess() }
            throw e
        }
    }.flowOn(Dispatchers.Default)

    override suspend fun complete(prompt: String, maxOutputTokens: Int): String =
        withContext(Dispatchers.Default) {
            if (!isReady) return@withContext ""
            val conv = ensureChatConversation(maxOutputTokens)
            val reply = conv.sendMessage(prompt)
            reply.contents.contents
                .filterIsInstance<Content.Text>()
                .joinToString("\n") { it.text }
                .trim()
        }

    override suspend fun callTools(
        prompt: String,
        tools: List<ToolDefinition>,
    ): ToolResult = withContext(Dispatchers.Default) {
        val exec = executor
        if (tools.isEmpty() || exec == null) return@withContext ToolResult.Answered(complete(prompt))

        toolConversation?.close()
        val providers = tools.map { tool(OpenApiToolBridge(exec, listOf(it))) }
        val conv = engine.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(""),
                tools = providers,
                automaticToolCalling = false,
            )
        )
        toolConversation = conv
        val reply = conv.sendMessage(prompt)

        val text = reply.contents.contents
            .filterIsInstance<Content.Text>()
            .joinToString("\n") { it.text }
            .trim()

        val calls: List<ToolCall> = reply.toolCalls.ifEmpty {
            FunctionCallParser.parse(text)?.let {
                listOf(ToolCall(it.name, it.arguments))
            }.orEmpty()
        }
        when {
            calls.isEmpty() -> ToolResult.Answered(text)
            else -> {
                val first = calls.first()
                if (tools.any { it.id.value == first.name }) {
                    ToolResult.Called(first.name, first.arguments)
                } else {
                    ToolResult.UnknownTool(first.name, first.arguments)
                }
            }
        }
    }

    override fun resetConversation() {
        runCatching { chatConversation?.close() }
        chatConversation = null
    }

    override fun cancelGeneration() {
        runCatching { chatConversation?.cancelProcess() }
        runCatching { toolConversation?.cancelProcess() }
    }

    override fun close() {
        runCatching { chatConversation?.close() }
        chatConversation = null
        runCatching { toolConversation?.close() }
        toolConversation = null
        runCatching { engine.close() }
    }

    private companion object {
        const val DEFAULT_MAX_NUM_TOKENS = 2048
        const val CHAT_SYSTEM_INSTRUCTION =
            "You are a concise, helpful on-device Android voice assistant. " +
                "Give direct, accurate answers in clear prose or short bullet points."
    }
}
