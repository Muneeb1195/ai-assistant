package com.assistant.llm.model

import com.assistant.model.RoutingTier

/**
 * A downloadable universal GPU/CPU `.litertlm` model artifact.
 */
data class ModelArtifact(
    val id: String,
    val tier: RoutingTier,
    val displayName: String,
    val downloadUrl: String,
    val sha256: String,
    val approxBytes: Long,
    val description: String,
    val gated: Boolean = false,
) {
    val approxMiB: Double get() = approxBytes / (1024.0 * 1024.0)
    val fileName: String get() = downloadUrl.substringAfterLast('/')
}

/**
 * Curated catalog of universal GPU/CPU `.litertlm` models.
 *
 * Users are never restricted to this list — any `.litertlm` bundle can be
 * imported via Android's file picker in [ModelManager].
 */
object ModelCatalog {

    val QWEN_2_5_1_5B = ModelArtifact(
        id = "qwen2.5-1.5b-instruct",
        tier = RoutingTier.CHAT_MODEL,
        displayName = "Qwen 2.5 1.5B Instruct",
        downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/" +
            "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        sha256 = "",
        approxBytes = 1_600L * 1024 * 1024,
        description = "Ungated 1.5B instruction-tuned model for universal Android GPU/CPU chat.",
        gated = false,
    )

    val GEMMA_3_1B = ModelArtifact(
        id = "gemma-3-1b-it",
        tier = RoutingTier.CHAT_MODEL,
        displayName = "Gemma 3 1B Instruct",
        downloadUrl = "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/" +
            "Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm",
        sha256 = "",
        approxBytes = 600L * 1024 * 1024,
        description = "Compact 1B chat model (~600 MiB). Download from Hugging Face after accepting the Gemma license, then import via file picker.",
        gated = true,
    )

    val all: List<ModelArtifact> = listOf(QWEN_2_5_1_5B, GEMMA_3_1B)

    fun byId(id: String): ModelArtifact? = all.firstOrNull { it.id == id }

    fun forTier(tier: RoutingTier): ModelArtifact? = all.firstOrNull { it.tier == tier }
}
