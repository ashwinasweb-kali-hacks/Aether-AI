package com.aether.ai.chat

import com.aether.ai.cloud.CloudProvider

/**
 * Which intelligence answers a normal chat turn. Everything else in the app —
 * Live conversation, camera understanding, screen sharing, speech, memory
 * storage — keeps using the on-device pipeline regardless of this selection.
 */
enum class ChatBackend(
    val id: String,
    val label: String,
    val subtitle: String,
    val provider: CloudProvider?
) {
    AETHER("aether", "AETHER", "On-device AI · Offline", null),
    NEMETRON("nemotron", "NEMETRON", "NVIDIA cloud AI · Online", CloudProvider.NVIDIA),
    QWEN("qwen", "QWEN", "Inferway cloud AI · Uncensored", CloudProvider.INFERWAY);

    val isCloud: Boolean get() = provider != null

    /** "Add an NVIDIA API key…" style message for the settings gate. */
    fun keyPrompt(): String =
        "Add an ${provider?.vendor} API key in Settings → Developer to use $label."

    companion object {
        fun from(id: String?): ChatBackend = entries.firstOrNull { it.id == id } ?: AETHER
    }
}
