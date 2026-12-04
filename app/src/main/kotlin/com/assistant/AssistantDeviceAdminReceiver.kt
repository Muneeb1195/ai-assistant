package com.assistant

import android.app.admin.DeviceAdminReceiver

/**
 * Device-admin component. Exists for one reason: enrolling this app as the
 * **device owner** is the only route Android leaves open for toggling Wi-Fi
 * silently.
 *
 * `WifiManager.setWifiEnabled` is a documented no-op for apps targeting API 29
 * or above — it always returns `false` — with exemptions for device owner,
 * profile owner and system apps only. Writing `Settings.Global.WIFI_ON` via
 * `DevicePolicyManager.setGlobalSetting` has had no effect since API 23 (the
 * DPM source lists it explicitly). So there is no permission, intent or
 * settings write that flips the radio; there is only this enrolment.
 *
 * Enrolment is over USB, once, and it refuses when any account exists on the
 * device — so on a daily-use phone it means remove-account, enrol, re-add:
 *
 *     adb shell dpm set-device-owner com.assistant/.AssistantDeviceAdminReceiver
 *
 * and it reverses with:
 *
 *     adb shell dpm remove-active-admin com.assistant/.AssistantDeviceAdminReceiver
 *
 * This class intentionally implements **no policy callbacks**. The declared
 * policy in `res/xml/device_admin.xml` follows the official
 * `DeviceAdminReceiver` sample verbatim; no lock, wipe or password API is ever
 * called. Until enrolment happens `IntentToolExecutor` keeps opening the Wi-Fi
 * panel, which is the honest fallback.
 */
class AssistantDeviceAdminReceiver : DeviceAdminReceiver()
