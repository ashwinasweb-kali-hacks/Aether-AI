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

/** One chat turn for an OpenAI-compatible endpoint. Images are base64 data URIs. */
data class CloudMessage(
    val role: String,
    val text: String,
    val imageDataUris: List<String> = emptyList()
)

/** Request budget reported by the provider's `x-ratelimit-*` headers, if any. */
data class ServerRate(val limit: Int, val remaining: Int, val resetEpochSeconds: Long?)

data class CloudReply(
    val text: String,
    val promptTokens: Int,
    val completionTokens: Int,
    val model: String,
    val elapsedMs: Long,
    val attempts: Int,
    val stop: String,
    val rate: ServerRate? = null
)

class CloudFailure(message: String, val kind: Kind, val httpCode: Int = 0) : Exception(message) {
    enum class Kind {
        NO_KEY, AUTH, RATE_LIMIT, QUOTA, MODEL, CONTEXT, TIMEOUT, NETWORK, SERVER, REQUEST, EMPTY, CANCELLED
    }
}

/**
 * Client for an OpenAI-compatible cloud endpoint (NVIDIA NIM, Inferway). One
 * instance per provider so each has its own rate limiter and cancel handle.
 *
 * Streams text deltas, retries 429/5xx with exponential backoff, honours
 * `Retry-After`, and can be cancelled by disconnecting the socket. Requests
 * always carry `enable_thinking=false`: both models otherwise stream a
 * `reasoning` block first and delay the visible answer.
 */
