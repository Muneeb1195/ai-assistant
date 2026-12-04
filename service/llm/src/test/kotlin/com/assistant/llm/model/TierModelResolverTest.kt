package com.assistant.llm.model

import com.assistant.model.RoutingTier
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * The NPU-default selection rule, and the `acceleratorOnly` flag that stops the
 * engine factory wasting a doomed CPU attempt.
 *
 * The regression this exists to prevent: selection used to be a single global
 * "match the catalogued byte length, else take the smallest file", so with the
 * 284 MB int8 CPU bundle and the 376 MB accelerator bundle staged together, a
 * 284 MB file won and Tier 1 ran on the CPU while looking perfectly healthy.
 */
class TierModelResolverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val accel1b = ModelCatalog.FUNCTION_GEMMA_NPU
    private val chat1b = ModelCatalog.GEMMA_3_1B_NPU

    // These bundles are 284 MB / 376 MB / 874 MB. Materialising them costs gigabytes
    // of heap and disk for a test that only cares about `File.length()`, so each
    // one is created sparse: setLength() is instant and costs no memory.
    private fun sandbox(vararg entries: Pair<String, Long>): File {
        val dir = tmp.newFolder("models")
        for ((name, bytes) in entries) {
            RandomAccessFile(File(dir, name), "rw").use { it.setLength(bytes) }
        }
        return dir
    }

    // ---- the default the user asked for -------------------------------------

    @Test
    fun `tier 1 prefers the accelerator bundle over the cpu build`() {
        val dir = sandbox(
            "mobile-actions_q8_ekv1024.litertlm" to 284_426_240L, // catalogued CPU artifact
            accel1b.fileName to accel1b.bytes,
        )

        val c = TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)!!

        assertThat(c.file.name).isEqualTo(accel1b.fileName)
        assertThat(c.acceleratorOnly).isTrue()
    }

    @Test
    fun `tier 2 prefers the gemma 3 accelerator bundle`() {
        val dir = sandbox(chat1b.fileName to chat1b.bytes)

        val c = TierModelResolver.resolve(dir, RoutingTier.CHAT_MODEL)!!

        assertThat(c.file.name).isEqualTo(chat1b.fileName)
        assertThat(c.acceleratorOnly).isTrue()
    }

    @Test
    fun `both tiers are satisfied from one sandbox holding three bundles`() {
        val dir = sandbox(
            "mobile-actions_q8_ekv1024.litertlm" to 284_426_240L,
            accel1b.fileName to accel1b.bytes,
            chat1b.fileName to chat1b.bytes,
        )

        val t1 = TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)!!
        val t2 = TierModelResolver.resolve(dir, RoutingTier.CHAT_MODEL)!!

        // They are different models for different tiers, not variants of one model.
        assertThat(t1.file.name).isEqualTo(accel1b.fileName)
        assertThat(t2.file.name).isEqualTo(chat1b.fileName)
    }

    // ---- identity is by name OR exact bytes ---------------------------------

    @Test
    fun `accelerator bundle is recognised by byte length under any filename`() {
        val dir = sandbox("renamed-by-a-push.litertlm" to accel1b.bytes)

        val c = TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)!!

        assertThat(c.file.name).isEqualTo("renamed-by-a-push.litertlm")
        assertThat(c.acceleratorOnly).isTrue()
    }

    // ---- degradation ---------------------------------------------------------

    @Test
    fun `tier 1 falls back to the cpu build when no accelerator bundle is staged`() {
        val dir = sandbox("mobile-actions_q8_ekv1024.litertlm" to 284_426_240L)

        val c = TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)!!

        assertThat(c.file.name).isEqualTo("mobile-actions_q8_ekv1024.litertlm")
        assertThat(c.acceleratorOnly).isFalse()
    }

    @Test
    fun `tier 1 falls back to the cpu build even when only gemma 3 is staged`() {
        // Gemma 3 is 874 MB. The old global rule took the *smallest* file, and a
        // size rule could take this one; neither is right for Tier 1.
        val dir = sandbox(chat1b.fileName to chat1b.bytes)

        val c = TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)!!

        assertThat(c.acceleratorOnly).isFalse()
        assertThat(c.file.name).isEqualTo(chat1b.fileName)
    }

    @Test
    fun `an unrecognised bundle is still found rather than reported missing`() {
        val dir = sandbox("something-else.litertlm" to 42L)

        val c = TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)!!

        assertThat(c.file.name).isEqualTo("something-else.litertlm")
        assertThat(c.acceleratorOnly).isFalse()
    }

    // ---- the choice is visible, not silent ----------------------------------

    @Test
    fun `names what it did not use`() {
        val dir = sandbox(
            "mobile-actions_q8_ekv1024.litertlm" to 284_426_240L,
            accel1b.fileName to accel1b.bytes,
        )

        val note = TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)!!.note()

        assertThat(note).contains("mobile-actions_q8_ekv1024.litertlm")
        assertThat(note).doesNotContain(accel1b.fileName)
    }

    @Test
    fun `a single staged bundle needs no note`() {
        val dir = sandbox(accel1b.fileName to accel1b.bytes)

        assertThat(TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)!!.note()).isEmpty()
    }

    // ---- empty / hostile inputs ---------------------------------------------

    @Test
    fun `missing or empty sandbox yields null so the tier degrades to zero`() {
        assertThat(TierModelResolver.resolve(File(tmp.root, "nope"), RoutingTier.FUNCTION_CALLING)).isNull()
        assertThat(TierModelResolver.resolve(tmp.newFolder("empty"), RoutingTier.FUNCTION_CALLING)).isNull()
    }

    @Test
    fun `non-litertlm files and directories are never candidates`() {
        val dir = tmp.newFolder("mixed")
        File(dir, "model.tflite").writeBytes(ByteArray(999))
        File(dir, "decoy.litertlm").mkdirs()

        assertThat(TierModelResolver.resolve(dir, RoutingTier.FUNCTION_CALLING)).isNull()
    }

    // ---- the catalog itself must agree with the device ----------------------

    @Test
    fun `catalog sizes are distinct so neither tier can claim the other's file`() {
        assertThat(accel1b.bytes).isNotEqualTo(chat1b.bytes)
        assertThat(accel1b.bytes).isNotEqualTo(ModelCatalog.FUNCTION_GEMMA.approxBytes)
        assertThat(accel1b.fileName).isNotEqualTo(ModelCatalog.FUNCTION_GEMMA.fileName)
    }
}