package com.aether.ai.automation

/** Preserve the user's exact message, capitalization and punctuation. */
fun directWhatsAppRequest(text: String): Action? {
    val input = text.trim()
    val prefix = "^(?:please\\s+|(?:could|can|would) you\\s+)?"
    val patterns = listOf(
        Regex(prefix + "(?:send (?:a )?(?:whatsapp )?message to|whatsapp|message|text)\\s+(.+?)\\s*(?:\\bsaying\\b|\\bthat\\b|:)\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
        Regex(prefix + "send\\s+(.+?)\\s+(?:a )?(?:whatsapp )?message\\s*(?:\\bsaying\\b|\\bthat\\b|:)\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    )
    for (pattern in patterns) {
        val match = pattern.matchEntire(input) ?: continue
        val recipient = match.groupValues[1].replace(Regex("(?i)\\s+(?:in|on|via|through) WhatsApp$"), "").trim()
        if (recipient.isBlank() || recipient.length > 120 || Regex("(?i)\\band\\b|,|\\bvia SMS\\b|\\bby SMS\\b").containsMatchIn(recipient)) return null
        if (recipient.lowercase() in setOf("him", "her", "them", "me", "that person", "this person")) return null
        val body = match.groupValues[2].trim().let { raw ->
            if (raw.length >= 2 && (raw.startsWith('"') && raw.endsWith('"') || raw.startsWith('“') && raw.endsWith('”'))) raw.substring(1, raw.length - 1) else raw
        }
        if (body.isBlank()) return null
        return Action("whatsapp_send", body, recipient)
    }
    val greeting = Regex(prefix + "send\\s+(?:(?:a|an)\\s+)?(hi|hello|hey|good morning|good night|happy birthday|thank you)(?:\\s+message)?\\s+to\\s+(.+?)(?:\\s+(?:in|on|via|through) WhatsApp)?[.!?]?$", RegexOption.IGNORE_CASE).matchEntire(input)
    if (greeting != null) {
        val recipient = greeting.groupValues[2].trim()
        if (recipient.length <= 120 && recipient.lowercase() !in setOf("him", "her", "them", "me") &&
            !Regex("(?i)\\band\\b|,|\\bsms\\b").containsMatchIn(recipient)) {
            return Action("whatsapp_send", greeting.groupValues[1], recipient)
        }
    }
    val incomplete = Regex(prefix + "send (?:a )?(?:whatsapp )?message to\\s+(.+?)[.!?]?$", RegexOption.IGNORE_CASE).matchEntire(input)
    if (incomplete != null) {
        val recipient = incomplete.groupValues[1].replace(Regex("(?i)\\s+(?:in|on|via|through) WhatsApp$"), "").trim()
        if (recipient.isNotBlank() && recipient.length <= 80 && !Regex("(?i)\\b(and|sms|email|that|saying|him|her|them)\\b|[:,]").containsMatchIn(recipient)) {
            return Action("whatsapp_send", "", recipient)
        }
    }
    return null
}

/** WhatsApp is the default channel; SMS and drafts require an explicit request. */
fun preferredMessagingAction(action: Action, current: String, recent: List<Pair<String, String>>): Action {
    if (action.tool !in setOf("sms", "whatsapp", "whatsapp_send")) return action
    fun intent(text: String) = text.split(Regex("(?i)\\bsaying\\b|\\bthat\\b|:"), limit = 2).first().lowercase()
    val latest = intent(current)
    val previous = recent.lastOrNull { it.first == "user" }?.second?.let(::intent).orEmpty()
    val explicitSms = Regex("\\bsms\\b").containsMatchIn(latest) ||
        (!Regex("\\b(send|message|text|whatsapp)\\b").containsMatchIn(latest) && Regex("\\bsms\\b").containsMatchIn(previous))
    val draftPattern = Regex("\\b(draft|compose)\\b|\\b(?:do not|don't) send\\b")
    val draft = draftPattern.containsMatchIn(latest) ||
        (!Regex("\\b(send|message|text|whatsapp)\\b").containsMatchIn(latest) && draftPattern.containsMatchIn(previous))
    return when {
        explicitSms -> action.copy(tool = "sms")
        draft -> action.copy(tool = "whatsapp")
        else -> action.copy(tool = "whatsapp_send")
    }
}

fun direct(text: String, previousDevice: String = "phone", previousControl: String = ""): List<Action>? {
    directWhatsAppRequest(text)?.let { return listOf(it) }
    val input = text.trim().lowercase().trimEnd('.', '!', '?')
    Regex("^(?:(?:please|can you|could you|would you) )?connect(?: to)? (?:the |my |this )?(?:android |smart |mi )?(?:tv|television)(?: (?:at|called|named) (.+))?$")
        .matchEntire(input)?.let { return listOf(Action("tv_connect", it.groupValues[1], device = "tv")) }
    val device = when {
        Regex("\\b(tv|television)\\b").containsMatchIn(input) -> "tv"
        Regex("\\b(phone|mobile)\\b").containsMatchIn(input) -> "phone"
        else -> previousDevice
    }
    val explicitDevice = Regex("\\b(tv|television|phone|mobile)\\b").containsMatchIn(input)
    val plain = input.replace(Regex("^(please |can you |could you )"), "")
        .replace(Regex("\\b((?:on|in) (the |my )?(phone|tv|television)|my (phone|tv|television)|the (phone|tv|television))\\b"), "")
        .replace(Regex("\\b(tv|television|phone|mobile)\\s+(?=volume|brightness|settings|apps|device|home)"), "")
        .replace(Regex("\\bthe (volume|brightness)\\b"), "$1")
        .replace(Regex("\\s+"), " ").trim()
    fun one(tool: String, value: String = "", target: String = ""): List<Action> {
        val shared = tool in setOf("volume", "navigate", "settings", "media", "apps", "open_app", "device_info", "tv_key", "ui_read", "click", "long_press", "type")
        return listOf(Action(tool, value, target, if (explicitDevice || shared) device else "phone"))
    }
    Regex("^(?:turn off|pause) (?:the )?(?:tv|television) after (\\d{1,8}) (seconds?|minutes?|hours?)$").matchEntire(input)?.let {
        val factor = when { it.groupValues[2].startsWith("hour") -> 3600; it.groupValues[2].startsWith("minute") -> 60; else -> 1 }
        return listOf(Action("tv_routine", (it.groupValues[1].toLong() * factor).toString(), if (input.startsWith("pause")) "pause" else "sleep"))
    }
    Regex("^(?:set|adjust) (?:media |ringtone |alarm |notification )?volume (?:to )?(\\d{1,3})(?:%| percent)?$").matchEntire(plain)?.let {
        val stream = listOf("ringtone", "alarm", "notification").firstOrNull { name -> plain.contains(name) }.orEmpty()
        return one("volume", it.groupValues[1], stream)
    }
    Regex("^(increase|raise|decrease|reduce|lower) (?:media |ringtone |alarm |notification )?volume(?: again)?$").matchEntire(plain)?.let {
        return one("volume", if (it.groupValues[1] in listOf("increase", "raise")) "up" else "down",
            listOf("ringtone", "alarm", "notification").firstOrNull { name -> plain.contains(name) }.orEmpty())
    }
    Regex("^set brightness (?:to )?(\\d{1,3})%?$").matchEntire(plain)?.let { return one("brightness", it.groupValues[1]) }
    if (plain in setOf("increase brightness", "raise brightness", "decrease brightness", "reduce brightness", "lower brightness")) return one("brightness", if (plain.startsWith("increase") || plain.startsWith("raise")) "up" else "down")
    Regex("^(?:turn|switch) (on|off) (?:the )?(?:flashlight|torch)$").matchEntire(plain)?.let { return one("flashlight", it.groupValues[1]) }
    Regex("^(?:turn|switch) (?:the )?(?:flashlight|torch) (on|off)$").matchEntire(plain)?.let { return one("flashlight", it.groupValues[1]) }
    Regex("^(?:enable|turn on|disable|turn off) (?:do not disturb|dnd)$").matchEntire(plain)?.let {
        return one("dnd", if (plain.startsWith("enable") || plain.startsWith("turn on")) "on" else "off")
    }
    Regex("^(?:set|enable) (silent|vibrate|normal)(?: mode)?$").matchEntire(plain)?.let { return one("ringer", it.groupValues[1]) }
    Regex("^(increase|raise|decrease|reduce|lower) it again$").matchEntire(plain)?.let {
        if (previousControl in setOf("volume", "brightness")) {
            return one(previousControl, if (it.groupValues[1] in setOf("increase", "raise")) "up" else "down")
        }
    }
    Regex("^(?:open|launch) (youtube|youtube music|whatsapp|netflix|prime video|hotstar|jiohotstar|sonyliv|spotify|chrome|calculator|camera|calendar|play store|vlc|netmirror)$").matchEntire(plain)?.let {
        return one("open_app", it.groupValues[1])
    }
    Regex("^call ([+0-9][0-9 ]{2,29})$").matchEntire(plain)?.let { return one("call_number", it.groupValues[1]) }
    Regex("^call (?:my )?([a-z][a-z.'-]*(?: [a-z][a-z.'-]*){0,2})$").matchEntire(plain)?.let {
        val name = it.groupValues[1]
        if (name.substringBefore(' ') !in setOf("me", "him", "her", "them", "us", "someone")) return one("contact_call", name)
    }
    Regex("^set (?:a )?timer (?:for )?(\\d{1,8}) (seconds?|minutes?|hours?)(?: called (.+))?$").matchEntire(plain)?.let {
        val factor = when { it.groupValues[2].startsWith("hour") -> 3600; it.groupValues[2].startsWith("minute") -> 60; else -> 1 }
        return one("timer", (it.groupValues[1].toLong() * factor).toString(), it.groupValues[3])
    }
    return when(plain) {
        "what is my battery percentage", "battery percentage", "check battery", "show battery" -> one("battery")
        "show storage", "check storage" -> one("storage")
        "show device info" -> one("device_info")
        "go home", "go to home screen" -> one("navigate", "home")
        "go back" -> one("navigate", "back")
        "volume up" -> one("volume", "up")
        "volume down" -> one("volume", "down")
        "press up", "navigate up", "go up" -> if (device == "tv") one("tv_key", "up") else null
        "press down", "navigate down", "go down" -> if (device == "tv") one("tv_key", "down") else null
        "press left", "navigate left", "go left" -> if (device == "tv") one("tv_key", "left") else null
        "press right", "navigate right", "go right" -> if (device == "tv") one("tv_key", "right") else null
        "press ok", "press select", "select" -> if (device == "tv") one("tv_key", "select") else null
        "lock", "lock phone", "lock screen" -> one("navigate", "lock")
        "open quick settings" -> one("navigate", "quick_settings")
        "open recent apps" -> one("navigate", "recents")
        "show notifications", "open notifications" -> one("navigate", "notifications")
        "read notifications", "read my latest notifications", "list notifications" -> one("notifications")
        "show calendar", "list calendar events", "show my calendar" -> one("calendar_list")
        "dismiss notifications" -> one("navigate", "dismiss_notifications")
        "take screenshot", "take a screenshot" -> one("navigate", "screenshot")
        "open wifi settings", "open wi-fi settings" -> one("settings", "wifi")
        "open bluetooth settings" -> one("settings", "bluetooth")
        "open hotspot settings" -> one("settings", "hotspot")
        "open settings" -> one("settings", "system")
        "mute", "mute volume" -> one("volume", "mute")
        "unmute", "unmute volume" -> one("volume", "unmute")
        "list apps", "show installed apps" -> one("apps")
        "sync contacts", "sync my contacts", "sync all contacts", "sync all my contacts", "refresh contacts" -> one("contact_sync")
        "list timers", "show timers" -> one("timers")
        "list tasks", "show tasks" -> one("tasks")
        "list routines", "show routines" -> one("routines")
        "turn off", "turn off tv" -> if (device == "tv") one("tv_key", "sleep") else null
        "turn on", "turn on tv", "wake tv" -> if (device == "tv") one("tv_key", "wake") else null
        "play", "resume playback" -> one("media", "play")
        "pause", "pause tv" -> if (device == "tv") one("media", "pause") else null
        "pause music", "pause playback" -> one("media", "pause")
        else -> null
    }
}

