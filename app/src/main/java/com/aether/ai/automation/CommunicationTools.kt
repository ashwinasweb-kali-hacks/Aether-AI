package com.aether.ai.automation

import android.app.RemoteInput
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telephony.PhoneNumberUtils
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.service.notification.NotificationListenerService

class DeviceNotifications : NotificationListenerService() {
    companion object {
        @Volatile var current: DeviceNotifications? = null
            private set
    }
    override fun onListenerConnected() { current = this }
    override fun onListenerDisconnected() { if (current === this) current = null }
    override fun onDestroy() { if (current === this) current = null; super.onDestroy() }
    fun read(): String = activeNotifications.sortedByDescending { it.postTime }.take(15)
        .joinToString("\n") {
            val extras = it.notification.extras
            "${it.key} · ${it.packageName} · ${extras.getCharSequence(android.app.Notification.EXTRA_TITLE).orEmptyText()} · ${extras.getCharSequence(android.app.Notification.EXTRA_TEXT).orEmptyText()}"
        }.ifBlank { "No accessible notifications." }
    fun reply(key: String, message: String): String {
        val notification = activeNotifications.singleOrNull { it.key == key } ?: error("Notification unavailable.")
        val reply = notification.notification.actions?.firstOrNull { action -> action.remoteInputs?.any { it.allowFreeFormInput } == true }
            ?: error("Notification has no supported reply action.")
        val inputs = reply.remoteInputs.filter { it.allowFreeFormInput }.toTypedArray()
        val intent = Intent()
        RemoteInput.addResultsToIntent(inputs, intent, Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, message) } })
        reply.actionIntent.send(this, 0, intent)
        return "Reply submitted to the notification's app."
    }
    fun latestReplyableKey(): String = activeNotifications.sortedByDescending { it.postTime }
        .firstOrNull { notification -> notification.notification.actions?.any { action ->
            action.remoteInputs?.any { it.allowFreeFormInput } == true
        } == true }?.key ?: error("I couldn't find a notification that accepts replies.")
    private fun CharSequence?.orEmptyText() = this?.toString()?.take(180).orEmpty()
}

class CommunicationTools(private val context: Context, private val directory: ContactDirectory) {
    private fun permission(name: String) {
        check(context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED) { "Grant the required Android permission from Aether's device management settings." }
    }
    private fun launch(intent: Intent) = context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    /** Resolve a human contact reference locally before displaying the confirmation. */
    fun prepare(action: Action): Action = when(action.tool) {
        "sms", "whatsapp", "whatsapp_send" -> {
            if (action.target.isBlank() && action.value.isBlank()) throw AutomationNeedsClarification("Who should receive the message, and what should it say?")
            if (action.target.isBlank()) throw AutomationNeedsClarification("Who should receive the message?")
            if (action.value.isBlank()) throw AutomationNeedsClarification("What should the message to ${action.target} say?")
            val original = action.target.trim()
            val isNumber = original.matches(Regex("[+0-9 ()-]{3,30}"))
            val contact = if (isNumber) null else directory.resolve(original)
            val number = contact?.number ?: PhoneNumberUtils.normalizeNumber(original)
            if (action.tool in setOf("whatsapp", "whatsapp_send")) {
                val international = contact?.international ?: directory.internationalNumber(number)
                if (international == null || !international.matches(Regex("\\+[1-9][0-9]{5,14}"))) throw AutomationNeedsClarification("What is the recipient's international phone number?")
                action.copy(target = international.removePrefix("+"), recipientName = contact?.name.orEmpty())
            } else {
                if (!number.matches(Regex("[+0-9]{3,30}"))) throw AutomationNeedsClarification("What phone number should I use?")
                action.copy(target = number, recipientName = contact?.name.orEmpty())
            }
        }
        "notification_reply" -> {
            if (action.value.isBlank()) throw AutomationNeedsClarification("What would you like me to reply?")
            if (action.target.equals("latest", true)) {
                val service = DeviceNotifications.current ?: error("Enable Aether notification access in Settings.")
                action.copy(target = service.latestReplyableKey())
            } else action
        }
        "contact_call" -> {
            if (action.value.isBlank()) throw AutomationNeedsClarification("Who would you like to call?")
            val contact = directory.resolve(action.value)
            action.copy(tool = "call_number", value = contact.number, target = contact.name)
        }
        else -> action
    }
    suspend fun run(action: Action): String {
        val target = action.target
        val value = action.value
        return when(action.tool) {
            "contact_sync" -> {
                val synced = directory.sync()
                "Synced ${synced.count} contacts and ${synced.phoneCount} phone numbers from your Android address book. They are available for named messaging and calls."
            }
            "contacts" -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (value.isBlank()) {
                    val synced = directory.sync()
                    "${synced.count} contacts are synced. Ask me for a specific contact by name."
                } else directory.search(value).take(30).joinToString("\n") { contact ->
                    "${contact.name}: ${contact.phones.joinToString(", ") { it.international ?: it.number }.ifBlank { "No phone number" }}"
                }.ifBlank { "No matching contacts." }
            }
            "contact_call" -> {
                val contact = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { directory.resolve(value) }
                permission(android.Manifest.permission.CALL_PHONE)
                launch(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", contact.number, null)))
                "Requested a call to ${contact.name}."
            }
            "call_number" -> {
                require(value.matches(Regex("[+0-9 ]{1,30}"))) { "Specify a valid phone number." }
                permission(android.Manifest.permission.CALL_PHONE)
                launch(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", value, null)))
                "Requested a call."
            }
            "contact_create" -> {
                require(target.isNotBlank() && value.isNotBlank())
                launch(Intent(Intent.ACTION_INSERT).setType(ContactsContract.Contacts.CONTENT_TYPE)
                    .putExtra(ContactsContract.Intents.Insert.NAME, target)
                    .putExtra(ContactsContract.Intents.Insert.PHONE, value))
                "Opened new contact form."
            }
            "notifications" -> (DeviceNotifications.current ?: error("Enable Aether notification access in Settings.")).read()
            "notification_reply" -> (DeviceNotifications.current ?: error("Enable Aether notification access in Settings.")).reply(target, value)
            "calendar_list" -> {
                permission(android.Manifest.permission.READ_CALENDAR)
                val now = System.currentTimeMillis()
                val until = now + 7L * 86400000
                val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().appendPath(now.toString()).appendPath(until.toString()).build()
                val projection = arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END)
                context.contentResolver.query(uri, projection, null, null, CalendarContract.Instances.BEGIN)?.use {
                    buildList { while (it.moveToNext() && size < 40) add("${java.util.Date(it.getLong(1))} · ${it.getString(0)} · until ${java.util.Date(it.getLong(2))}") }
                }.orEmpty().joinToString("\n").ifBlank { "No events in the next seven days." }
            }
            "calendar_create" -> {
                val times = value.split(",")
                require(times.size == 2)
                val begin = java.time.Instant.parse(times[0]).toEpochMilli()
                val end = java.time.Instant.parse(times[1]).toEpochMilli()
                require(end > begin && target.isNotBlank())
                launch(Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                    .putExtra(CalendarContract.Events.TITLE, target)
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end))
                "Opened calendar event form."
            }
            else -> error("Unsupported communication action.")
        }
    }

    companion object {
        val tools = setOf("contacts", "contact_sync", "contact_call", "call_number", "contact_create", "notifications", "notification_reply", "calendar_list", "calendar_create")
    }
}
