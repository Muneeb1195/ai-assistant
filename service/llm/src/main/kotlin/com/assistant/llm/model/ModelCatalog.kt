package com.assistant.llm.model

import com.assistant.model.RoutingTier

/**
 * A downloadable model artifact.
 *
 * [sha256] is the LFS etag from Hugging Face and is the only integrity gate in
 * the download path — an ad-hoc hash would be worse than none.
 */
data class ModelArtifact(
    val id: String,
    val tier: RoutingTier,
    val displayName: String,
    val downloadUrl: String,
    val sha256: String,
    val approxBytes: Long,
    val description: String,
) {
    /** Progress-friendly size in MiB, matching how the download UI reports. */
    val approxMiB: Double get() = approxBytes / (1024.0 * 1024.0)

    /**
     * The name this artifact is saved under.
     *
     * Taken from the tail of [downloadUrl] rather than declared separately, so the
     * two cannot drift apart. It is what the downloader writes into `files/models/`
     * and therefore what [TierModelResolver] looks for on disk.
     */
    val fileName: String get() = downloadUrl.substringAfterLast('/')
}

/**
 * An AOT-compiled bundle that runs on a Tensor accelerator instead of the CPU.
 *
 * ## These are not downloads
 *
 * Unlike [ModelArtifact] there is no [downloadUrl]: these are compiled by the
 * Google Tensor compiler (`aot_compile(soc_model = …)`) from the weights plus a
 * local export/quantise/surgery pipeline. The bytes only exist because we built
 * them, so "how do I get this" is answered by the build scripts, not a URL.
 *
 * ## Why a bundle is accelerator-only
 *
 * A dispatch bundle's Section 3 is an AOT `prefill_decode` graph. There is no
 * CPU or GPU graph to fall back to, so **every** non-NPU backend fails with
 * `!model_signatures.input_positions.empty(): Input positions not found`. That
 * is a capability mismatch, not a corrupt file, and it is the reason
 * [bytes] is load-bearing: the app uses it to recognise a staged file it has
 * never seen before and know not to waste a CPU attempt on it.
 *
 * [sha256] is verified against the file on the device and on the build host, so
 * it is a real integrity check here rather than an LFS etag of something we
 * did not build.
 */
data class AcceleratedArtifact(
    val id: String,
    val tier: RoutingTier,
    val displayName: String,
    val fileName: String,
    val bytes: Long,
    val sha256: String,
    val socModel: String,
    val description: String,
) {
    val approxMiB: Double get() = bytes / (1024.0 * 1024.0)
}

/**
 * The models this assistant downloads, with URLs and checksums verified against
 * Hugging Face on 2026-10-11 rather than copied from notes.
 *
 * Two facts about the catalog as a whole are load-bearing:
 *
 * 1. **Only [FUNCTION_GEMMA] is actually obtainable.** `litert-community/Gemma3-1B-IT`
 *    is `gated: auto` — it returns HTTP 401 until someone accepts the license terms
 *    on the model page. So [GEMMA_3_1B] can be declared but not downloaded, and the
 *    app must degrade to answering "I can only do that on device with the chat model,
 *    which isn't installed" instead of hanging.
 * 2. **The FunctionGemma URL is a mirror, not the original repo.** The first host
 *    this was sourced from went away between when the checksum was taken and now;
 *    the `sha256` below is the reason the move is survivable — it is the invariant,
 *    the host is not. Prefer a source whose bytes hash to this value over one that
 *    merely has the right filename.
 */
object ModelCatalog {

    val FUNCTION_GEMMA = ModelArtifact(
        id = "functiongemma-270m-mobile-actions",
        tier = RoutingTier.FUNCTION_CALLING,
        displayName = "FunctionGemma 270M",
        downloadUrl = "https://huggingface.co/JackJ1/functiongemma-270m-it-mobile-actions-litertlm" +
            "/resolve/main/mobile-actions_q8_ekv1024.litertlm",
        sha256 = "510c8257d1f9d12b5be630b5d6a593732e10896e9ee0b3f3d20b2eebff8e1b13",
        approxBytes = 284_426_240L,
        description = "270M function-calling model, INT8, 1024-token KV cache. " +
            "Tier 1 of the cascade; 85% on Mobile Actions after the mobile-actions fine-tune.",
    )

