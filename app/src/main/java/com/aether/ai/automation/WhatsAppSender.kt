package com.aether.ai.automation

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun matchesWhatsAppRecipient(label: String, international: String, uniqueNames: Set<String>): Boolean {
    val text = label.trim()
    if (text.isBlank()) return false
    val fullNumber = text.matches(Regex("[+0-9 ().-]{6,30}")) &&
        text.filter(Char::isDigit) == international.filter(Char::isDigit)
    return fullNumber || uniqueNames.any { contactNameKey(it) == contactNameKey(text) }
}

internal data class WhatsAppUiElement(
    val id: String,
    val parentId: String,
    val text: String,
    val description: String,
    val editable: Boolean,
    val clickable: Boolean,
    val enabled: Boolean
)

internal fun hasWhatsAppRecipient(tree: List<WhatsAppUiElement>, international: String, uniqueNames: Set<String>): Boolean =
    tree.any { node ->
        val header = node.id in setOf("conversation_contact_name", "conversation_contact", "conversation_contact_name_text", "toolbar_title") ||
            (node.id == "title" && node.parentId in setOf("toolbar", "action_bar", "conversation_toolbar"))
        header && !node.editable && listOf(node.text, node.description).any { matchesWhatsAppRecipient(it, international, uniqueNames) }
    }

internal fun verifiedWhatsAppSendIndex(tree: List<WhatsAppUiElement>, international: String, names: Set<String>, message: String): Int? {
    if (!hasWhatsAppRecipient(tree, international, names)) return null
    val composer = tree.filter { it.enabled && it.editable && it.id in setOf("entry", "compose_message", "message_input") }
    if (composer.size != 1 || composer.single().text != message) return null
    return tree.indices.singleOrNull { index ->
        val node = tree[index]
        node.enabled && node.clickable && (node.id == "send" || (node.id == "send_button" && node.description.equals("Send", true)))
    }
}

/** The contact-info card exposes the actual international number, including aliases. */
internal fun verifiedWhatsAppProfileNumber(tree: List<WhatsAppUiElement>, international: String): Boolean =
    tree.any { node ->
        node.id == "contact_subtitle" && node.parentId == "top_info_card" && !node.editable &&
            matchesWhatsAppRecipient(node.text, international, emptySet())
    }

/** WhatsApp may add whitespace or append another copy of the same click-to-chat draft. */
internal fun whitespaceOnlyComposerDifference(actual: String, approved: String): Boolean =
    actual != approved && approved.isNotBlank() &&
        Regex("^${Regex.escape(approved.trim())}(?:\\s+${Regex.escape(approved.trim())})*$").matches(actual.trim())

/** Opens an authorized WhatsApp conversation and delegates the actual click to accessibility. */
class WhatsAppSender(private val context: Context, private val contacts: ContactDirectory) {
    fun installedPackage(): String? = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { pkg ->
        try { context.packageManager.getApplicationInfo(pkg, 0).enabled }
        catch (_: PackageManager.NameNotFoundException) { false }
    }

    private fun chatIntent(pkg: String, international: String, message: String): Intent = Intent(Intent.ACTION_VIEW,
        Uri.parse("https://wa.me/${international.removePrefix("+")}?text=${Uri.encode(message)}"))
        .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    suspend fun openDraft(action: Action): String = withContext(Dispatchers.Main) {
        val international = "+${action.target.removePrefix("+")}"
        require(international.matches(Regex("\\+[1-9][0-9]{5,14}"))) { "The recipient needs a valid international phone number." }
        val pkg = installedPackage() ?: error("WhatsApp is not installed on this phone.")
        (DeviceAccessibility.current ?: context).startActivity(chatIntent(pkg, international, action.value))
        "Opened a WhatsApp draft for ${action.recipientName.ifBlank { international }}."
    }

    suspend fun send(action: Action): String {
        val international = "+${action.target.removePrefix("+")}"
        require(international.matches(Regex("\\+[1-9][0-9]{5,14}"))) { "The recipient needs a valid international phone number." }
        require(action.value.isNotBlank()) { "The WhatsApp message is empty." }
        val pkg = installedPackage() ?: error("WhatsApp is not installed on this phone.")
        val names = withContext(Dispatchers.IO) {
            try { contacts.uniqueNamesForNumber(international) } catch (_: SecurityException) { emptySet() }
        }
        return withContext(Dispatchers.Main) {
            val service = DeviceAccessibility.current ?: error("Enable Aether Accessibility in Settings to send WhatsApp messages automatically. The message has not been sent.")
            service.startActivity(chatIntent(pkg, international, action.value))
            service.sendVerifiedWhatsApp(pkg, international, names, action.value)
        }
    }
}
