package com.assistant.tools

/**
 * The Wi-Fi toggle decision, kept pure (no `android.*`) so it is testable on
 * the JVM with no device.
 *
 * WHY THIS EXISTS
 * ---------------
 * `WifiManager.setWifiEnabled` is a documented no-op for apps targeting API 29
 * or above — it always returns `false` — with exemptions for device owner,
 * profile owner and system apps only. Writing `Settings.Global.WIFI_ON` has
 * had no effect since API 23. So the radio can only be flipped silently when
 * this app is enrolled as device owner (see `AssistantDeviceAdminReceiver`);
 * otherwise the honest move is the settings panel, with the requested state
 * reported rather than claimed.
 *
 * The three outcomes:
 * - **ToggleSilently** — enrolled AND the utterance carried a polarity, so
 *   flip the radio and report the result truthfully.
 * - **OpenPanel** — not enrolled (the common case), or no polarity was
 *   resolved. The panel is the supported route; the reply must say the switch
 *   is the user's to flip, never that it already happened.
 */
sealed interface WifiAction {
    data class ToggleSilently(val enabled: Boolean) : WifiAction
    data object OpenPanel : WifiAction
}

object WifiControl {
    fun resolve(requested: Boolean?, isDeviceOwner: Boolean): WifiAction =
        if (requested != null && isDeviceOwner) WifiAction.ToggleSilently(requested)
        else WifiAction.OpenPanel
}