    /**
     * Tier 2 chat. **Not a usable download today**, which is why [sha256] is
     * empty despite being known.
     *
     * Two different Gemma 3 1B artifacts exist and this entry describes the one
     * that does not exist on the device. What is actually staged is
     * `Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm` — the 874,631,968 B
     * **Tensor-NPU AOT** bundle from `litert-community/Gemma3-1B-IT-Tensor-NPU`
     * (sha256 `43f1b935cc24fb2e636f3ef910ad02ee838cebe2393900da3d2a629ffd091c3e`,
     * verified against the staged file). That build has **no CPU or GPU graph at
     * all** — every non-NPU backend fails with `Input positions not found`, which
     * is expected of an AOT DGC, not a defect.
     *
     * Its **NPU path does run**: `NPU accelerator registered` → `Found async
     * dispatch capabilities` (×2 subgraphs) → prefill → decode → `DestroyAccelerator`,
     * measured at ~550 tok/s prefill / ~10 tok/s decode. An earlier version of this
     * comment claimed the NPU stopped at `Failed to get SB invocation context`. That
     * was caused by our own one-byte patch to `edgetpu_use_tpu_tachyon`, which forced
     * the modern SouthBound path into the app-allowlisted `getEdgeTpuFd`; shipping
     * the vendor dispatch lib unpatched uses the legacy Tachyon path and works. The
     * speed split is why this is still not a useful chat tier — ~10 tok/s decode
     * against the CPU's 40.8. See plan §19.6 and §21.
     *
     * Filling in the hash would make this entry look like a verified download
     * for a file it is not describing, so it stays empty ("unverified").
     */
    val GEMMA_3_1B = ModelArtifact(
        id = "gemma-3-1b-it",
        tier = RoutingTier.CHAT_MODEL,
        displayName = "Gemma 3 1B",
        downloadUrl = "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/" +
            "Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm",
        // Gated: HF returns 401 without accepted terms, so no checksum is knowable
        // until the model is accessible. Empty means "unverified".
        sha256 = "",
        approxBytes = 600L * 1024 * 1024,
        description = "1B chat model. Tier 2 of the cascade. Gated on Hugging Face — " +
            "accept the licence on the model page before this can be downloaded.",
    )