class CloudChatClient(
    val provider: CloudProvider,
    private val credentials: CloudCredentials,
    private val limiter: RateLimiter
) {
    private companion object {
        const val TAG = "CloudChat"
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 120_000
        const val MAX_RETRIES = 3
        const val FIRST_BACKOFF_MS = 1_200L
    }

    @Volatile
    private var active: HttpURLConnection? = null

    val hasKey: Boolean get() = credentials.isConfigured(provider)

    fun cancel() {
        runCatching { active?.disconnect() }
        active = null
    }

    suspend fun stream(
        messages: List<CloudMessage>,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        onDelta: (String) -> Unit
    ): CloudReply = withContext(Dispatchers.IO) {
        val key = credentials.apiKey(provider) ?: throw CloudFailure(
            "No ${provider.vendor} API key stored.", CloudFailure.Kind.NO_KEY
        )
        val body = requestBody(messages, maxTokens, temperature, topP)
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
                connection = open(key, body)
                active = connection
                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_OK) {
                    return@withContext readStream(connection, startedAt, attempt, onDelta)
                }

                val detail = errorMessage(connection)
                when {
                    code == 429 -> {
                        if (attempt > MAX_RETRIES) throw CloudFailure(
                            rateLimitMessage(connection), CloudFailure.Kind.RATE_LIMIT, code
                        )
                        val wait = retryAfterMillis(connection) ?: backoff
                        limiter.penalize(wait)
                        Log.w(TAG, "429 from ${provider.vendor}, retrying in ${wait}ms (attempt $attempt)")
                        delay(wait)
                        backoff *= 2
                        continue
                    }
                    code in 500..599 -> {
                        if (attempt > MAX_RETRIES) throw CloudFailure(
                            "${provider.vendor} service error $code. Try again or switch to AETHER.",
                            CloudFailure.Kind.SERVER, code
                        )
                        delay(backoff)
                        backoff *= 2
                        continue
                    }
                    code == 401 || code == 403 -> throw CloudFailure(
                        "${provider.vendor} rejected the API key. Check it in Settings → Developer.",
                        CloudFailure.Kind.AUTH, code
                    )
                    code == 402 -> throw CloudFailure(
                        "${provider.vendor} says the free quota is exhausted. Switch to AETHER or NEMETRON.",
                        CloudFailure.Kind.QUOTA, code
                    )
                    code == 404 || detail.looksLikeMissingModel() -> throw CloudFailure(
                        "${provider.vendor} does not offer ${provider.modelId}. Switch to AETHER or NEMETRON.",
                        CloudFailure.Kind.MODEL, code
                    )
                    detail.looksLikeQuota() -> throw CloudFailure(
                        "${provider.vendor} says the free quota is exhausted. Switch to AETHER or NEMETRON.",
                        CloudFailure.Kind.QUOTA, code
                    )
                    detail.looksLikeContextOverflow() -> throw CloudFailure(
                        "${provider.vendor} rejected the request because the context is too long. " +
                            "Start a new chat or switch to AETHER.",
                        CloudFailure.Kind.CONTEXT, code
                    )
                    else -> throw CloudFailure(
                        "${provider.vendor} request failed ($code)." +
                            detail.takeIf { it.isPlainText() }?.let { " $it" }.orEmpty(),
                        CloudFailure.Kind.REQUEST, code
                    )
                }
            } catch (timeout: SocketTimeoutException) {
                currentCoroutineContext().ensureActive()
                if (attempt > 1) throw CloudFailure(
                    "${provider.vendor} did not answer in time.", CloudFailure.Kind.TIMEOUT
                )
                delay(backoff)
                backoff *= 2
            } catch (failure: CloudFailure) {
                currentCoroutineContext().ensureActive()
                throw failure
            } catch (io: IOException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "${provider.vendor} connection failed: ${io.message}")
                if (attempt > 1) throw CloudFailure(
                    "Cannot reach ${provider.vendor}. Check the connection.", CloudFailure.Kind.NETWORK
                )
                delay(backoff)
                backoff *= 2
            } finally {
                if (active === connection) active = null
                runCatching { connection?.disconnect() }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw CloudFailure("${provider.vendor} request ended unexpectedly.", CloudFailure.Kind.NETWORK)
    }

    /** Compact helper used by memory extraction, document summaries and the key test. */
    suspend fun complete(
        system: String,
        user: String,
        maxTokens: Int = 400,
        temperature: Float = 0.1f
    ): String? {
        val reply = stream(
            listOf(CloudMessage("system", system), CloudMessage("user", user)),
            maxTokens,
            temperature,
            0.9f
        ) {}
        return reply.text.ifBlank { null }
    }

    suspend fun probe(): String {
        val reply = stream(
            listOf(
                CloudMessage("system", "You are a connection test. Answer with the single word ready."),
                CloudMessage("user", "Reply with exactly: ready")
            ),
            16, 0f, 1f
        ) {}
        val text = reply.text.trim()
        return if (text.isEmpty()) "Connected to ${reply.model.ifBlank { provider.modelId }} (empty answer)" else
            "Connected · ${reply.model.ifBlank { provider.modelId }} · ${reply.elapsedMs} ms"
    }

    // ------------------------------------------------------------ internals

    private fun open(key: String, body: String): HttpURLConnection {
        val connection = URL("${provider.baseUrl}/chat/completions").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $key")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "text/event-stream")
        connection.setRequestProperty("User-Agent", "AetherAI/1.0 (Android)")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return connection
    }

    private fun requestBody(
        messages: List<CloudMessage>,
        maxTokens: Int,
        temperature: Float,
        topP: Float
    ): String {
        val array = JSONArray()
        for (message in messages) {
            val entry = JSONObject().put("role", message.role)
            if (message.imageDataUris.isEmpty()) {
                entry.put("content", message.text)
            } else {
                val parts = JSONArray()
                parts.put(JSONObject().put("type", "text").put("text", message.text))
                message.imageDataUris.forEach { uri ->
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
            .put("model", provider.modelId)
            .put("messages", array)
            .put("max_tokens", maxTokens.coerceIn(1, 8192))
            .put("temperature", temperature.coerceIn(0f, 2f).toDouble())
            .put("top_p", topP.coerceIn(0f, 1f).toDouble())
            .put("stream", true)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            .apply {
                // Inferway reports token usage only when asked; NVIDIA always does.
                if (provider == CloudProvider.INFERWAY) {
                    put("stream_options", JSONObject().put("include_usage", true))
                }
            }
            .toString()
    }

    private fun readStream(
        connection: HttpURLConnection,
        startedAt: Long,
        attempt: Int,
        onDelta: (String) -> Unit
    ): CloudReply {
        val builder = StringBuilder()
        var promptTokens = 0
        var completionTokens = 0
        var model = provider.modelId
        var stop = "stop"
        var reasoningOnly = false
        val reader = connection.inputStream.bufferedReader(Charsets.UTF_8)
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.substring(5).trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") break
                val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                model = (chunk.opt("model") as? String)?.ifBlank { model } ?: model
                chunk.optJSONObject("usage")?.let { usage ->
                    promptTokens = usage.optInt("prompt_tokens", promptTokens)
                    completionTokens = usage.optInt("completion_tokens", completionTokens)
                }
                val choices = chunk.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val choice = choices.optJSONObject(0) ?: continue
                (choice.opt("finish_reason") as? String)?.takeIf { it.isNotBlank() }?.let { stop = it }
                val delta = choice.optJSONObject("delta") ?: continue
                if (!delta.has("content") && delta.has("reasoning_content")) reasoningOnly = true
                val piece = delta.opt("content") as? String ?: continue
                if (piece.isEmpty()) continue
                builder.append(piece)
                onDelta(piece)
            }
        } finally {
            runCatching { reader.close() }
        }
        val text = builder.toString()
        if (text.isBlank()) {
            throw CloudFailure(
                if (reasoningOnly) "${provider.vendor} returned only reasoning, not an answer."
                else "${provider.vendor} returned an empty reply.",
                CloudFailure.Kind.EMPTY
            )
        }
        val elapsed = System.currentTimeMillis() - startedAt
        return CloudReply(
            text = text,
            promptTokens = promptTokens,
            completionTokens = if (completionTokens > 0) completionTokens else (text.length / 4).coerceAtLeast(1),
            model = model,
            elapsedMs = elapsed,
            attempts = attempt,
            stop = stop,
            rate = readRate(connection)
        )
    }

    private fun readRate(connection: HttpURLConnection): ServerRate? {
        val limit = headerInt(connection, "x-ratelimit-limit") ?: return null
        val remaining = headerInt(connection, "x-ratelimit-remaining") ?: 0
        val reset = headerInt(connection, "x-ratelimit-reset")?.toLong()
        return ServerRate(limit, remaining, reset)
    }

    private fun headerInt(connection: HttpURLConnection, name: String): Int? =
        connection.getHeaderField(name)?.trim()?.toIntOrNull()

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
        return "${provider.vendor} rate limit reached.$suffix Wait a moment, or switch to AETHER."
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

    private fun String.looksLikeMissingModel(): Boolean {
        val text = lowercase()
        return text.contains("model not found") || text.contains("model does not exist") ||
            text.contains("unknown model") || text.contains("invalid model")
    }

    /** Server details are only shown when they read like a sentence, not JSON. */
    private fun String.isPlainText(): Boolean =
        isNotBlank() && length <= 160 && !contains('{') && !contains('<')
}
