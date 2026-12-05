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
        val indexed = ContactIndex.snapshot().ifEmpty { ContactIndex.warmAndRefresh(context) }
        return resolveFromIndexed(query, indexed)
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
    fun resolveFromList(rawQuery: String, contacts: List<ContactEntry>): ContactLookupResult =
        resolveFromIndexed(
            rawQuery,
            contacts.map { IndexedContact(it.displayName, it.phoneNumber, it.isPrimary) },
        )

    /** Resolves against pre-indexed contacts (including nicknames, phonetic names, and ASR word merges). */
    fun resolveFromIndexed(rawQuery: String, contacts: List<IndexedContact>): ContactLookupResult {
        val query = normalise(rawQuery)
        if (query.isEmpty() || contacts.isEmpty()) return ContactLookupResult.NotFound(rawQuery)

        fun toEntry(ic: IndexedContact) = ContactEntry(ic.displayName, ic.phoneNumber, ic.isPrimary)
        fun searchableStrings(ic: IndexedContact): List<String> =
            (listOf(ic.displayName) + ic.aliases).map(::normalise).filter { it.isNotEmpty() }

        // 1. Exact full-name or alias match (including concatenated ASR forms like "zee shan" == "zeeshan")
        val queryNoSpace = query.replace(" ", "")
        val exact = contacts.filter { ic ->
            searchableStrings(ic).any { s ->
                s == query || s.replace(" ", "") == queryNoSpace ||
                    (' ' in query && s.split(' ').any { it == queryNoSpace })
            }
        }
        if (exact.size == 1) return ContactLookupResult.Resolved(toEntry(exact.first()))
        if (exact.size > 1) return ContactLookupResult.Ambiguous(exact.take(5).map(::toEntry))

        // 2. Whole-word / first-name match (e.g. "ali" matches "Ali Khan" & "Ali Raza")
        val queryWords = query.split(' ').filter { it.isNotEmpty() }
        val wordMatches = contacts.filter { ic ->
            val allWords = searchableStrings(ic).flatMap { it.split(' ') }.filter { it.isNotEmpty() }.toSet()
            if (queryWords.size == 1) {
                queryWords[0] in allWords
            } else {
                queryWords.all { qw -> qw in allWords }
            }
        }
        if (wordMatches.size == 1) return ContactLookupResult.Resolved(toEntry(wordMatches.first()))
        if (wordMatches.size > 1) return ContactLookupResult.Ambiguous(wordMatches.take(5).map(::toEntry))

        // 3. Exact South Asian / Urdu / Arabic phonetic-skeleton match
        //    (e.g. Munib/Moneeb -> Muneeb, Osman -> Usman, Kasim -> Qasim, Humza -> Hamza, Aisha -> Ayesha,
        //    also handles ASR split words like "zee shan" -> "zeeshan")
        if (queryNoSpace.length >= 3) {
            val queryKeys = if (queryWords.size > 1) {
                queryWords.map { phoneticKey(it) }.filter { it.length >= 2 }
            } else {
                listOf(phoneticKey(queryNoSpace))
            }
            val joinedPhonetic = phoneticKey(queryNoSpace)
            if (queryKeys.isNotEmpty()) {
                val phoneticMatches = contacts.filter { ic ->
                    val entryWords = searchableStrings(ic).flatMap { it.split(' ') }.filter { it.length >= 3 }
                    val joinedEntryWords = searchableStrings(ic).map { it.replace(" ", "") }
                    val singleOrJoinedMatch = joinedEntryWords.any { jew ->
                        phoneticKey(jew) == joinedPhonetic && kotlin.math.abs(jew.length - queryNoSpace.length) <= 2
                    } || (queryWords.size == 1 && entryWords.any { ew ->
                        phoneticKey(ew) == queryKeys[0] && kotlin.math.abs(ew.length - queryWords[0].length) <= 2
                    })
                    val multiWordMatch = queryWords.size > 1 && queryWords.zip(queryKeys).all { (qw, qk) ->
                        entryWords.any { ew ->
                            phoneticKey(ew) == qk && kotlin.math.abs(ew.length - qw.length) <= 2
                        }
                    }
                    singleOrJoinedMatch || multiWordMatch
                }
                if (phoneticMatches.size == 1) return ContactLookupResult.Resolved(toEntry(phoneticMatches.first()))
                if (phoneticMatches.size > 1) return ContactLookupResult.Ambiguous(phoneticMatches.take(5).map(::toEntry))
            }
        }

        // 4. Prefix match on first name / alias (e.g. "mune" -> "Muneeb") when query >= 3 chars
        if (query.length >= 3) {
            val prefixMatches = contacts.filter { ic ->
                val words = searchableStrings(ic).flatMap { it.split(' ') }.filter { it.isNotEmpty() }
                words.any { it.startsWith(query) }
            }
            if (prefixMatches.size == 1) return ContactLookupResult.Resolved(toEntry(prefixMatches.first()))
            if (prefixMatches.size in 2..5) return ContactLookupResult.Ambiguous(prefixMatches.map(::toEntry))
        }

        // 5. Safe hybrid Jaro-Winkler + phonetic + bigram confirmation (>= 0.76):
        //    NEVER silently auto-resolve a loose fuzzy guess — always ask confirmation chips
        //    ("Did you mean X?") so an ASR misspelling cannot message the wrong person.
        if (queryNoSpace.length >= 3) {
            val queryPhonetic = phoneticKey(queryNoSpace)
            val scored = contacts.mapNotNull { ic ->
                val best = searchableStrings(ic).maxOfOrNull { normName ->
                    val fullScore = max(
                        jaroWinkler(query, normName),
                        jaroWinkler(queryNoSpace, normName.replace(" ", "")),
                    )
                    val wordScore = normName.split(' ')
                        .filter { it.length >= 3 }
                        .maxOfOrNull { word ->
                            val jw = jaroWinkler(queryNoSpace, word)
                            val pJw = jaroWinkler(queryPhonetic, phoneticKey(word)) * 0.94
                            val bg = bigramDice(queryNoSpace, word) * 0.92
                            max(jw, max(pJw, bg))
                        } ?: 0.0
                    max(fullScore, wordScore)
                } ?: 0.0
                if (best >= FUZZY_CONFIRM_THRESHOLD) ic to best else null
            }.sortedByDescending { it.second }

            if (scored.isNotEmpty()) {
                val topScore = scored.first().second
                val candidates = scored
                    .filter { topScore - it.second <= 0.08 }
                    .map { toEntry(it.first) }
                    .take(4)
                return ContactLookupResult.Ambiguous(candidates)
            }
        }

        return ContactLookupResult.NotFound(rawQuery)
    }

    private fun bigramDice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val aBi = (0 until a.length - 1).map { a.substring(it, it + 2) }.toSet()
        val bBi = (0 until b.length - 1).map { b.substring(it, it + 2) }.toSet()
        val overlap = aBi.count { it in bBi }
        return (2.0 * overlap) / (aBi.size + bBi.size)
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

    private const val FUZZY_CONFIRM_THRESHOLD = 0.76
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
