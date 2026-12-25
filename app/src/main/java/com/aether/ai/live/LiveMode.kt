package com.aether.ai.live

/**
 * Live conversation processing mode.
 *
 * OFFLINE keeps everything on-device (Gemma 4 E2B + Zipformer + Kokoro).
 * ONLINE routes intelligence to NVIDIA Nemotron 3 Nano Omni, speech to Groq
 * Whisper Large V3 Turbo, and voice to Edge Neural TTS.
 */
enum class LiveMode(val label: String, val subtitle: String) {
    OFFLINE(
        "Offline Mode",
        "On-device Gemma 4 E2B · Zipformer · offline voice · no cloud API use"
    ),
    ONLINE(
        "Online Mode",
        "NVIDIA Nemotron Omni · Groq Whisper · Edge Neural TTS · internet required"
    )
}
