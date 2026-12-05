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
     * Queries distinct contact display names AND first names (starred first) for
     * speech-recognition biasing so both "Muneeb" and "Muneeb Ur Rehman" are biased.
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
                        val full = cursor.getString(idx)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        val first = full.substringBefore(' ').trim()
                        if (first.length >= 3 && names.size < maxCount) names += first
                        if (names.size < maxCount) names += full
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

        // 3. Exact South Asian / Urdu / Arabic phonetic-skeleton match
        //    (e.g. Munib/Moneeb -> Muneeb, Osman -> Usman, Kasim -> Qasim, Humza -> Hamza, Aisha -> Ayesha)
        if (query.length >= 3) {
            val queryKeys = queryWords.map { phoneticKey(it) }.filter { it.length >= 2 }
            if (queryKeys.isNotEmpty()) {
                val phoneticMatches = contacts.filter { entry ->
                    val entryWords = normalise(entry.displayName).split(' ').filter { it.length >= 3 }
                    if (queryWords.size == 1) {
                        val qk = queryKeys[0]
                        entryWords.any { ew ->
                            phoneticKey(ew) == qk && kotlin.math.abs(ew.length - queryWords[0].length) <= 2
                        }
                    } else {
                        queryWords.zip(queryKeys).all { (qw, qk) ->
                            entryWords.any { ew ->
                                phoneticKey(ew) == qk && kotlin.math.abs(ew.length - qw.length) <= 2
                            }
                        }
                    }
                }
                if (phoneticMatches.size == 1) return ContactLookupResult.Resolved(phoneticMatches.first())
                if (phoneticMatches.size > 1) return ContactLookupResult.Ambiguous(phoneticMatches.take(5))
            }
        }

        // 4. Prefix match on first name (e.g. "mune" -> "Muneeb") when query >= 3 chars
        if (query.length >= 3) {
            val prefixMatches = contacts.filter { entry ->
                val words = normalise(entry.displayName).split(' ').filter { it.isNotEmpty() }
                words.any { it.startsWith(query) }
            }
            if (prefixMatches.size == 1) return ContactLookupResult.Resolved(prefixMatches.first())
            if (prefixMatches.size in 2..5) return ContactLookupResult.Ambiguous(prefixMatches)
        }

        // 5. Safe Jaro-Winkler fuzzy fallback (>= 0.80 on normalized or phonetic key):
        //    NEVER silently auto-resolve a loose fuzzy guess — always ask confirmation chips
        //    ("Did you mean X?") so an ASR misspelling cannot message the wrong person.
        if (query.length >= 3) {
            val queryPhonetic = phoneticKey(query)
            val scored = contacts.mapNotNull { entry ->
                val normName = normalise(entry.displayName)
                val fullScore = jaroWinkler(query, normName)
                val bestWordScore = normName.split(' ')
                    .filter { it.length >= 3 }
                    .maxOfOrNull { word ->
                        max(jaroWinkler(query, word), jaroWinkler(queryPhonetic, phoneticKey(word)) * 0.96)
                    } ?: 0.0
                val best = max(fullScore, bestWordScore)
                if (best >= FUZZY_CONFIRM_THRESHOLD) entry to best else null
            }.sortedByDescending { it.second }

            if (scored.isNotEmpty()) {
                val topScore = scored.first().second
                val candidates = scored
                    .filter { topScore - it.second <= 0.06 }
                    .map { it.first }
                    .take(4)
                return ContactLookupResult.Ambiguous(candidates)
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

    /**
     * Converts a contact phone number into international digits without `+` for
     * `whatsapp://send?phone=...`. Local numbers starting with `0` (e.g. Pakistani
     * `0300-1234567`) are expanded using [defaultCountryIso] (`PK` -> `923001234567`).
     */
    fun whatsappDigits(phone: String, defaultCountryIso: String? = null): String {
        val trimmed = phone.trim()
        var digits = trimmed.filter { it.isDigit() }
        if (digits.isEmpty()) return ""
        if (trimmed.startsWith("+")) return digits
        if (digits.startsWith("00") && digits.length > 6) return digits.drop(2)
        if (digits.startsWith("0") && digits.length in 9..12) {
            val cc = COUNTRY_CALLING_CODES[defaultCountryIso?.uppercase(Locale.ROOT)]
            if (cc != null) {
                return cc + digits.drop(1)
            }
        }
        return digits
    }

    /**
     * South Asian / Urdu / Arabic / English phonetic key for romanized names.
     * Collapses common vowel & consonant spelling variants (ee/i, u/o, q/k, ph/f,
     * kh/k, gh/g, ay/ai, double letters) while keeping distinct consonants apart
     * (so e.g. Munir != Muneeb, Farhan != Furqan).
     */
    internal fun phoneticKey(rawWord: String): String {
        var s = normalise(rawWord).replace(" ", "")
        if (s.length < 3) return s
        s = s
            .replace("ph", "f")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("sh", "s")
            .replace("th", "t")
            .replace("dh", "d")
            .replace("zh", "z")
            .replace("q", "k")
            .replace("v", "w")
            .replace(Regex("c(?=[eiy])"), "s")
            .replace("c", "k")
        if (s.length > 3 && s.endsWith("h") && s[s.length - 2] in "aeiouy") {
            s = s.dropLast(1)
        }
        // Collapse consecutive duplicates ("ee" -> "e", "ss" -> "s", "ll" -> "l")
        val dedup = StringBuilder(s.length)
        for (ch in s) {
            if (dedup.isEmpty() || dedup.last() != ch) dedup.append(ch)
        }
        val first = when (val c = dedup[0]) {
            'o' -> 'u'
            'e', 'y' -> 'i'
            else -> c
        }
        val out = StringBuilder(dedup.length).append(first)
        for (i in 1 until dedup.length) {
            val ch = dedup[i]
            if (ch !in "aeiouy" && out.last() != ch) {
                out.append(ch)
            }
        }
        return out.toString()
    }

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

    private const val FUZZY_CONFIRM_THRESHOLD = 0.80
    private val DIACRITICS = "\\p{Mn}".toRegex()
    private val NON_ALNUM = "[^a-z0-9]".toRegex()
    private val MULTI_SPACE = "\\s+".toRegex()
    private val COUNTRY_CALLING_CODES = mapOf(
        "PK" to "92",
        "IN" to "91",
        "BD" to "880",
        "AE" to "971",
        "SA" to "966",
        "GB" to "44",
        "US" to "1",
        "CA" to "1",
        "AU" to "61",
        "DE" to "49",
        "FR" to "33",
        "TR" to "90",
        "MY" to "60",
    )
}
