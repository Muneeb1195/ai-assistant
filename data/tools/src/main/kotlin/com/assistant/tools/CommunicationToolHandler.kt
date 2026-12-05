package com.assistant.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.telephony.TelephonyManager
import com.assistant.model.ToolCall
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Handles calls, SMS, WhatsApp (with contact resolution), and Maps navigation/nearby. */
internal class CommunicationToolHandler(
    private val context: Context,
    private val contactLookupProvider: () -> (String) -> ContactLookupResult,
) {
    private val packageManager: PackageManager get() = context.packageManager

    suspend fun dial(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("call.dial", "No recipient was resolved")
        val resolved = lookupRecipientOrOutcome("call.dial", recipient, "call")
        if (resolved is ToolOutcome) return resolved
        val contact = resolved as ContactEntry
        // ACTION_DIAL, never ACTION_CALL: the user confirms in the phone app.
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(contact.phoneNumber)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("call.dial", intent, "Calling ${contact.displayName}")
    }

    suspend fun sms(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("message.sms", "No recipient was resolved")
        val body = call.text("body")
            ?: return ToolOutcome.Failed("message.sms", "No message was resolved")
        val resolved = lookupRecipientOrOutcome("message.sms", recipient, "text")
        if (resolved is ToolOutcome) return resolved
        val contact = resolved as ContactEntry
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(contact.phoneNumber)}")).apply {
            putExtra(EXTRA_SMS_BODY, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("message.sms", intent, "Texting ${contact.displayName}")
    }

    suspend fun whatsapp(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("message.whatsapp", "No recipient was resolved")
        val body = call.text("body")
            ?: return ToolOutcome.Failed("message.whatsapp", "No message was resolved")

        val target = firstInstalled(WHATSAPP, WHATSAPP_BUSINESS)
            ?: return ToolOutcome.Failed("message.whatsapp", "WhatsApp isn't installed")

        val resolved = lookupRecipientOrOutcome("message.whatsapp", recipient, "message on WhatsApp")
        if (resolved is ToolOutcome) return resolved
        val contact = resolved as ContactEntry

        val digits = ContactResolver.whatsappDigits(contact.phoneNumber, deviceCountryIso())
        val query = buildString {
            append("whatsapp://send?")
            if (digits.isNotBlank()) append("phone=${Uri.encode(digits)}&")
            append("text=${Uri.encode(body)}")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(query)).apply {
            setPackage(target)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("message.whatsapp", intent, "Messaging ${contact.displayName} on WhatsApp")
    }

    fun navigate(call: ToolCall): ToolOutcome {
        val destination = call.text("destination")
            ?: return ToolOutcome.Failed("navigation.start", "No destination was resolved")
        val mode = when (call.text("mode")) {
            "walking" -> "w"
            "cycling" -> "b"
            "driving" -> "d"
            "transit" -> "r"
            else -> null
        }
        val uri = "google.navigation:q=${Uri.encode(destination)}" + (mode?.let { "&mode=$it" } ?: "")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("navigation.start", intent, "Directions to $destination")
    }

    fun nearby(call: ToolCall): ToolOutcome {
        val query = call.text("query")?.trim()
            ?: return ToolOutcome.Failed("navigation.nearby", "No place type was given")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(query)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("navigation.nearby", intent, "Searching nearby for $query")
    }

    private suspend fun lookupRecipientOrOutcome(
        toolId: String,
        rawRecipient: String,
        actionVerb: String,
    ): Any {
        if (rawRecipient.isPhoneNumber()) {
            return ContactEntry(displayName = rawRecipient, phoneNumber = ContactResolver.normalizePhone(rawRecipient))
        }
        return when (val res = withContext(Dispatchers.IO) { contactLookupProvider()(rawRecipient) }) {
            is ContactLookupResult.Resolved -> res.contact
            is ContactLookupResult.Ambiguous -> {
                val prompt = if (res.candidates.size == 1) {
                    "Did you mean ${res.candidates.first().displayName}?"
                } else {
                    "Which $rawRecipient did you want to $actionVerb?"
                }
                ToolOutcome.Disambiguate(
                    toolId = toolId,
                    slotName = "recipient",
                    prompt = prompt,
                    options = res.candidates.take(4).map { it.displayName } + "Cancel",
                )
            }
            is ContactLookupResult.NotFound -> ToolOutcome.Failed(
                toolId,
                "I couldn't find $rawRecipient in your contacts",
            )
            ContactLookupResult.PermissionMissing -> ToolOutcome.PermissionRequired(
                toolId = toolId,
                permission = android.Manifest.permission.READ_CONTACTS,
                message = "Allow contacts access so I can find $rawRecipient",
            )
        }
    }

    private fun deviceCountryIso(): String? {
        val tm = context.getSystemService(TelephonyManager::class.java)
        return tm?.networkCountryIso?.takeIf { it.length == 2 }
            ?: tm?.simCountryIso?.takeIf { it.length == 2 }
            ?: Locale.getDefault().country.takeIf { it.length == 2 }
    }

    private fun firstInstalled(vararg packages: String): String? =
        packages.firstOrNull { pkg ->
            runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess
        }

    private companion object {
        const val WHATSAPP = "com.whatsapp"
        const val WHATSAPP_BUSINESS = "com.whatsapp.w4b"
        const val EXTRA_SMS_BODY = "sms_body"
    }
}
