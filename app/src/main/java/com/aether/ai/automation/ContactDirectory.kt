package com.aether.ai.automation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class ContactPhone(val number: String, val international: String?, val label: String, val primary: Boolean)
data class LocalContact(val id: Long, val name: String, val phones: List<ContactPhone>)
data class ContactRecipient(val name: String, val number: String, val international: String?)
data class ContactSyncState(val count: Int = 0, val phoneCount: Int = 0, val synced: Boolean = false, val error: String = "")

internal fun contactNameKey(name: String): String =
    Normalizer.normalize(name, Normalizer.Form.NFC)
        .lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()

internal fun matchingContacts(contacts: List<LocalContact>, query: String): List<LocalContact> {
    val key = contactNameKey(query)
    if (key.isBlank()) return emptyList()
    val exact = contacts.filter { contactNameKey(it.name) == key }
    return exact.ifEmpty { contacts.filter { contactNameKey(it.name).contains(key) } }
}

internal fun resolveContact(contacts: List<LocalContact>, query: String): ContactRecipient {
    var matches = matchingContacts(contacts, query)
    var label: String? = null
    var digits: String? = null
    if (matches.isEmpty()) {
        val labeled = Regex("^(.+?)\\s+\\(([^)]+)\\)$").matchEntire(query.trim())
        val ending = Regex("(?i)^(.+?)\\s+ending\\s+([0-9]{4})$").matchEntire(query.trim())
        when {
            labeled != null -> {
                matches = matchingContacts(contacts, labeled.groupValues[1])
                label = contactNameKey(labeled.groupValues[2])
            }
            ending != null -> {
                matches = matchingContacts(contacts, ending.groupValues[1])
                digits = ending.groupValues[2]
            }
        }
    }
    val candidates = matches.flatMap { contact -> contact.phones.map { contact to it } }
        .filter { (_, phone) -> (label == null || contactNameKey(phone.label) == label) && (digits == null || phone.number.endsWith(digits)) }
        .distinctBy { (_, phone) -> phone.international ?: phone.number }
    val selected = if (candidates.size == 1) candidates.single()
        else candidates.filter { (_, phone) -> phone.primary }.singleOrNull()?.takeIf { matches.size == 1 }
    if (selected == null) {
        val options = candidates.take(6).joinToString("; ") { (contact, phone) ->
            "${contact.name} (${phone.label.ifBlank { "number" }}, ending ${phone.number.takeLast(4)})"
        }
        throw AutomationNeedsClarification(if (options.isBlank()) "I couldn't find a phone number for $query. Who should I message or call?"
            else "I found more than one number for $query: $options. Which one or full phone number should I use?")
    }
    return ContactRecipient(selected.first.name, selected.second.number, selected.second.international)
}

/**
 * The Android address book remains authoritative. All contacts are indexed
 * locally in memory and refreshed on provider changes; nothing is uploaded.
 */
class ContactDirectory(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var contacts: List<LocalContact> = emptyList()
    private var observing = false
    private val revision = AtomicLong(1)
    private var loadedRevision = 0L
    val state = MutableStateFlow(ContactSyncState())
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            revision.incrementAndGet()
            refreshInBackground()
        }
    }

    private fun permitted() = context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    @Synchronized private fun load(force: Boolean): List<LocalContact> {
        if (!permitted()) {
            if (observing) context.contentResolver.unregisterContentObserver(observer)
            observing = false
            contacts = emptyList()
            loadedRevision = 0
            state.value = ContactSyncState(error = "Allow contacts access in Aether Settings.")
            error(state.value.error)
        }
        if (!observing) {
            context.contentResolver.registerContentObserver(ContactsContract.AUTHORITY_URI, true, observer)
            observing = true
        }
        val loadingRevision = revision.get()
        if (!force && loadedRevision == loadingRevision) return contacts
        val resolver = context.contentResolver
        val people = linkedMapOf<Long, String>()
        checkNotNull(resolver.query(ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY), null, null, null)).use {
            while (it.moveToNext()) people[it.getLong(0)] = it.getString(1).orEmpty()
        }
        val phones = mutableMapOf<Long, MutableList<ContactPhone>>()
        val telephony = context.getSystemService(TelephonyManager::class.java)
        val region = runCatching { telephony.networkCountryIso.ifBlank { telephony.simCountryIso } }.getOrDefault("").uppercase(Locale.ROOT)
        val phoneProjection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
            ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY
        )
        checkNotNull(resolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, phoneProjection, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                people.putIfAbsent(id, cursor.getString(1).orEmpty())
                val raw = cursor.getString(2).orEmpty()
                val number = PhoneNumberUtils.normalizeNumber(raw)
                if (number.isBlank()) continue
                val international = cursor.getString(3)?.takeIf { it.matches(Regex("\\+[1-9][0-9]{5,14}")) }
                    ?: number.takeIf { it.matches(Regex("\\+[1-9][0-9]{5,14}")) }
                    ?: region.takeIf { it.length == 2 }?.let { PhoneNumberUtils.formatNumberToE164(raw, it) }
                val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(context.resources, cursor.getInt(4), cursor.getString(5)).toString()
                phones.getOrPut(id) { mutableListOf() }.add(ContactPhone(number, international, label, cursor.getInt(6) != 0))
            }
        }
        contacts = people.map { (id, name) -> LocalContact(id, name, phones[id].orEmpty().distinct()) }
        loadedRevision = loadingRevision
        state.value = ContactSyncState(contacts.size, contacts.sumOf { it.phones.size }, synced = true)
        return contacts
    }

    fun refreshInBackground() {
        scope.launch {
            try { load(false) } catch (e: Exception) { state.value = ContactSyncState(error = e.message ?: "Contact sync failed.") }
        }
    }

    suspend fun sync(): ContactSyncState = withContext(Dispatchers.IO) {
        load(true)
        state.value
    }

    fun search(query: String): List<LocalContact> = matchingContacts(load(false), query)
    fun resolve(query: String): ContactRecipient = resolveContact(load(false), query)

    fun internationalNumber(raw: String): String? {
        val normalized = PhoneNumberUtils.normalizeNumber(raw)
        if (normalized.matches(Regex("\\+[1-9][0-9]{5,14}"))) return normalized
        val telephony = context.getSystemService(TelephonyManager::class.java)
        val region = runCatching { telephony.networkCountryIso.ifBlank { telephony.simCountryIso } }.getOrDefault("").uppercase(Locale.ROOT)
        return region.takeIf { it.length == 2 }?.let { PhoneNumberUtils.formatNumberToE164(raw, it) }
    }

    /** A display name is proof of identity only when it maps to one phone number. */
    fun uniqueNamesForNumber(international: String): Set<String> {
        if (!permitted()) return emptySet()
        val all = load(false)
        val matching = all.filter { contact -> contact.phones.any { it.international == international } }
        return matching.mapNotNull { contact ->
            val sameName = all.filter { contactNameKey(it.name) == contactNameKey(contact.name) }
            val numbers = sameName.flatMap { it.phones }.map { it.international ?: it.number }.distinct()
            contact.name.takeIf { it.isNotBlank() && numbers == listOf(international) }
        }.toSet()
    }
}
