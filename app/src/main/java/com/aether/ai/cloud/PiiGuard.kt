package com.aether.ai.cloud

/**
 * Last line of defence before text leaves the phone. Memory records flagged
 * sensitive are never selected for cloud context; everything else passes through
 * these patterns so obvious identifiers are replaced with placeholders.
 *
 * This is deliberately conservative: it removes values, never adds or rewrites
 * meaning, and it is applied to retrieved context and older history. The user's
 * current message is sent as typed because mangling an address or number would
 * break the request they just made.
 */
object PiiGuard {
    private val EMAIL = Regex("""[\w.+-]+@[\w-]+\.[\w.-]{2,}""")
    private val CARD = Regex("""\b(?:\d[ -]?){13,19}\b""")
    private val AADHAAR = Regex("""\b\d{4}\s\d{4}\s\d{4}\b""")
    private val INTL_PHONE = Regex("""\+\d{8,15}""")
    private val LOCAL_PHONE = Regex("""(?<!\d)\d{10}(?!\d)""")
    private val URL_TOKEN = Regex("""(https?://\S+?[?&](?:token|key|secret|password)=)[^&\s]+""", RegexOption.IGNORE_CASE)

    fun redact(text: String): String {
        if (text.isBlank()) return text
        var out = text
        out = URL_TOKEN.replace(out, "$1[redacted]")
        out = EMAIL.replace(out, "[redacted email]")
        out = AADHAAR.replace(out, "[redacted id]")
        out = CARD.replace(out, "[redacted number]")
        out = INTL_PHONE.replace(out, "[redacted phone]")
        out = LOCAL_PHONE.replace(out, "[redacted phone]")
        return out
    }
}
