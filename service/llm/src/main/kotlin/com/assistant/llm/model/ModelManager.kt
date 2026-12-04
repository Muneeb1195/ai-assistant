package com.assistant.llm.model

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

data class InstalledModel(
    val file: File,
    val displayName: String,
    val sizeBytes: Long,
) {
    val sizeMiB: Long get() = sizeBytes / (1024 * 1024)
}

sealed interface ModelTransferEvent {
    data class Progress(val bytesDone: Long, val totalBytes: Long) : ModelTransferEvent {
        val fraction: Float
            get() = if (totalBytes > 0L) (bytesDone.toFloat() / totalBytes).coerceIn(0f, 1f) else -1f
    }
    data class Completed(val model: InstalledModel) : ModelTransferEvent
    data class Failed(val message: String) : ModelTransferEvent
}

/**
 * Manages local `.litertlm` model files in app-private storage (`files/models/`):
 * listing, SAF file-picker import (BYO models), direct HTTP downloads, and deletion.
 */
class ModelManager(private val context: Context) {

    val modelsDir: File
        get() = File(context.filesDir, "models").apply { mkdirs() }

    suspend fun listInstalled(): List<InstalledModel> = withContext(Dispatchers.IO) {
        modelsDir.listFiles()
            ?.filter { it.isFile && (it.extension.equals("litertlm", ignoreCase = true) || it.extension.equals("task", ignoreCase = true)) }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                InstalledModel(
                    file = f,
                    displayName = f.nameWithoutExtension.replace('_', ' '),
                    sizeBytes = f.length(),
                )
            }
            .orEmpty()
    }

    suspend fun deleteModel(file: File): Boolean = withContext(Dispatchers.IO) {
        file.exists() && file.delete()
    }

    /** Copies a user-selected `.litertlm` file from Android's SAF picker into `files/models/`. */
    fun importFromUri(uri: Uri): Flow<ModelTransferEvent> = flow {
        val resolver = context.contentResolver
        var fileName = "custom_model.litertlm"
        var totalBytes = -1L

        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { fileName = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        totalBytes = cursor.getLong(sizeIdx)
                    }
                }
            }

        val sanitized = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val finalName = if (sanitized.endsWith(".litertlm", ignoreCase = true) || sanitized.endsWith(".task", ignoreCase = true)) {
            sanitized
        } else {
            "$sanitized.litertlm"
        }

        val tempFile = File(modelsDir, "$finalName.part")
        val targetFile = File(modelsDir, finalName)
        try {
            val input = resolver.openInputStream(uri)
                ?: throw IllegalStateException("Could not open selected file")
            var copied = 0L
            var lastEmit = 0L
            input.use { src ->
                FileOutputStream(tempFile).use { dst ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = src.read(buf)
                        if (read <= 0) break
                        dst.write(buf, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L) {
                            emit(ModelTransferEvent.Progress(copied, totalBytes))
                            lastEmit = now
                        }
                    }
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            emit(
                ModelTransferEvent.Completed(
                    InstalledModel(
                        file = targetFile,
                        displayName = targetFile.nameWithoutExtension.replace('_', ' '),
                        sizeBytes = targetFile.length(),
                    )
                )
            )
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: Throwable) {
            tempFile.delete()
            emit(ModelTransferEvent.Failed(e.message ?: "Import failed"))
        }
    }.flowOn(Dispatchers.IO)

    /** Downloads a curated or custom URL `.litertlm` file using platform [HttpURLConnection]. */
    fun download(artifact: ModelArtifact): Flow<ModelTransferEvent> = flow {
        val tempFile = File(modelsDir, "${artifact.fileName}.part")
        val targetFile = File(modelsDir, artifact.fileName)
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(artifact.downloadUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 30_000
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val hint = if (code == 401 || code == 403) {
                    "This model requires accepting its license on Hugging Face first — download in your browser and use Import."
                } else {
                    "Download failed (HTTP $code)"
                }
                emit(ModelTransferEvent.Failed(hint))
                return@flow
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: artifact.approxBytes
            val digest = if (artifact.sha256.isNotBlank()) MessageDigest.getInstance("SHA-256") else null
            var downloaded = 0L
            var lastEmit = 0L

            conn.inputStream.use { src ->
                FileOutputStream(tempFile).use { dst ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = src.read(buf)
                        if (read <= 0) break
                        dst.write(buf, 0, read)
                        digest?.update(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 150L) {
                            emit(ModelTransferEvent.Progress(downloaded, total))
                            lastEmit = now
                        }
                    }
                }
            }

            if (digest != null) {
                val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualHex.equals(artifact.sha256, ignoreCase = true)) {
                    tempFile.delete()
                    emit(ModelTransferEvent.Failed("Checksum mismatch — download may be corrupted"))
                    return@flow
                }
            }

            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            emit(
                ModelTransferEvent.Completed(
                    InstalledModel(
                        file = targetFile,
                        displayName = artifact.displayName,
                        sizeBytes = targetFile.length(),
                    )
                )
            )
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: Throwable) {
            tempFile.delete()
            emit(ModelTransferEvent.Failed(e.message ?: "Download failed"))
        } finally {
            runCatching { conn?.disconnect() }
        }
    }.flowOn(Dispatchers.IO)
}
