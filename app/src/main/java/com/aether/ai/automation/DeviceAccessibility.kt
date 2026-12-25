package com.aether.ai.automation

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

class DeviceAccessibility : AccessibilityService() {
    companion object {
        @Volatile var current: DeviceAccessibility? = null
            private set
    }

    override fun onServiceConnected() { current = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    private fun nodes(root: AccessibilityNodeInfo = rootInActiveWindow ?: error("No accessible active window.")): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 1200 && result.size < 600) {
            val node = queue.removeFirst()
            if (node.isVisibleToUser) result.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return result
    }

    /**
     * A confirmed message may be sent once, only in the intended WhatsApp chat
     * with the exact confirmed text visible in an editable composer.
     */
    suspend fun sendVerifiedWhatsApp(pkg: String, international: String, uniqueNames: Set<String>, message: String): String {
        require(pkg in setOf("com.whatsapp", "com.whatsapp.w4b"))
        fun currentChat(): List<AccessibilityNodeInfo> {
            val root = rootInActiveWindow ?: return emptyList()
            if (current !== this || root.packageName?.toString() != pkg) return emptyList()
            return nodes(root).filter { it.packageName?.toString() == pkg && !it.isPassword }
        }
        fun id(node: AccessibilityNodeInfo) = node.viewIdResourceName?.substringAfter(":id/").orEmpty()
        fun evidence(tree: List<AccessibilityNodeInfo>) = tree.map {
            WhatsAppUiElement(id(it), it.parent?.let(::id).orEmpty(), it.text?.toString().orEmpty(),
                it.contentDescription?.toString().orEmpty(), it.isEditable, it.isClickable, it.isEnabled)
        }
        fun composer(tree: List<AccessibilityNodeInfo>) = tree.singleOrNull {
            it.isEnabled && it.isEditable && id(it) in setOf("entry", "compose_message", "message_input") &&
                it.text?.toString() == message
        }
        fun messageCount(tree: List<AccessibilityNodeInfo>) = tree.count {
            !it.isEditable && id(it) in setOf("message_text", "message_text_view", "conversation_message") &&
                it.text?.toString() == message
        }
        // A WhatsApp profile name can differ from Android contacts or represent
        // multiple saved numbers. In that case verify the exact number directly
        // from the chat's contact-info card, then return to the same chat.
        var verifiedNames = uniqueNames
        var triedProfile = false
        suspend fun verifyProfile(tree: List<AccessibilityNodeInfo>): String? {
            val header = tree.singleOrNull { id(it) == "conversation_contact_name" } ?: return null
            val label = header.text?.toString()?.takeIf { it.isNotBlank() } ?: return null
            val contact = tree.singleOrNull { id(it) == "conversation_contact" && it.isEnabled && it.isClickable } ?: return null
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!contact.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return null
            var profileOpened = false
            var numberVerified = false
            for (attempt in 0 until 24) {
                val profile = evidence(currentChat())
                if (profile.any { it.id == "top_info_card" }) {
                    profileOpened = true
                    if (verifiedWhatsAppProfileNumber(profile, international)) {
                        numberVerified = true
                        break
                    }
                }
                delay(250)
            }
            if (!profileOpened) return null
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!performGlobalAction(GLOBAL_ACTION_BACK) || !numberVerified) return null
            for (attempt in 0 until 24) {
                val returned = evidence(currentChat())
                if (returned.any { it.id == "conversation_contact_name" && it.text == label } &&
                    returned.any { it.id in setOf("entry", "compose_message", "message_input") && it.editable }) return label
                delay(250)
            }
            return null
        }
        var ready = false
        var normalizedComposer = false
        var sawRecipient = false
        var sawComposer = false
        for (attempt in 0 until 48) {
            val tree = currentChat()
            val snapshot = evidence(tree)
            val recipientVerified = hasWhatsAppRecipient(snapshot, international, verifiedNames)
            sawRecipient = sawRecipient || recipientVerified
            val editable = tree.singleOrNull { it.isEnabled && it.isEditable && id(it) in setOf("entry", "compose_message", "message_input") }
            sawComposer = sawComposer || (recipientVerified && editable != null)
            ready = verifiedWhatsAppSendIndex(snapshot, international, verifiedNames, message) != null
            if (ready) break
            if (!triedProfile && !recipientVerified && editable != null &&
                (editable.text?.toString() == message || whitespaceOnlyComposerDifference(editable.text?.toString().orEmpty(), message))) {
                triedProfile = true
                val verifiedLabel = verifyProfile(tree)
                if (verifiedLabel != null) verifiedNames = verifiedNames + verifiedLabel
                continue
            }
            if (!normalizedComposer && recipientVerified && editable != null &&
                whitespaceOnlyComposerDifference(editable.text?.toString().orEmpty(), message)) {
                // Never replace an unrelated draft. Only restore the exact approved
                // body when WhatsApp added whitespace or repeated that same message.
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                normalizedComposer = true
                editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, message)
                })
            }
            delay(250)
        }
        check(ready) {
            val reason = when {
                !sawRecipient -> "I couldn't verify the recipient in WhatsApp."
                !sawComposer -> "I couldn't locate the message composer in the verified chat."
                else -> "I couldn't verify the exact approved message and Send button in WhatsApp."
            }
            "$reason I've left the chat open; please review it manually. Nothing was sent automatically."
        }
        // Re-read the active tree immediately before the single irreversible click.
        val verified = currentChat()
        val index = verifiedWhatsAppSendIndex(evidence(verified), international, verifiedNames, message)
            ?: error("The conversation changed before sending. Nothing was sent.")
        val button = verified[index]
        val before = messageCount(verified)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "WhatsApp did not accept the Send action. Check the conversation." }
        repeat(20) {
            delay(250)
            val updated = currentChat()
            if (hasWhatsAppRecipient(evidence(updated), international, verifiedNames) && composer(updated) == null && messageCount(updated) > before) {
                return "Sent your WhatsApp message to ${verifiedNames.firstOrNull() ?: international}."
            }
        }
        return "I tapped Send in the verified WhatsApp chat, but couldn't confirm the message appeared. Please check WhatsApp before retrying."
    }

    fun describe(): String = nodes().filter { !it.isPassword && it.isVisibleToUser }
        .take(80).mapIndexed { index, it ->
            val bounds = Rect().also(it::getBoundsInScreen)
            "$index | window=${it.windowId} | ${it.packageName} | ${it.className} | parent=${it.parent?.viewIdResourceName.orEmpty()} | ${it.viewIdResourceName.orEmpty()} | ${it.text?.toString().orEmpty().take(120)} | " +
                "${it.contentDescription?.toString().orEmpty().take(100)} | $bounds | clickable=${it.isClickable} editable=${it.isEditable} scrollable=${it.isScrollable} enabled=${it.isEnabled} selected=${it.isSelected}"
        }.joinToString("\n").ifBlank { "No readable accessible elements." }

    suspend fun interact(operation: String, selector: String, value: String = ""): String {
        val pkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        require(pkg.isNotBlank() && !pkg.contains("permissioncontroller", true) &&
            !pkg.contains("packageinstaller", true) && pkg != "com.android.systemui") {
            "This protected system interface requires manual interaction."
        }
        val candidates = nodes().filter { it.isEnabled && !it.isPassword }
        val matches = when {
            operation == "scroll" && selector.isBlank() -> candidates.filter { it.isScrollable }
            operation == "type" && selector.isBlank() -> candidates.filter { it.isEditable && it.isFocused }
            else -> {
                require(selector.isNotBlank()) { "Specify an accessible element." }
                candidates.filter { it.viewIdResourceName == selector }.ifEmpty {
                    candidates.filter { it.text?.toString()?.equals(selector, true) == true }
                }.ifEmpty {
                    candidates.filter { it.contentDescription?.toString()?.equals(selector, true) == true }
                }.ifEmpty {
                    candidates.filter { it.text?.toString()?.contains(selector, true) == true ||
                        it.contentDescription?.toString()?.contains(selector, true) == true }
                }
            }
        }
        require(matches.size == 1) { if (matches.isEmpty()) "Accessible element unavailable." else "Multiple matching elements. Specify the exact resource ID or label." }
        var node = matches.single()
        val success = when (operation) {
            "click", "long_press" -> {
                while (!(if (operation == "click") node.isClickable else node.isLongClickable)) {
                    node = node.parent ?: error("The element exposes no actionable control.")
                }
                node.performAction(if (operation == "click") AccessibilityNodeInfo.ACTION_CLICK else AccessibilityNodeInfo.ACTION_LONG_CLICK)
            }
            "type" -> {
                require(node.isEditable) { "The selected element is not editable." }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                })
            }
            "scroll" -> node.performAction(if (value == "backward") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            else -> error("Unsupported accessibility operation.")
        }
        check(success) { "Android rejected the accessibility action." }
        delay(350)
        val updated = rootInActiveWindow
        return "Action accepted. " + if (updated == null) "Updated window unavailable." else "Current app: ${updated.packageName}."
    }
}
