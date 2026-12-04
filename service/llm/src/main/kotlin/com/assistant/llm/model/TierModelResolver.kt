package com.assistant.llm.model

import com.assistant.model.RoutingTier
import java.io.File

/**
 * Resolves the active local `.litertlm` model file in the app sandbox.
 * Prefers an explicitly user-selected path if it exists, then falls back to the
 * newest/largest staged `.litertlm` bundle.
 */
object TierModelResolver {

    data class Choice(
        val file: File,
        val skipped: List<File>,
    ) {
        fun note(): String =
            if (skipped.isEmpty()) "" else skipped.joinToString(
                prefix = "other staged models: ",
                separator = ", ",
            ) { it.name }
    }

    fun resolve(
        sandbox: File,
        tier: RoutingTier = RoutingTier.CHAT_MODEL,
        preferredPath: String? = null,
    ): Choice? {
        val staged = sandbox.listFiles()
            ?.filter { it.isFile && (it.extension.equals("litertlm", ignoreCase = true) || it.extension.equals("task", ignoreCase = true)) }
            .orEmpty()

        preferredPath?.let { path ->
            val explicit = File(path)
            if (explicit.isFile) {
                return Choice(explicit, staged.filterNot { it.absolutePath == explicit.absolutePath })
            }
        }

        if (staged.isEmpty()) return null

        val catalogMatch = ModelCatalog.forTier(tier)
        if (catalogMatch != null) {
            staged.firstOrNull { it.name == catalogMatch.fileName }?.let {
                return Choice(it, staged - it)
            }
        }

        val ordered = staged.sortedByDescending { it.length() }
        return Choice(ordered.first(), ordered.drop(1))
    }
}
