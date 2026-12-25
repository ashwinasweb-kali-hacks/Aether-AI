package com.aether.ai.chat

/** Keeps leading model reasoning blocks, including split stream markers, out of the reply. */
internal fun visibleReply(raw: CharSequence, complete: Boolean = false): String {
    val open = "<think>"
    val close = "</think>"
    var start = 0
    while (true) {
        while (start < raw.length && raw[start].isWhitespace()) start++
        if (raw.startsWith(open, start, ignoreCase = true)) {
            val end = raw.indexOf(close, start + open.length, ignoreCase = true)
            if (end < 0) return ""
            start = end + close.length
            continue
        }
        val reply = raw.subSequence(start, raw.length).toString()
        if (!complete && open.startsWith(reply, ignoreCase = true)) return ""
        return if (complete) reply.trimEnd() else reply
    }
}
