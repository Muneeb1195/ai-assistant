package com.assistant

import java.io.File

/**
 * Decides which `.litertlm` bundle a device-level benchmark should load.
 *
 * This exists because the previous inline fallback chain ended in
 * `listFiles()?.filter { it.extension == "litertlm" }?.minByOrNull { it.length() }`
 * — i.e. *silently benchmark the smallest bundle in the sandbox*. That is wrong in
 * a way that looks like success: with a 284 MB CPU bundle and a 376 MB
 * Tensor-G3 bundle staged side by side, tapping "Benchmark model on device"
 * measured the CPU one and reported a clean result, so the NPU was never
 * exercised and nothing looked wrong. Size carries no meaning here; the two
 * bundles are different *targets*, not different sizes of the same target.
 *
 * So: an exact name always wins, and when we have to guess we say which file we
 * chose **and which ones we skipped**, rather than choosing silently.
 *
 * Pure and Android-free so it can be tested directly.
 */
internal object ModelResolver {

    /**
     * @param file the bundle to benchmark.
     * @param skipped other bundles that were present and *not* chosen. Empty in the
     *   ordinary single-bundle case; non-empty means the choice was a judgement
     *   call and the caller should surface it.
     */
    data class Resolution(val file: File, val skipped: List<File>) {
        /** Human-readable note naming the skipped bundles, or `""` when unambiguous. */
        fun ambiguityNote(): String =
            if (skipped.isEmpty()) "" else skipped.joinToString(
                prefix = "note: also present but not benchmarked: ",
                separator = ", ",
            ) { it.name }
    }

    /**
     * @param sandbox usually `filesDir/models`.
     * @param requested the name the caller asked for.
     * @param defaultName the catalog's preferred name.
     * @return the bundle to use, or `null` if the sandbox holds nothing usable —
     *   the caller is then expected to fall back to staging from Downloads.
     */
    fun resolve(sandbox: File, requested: String, defaultName: String): Resolution? {
        // 1. Exactly what the caller asked for.
        File(sandbox, requested).takeIf { it.isFile }
            ?.let { return Resolution(it, emptyList()) }

        // 2. The catalog default.
        File(sandbox, defaultName).takeIf { it.isFile }
            ?.let { return Resolution(it, emptyList()) }

        // 3. Whatever is staged. An exact name always beat this branch above, so
        //    reaching here means the caller's name is genuinely absent.
        val bundles = sandbox.listFiles()
            ?.filter { it.isFile && it.extension == "litertlm" }
            ?.sortedByDescending { it.length() }
            .orEmpty()
        val chosen = bundles.firstOrNull() ?: return null
        return Resolution(chosen, bundles.drop(1))
    }
}