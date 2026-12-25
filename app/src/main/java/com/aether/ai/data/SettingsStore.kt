package com.aether.ai.data

import android.content.Context
import android.content.SharedPreferences

class SettingsStore(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("aether_settings", Context.MODE_PRIVATE)

    // Personalisation
    var userName: String
        get() = sp.getString("user_name", "") ?: ""
        set(v) = sp.edit().putString("user_name", v).apply()
    var assistantName: String
        get() = sp.getString("assistant_name", "Aether") ?: "Aether"
        set(v) = sp.edit().putString("assistant_name", v).apply()
    var customInstructions: String
        get() = sp.getString("custom_instructions", "") ?: ""
        set(v) = sp.edit().putString("custom_instructions", v).apply()
    var personality: String
        get() = sp.getString("personality", "balanced") ?: "balanced"
        set(v) = sp.edit().putString("personality", v).apply()

    // Appearance
    var fullScreen: Boolean
        get() = sp.getBoolean("full_screen", false)
        set(v) = sp.edit().putBoolean("full_screen", v).apply()
    var theme: String
        get() = sp.getString("theme", "amoled") ?: "amoled"
        set(v) = sp.edit().putString("theme", v).apply()
    var accent: Int
        get() = sp.getInt("accent", 0xFF5278FF.toInt())
        set(v) = sp.edit().putInt("accent", v).apply()
    var fontScale: Float
        get() = sp.getFloat("font_scale", 1.0f)
        set(v) = sp.edit().putFloat("font_scale", v).apply()
    var animationsEnabled: Boolean
        get() = sp.getBoolean("animations", true)
        set(v) = sp.edit().putBoolean("animations", v).apply()
    var haptics: Boolean
        get() = sp.getBoolean("haptics", true)
        set(v) = sp.edit().putBoolean("haptics", v).apply()

    // Engine
    var developerMode: Boolean
        get() = sp.getBoolean("developer_mode", false)
        set(v) = sp.edit().putBoolean("developer_mode", v).apply()
    var backgroundAi: String
        get() = sp.getString("background_ai", "ask") ?: "ask"
        set(v) = sp.edit().putString("background_ai", v).apply()
    var contextLength: Int
        get() = sp.getInt("context_length", 4096)
        set(v) = sp.edit().putInt("context_length", v).apply()
    var temperature: Float
        get() = sp.getFloat("temperature", 0.7f)
        set(v) = sp.edit().putFloat("temperature", v).apply()
    var topP: Float
        get() = sp.getFloat("top_p", 0.9f)
        set(v) = sp.edit().putFloat("top_p", v).apply()
    var topK: Int
        get() = sp.getInt("top_k", 40)
        set(v) = sp.edit().putInt("top_k", v).apply()
    var minP: Float
        get() = sp.getFloat("min_p", 0.05f)
        set(v) = sp.edit().putFloat("min_p", v).apply()
    var maxTokens: Int
        get() = sp.getInt("max_tokens", 768)
        set(v) = sp.edit().putInt("max_tokens", v).apply()
    var threads: Int
        get() = sp.getInt("threads", 0) // 0 = auto
        set(v) = sp.edit().putInt("threads", v).apply()
    var keepModelLoaded: Boolean
        get() = sp.getBoolean("keep_model_loaded", true)
        set(v) = sp.edit().putBoolean("keep_model_loaded", v).apply()

    // Memory & privacy
    var memoryEnabled: Boolean
        get() = sp.getBoolean("memory_enabled", true)
        set(v) = sp.edit().putBoolean("memory_enabled", v).apply()
    var crossConversationRecall: Boolean
        get() = sp.getBoolean("cross_recall", true)
        set(v) = sp.edit().putBoolean("cross_recall", v).apply()
    var autoExtraction: Boolean
        get() = sp.getBoolean("auto_extraction", true)
        set(v) = sp.edit().putBoolean("auto_extraction", v).apply()
    var storeImages: Boolean
        get() = sp.getBoolean("store_images", true)
        set(v) = sp.edit().putBoolean("store_images", v).apply()
    var retentionDays: Int
        get() = sp.getInt("retention_days", 365)
        set(v) = sp.edit().putInt("retention_days", v).apply()
    var consolidationEnabled: Boolean
        get() = sp.getBoolean("consolidation", true)
        set(v) = sp.edit().putBoolean("consolidation", v).apply()

    // Chat backend (AETHER local / NEMETRON NVIDIA / QWEN Inferway cloud)
    var chatBackend: String
        get() = sp.getString("chat_backend", "aether") ?: "aether"
        set(v) = sp.edit().putString("chat_backend", v).apply()
    var nvidiaRpm: Int
        get() = sp.getInt("nvidia_rpm", 35)
        set(v) = sp.edit().putInt("nvidia_rpm", v.coerceIn(1, 600)).apply()
    var inferwayRpm: Int
        get() = sp.getInt("inferway_rpm", 60)
        set(v) = sp.edit().putInt("inferway_rpm", v.coerceIn(1, 600)).apply()
    var groqRpm: Int
        get() = sp.getInt("groq_rpm", 30)
        set(v) = sp.edit().putInt("groq_rpm", v.coerceIn(1, 600)).apply()
    var cloudRedactPii: Boolean
        get() = sp.getBoolean("cloud_redact_pii", true)
        set(v) = sp.edit().putBoolean("cloud_redact_pii", v).apply()
    var cloudShareMemory: Boolean
        get() = sp.getBoolean("cloud_share_memory", true)
        set(v) = sp.edit().putBoolean("cloud_share_memory", v).apply()

    // Voice
    var sttLocale: String
        get() = sp.getString("stt_locale", "en-IN") ?: "en-IN"
        set(v) = sp.edit().putString("stt_locale", v).apply()

    // Live conversation (online/offline)
    var liveMode: String
        get() = sp.getString("live_mode", "offline") ?: "offline"
        set(v) = sp.edit().putString("live_mode", v).apply()
    var liveEdgeTtsEndpoint: String
        get() = sp.getString("live_edge_tts_endpoint", "") ?: ""
        set(v) = sp.edit().putString("live_edge_tts_endpoint", v).apply()
    var liveTamilVoice: String
        get() = sp.getString("live_tamil_voice", "ta-IN-PallaviNeural") ?: "ta-IN-PallaviNeural"
        set(v) = sp.edit().putString("live_tamil_voice", v).apply()
    var liveEnglishVoice: String
        get() = sp.getString("live_english_voice", "en-IN-NeerjaNeural") ?: "en-IN-NeerjaNeural"
        set(v) = sp.edit().putString("live_english_voice", v).apply()
    var liveVoiceTamilFemale: String
        get() = sp.getString("live_voice_ta_f", "ta-IN-PallaviNeural") ?: "ta-IN-PallaviNeural"
        set(v) = sp.edit().putString("live_voice_ta_f", v).apply()
    var liveVoiceTamilMale: String
        get() = sp.getString("live_voice_ta_m", "ta-IN-ValluvarNeural") ?: "ta-IN-ValluvarNeural"
        set(v) = sp.edit().putString("live_voice_ta_m", v).apply()
    var liveVoiceEnglishFemale: String
        get() = sp.getString("live_voice_en_f", "en-IN-NeerjaNeural") ?: "en-IN-NeerjaNeural"
        set(v) = sp.edit().putString("live_voice_en_f", v).apply()
    var liveVoiceEnglishMale: String
        get() = sp.getString("live_voice_en_m", "en-IN-PrabhatNeural") ?: "en-IN-PrabhatNeural"
        set(v) = sp.edit().putString("live_voice_en_m", v).apply()
    var liveEdgeTtsRate: Float
        get() = sp.getFloat("live_edge_tts_rate", 1.0f)
        set(v) = sp.edit().putFloat("live_edge_tts_rate", v.coerceIn(0.5f, 2.0f)).apply()
    var liveEdgeTtsPitch: Float
        get() = sp.getFloat("live_edge_tts_pitch", 1.0f)
        set(v) = sp.edit().putFloat("live_edge_tts_pitch", v.coerceIn(0.5f, 2.0f)).apply()
    var liveEdgeTtsVolume: Float
        get() = sp.getFloat("live_edge_tts_volume", 1.0f)
        set(v) = sp.edit().putFloat("live_edge_tts_volume", v.coerceIn(0.0f, 2.0f)).apply()

    var firstRunDone: Boolean
        get() = sp.getBoolean("first_run_done", false)
        set(v) = sp.edit().putBoolean("first_run_done", v).apply()

    var installedModelPath: String
        get() = sp.getString("model_path", "") ?: ""
        set(v) = sp.edit().putString("model_path", v).apply()
    var installedMmprojPath: String
        get() = sp.getString("mmproj_path", "") ?: ""
        set(v) = sp.edit().putString("mmproj_path", v).apply()
    var activeModelName: String
        get() = sp.getString("model_name", "") ?: ""
        set(v) = sp.edit().putString("model_name", v).apply()
}
