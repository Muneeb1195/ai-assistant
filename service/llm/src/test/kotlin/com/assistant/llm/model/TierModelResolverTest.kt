package com.assistant.llm.model

import com.assistant.model.RoutingTier
import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.RandomAccessFile
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TierModelResolverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sandbox(vararg entries: Pair<String, Long>): File {
        val dir = tmp.newFolder("models")
        for ((name, bytes) in entries) {
            RandomAccessFile(File(dir, name), "rw").use { it.setLength(bytes) }
        }
        return dir
    }

    @Test
    fun `prefers explicit user-selected model path when it exists`() {
        val dir = sandbox(
            "big.litertlm" to 10_000L,
            "my-custom.litertlm" to 5_000L,
        )
        val explicit = File(dir, "my-custom.litertlm")

        val c = TierModelResolver.resolve(dir, RoutingTier.CHAT_MODEL, preferredPath = explicit.absolutePath)!!

        assertThat(c.file.name).isEqualTo("my-custom.litertlm")
        assertThat(c.skipped.map { it.name }).containsExactly("big.litertlm")
    }

    @Test
    fun `falls back to largest staged model when preferred path is missing`() {
        val dir = sandbox(
            "small.litertlm" to 1_000L,
            "larger.litertlm" to 9_000L,
        )

        val c = TierModelResolver.resolve(dir, RoutingTier.CHAT_MODEL, preferredPath = "/nope/missing.litertlm")!!

        assertThat(c.file.name).isEqualTo("larger.litertlm")
        assertThat(c.note()).contains("small.litertlm")
    }

    @Test
    fun `accepts task files alongside litertlm bundles`() {
        val dir = sandbox("gemma.task" to 4_096L)

        val c = TierModelResolver.resolve(dir)!!

        assertThat(c.file.name).isEqualTo("gemma.task")
        assertThat(c.note()).isEmpty()
    }

    @Test
    fun `missing or empty sandbox yields null`() {
        assertThat(TierModelResolver.resolve(File(tmp.root, "nope"))).isNull()
        assertThat(TierModelResolver.resolve(tmp.newFolder("empty"))).isNull()
    }

    @Test
    fun `non-model files and directories are ignored`() {
        val dir = tmp.newFolder("mixed")
        File(dir, "notes.txt").writeText("hi")
        File(dir, "decoy.litertlm").mkdirs()

        assertThat(TierModelResolver.resolve(dir)).isNull()
    }
}
