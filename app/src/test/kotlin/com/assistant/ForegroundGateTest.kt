package com.assistant

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Tests for [ForegroundGate].
 *
 * The load-bearing property is the clamp: one spurious stop must neither
 * release anything nor desync the counter permanently. Each test below is
 * paired with the mutation that must break it (verified, then reverted).
 */
class ForegroundGateTest {

    private var now = 1_000_000L
    private fun gate() = ForegroundGate(clock = { now })

    @Test
    fun `the first start requests the models`() {
        assertThat(gate().onStarted()).isTrue()
    }

    @Test
    fun `a second start requests nothing`() {
        val gate = gate()
        gate.onStarted()
        assertThat(gate.onStarted()).isFalse()
    }

    @Test
    fun `a stop with nothing started changes nothing`() {
        // This is the clamp. Without it the counter goes to -1, after which
        // it can never equal 0 or 1 again and the feature silently dies.
        val gate = gate()
        assertThat(gate.onStopped()).isFalse()
        assertThat(gate.onStopped()).isFalse()
        // …and the gate still works afterwards instead of staying desynced.
        assertThat(gate.onStarted()).isTrue()
    }

    @Test
    fun `reaching zero arms the release instead of firing it`() {
        val gate = gate()
        gate.onStarted()
        assertThat(gate.onStopped()).isTrue()
        // Armed is not released: inside the grace nothing is due.
        assertThat(gate.shouldRelease(now)).isFalse()
    }

    @Test
    fun `the release becomes due only after the full grace`() {
        val gate = gate()
        gate.onStarted()
        gate.onStopped()
        assertThat(gate.shouldRelease(now + ForegroundGate.RELEASE_GRACE_MS - 1)).isFalse()
        assertThat(gate.shouldRelease(now + ForegroundGate.RELEASE_GRACE_MS)).isTrue()
    }

    @Test
    fun `a return inside the grace cancels the release`() {
        val gate = gate()
        gate.onStarted()
        gate.onStopped()
        now += 30_000L
        assertThat(gate.onStarted()).isTrue()
        assertThat(gate.shouldRelease(now + ForegroundGate.RELEASE_GRACE_MS)).isFalse()
    }

    @Test
    fun `a fresh gate never releases`() {
        // No transition ever armed it: zeroSince is null.
        assertThat(gate().shouldRelease(now + 10 * ForegroundGate.RELEASE_GRACE_MS)).isFalse()
    }
}
