package com.assistant

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Regression tests for the silent-smallest-model bug.
 *
 * The original code ended its fallback chain in
 * `listFiles()?.filter { .litertlm }?.minByOrNull { it.length() }`. With a 284 MB
 * CPU bundle and a 376 MB Tensor-G3 bundle staged together, "Benchmark model on
 * device" therefore measured the CPU bundle, reported a clean pass, and never
 * touched the NPU. Every assertion here is mutation-verified: reverting to
 * `minByOrNull { it.length() }` fails [picksLargestWhenTheNameIsAbsent] and
 * [namesWhatItSkipped].
 */
class ModelResolverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sandbox(vararg entries: Pair<String, Int>): File {
        val dir = tmp.newFolder("models")
        for ((name, bytes) in entries) File(dir, name).writeBytes(ByteArray(bytes))
        return dir
    }

    @Test
    fun `exact requested name wins even when it is the smaller bundle`() {
        val dir = sandbox(
            "wanted.litertlm" to 10,
            "bigger.litertlm" to 999,
        )

        val r = ModelResolver.resolve(dir, "wanted.litertlm", "default.litertlm")

        assertThat(r!!.file.name).isEqualTo("wanted.litertlm")
        // An exact hit is not a judgement call, so nothing needs reporting.
        assertThat(r.skipped).isEmpty()
        assertThat(r.ambiguityNote()).isEmpty()
    }

    @Test
    fun `catalog default is used when the requested name is absent`() {
        val dir = sandbox("default.litertlm" to 10, "other.litertlm" to 999)

        val r = ModelResolver.resolve(dir, "absent.litertlm", "default.litertlm")

        assertThat(r!!.file.name).isEqualTo("default.litertlm")
        assertThat(r.skipped).isEmpty()
    }

    @Test
    fun `picksLargestWhenTheNameIsAbsent`() {
        val dir = sandbox(
            "mobile-actions_q8_ekv1024.litertlm" to 284_426_240,
            "functiongemma_qat_hr_Tensor_G3.litertlm" to 376_484_712,
        )

        val r = ModelResolver.resolve(dir, "functiongemma-mobile-actions.litertlm", "functiongemma-mobile-actions.litertlm")

        // The bug: this returned the 284 MB CPU bundle.
        assertThat(r!!.file.name).isEqualTo("functiongemma_qat_hr_Tensor_G3.litertlm")
    }

    @Test
    fun `namesWhatItSkipped`() {
        val dir = sandbox(
            "mobile-actions_q8_ekv1024.litertlm" to 284_426_240,
            "functiongemma_qat_hr_Tensor_G3.litertlm" to 376_484_712,
            "spare.litertlm" to 5,
        )

        val note = ModelResolver.resolve(dir, "absent.litertlm", "also-absent.litertlm")!!.ambiguityNote()

        // A guess must be visible, or the same class of bug returns.
        assertThat(note).contains("mobile-actions_q8_ekv1024.litertlm")
        assertThat(note).contains("spare.litertlm")
        assertThat(note).doesNotContain("functiongemma_qat_hr_Tensor_G3.litertlm")
    }

    @Test
    fun `single staged bundle is unambiguous`() {
        val dir = sandbox("only.litertlm" to 10)

        val r = ModelResolver.resolve(dir, "absent.litertlm", "also-absent.litertlm")

        assertThat(r!!.file.name).isEqualTo("only.litertlm")
        assertThat(r.ambiguityNote()).isEmpty()
    }

    @Test
    fun `non-litertlm files are never candidates`() {
        val dir = sandbox("model.tflite" to 999_999, "notes.txt" to 10)

        assertThat(ModelResolver.resolve(dir, "absent.litertlm", "also-absent.litertlm")).isNull()
    }

    @Test
    fun `a directory named like a bundle is not a candidate`() {
        val dir = tmp.newFolder("models2")
        File(dir, "decoy.litertlm").mkdirs()

        assertThat(ModelResolver.resolve(dir, "absent.litertlm", "also-absent.litertlm")).isNull()
    }

    @Test
    fun `missing sandbox yields null so the caller can stage from Downloads`() {
        assertThat(ModelResolver.resolve(File(tmp.root, "nope"), "absent.litertlm", "also-absent.litertlm"))
            .isNull()
    }
}