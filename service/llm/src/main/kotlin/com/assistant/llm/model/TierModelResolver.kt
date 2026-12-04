package com.assistant.llm.model

import com.assistant.model.RoutingTier
import java.io.File

/**
 * Decides which `.litertlm` bundle a tier runs, and whether that bundle can run
 * anywhere except the accelerator.
 *
 * ## Why this is per-tier and not one global choice
 *
 * The sandbox can hold several bundles at once — the int8 CPU FunctionGemma, the
 * Tensor-G3 FunctionGemma, the Tensor-G3 Gemma 3 — and they are not variants of
 * one model, they are *different models for different tiers*. The old selection
 * ignored that and picked by file size against a single catalogued number, which
 * meant a 284 MB CPU file won over a 376 MB accelerator file and Tier 1 quietly
 * ran on the CPU. Size is not identity.
 *
 * ## The rule, in order
 *
 * 1. The tier's [AcceleratedArtifact] by exact filename.
 * 2. That same artifact by byte length — a download or a `push` may land the file
 *    under a different name, and [AcceleratedArtifact.bytes] is exact, not
 *    approximate, because we compiled these ourselves.
 * 3. The tier's catalogued [ModelArtifact], by exact filename then by byte length.
 * 4. The largest staged `.litertlm`, with everything else reported as [skipped].
 *
 * The accelerator is preferred over the CPU build for a given tier because it is
 * strictly faster to first token (Tier 1: TTFT 0.13 s against 0.43 s) and because
 * the CPU build of the *same tier* is not a better model, just a slower one. If
 * no accelerator bundle is staged the tier still runs, on the CPU artifact.
 *
 * Pure and Android-free so it can be tested directly.
 */
object TierModelResolver {

    /**
     * @param file the bundle this tier should load.
     * @param acceleratorOnly true when [file] is an AOT dispatch bundle with no
     *   CPU or GPU graph, so the caller must not waste an attempt on one.
     * @param skipped other staged bundles that were not chosen. Non-empty means
     *   the choice was a judgement call and should be surfaced, not hidden.
     */
    data class Choice(
        val file: File,
        val acceleratorOnly: Boolean,
        val skipped: List<File>,
    ) {
        /** Names the bundles that were present but not used, or `""` if unambiguous. */
        fun note(): String =
            if (skipped.isEmpty()) "" else skipped.joinToString(
                prefix = "also staged, not used by this tier: ",
                separator = ", ",
            ) { it.name }
    }

    fun resolve(sandbox: File, tier: RoutingTier): Choice? {
        val staged = sandbox.listFiles()
            ?.filter { it.isFile && it.extension == "litertlm" }
            ?: return null
        if (staged.isEmpty()) return null

        val accelerator = ModelCatalog.acceleratedForTier(tier)
        pick(staged, accelerator?.fileName, accelerator?.bytes, acceleratorOnly = true)?.let {
            return Choice(it, true, staged - it)
        }

        val cpu = ModelCatalog.forTier(tier)
        if (cpu != null) {
            pick(staged, cpu.fileName, cpu.approxBytes, acceleratorOnly = false)?.let {
                return Choice(it, false, staged - it)
            }
        }

        val ordered = staged.sortedByDescending { it.length() }
        return Choice(ordered.first(), false, ordered.drop(1))
    }

    /** Exact filename first, then exact byte length. Both are real identities here. */
    private fun pick(
        staged: List<File>,
        fileName: String?,
        bytes: Long?,
        acceleratorOnly: Boolean,
    ): File? {
        if (fileName != null) staged.firstOrNull { it.name == fileName }?.let { return it }
        if (bytes != null) staged.firstOrNull { it.length() == bytes }?.let { return it }
        return null
    }
}