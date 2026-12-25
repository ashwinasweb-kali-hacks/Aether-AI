package com.aether.ai.cloud

/**
 * A cloud chat endpoint the app can talk to. Both providers speak the same
 * OpenAI-compatible `chat/completions` dialect (streamed SSE, data-URI images,
 * `enable_thinking=false`), so one client implementation serves both.
 *
 * Values below were verified against each provider's authenticated
 * `/v1/models` listing; the user only supplies the API key.
 */
enum class CloudProvider(
    val id: String,
    val vendor: String,
    val displayName: String,
    val baseUrl: String,
    val modelId: String,
    val keyLabel: String,
    val keyPlaceholder: String
) {
    NVIDIA(
        id = "nemotron",
        vendor = "NVIDIA",
        displayName = "NVIDIA NIM · Nemotron 3.5 Super VL",
        baseUrl = "https://integrate.api.nvidia.com/v1",
        modelId = "nvidia/nemotron-3.5-super-vl-120b-a12b",
        keyLabel = "NVIDIA API key",
        keyPlaceholder = "nvapi-…"
    ),
    INFERWAY(
        id = "inferway",
        vendor = "Inferway",
        displayName = "Inferway · Qwen4 35B A3B Uncensored",
        baseUrl = "https://api.inferway.ai/v1",
        modelId = "qwen/qwen4-35b-a3b-uncensored",
        keyLabel = "Inferway API key",
        keyPlaceholder = "inferway_live_…"
    ),
    GROQ(
        id = "groq",
        vendor = "Groq",
        displayName = "Groq · Whisper Large V3 Turbo (STT)",
        baseUrl = "https://api.groq.com/openai/v1",
        modelId = "whisper-large-v3-turbo",
        keyLabel = "Groq API key",
        keyPlaceholder = "gsk_…"
    )
}
