package com.assistant.voiceinteraction.ui

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import timber.log.Timber

/**
 * Shared Activity helper for launching delegated tool intents (with Google
 * browser fallback for `ACTION_WEB_SEARCH`) and opening app permission settings.
 */
object AssistantActivityDelegate {

    fun launchDelegated(
        context: Context,
        intent: Intent,
        onFailure: (String) -> Unit,
        onDone: () -> Unit,
    ) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            if (intent.action == Intent.ACTION_WEB_SEARCH) {
                val query = intent.getStringExtra(SearchManager.QUERY)
                if (!query.isNullOrBlank()) {
                    val fallback = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val opened = runCatching { context.startActivity(fallback) }.isSuccess
                    if (opened) {
                        onDone()
                        return
                    }
                }
            }
            Timber.tag(TAG).w(e, "no handler for delegated intent")
            onFailure(handlerLabel(context, intent) ?: "that app")
        } catch (e: SecurityException) {
            Timber.tag(TAG).w(e, "not permitted to start %s", intent.action)
            onFailure(handlerLabel(context, intent) ?: "that app")
        } finally {
            onDone()
        }
    }

    fun openAppSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    fun handlerLabel(context: Context, intent: Intent): String? {
        val pm = context.packageManager
        return pm.queryIntentActivities(intent, 0).firstOrNull()?.loadLabel(pm)?.toString()
    }

    private const val TAG = "AssistantActivityDelegate"
}
