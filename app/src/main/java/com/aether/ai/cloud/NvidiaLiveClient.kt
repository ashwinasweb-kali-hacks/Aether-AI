package com.aether.ai.cloud

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * NVIDIA Nemotron 3 Nano Omni client for live conversation only.
 *
 * Strictly isolated from regular chat (`CloudChatClient`). Supports streaming
 * SSE responses, multimodal `image_url` payloads for camera/screen frames,
 * request prioritization (reserving RPM headroom for user turns over passive
 * background visual hints), 429 Retry-After backoff, and usage tracking.
 */
class NvidiaLiveClient(
    private val credentials: CloudCredentials,
    private val limiter: RateLimiter,
    private val usage: CloudUsage? = null
) {
    enum class Priority { USER, BACKGROUND }

    private companion object {
        const val TAG = "NvidiaLive"
        const val MODEL_ID = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning"
        const val BASE_URL = "https://integrate.api.nvidia.com/v1"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val TEXT_READ_TIMEOUT_MS = 15_000
        const val VISION_READ_TIMEOUT_MS = 12_000
        const val MAX_RETRIES = 2
        const val FIRST_BACKOFF_MS = 800L
    }

    @Volatile
    private var active: HttpURLConnection? = null

    val hasKey: Boolean get() = credentials.isConfigured(CloudProvider.NVIDIA)

    fun cancel() {
        runCatching { active?.disconnect() }
        active = null
    }

    /**
     * Stream a live conversation turn. [images] (data URIs) are attached only to
     * the final user message so historical turns stay compact.
     */
    suspend fun stream(
        messages: List<CloudMessage>,
        images: List<String> = emptyList(),
        maxTokens: Int = 256,
        temperature: Float = 0.4f,
        topP: Float = 0.9f,
        priority: Priority = Priority.USER,
        onDelta: (String) -> Unit = {},
        onUsage: (Int, Int) -> Unit = { _, _ -> }
    ): String = withContext(Dispatchers.IO) {
        val key = credentials.apiKey(CloudProvider.NVIDIA) ?: throw CloudFailure(
            "No NVIDIA API key stored for live mode.", CloudFailure.Kind.NO_KEY
        )
        // Yield background visual-hint calls when RPM budget is tightening.
        if (priority == Priority.BACKGROUND && limiter.usedInWindow() >= (limiter.permitsPerMinute * 3 / 4).coerceAtLeast(1)) {
            throw CloudFailure("Skipped background visual check to preserve quota.", CloudFailure.Kind.RATE_LIMIT, 429)
        }

        val body = requestBody(messages, images, maxTokens, temperature, topP)
        val readTimeout = if (images.isNotEmpty()) VISION_READ_TIMEOUT_MS else TEXT_READ_TIMEOUT_MS
        var attempt = 0
        var backoff = FIRST_BACKOFF_MS
        val startedAt = System.currentTimeMillis()

        while (true) {
            currentCoroutineContext().ensureActive()
            limiter.acquire()
            currentCoroutineContext().ensureActive()
            attempt++
            var connection: HttpURLConnection? = null
            try {
                connection = open(key, body, readTimeout, hasVision = images.isNotEmpty())
                active = connection
                val code = connection.responseCode
                readRate(connection)?.let { usage?.recordRate(CloudProvider.NVIDIA, it) }

                if (code == HttpURLConnection.HTTP_OK) {
                    return@withContext readStream(connection, startedAt, onDelta) { prompt, completion ->
                        usage?.record(CloudProvider.NVIDIA, prompt, completion)
                        onUsage(prompt, completion)
                    }
                }

                val detail = errorMessage(connection)
                when {
                    code == 429 -> {
                        val wait = retryAfterMillis(connection) ?: backoff
                        limiter.penalize(wait)
                        if (priority == Priority.BACKGROUND || attempt > MAX_RETRIES) throw CloudFailure(
                            rateLimitMessage(connection), CloudFailure.Kind.RATE_LIMIT, code
                        )
                        Log.w(TAG, "429 from NVIDIA, retrying in ${wait}ms (attempt $attempt)")
                        delay(wait)
                        backoff *= 2
                        continue
                    }
                    code in 500..599 -> {
                        if (priority == Priority.BACKGROUND || attempt > MAX_RETRIES) throw CloudFailure(
                            "NVIDIA service error $code. Switching to offline.",
                            CloudFailure.Kind.SERVER, code
                        )
                        delay(backoff)
                        backoff *= 2
                        continue
                    }
                    code == 401 || code == 403 -> throw CloudFailure(
                        "NVIDIA rejected the API key. Check it in Settings → Developer.",
                        CloudFailure.Kind.AUTH, code
                    )
                    code == 402 || detail.looksLikeQuota() -> throw CloudFailure(
                        "NVIDIA quota exhausted. Switching to offline mode.",
                        CloudFailure.Kind.QUOTA, code
                    )
                    detail.looksLikeContextOverflow() -> throw CloudFailure(
                        "NVIDIA context limit reached.",
                        CloudFailure.Kind.CONTEXT, code
                    )
                    else -> throw CloudFailure(
                        "NVIDIA request failed ($code).${detail.takeIf { it.isPlainText() }?.let { " $it" }.orEmpty()}",
                        CloudFailure.Kind.REQUEST, code
                    )
                }
            } catch (timeout: SocketTimeoutException) {
                currentCoroutineContext().ensureActive()
                // Fail fast on live vision or background requests so fallback to Gemma triggers promptly.
                if (images.isNotEmpty() || priority == Priority.BACKGROUND || attempt > 1) throw CloudFailure(
                    "NVIDIA did not answer in time.", CloudFailure.Kind.TIMEOUT
                )
                delay(backoff)
                backoff *= 2
            } catch (failure: CloudFailure) {
                currentCoroutineContext().ensureActive()
                throw failure
            } catch (io: IOException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "NVIDIA connection failed: ${io.message}")
                if (priority == Priority.BACKGROUND || attempt > 1) throw CloudFailure(
                    "Cannot reach NVIDIA. Check the connection.", CloudFailure.Kind.NETWORK
                )
                delay(backoff)
                backoff *= 2
            } finally {
                if (active === connection) active = null
                runCatching { connection?.disconnect() }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw CloudFailure("NVIDIA request ended unexpectedly.", CloudFailure.Kind.NETWORK)
    }

    /** One-shot non-streaming helper (used for memory extraction / fallback). */
    suspend fun complete(system: String, user: String, maxTokens: Int = 256): String? {
        val reply = stream(
            listOf(CloudMessage("system", system), CloudMessage("user", user)),
            maxTokens = maxTokens,
            temperature = 0.1f,
            topP = 0.9f
        )
        return reply.ifBlank { null }
    }

    suspend fun probe(): String {
        val started = System.currentTimeMillis()
        val text = stream(
            listOf(
                CloudMessage("system", "You are a connection test. Answer with the single word ready."),
                CloudMessage("user", "Reply with exactly: ready")
            ),
            maxTokens = 16,
            temperature = 0f,
            topP = 1f
        )
        val elapsed = System.currentTimeMillis() - started
        val t = text.trim()
        return if (t.isEmpty()) "Connected to $MODEL_ID (${elapsed} ms)" else "Connected · $MODEL_ID · ${elapsed} ms"
    }

    // ------------------------------------------------------------ internals

    private fun open(key: String, body: String, readTimeoutMs: Int, hasVision: Boolean): HttpURLConnection {
        val connection = URL("$BASE_URL/chat/completions").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = readTimeoutMs
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $key")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "text/event-stream")
        connection.setRequestProperty("User-Agent", "AetherAI/1.0 (Android)")
        if (hasVision) connection.setRequestProperty("NVCF-POLL-SECONDS", "60")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return connection
    }

    private fun requestBody(
        messages: List<CloudMessage>,
        images: List<String>,
        maxTokens: Int,
        temperature: Float,
        topP: Float
    ): String {
        val lastUserIndex = messages.indexOfLast { it.role == "user" }
        val array = JSONArray()
        for ((index, message) in messages.withIndex()) {
            val entry = JSONObject().put("role", message.role)
            val imgs = when {
                index == lastUserIndex && images.isNotEmpty() -> images
                message.imageDataUris.isNotEmpty() -> message.imageDataUris
                else -> emptyList()
            }
            if (imgs.isEmpty()) {
                entry.put("content", message.text)
            } else {
                val parts = JSONArray()
                parts.put(JSONObject().put("type", "text").put("text", message.text))
                imgs.forEach { uri ->
                    parts.put(
                        JSONObject().put("type", "image_url")
                            .put("image_url", JSONObject().put("url", uri))
                    )
                }
                entry.put("content", parts)
            }
            array.put(entry)
        }
        return JSONObject()
            .put("model", MODEL_ID)
            .put("messages", array)
            .put("max_tokens", maxTokens.coerceIn(1, 4096))
            .put("temperature", temperature.coerceIn(0f, 2f).toDouble())
            .put("top_p", topP.coerceIn(0f, 1f).toDouble())
            .put("stream", true)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            .put("stream_options", JSONObject().put("include_usage", true))
            .toString()
    }

    private fun readStream(
        connection: HttpURLConnection,
        startedAt: Long,
        onDelta: (String) -> Unit,
        onUsage: (Int, Int) -> Unit
    ): String {
        val builder = StringBuilder()
        var promptTokens = 0
        var completionTokens = 0
        var firstDeltaLogged = false
        val reader = connection.inputStream.bufferedReader(Charsets.UTF_8)
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.substring(5).trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") break
                val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                chunk.optJSONObject("usage")?.let { usage ->
                    promptTokens = usage.optInt("prompt_tokens", promptTokens)
                    completionTokens = usage.optInt("completion_tokens", completionTokens)
                }
                val choices = chunk.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val choice = choices.optJSONObject(0) ?: continue
                val delta = choice.optJSONObject("delta") ?: continue
                val piece = delta.opt("content") as? String ?: continue
                if (piece.isEmpty()) continue
                if (!firstDeltaLogged) {
                    firstDeltaLogged = true
                    Log.i(TAG, "First token in ${System.currentTimeMillis() - startedAt} ms")
                }
                builder.append(piece)
                onDelta(piece)
            }
        } finally {
            runCatching { reader.close() }
        }
        val text = builder.toString()
        if (text.isBlank()) {
            throw CloudFailure("NVIDIA returned an empty reply.", CloudFailure.Kind.EMPTY)
        }
        val finalCompletion = if (completionTokens > 0) completionTokens else (text.length / 4).coerceAtLeast(1)
        onUsage(promptTokens, finalCompletion)
        return text
    }

    private fun readRate(connection: HttpURLConnection): ServerRate? {
        val limit = connection.getHeaderField("x-ratelimit-limit")?.trim()?.toIntOrNull() ?: return null
        val remaining = connection.getHeaderField("x-ratelimit-remaining")?.trim()?.toIntOrNull() ?: 0
        val reset = connection.getHeaderField("x-ratelimit-reset")?.trim()?.toLongOrNull()
        return ServerRate(limit, remaining, reset)
    }

    private fun errorMessage(connection: HttpURLConnection): String {
        val body = runCatching {
            (connection.errorStream ?: connection.inputStream)?.bufferedReader()?.use { it.readText() }
        }.getOrNull().orEmpty()
        if (body.isBlank()) return ""
        return runCatching {
            val error = JSONObject(body).opt("error")
            when {
                error is JSONObject -> error.optString("message")
                error is String -> error
                else -> body
            }
        }.getOrElse { body }.take(300)
    }

    private fun rateLimitMessage(connection: HttpURLConnection): String {
        val wait = retryAfterMillis(connection)
        val suffix = if (wait != null) " Try again in ${wait / 1000}s." else ""
        return "NVIDIA rate limit reached.$suffix"
    }

    private fun retryAfterMillis(connection: HttpURLConnection): Long? =
        connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.let { seconds ->
            (seconds * 1000).coerceIn(1_000, 60_000)
        }

    private fun String.looksLikeContextOverflow(): Boolean {
        val text = lowercase()
        return text.contains("context length") || text.contains("maximum context") ||
            text.contains("too long") || text.contains("token limit") || text.contains("context window")
    }

    private fun String.looksLikeQuota(): Boolean {
        val text = lowercase()
        return text.contains("quota") || text.contains("insufficient credit") ||
            text.contains("out of credit") || text.contains("billing")
    }

    private fun String.isPlainText(): Boolean =
        isNotBlank() && length <= 160 && !contains('{') && !contains('<')
}
