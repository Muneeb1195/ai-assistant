package com.assistant.tools

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Tests for [WifiControl.resolve].
 *
 * The property that matters: the radio is flipped **only** when the app is
 * enrolled as device owner AND a polarity was resolved. Every other
 * combination opens the panel — especially the enrolled-but-no-polarity case,
 * because guessing a switch direction would be worse than asking.
 */
class WifiControlTest {

    @Test
    fun `enrolled with a polarity toggles silently`() {
        assertThat(WifiControl.resolve(true, isDeviceOwner = true))
            .isEqualTo(WifiAction.ToggleSilently(true))
        assertThat(WifiControl.resolve(false, isDeviceOwner = true))
            .isEqualTo(WifiAction.ToggleSilently(false))
    }

    @Test
    fun `not enrolled always opens the panel`() {
        assertThat(WifiControl.resolve(true, isDeviceOwner = false))
            .isEqualTo(WifiAction.OpenPanel)
        assertThat(WifiControl.resolve(false, isDeviceOwner = false))
            .isEqualTo(WifiAction.OpenPanel)
    }

    @Test
    fun `no polarity never toggles even when enrolled`() {
        assertThat(WifiControl.resolve(null, isDeviceOwner = true))
            .isEqualTo(WifiAction.OpenPanel)
    }

    @Test
    fun `no polarity and not enrolled opens the panel`() {
        assertThat(WifiControl.resolve(null, isDeviceOwner = false))
            .isEqualTo(WifiAction.OpenPanel)
    }
}
