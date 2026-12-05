package com.assistant.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class IndexedContact(
    val displayName: String,
    val phoneNumber: String,
    val isPrimary: Boolean = false,
    val aliases: List<String> = emptyList(),
)

/**
 * Pre-built on-device contact index persisted to `filesDir/contact_index.json`
 * and kept hot in memory.
 *
 * Reads phone numbers, display names, nicknames, and phonetic given/family names
 * ahead of time (on startup / permission grant) so voice commands never pay a
 * ContactsProvider query per turn and can match nicknames, phonetic spellings,
 * and ASR word splits/merges in <1 ms.
 */
object ContactIndex {

    @Volatile
    private var cached: List<IndexedContact> = emptyList()

    private val json = Json { ignoreUnknownKeys = true }

    fun snapshot(): List<IndexedContact> = cached

    /**
     * Loads any persisted index from disk into memory immediately (fast startup),
     * then refreshes from `ContactsContract` if `READ_CONTACTS` is granted.
     */
    fun warmAndRefresh(context: Context): List<IndexedContact> {
        if (cached.isEmpty()) {
            loadFromDisk(context)?.let { cached = it }
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return cached
        }
        val fresh = buildFromProvider(context)
        if (fresh.isNotEmpty() || cached.isEmpty()) {
            cached = fresh
            saveToDisk(context, fresh)
        }
        return fresh
    }

    fun clearForTest() {
        cached = emptyList()
    }

    private fun buildFromProvider(context: Context): List<IndexedContact> {
        val phoneEntries = ContactResolver.queryAllPhoneContacts(context)
        if (phoneEntries.isEmpty()) return emptyList()

        val extraAliasesByContactId = HashMap<Long, MutableSet<String>>()
        val contactIdByNameKey = HashMap<String, Long>()

        try {
            // Map display name -> contactId + collect nicknames & phonetic names
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(
                    ContactsContract.Data.CONTACT_ID,
                    ContactsContract.Data.DISPLAY_NAME_PRIMARY,
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.Nickname.NAME,
                    ContactsContract.CommonDataKinds.StructuredName.PHONETIC_GIVEN_NAME,
                    ContactsContract.CommonDataKinds.StructuredName.PHONETIC_FAMILY_NAME,
                ),
                "${ContactsContract.Data.MIMETYPE} IN (?, ?)",
                arrayOf(
                    ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE,
                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                ),
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.Data.CONTACT_ID)
                val nameIdx = cursor.getColumnIndex(ContactsContract.Data.DISPLAY_NAME_PRIMARY)
                val mimeIdx = cursor.getColumnIndex(ContactsContract.Data.MIMETYPE)
                val data1Idx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Nickname.NAME)
                val phonGivenIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.PHONETIC_GIVEN_NAME)
                val phonFamIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.PHONETIC_FAMILY_NAME)

                while (cursor.moveToNext()) {
                    if (idIdx < 0 || nameIdx < 0 || mimeIdx < 0) continue
                    val cid = cursor.getLong(idIdx)
                    val disp = cursor.getString(nameIdx)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    contactIdByNameKey[ContactResolver.normalise(disp)] = cid
                    val bucket = extraAliasesByContactId.getOrPut(cid) { LinkedHashSet() }
                    when (cursor.getString(mimeIdx)) {
                        ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE -> {
                            if (data1Idx >= 0) cursor.getString(data1Idx)?.trim()?.takeIf { it.isNotEmpty() }?.let(bucket::add)
                        }
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE -> {
                            val pg = if (phonGivenIdx >= 0) cursor.getString(phonGivenIdx)?.trim().orEmpty() else ""
                            val pf = if (phonFamIdx >= 0) cursor.getString(phonFamIdx)?.trim().orEmpty() else ""
                            if (pg.isNotEmpty()) bucket.add(pg)
                            if (pf.isNotEmpty()) bucket.add(pf)
                            if (pg.isNotEmpty() && pf.isNotEmpty()) bucket.add("$pg $pf")
                        }
                    }
                }
            }
        } catch (_: SecurityException) {
            // Proceed with phone entries only
        }

        return phoneEntries.map { entry ->
            val cid = contactIdByNameKey[ContactResolver.normalise(entry.displayName)]
            val extras = cid?.let { extraAliasesByContactId[it] }.orEmpty()
            IndexedContact(
                displayName = entry.displayName,
                phoneNumber = entry.phoneNumber,
                isPrimary = entry.isPrimary,
                aliases = extras.toList(),
            )
        }
    }

    private fun indexFile(context: Context): File = File(context.filesDir, "contact_index.json")

    private fun loadFromDisk(context: Context): List<IndexedContact>? = runCatching {
        val f = indexFile(context)
        if (!f.isFile) return null
        json.decodeFromString<List<IndexedContact>>(f.readText())
    }.getOrNull()

    private fun saveToDisk(context: Context, entries: List<IndexedContact>) {
        runCatching {
            indexFile(context).writeText(json.encodeToString(entries))
        }
    }
}
