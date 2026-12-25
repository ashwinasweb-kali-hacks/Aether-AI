package com.aether.ai.cloud

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Per-device cloud usage counters. Inferway publishes request headers but no
 * documented daily quota, so the app counts what it actually sent today and
 * shows the server's last `x-ratelimit-*` report verbatim. These numbers are a
 * local observation, not a promise about the provider's billing.
 */
class CloudUsage(context: Context) {
    data class Today(
        val requests: Int,
        val promptTokens: Int,
        val completionTokens: Int,
        val audioSeconds: Int = 0
    ) {
        val hasActivity: Boolean get() = requests > 0
    }

    private companion object {
        const val PREFS = "aether_usage"
        const val DAY_FORMAT = "yyyy-MM-dd"
        const val RATE_FRESH_MS = 5 * 60_000L
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun dayKey(): String = SimpleDateFormat(DAY_FORMAT, Locale.US).format(Date())

    fun record(
        provider: CloudProvider,
        promptTokens: Int,
        completionTokens: Int,
        audioSeconds: Int = 0
    ) {
        val today = dayKey()
        val current = readToday(provider, today)
        val next = Today(
            requests = current.requests + 1,
            promptTokens = current.promptTokens + promptTokens.coerceAtLeast(0),
            completionTokens = current.completionTokens + completionTokens.coerceAtLeast(0),
            audioSeconds = current.audioSeconds + audioSeconds.coerceAtLeast(0)
        )
        prefs.edit().putString(
            "${provider.id}_today",
            JSONObject()
                .put("day", today)
                .put("requests", next.requests)
                .put("prompt", next.promptTokens)
                .put("completion", next.completionTokens)
                .put("audio_sec", next.audioSeconds)
                .toString()
        ).apply()
    }

    fun today(provider: CloudProvider): Today {
        val today = dayKey()
        return readToday(provider, today)
    }

    fun recordRate(provider: CloudProvider, rate: ServerRate) {
        prefs.edit().putString(
            "${provider.id}_rate",
            JSONObject()
                .put("limit", rate.limit)
                .put("remaining", rate.remaining)
                .put("reset", rate.resetEpochSeconds ?: 0L)
                .put("at", System.currentTimeMillis())
                .toString()
        ).apply()
    }

    /** Latest server rate report, only while it is still fresh. */
    fun rateLine(provider: CloudProvider): String? {
        val raw = prefs.getString("${provider.id}_rate", null) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val at = json.optLong("at", 0L)
        if (System.currentTimeMillis() - at > RATE_FRESH_MS) return null
        val limit = json.optInt("limit", 0)
        val remaining = json.optInt("remaining", 0)
        if (limit <= 0) return null
        val reset = json.optLong("reset", 0L)
        val resetSeconds = if (reset > 0) (reset - System.currentTimeMillis() / 1000).coerceAtLeast(0) else 0
        val resetText = if (resetSeconds > 0) " · resets in ${resetSeconds}s" else ""
        return "Server reports $remaining/$limit requests left$resetText"
    }

    private fun readToday(provider: CloudProvider, day: String): Today {
        val raw = prefs.getString("${provider.id}_today", null) ?: return Today(0, 0, 0, 0)
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return Today(0, 0, 0, 0)
        if (json.optString("day") != day) return Today(0, 0, 0, 0)
        return Today(
            requests = json.optInt("requests", 0),
            promptTokens = json.optInt("prompt", 0),
            completionTokens = json.optInt("completion", 0),
            audioSeconds = json.optInt("audio_sec", 0)
        )
    }
}
