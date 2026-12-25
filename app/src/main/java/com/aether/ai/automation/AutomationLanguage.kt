package com.aether.ai.automation

import com.aether.ai.data.ConversationRepository
import com.aether.ai.data.Message

/** User approval is interpreted independently of model-generated tool plans. */
enum class AutomationApproval { NONE, CONFIRM, CANCEL }
enum class AutomationRouteKind { DIRECT, MODEL, CONFIRM, CANCEL }
data class AutomationRoute(val kind: AutomationRouteKind, val actions: List<Action>? = null)

fun routeAutomationRequest(text: String, previousDevice: String, previousControl: String, followingConfirmation: Boolean): AutomationRoute {
    return when (automationApproval(text, followingConfirmation)) {
        AutomationApproval.CONFIRM -> AutomationRoute(AutomationRouteKind.CONFIRM)
        AutomationApproval.CANCEL -> AutomationRoute(AutomationRouteKind.CANCEL)
        AutomationApproval.NONE -> {
            val direct = direct(text, previousDevice, previousControl)
            if (direct != null) AutomationRoute(AutomationRouteKind.DIRECT, direct)
            else AutomationRoute(AutomationRouteKind.MODEL)
        }
    }
}

fun automationApproval(text: String, followingConfirmation: Boolean): AutomationApproval {
    val normalized = text.trim().lowercase().replace('’', '\'').replace(Regex("[.,!?]+"), " ")
        .replace(Regex("\\s+"), " ").trim()
    if (normalized in setOf("confirm automation", "confirm the automation")) return AutomationApproval.CONFIRM
    if (normalized in setOf("cancel automation", "stop automation", "cancel the automation", "stop the automation")) return AutomationApproval.CANCEL
    if (!followingConfirmation) return AutomationApproval.NONE
    val yes = Regex("^(?:(?:yes|yeah|yep|sure|okay|ok|alright|all right|of course|please) )*(?:go ahead|proceed|do it|please do|go for it|that's fine|that is fine|sounds good|confirm|yes|yeah|yep|sure|okay|ok|alright|all right)(?: please| thanks)?$")
    val no = Regex("^(?:no(?: thanks| please)?|not now|never mind|nevermind|cancel(?: it| that| please)?|stop(?: it| that| please)?|don't(?: do it| proceed)?|do not(?: do it| proceed)?)$")
    return when {
        yes.matches(normalized) -> AutomationApproval.CONFIRM
        no.matches(normalized) -> AutomationApproval.CANCEL
        else -> AutomationApproval.NONE
    }
}

enum class AutomationReplyKind { RESULT, CLARIFICATION, CONFIRMATION }
data class AutomationReply(val text: String, val kind: AutomationReplyKind = AutomationReplyKind.RESULT)
class AutomationNeedsClarification(message: String) : IllegalArgumentException(message)

fun AutomationReply.stats(): String = when (kind) {
    AutomationReplyKind.RESULT -> ConversationRepository.AUTOMATION_STATS
    AutomationReplyKind.CLARIFICATION -> ConversationRepository.AUTOMATION_CLARIFICATION_STATS
    AutomationReplyKind.CONFIRMATION -> ConversationRepository.AUTOMATION_CONFIRMATION_STATS
}

fun followingAutomationConfirmation(messages: List<Message>): Boolean {
    val last = messages.lastOrNull() ?: return false
    if (last.role != "assistant") return false
    return last.stats == ConversationRepository.AUTOMATION_CONFIRMATION_STATS ||
        (last.stats == ConversationRepository.AUTOMATION_STATS && last.content.startsWith("Confirmation required for"))
}

/** Clarification exchanges are needed by the router; private tool results are not. */
fun automationHistory(messages: List<Message>, redact: (String) -> String): List<Pair<String, String>> =
    messages.asSequence()
        .filter { it.role == "user" || it.role == "assistant" }
        .filter { !ConversationRepository.isAutomation(it.stats) || it.stats == ConversationRepository.AUTOMATION_CLARIFICATION_STATS }
        .toList().takeLast(8).map { it.role to redact(it.content.replace("<__media__>", "").take(650)) }

enum class PlannerResponseKind { CHAT, CLARIFICATION, ACTIONS, INVALID }
data class PlannerResponse(val kind: PlannerResponseKind, val content: String = "")

/** Keep tool syntax out of the conversational response, even for reasoning models. */
fun interpretPlannerResponse(raw: String): PlannerResponse {
    val clean = com.aether.ai.chat.visibleReply(raw, complete = true).trim()
        .replaceFirst(Regex("(?i)^```(?:json)?\\s*"), "").removeSuffix("```").trim()
    if (clean.equals("NONE", true) || clean.equals("NONE.", true)) return PlannerResponse(PlannerResponseKind.CHAT)
    if (clean.startsWith("ASK:", true)) {
        val question = clean.substringAfter(':').trim()
        return if (question.isNotBlank() && question.length <= 500) PlannerResponse(PlannerResponseKind.CLARIFICATION, question)
        else PlannerResponse(PlannerResponseKind.INVALID)
    }
    if (clean.startsWith("[") && clean.endsWith("]") || clean.startsWith("{") && clean.endsWith("}"))
        return PlannerResponse(PlannerResponseKind.ACTIONS, clean)
    return PlannerResponse(PlannerResponseKind.INVALID)
}
