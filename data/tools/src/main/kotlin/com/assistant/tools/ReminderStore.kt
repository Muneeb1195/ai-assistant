package com.assistant.tools

import android.content.Context
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ReminderItem(
    val id: Long,
    val text: String,
    val triggerAtEpochMs: Long? = null,
    val timeLabel: String? = null,
    val createdAtEpochMs: Long,
    val completed: Boolean = false,
)

/**
 * Lightweight local JSON persistence for reminders (`files/reminders.json`).
 * Zero Room/SQLite boilerplate; atomic temp-file writes prevent corruption.
 */
class ReminderStore(private val file: File) {

    constructor(context: Context) : this(File(context.filesDir, "reminders.json"))

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    fun listActive(): List<ReminderItem> = synchronized(lock) {
        readAll().filterNot { it.completed }
    }

    fun listAll(): List<ReminderItem> = synchronized(lock) {
        readAll()
    }

    fun add(
        text: String,
        triggerAtEpochMs: Long? = null,
        timeLabel: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ReminderItem = synchronized(lock) {
        val current = readAll().toMutableList()
        val nextId = (current.maxOfOrNull { it.id } ?: 0L) + 1L
        val item = ReminderItem(
            id = nextId,
            text = text.trim(),
            triggerAtEpochMs = triggerAtEpochMs,
            timeLabel = timeLabel,
            createdAtEpochMs = nowMs,
        )
        current.add(item)
        writeAll(current)
        item
    }

    fun markCompleted(id: Long): Boolean = synchronized(lock) {
        val current = readAll().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        current[idx] = current[idx].copy(completed = true)
        writeAll(current)
        true
    }

    fun delete(id: Long): Boolean = synchronized(lock) {
        val current = readAll().toMutableList()
        val removed = current.removeAll { it.id == id }
        if (removed) writeAll(current)
        removed
    }

    private fun readAll(): List<ReminderItem> {
        if (!file.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<ReminderItem>>(file.readText())
        }.getOrDefault(emptyList())
    }

    private fun writeAll(items: List<ReminderItem>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(items))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }
}