    /**
     * Tier 1 on the Tensor G3, built from `fgweights_qat_hr` (the Hadamard-rotated
     * QAT weights, the ones that score 6/6 exact on the host quality gate).
     *
     * Pipeline, all measured on the build host: export float with
     * `split_cache=True, externalize_embedder=True, prefill_lengths=[128],
     * cache_length=1024` → `recipe.dynamic_wi4c_hr_afp32()` → rank-2 FC surgery
     * → `aot_compile(soc_model="Tensor_G3")` → swap into a harvested `model.toml`.
     *
     * Measured on the accelerator on 2026-10-14: **prefill 1639–1669 tok/s,
     * decode 18.0–18.6 tok/s, TTFT 0.13 s**, init ~5 s, and a Tier 1 turn
     * (`turn wifi on`) produced and executed a correct `network.wifi` call.
     *
     * `prefill_lengths=[128]` is not a shortcut: the Tensor_G3 compiler **segfaults
     * its worker** on any model with more than the two subgraphs `prefill_128` +
     * `decode`, with an empty `INTERNAL` error and 21 GiB free. Google's own
     * Gemma 3 G3 bundle ships exactly two for the same reason.
     */
    /**
     * Tier 1's accelerator build.
     *
     * The embedding table is 167.8 M params against a 100.3 M param body and it is
     * 46% of the bundle, so it dominates size. It is **INT4 with a Hadamard rotation**
     * here, not INT8, and that is measured rather than assumed:
     *
     * - INT8 embedder (what `export_hf` emits by default and what we shipped first):
     *   376,484,712 B.
     * - **INT4-HR embedder: 292,664,168 B (−22.3%)** — both Tier-1-exclusive gates pass
     *   on device (`network.wifi {enabled=Bool(true)}` and
     *   `time.reminder.add {text=Text(water the plants at 6pm)}`, the latter proving a
     *   free-text argument survives). The resulting embedder is byte-identical to the
     *   one in the host quality-gate reference bundle, so it is gate-validated too.
     * - **INT2-HR embedder: 250,721,128 B — REJECTED, do not ship.** It keeps the right
     *   tool and right value but mangles the structural tokens: the raw output was
     *   `call:network.wifi{network.bluetooth{arrival:turn on or off.,parameters:enabled…`,
     *   i.e. `{` `:` `}` decode as words. Rare punctuation tokens degrade before common
     *   semantic ones, which is why it still sounds right. INT4 is the floor for
     *   byte-exact tool-call markup.
     *
     * `blockwise` scales (b32/b64) were also measured and rejected: 94,377,472 B /
     * 89,134,592 B versus 90,251,856 B for plain per-channel INT4-HR, i.e. *worse* for
     * a 262,144-row table at this width.
     */
    val FUNCTION_GEMMA_NPU = AcceleratedArtifact(
        id = "functiongemma-270m-qat-hr-emb-i4-tensor-g3",
        tier = RoutingTier.FUNCTION_CALLING,
        displayName = "FunctionGemma 270M — Tensor G3 (INT4 embedder)",
        fileName = "functiongemma_qat_hr_emb_i4_Tensor_G3.litertlm",
        bytes = 292_664_168L,
        sha256 = "6661835ecf32d317c36277455fa08d7394525db642c73a8dabbdd6b90d5f8fc7",
        socModel = "Tensor_G3",
        description = "270M function-calling model, INT4 per-channel with a Hadamard " +
            "rotation, AOT-compiled for the Tensor G3. Has no CPU or GPU graph. " +
            "Tier 1's default when this file is staged.",
    )

    /**
     * Tier 2 on the Tensor G3 — Google's own shipping build,
     * `litert-community/Gemma3-1B-IT-Tensor-NPU`.
     *
     * This is the file [GEMMA_3_1B] describes but is not: [GEMMA_3_1B] points at
     * a CPU-oriented 600 MiB artifact that is gated on Hugging Face, while this is
     * the 874,631,968 B dispatch bundle that is actually staged, whose sha256 was
     * verified against the file on both host and device.
     *
     * Its split is the same shape as the Tier 1 NPU bundle's — it wins prefill by a
     * wide margin and loses decode — so [LlmEngines] treats accelerator-only
     * bundles the same way for both tiers.
     */
    val GEMMA_3_1B_NPU = AcceleratedArtifact(
        id = "gemma-3-1b-it-tensor-npu",
        tier = RoutingTier.CHAT_MODEL,
        displayName = "Gemma 3 1B — Tensor G3",
        fileName = "Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm",
        bytes = 874_631_968L,
        sha256 = "43f1b935cc24fb2e636f3ef910ad02ee838cebe2393900da3d2a629ffd091c3e",
        socModel = "Tensor_G3",
        description = "1B chat model, INT4 with a Hadamard rotation, AOT-compiled for " +
            "the Tensor G3, ekv4096. Google's shipping build. Has no CPU or GPU graph. " +
            "Tier 2's default when this file is staged.",
    )

    val accelerated: List<AcceleratedArtifact> = listOf(FUNCTION_GEMMA_NPU, GEMMA_3_1B_NPU)

    fun acceleratedForTier(tier: RoutingTier): AcceleratedArtifact? =
        accelerated.firstOrNull { it.tier == tier }

    val all: List<ModelArtifact> = listOf(FUNCTION_GEMMA, GEMMA_3_1B)

    fun byId(id: String): ModelArtifact? = all.firstOrNull { it.id == id }

    fun forTier(tier: RoutingTier): ModelArtifact? = all.firstOrNull { it.tier == tier }

    /** Sum of the artefacts the user can actually get today. */
    val downloadableApproxBytes: Long get() = listOf(FUNCTION_GEMMA).sumOf { it.approxBytes }

    val totalApproxBytes: Long get() = all.sumOf { it.approxBytes }
}
