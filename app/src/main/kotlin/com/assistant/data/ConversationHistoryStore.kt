package com.assistant.data

import android.content.Context
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SavedExchange(
    val utterance: String,
    val reply: String,
    val trace: String = "",
    val modelLabel: String = "",
    val isChat: Boolean = false,
)

@Serializable
data class SavedConversation(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
    val exchanges: List<SavedExchange>,
)

/**
 * Lightweight local JSON persistence for main-app conversation history (`files/conversations.json`).
 */
class ConversationHistoryStore(private val file: File) {

    constructor(context: Context) : this(File(context.filesDir, "conversations.json"))

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    fun list(): List<SavedConversation> = synchronized(lock) {
        readAll().sortedByDescending { it.updatedAtMs }
    }

    fun upsert(conversation: SavedConversation) = synchronized(lock) {
        val current = readAll().filterNot { it.id == conversation.id }.toMutableList()
        current.add(0, conversation)
        writeAll(current.take(MAX_THREADS))
    }

    fun delete(id: String) = synchronized(lock) {
        val updated = readAll().filterNot { it.id == id }
        writeAll(updated)
    }

    private fun readAll(): List<SavedConversation> {
        if (!file.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<SavedConversation>>(file.readText())
        }.getOrDefault(emptyList())
    }

    private fun writeAll(items: List<SavedConversation>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(items))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private companion object {
        const val MAX_THREADS = 40
    }
}
