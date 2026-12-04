package com.assistant.voiceinteraction.speech

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * The [RecognitionService] this app should hand speech to.
 *
 * There are three ways to get one and they are *not* equivalent:
 *
 * 1. `SpeechRecognizer.createSpeechRecognizer(context)` — uses whatever
 *    `Settings.Secure.recognition_service` says. On a device where no default is
 *    picked (including a phone where we just took the assistant role and the
 *    system never set a default) this is `null`, and every listen fails with
 *    `ERROR_CANNOT_CHECK_SUPPORT`. That is the bug this exists to fix.
 * 2. `SpeechRecognizer.createSpeechRecognizer(context, component)` — an
 *    explicit target. Always available, because we resolve it ourselves.
 * 3. Our own `AssistantRecognitionService`, which the framework binds as the
 *    assistant's recognizer and which delegates onward with the same logic.
 *
 * So the app talks to (3) when the framework asks it to, and to (2) when it
 * asks itself. Both bottoms out in [bestDeviceRecognizer].
 *
 * The self-exclusion is not defensive tidiness: once we are the system default
 * recognizer, `createSpeechRecognizer(context)` resolves to *us*, and a service
 * that binds itself listening never hears a word.
 */
internal fun Context.bestDeviceRecognizer(): ComponentName? {
    val preferred = Settings.Secure.getString(contentResolver, "recognition_service")
        ?.let { ComponentName.unflattenFromString(it) }
    if (preferred != null && preferred.packageName != packageName) {
        return preferred
    }
    return queryForDeviceRecognizer(packageName, packageManager)
}

/**
 * Every installed [RecognitionService] that isn't [selfPackage], best first.
 *
 * "Best" prefers a platform-signed recognizer, because that one can run on the
 * DSP and is the one that works with the screen off; the tie-break on package
 * name keeps the choice stable across calls rather than depending on the order
 * the package manager happens to return.
 */
internal fun queryForDeviceRecognizer(
    selfPackage: String,
    packageManager: PackageManager,
): ComponentName? {
    val candidates = packageManager.queryIntentServices(
        Intent(RecognitionService.SERVICE_INTERFACE),
        PackageManager.GET_META_DATA,
    )
        .asSequence()
        .map { it.serviceInfo }
        .toList()

    Log.i(
        "RecognizerDelegation",
        "queryIntentServices found ${candidates.size}: " +
            candidates.joinToString { "${it.packageName}/${it.name}" },
    )

    val best = candidates.asSequence()
        .filter { it.packageName != selfPackage }
        .sortedWith(
            compareByDescending<android.content.pm.ServiceInfo> {
                it.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
            }.thenBy { it.packageName },
        )
        .firstOrNull() ?: return null

    Log.i("RecognizerDelegation", "delegating ASR to ${best.packageName}/${best.name}")
    return ComponentName(best.packageName, best.name)
}

/**
 * True when this device has a recognizer we can actually bind to.
 *
 * Prefers our own resolved pick over the platform's availability check, so a
 * device with a perfectly good system recognizer but no selected default still
 * reports as usable.
 */
internal fun Context.hasDeviceRecognizer(): Boolean =
    bestDeviceRecognizer() != null || SpeechRecognizer.isRecognitionAvailable(this)
