package com.assistant.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

data class ContactEntry(
    val displayName: String,
    val phoneNumber: String,
    val isPrimary: Boolean = false,
)

sealed interface ContactLookupResult {
    data class Resolved(val contact: ContactEntry) : ContactLookupResult
    data class Ambiguous(val candidates: List<ContactEntry>) : ContactLookupResult
    data class NotFound(val query: String) : ContactLookupResult
    data object PermissionMissing : ContactLookupResult
}

/**
 * Resolves spoken or typed contact names against Android's address book
 * (`ContactsContract.CommonDataKinds.Phone`) using:
 * 1. Exact normalized full-name match
 * 2. Exact first-name or whole-word match
 * 3. Jaro-Winkler fuzzy match (floor 0.85) for spelling/ASR variants (e.g. Ahmad/Ahmed, Munib/Muneeb)
 */
object ContactResolver {

    fun lookup(context: Context, query: String): ContactLookupResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return ContactLookupResult.PermissionMissing
        }
        val contacts = queryAllPhoneContacts(context)
        return resolveFromList(query, contacts)
    }

    fun queryAllPhoneContacts(context: Context): List<ContactEntry> {
        val byName = LinkedHashMap<String, ContactEntry>()
        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY,
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC, ${ContactsContract.CommonDataKinds.Phone.STARRED} DESC",
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val primIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY)
                if (nameIdx >= 0 && numIdx >= 0) {
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameIdx)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        val number = cursor.getString(numIdx)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        val primary = primIdx >= 0 && cursor.getInt(primIdx) != 0
                        val key = normalise(name)
                        val existing = byName[key]
                        if (existing == null || (primary && !existing.isPrimary)) {
                            byName[key] = ContactEntry(name, normalizePhone(number), primary)
                        }
                    }
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        }
        return byName.values.toList()
    }

    /**
     * Queries distinct contact display names (starred first) for speech-recognition biasing.
     * Returns an empty list if `READ_CONTACTS` is not granted.
     */
    fun listDisplayNames(context: Context, maxCount: Int = 200): List<String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val names = LinkedHashSet<String>()
        try {
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} IS NOT NULL",
                null,
                "${ContactsContract.Contacts.STARRED} DESC, ${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} ASC",
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                if (idx >= 0) {
                    while (cursor.moveToNext() && names.size < maxCount) {
                        cursor.getString(idx)?.trim()?.takeIf { it.isNotEmpty() }?.let(names::add)
                    }
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        }
        return names.toList()
    }

    /** Pure JVM matching logic — unit-testable without Android ContactsProvider. */
    fun resolveFromList(rawQuery: String, contacts: List<ContactEntry>): ContactLookupResult {
        val query = normalise(rawQuery)
        if (query.isEmpty() || contacts.isEmpty()) return ContactLookupResult.NotFound(rawQuery)

        // 1. Exact full-name match
        val exact = contacts.filter { normalise(it.displayName) == query }
        if (exact.size == 1) return ContactLookupResult.Resolved(exact.first())
        if (exact.size > 1) return ContactLookupResult.Ambiguous(exact.take(5))

        // 2. Whole-word / first-name match (e.g. "ali" matches "Ali Khan" & "Ali Raza")
        val queryWords = query.split(' ').filter { it.isNotEmpty() }
        val wordMatches = contacts.filter { entry ->
            val words = normalise(entry.displayName).split(' ').filter { it.isNotEmpty() }
            if (queryWords.size == 1) {
                words.any { it == queryWords[0] }
            } else {
                queryWords.all { qw -> words.any { it == qw } }
            }
        }
        if (wordMatches.size == 1) return ContactLookupResult.Resolved(wordMatches.first())
        if (wordMatches.size > 1) return ContactLookupResult.Ambiguous(wordMatches.take(5))

        // 3. Prefix match on first name (e.g. "mune" -> "Muneeb") when query >= 3 chars
        if (query.length >= 3) {
            val prefixMatches = contacts.filter { entry ->
                val words = normalise(entry.displayName).split(' ').filter { it.isNotEmpty() }
                words.any { it.startsWith(query) }
            }
            if (prefixMatches.size == 1) return ContactLookupResult.Resolved(prefixMatches.first())
            if (prefixMatches.size in 2..5) return ContactLookupResult.Ambiguous(prefixMatches)
        }

        // 4. Jaro-Winkler fuzzy match (>= 0.85) for ASR/spelling variants (Ahmad/Ahmed, Munib/Muneeb)
        if (query.length >= 3) {
            val scored = contacts.mapNotNull { entry ->
                val normName = normalise(entry.displayName)
                val fullScore = jaroWinkler(query, normName)
                val bestWordScore = normName.split(' ')
                    .filter { it.length >= 3 }
                    .maxOfOrNull { jaroWinkler(query, it) } ?: 0.0
                val best = max(fullScore, bestWordScore)
                if (best >= FUZZY_THRESHOLD) entry to best else null
            }.sortedByDescending { it.second }

            if (scored.isNotEmpty()) {
                val topScore = scored.first().second
                val nearTop = scored.filter { topScore - it.second <= 0.03 }.map { it.first }
                return if (nearTop.size == 1) {
                    ContactLookupResult.Resolved(nearTop.first())
                } else {
                    ContactLookupResult.Ambiguous(nearTop.take(5))
                }
            }
        }

        return ContactLookupResult.NotFound(rawQuery)
    }

    fun normalizePhone(raw: String): String {
        val trimmed = raw.trim()
        val hasPlus = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        return if (hasPlus) "+$digits" else digits
    }

    fun whatsappDigits(phone: String): String = phone.filter { it.isDigit() }

    internal fun normalise(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(DIACRITICS, "")
            .lowercase(Locale.ROOT)
            .replace(NON_ALNUM, " ")
            .trim()
            .replace(MULTI_SPACE, " ")

    internal fun jaroWinkler(s1: String, s2: String): Double {
        if (s1 == s2) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0
        val matchDistance = max(s1.length, s2.length) / 2 - 1
        val s1Matches = BooleanArray(s1.length)
        val s2Matches = BooleanArray(s2.length)
        var matches = 0
        for (i in s1.indices) {
            val start = max(0, i - matchDistance)
            val end = min(i + matchDistance + 1, s2.length)
            for (j in start until end) {
                if (s2Matches[j] || s1[i] != s2[j]) continue
                s1Matches[i] = true
                s2Matches[j] = true
                matches++
                break
            }
        }
        if (matches == 0) return 0.0
        var t = 0.0
        var k = 0
        for (i in s1.indices) {
            if (!s1Matches[i]) continue
            while (!s2Matches[k]) k++
            if (s1[i] != s2[k]) t += 1.0
            k++
        }
        val m = matches.toDouble()
        val jaro = (m / s1.length + m / s2.length + (m - t / 2.0) / m) / 3.0
        var prefix = 0
        for (i in 0 until min(4, min(s1.length, s2.length))) {
            if (s1[i] == s2[i]) prefix++ else break
        }
        return jaro + prefix * 0.1 * (1.0 - jaro)
    }

    private const val FUZZY_THRESHOLD = 0.85
    private val DIACRITICS = "\\p{Mn}".toRegex()
    private val NON_ALNUM = "[^a-z0-9]".toRegex()
    private val MULTI_SPACE = "\\s+".toRegex()
}
