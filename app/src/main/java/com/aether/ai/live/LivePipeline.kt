package com.aether.ai.live

import com.aether.ai.cloud.CloudFailure

/**
 * All conversation lifecycle states required for the interruption-aware
 * hybrid live conversation pipeline.
 */
enum class LiveConversationState(val label: String) {
    IDLE("Ready"),
    LISTENING("Listening"),
    DETECTING_SPEECH("Hearing you"),
    TRANSCRIBING("Transcribing"),
    UNDERSTANDING("Understanding"),
    PROCESSING("Thinking"),
    SPEAKING("Speaking"),
    INTERRUPTED("Interrupted"),
    RECONNECTING("Reconnecting")
}

/**
 * Tracks active component-level fallback state so the UI can display subtle
 * notices without interrupting the conversation.
 */
data class LiveComponentStatus(
    val sttFallback: Boolean = false,
    val aiFallback: Boolean = false,
    val ttsFallback: Boolean = false,
    val notice: String = ""
) {
    val anyFallback: Boolean get() = sttFallback || aiFallback || ttsFallback
}

internal object LivePipelineHelpers {
    /** Map any cloud failure into a short human-readable fallback reason. */
    fun fallbackReason(component: String, error: Throwable): String = when (error) {
        is CloudFailure -> when (error.kind) {
            CloudFailure.Kind.NO_KEY -> "$component key missing — switched to offline"
            CloudFailure.Kind.AUTH -> "$component auth failed — switched to offline"
            CloudFailure.Kind.QUOTA -> "$component quota exhausted — switched to offline"
            CloudFailure.Kind.RATE_LIMIT -> "$component rate limited — switched to offline"
            CloudFailure.Kind.TIMEOUT -> "$component timed out — switched to offline"
            CloudFailure.Kind.NETWORK -> "$component unreachable — switched to offline"
            else -> "$component unavailable — switched to offline"
        }
        else -> "$component unavailable — switched to offline"
    }

    /** Unicode-aware normalization for playback echo detection (works for Tamil & English). */
    fun normalizeForEcho(value: String): String =
        value.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), "").replace(Regex("\\s+"), " ").trim()
}
