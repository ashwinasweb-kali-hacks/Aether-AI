package com.aether.ai.cloud

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.math.sqrt

/**
 * Groq Whisper Large V3 Turbo speech-to-text client for live conversation.
 *
 * Sends 16 kHz mono 16-bit PCM audio (WAV) to
 * `https://api.groq.com/openai/v1/audio/transcriptions` with `temperature=0.0`
 * and automatic language detection (Tamil, English, Hindi, mixed Tamil-English).
 * Tracks usage and rate-limit headers; throws [CloudFailure] on exhaustion or
 * unavailability so the live pipeline falls back cleanly to offline Zipformer.
 */
class GroqSttClient(
    private val credentials: CloudCredentials,
    private val limiter: RateLimiter,
    private val usage: CloudUsage? = null
) {
    private companion object {
        const val TAG = "GroqStt"
        const val BASE_URL = "https://api.groq.com/openai/v1"
        const val MODEL_ID = "whisper-large-v3-turbo"
        const val SAMPLE_RATE = 16_000
        const val MIN_SAMPLES = SAMPLE_RATE / 4 // 250 ms minimum speech audio
        const val MIN_RMS = 0.004f
        const val CONNECT_TIMEOUT_MS = 12_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_RETRIES = 2
        const val FIRST_BACKOFF_MS = 900L
        const val DEDUP_WINDOW_MS = 2_500L
    }

    @Volatile
    private var active: HttpURLConnection? = null
    private var lastTranscript: String = ""
    private var lastTranscriptAt: Long = 0L

    val hasKey: Boolean get() = credentials.isConfigured(CloudProvider.GROQ)

    fun cancel() {
        runCatching { active?.disconnect() }
        active = null
    }

    fun resetDeduplication() {
        lastTranscript = ""
        lastTranscriptAt = 0L
    }

    /**
     * Transcribe 16 kHz mono 16-bit PCM audio. Returns the trimmed transcript or null
     * when the chunk is silent/too short or duplicates the immediately preceding chunk.
     */
    suspend fun transcribe(pcm: ShortArray): String? = withContext(Dispatchers.IO) {
        if (pcm.size < MIN_SAMPLES || rms(pcm) < MIN_RMS) return@withContext null

        val key = credentials.apiKey(CloudProvider.GROQ) ?: throw CloudFailure(
            "No Groq API key stored for live mode.", CloudFailure.Kind.NO_KEY
        )
        val wav = pcmToWav(pcm)
        val durationSec = ((pcm.size.toFloat() / SAMPLE_RATE) + 0.5f).toInt().coerceAtLeast(1)
        var attempt = 0
        var backoff = FIRST_BACKOFF_MS

        while (true) {
            currentCoroutineContext().ensureActive()
            limiter.acquire()
            currentCoroutineContext().ensureActive()
            attempt++
            var connection: HttpURLConnection? = null
            try {
                connection = openTranscription(key, wav)
                active = connection
                val code = connection.responseCode
                readRate(connection)?.let { usage?.recordRate(CloudProvider.GROQ, it) }

                if (code == HttpURLConnection.HTTP_OK) {
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    usage?.record(CloudProvider.GROQ, 0, 0, audioSeconds = durationSec)
                    val text = runCatching {
                        JSONObject(body).optString("text", "").trim()
                    }.getOrElse { "" }
                    if (text.isBlank()) return@withContext null
                    return@withContext deduplicate(text)
                }

                val detail = errorBody(connection)
                when {
                    code == 429 || code == 402 -> {
                        val wait = retryAfterMillis(connection) ?: backoff
                        limiter.penalize(wait)
                        if (code == 402 || attempt > MAX_RETRIES) throw CloudFailure(
                            "Groq transcription quota exhausted.", CloudFailure.Kind.QUOTA, code
                        )
                        Log.w(TAG, "429 from Groq, retrying in ${wait}ms (attempt $attempt)")
                        delay(wait)
                        backoff *= 2
                        continue
                    }
                    code in 500..599 -> {
                        if (attempt > MAX_RETRIES) throw CloudFailure(
                            "Groq service error $code.", CloudFailure.Kind.SERVER, code
                        )
                        delay(backoff)
                        backoff *= 2
                        continue
                    }
                    code == 401 || code == 403 -> throw CloudFailure(
                        "Groq rejected the API key. Check it in Settings → Live.",
                        CloudFailure.Kind.AUTH, code
                    )
                    else -> throw CloudFailure(
                        "Groq transcription failed ($code).${detail.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}",
                        CloudFailure.Kind.REQUEST, code
                    )
                }
            } catch (timeout: SocketTimeoutException) {
                currentCoroutineContext().ensureActive()
                if (attempt > 1) throw CloudFailure(
                    "Groq transcription timed out.", CloudFailure.Kind.TIMEOUT
                )
                delay(backoff)
                backoff *= 2
            } catch (failure: CloudFailure) {
                currentCoroutineContext().ensureActive()
                throw failure
            } catch (io: IOException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Groq connection failed: ${io.message}")
                if (attempt > 1) throw CloudFailure(
                    "Cannot reach Groq. Check the connection.", CloudFailure.Kind.NETWORK
                )
                delay(backoff)
                backoff *= 2
            } finally {
                if (active === connection) active = null
                runCatching { connection?.disconnect() }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    /** Zero-audio probe against `/models` to verify key and `whisper-large-v3-turbo` availability. */
    suspend fun probe(): String = withContext(Dispatchers.IO) {
        val key = credentials.apiKey(CloudProvider.GROQ) ?: throw CloudFailure(
            "No Groq API key stored.", CloudFailure.Kind.NO_KEY
        )
        val started = System.currentTimeMillis()
        val connection = (URL("$BASE_URL/models").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = CONNECT_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("User-Agent", "AetherAI/1.0 (Android)")
        }
        try {
            val code = connection.responseCode
            val elapsed = System.currentTimeMillis() - started
            if (code == HttpURLConnection.HTTP_OK) {
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val hasModel = body.contains(MODEL_ID)
                return@withContext if (hasModel) "Connected · $MODEL_ID · ${elapsed} ms"
                else "Connected to Groq (${elapsed} ms), $MODEL_ID not listed"
            }
            val detail = errorBody(connection)
            if (code == 401 || code == 403) {
                throw CloudFailure("Groq rejected the API key (HTTP $code).", CloudFailure.Kind.AUTH, code)
            }
            throw CloudFailure("Groq check failed ($code). $detail".trim(), CloudFailure.Kind.REQUEST, code)
        } catch (io: IOException) {
            throw CloudFailure("Cannot reach Groq: ${io.message}", CloudFailure.Kind.NETWORK)
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    // ------------------------------------------------------------ internals

    private fun deduplicate(text: String): String? {
        val now = System.currentTimeMillis()
        val norm = text.lowercase().replace(Regex("\\s+"), " ").trim()
        val prev = lastTranscript.lowercase().replace(Regex("\\s+"), " ").trim()
        if (norm.isNotEmpty() && norm == prev && now - lastTranscriptAt < DEDUP_WINDOW_MS) {
            Log.d(TAG, "Dropped duplicate transcript within ${now - lastTranscriptAt}ms")
            return null
        }
        lastTranscript = text
        lastTranscriptAt = now
        return text
    }

    private fun rms(pcm: ShortArray): Float {
        var sum = 0.0
        for (s in pcm) {
            val f = s / 32768.0
            sum += f * f
        }
        return sqrt(sum / pcm.size).toFloat()
    }

    private fun openTranscription(key: String, wav: ByteArray): HttpURLConnection {
        val boundary = "AetherBoundary${System.currentTimeMillis()}"
        val connection = URL("$BASE_URL/audio/transcriptions").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $key")
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        connection.setRequestProperty("User-Agent", "AetherAI/1.0 (Android)")

        connection.outputStream.use { out ->
            out.write(("--$boundary\r\n").toByteArray())
            out.write("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n".toByteArray())
            out.write("Content-Type: audio/wav\r\n\r\n".toByteArray())
            out.write(wav)
            out.write("\r\n".toByteArray())

            out.write(("--$boundary\r\n").toByteArray())
            out.write("Content-Disposition: form-data; name=\"model\"\r\n\r\n".toByteArray())
            out.write(MODEL_ID.toByteArray())
            out.write("\r\n".toByteArray())

            out.write(("--$boundary\r\n").toByteArray())
            out.write("Content-Disposition: form-data; name=\"temperature\"\r\n\r\n".toByteArray())
            out.write("0.0\r\n".toByteArray())

            out.write(("--$boundary\r\n").toByteArray())
            out.write("Content-Disposition: form-data; name=\"response_format\"\r\n\r\n".toByteArray())
            out.write("json\r\n".toByteArray())

            out.write(("--$boundary--\r\n").toByteArray())
        }
        return connection
    }

    private fun pcmToWav(pcm: ShortArray): ByteArray {
        val byteCount = pcm.size * 2
        val totalSize = 36 + byteCount
        val baos = ByteArrayOutputStream(totalSize)
        baos.write("RIFF".toByteArray())
        baos.write(intLittleEndian(totalSize - 8))
        baos.write("WAVE".toByteArray())
        baos.write("fmt ".toByteArray())
        baos.write(intLittleEndian(16))
        baos.write(shortLittleEndian(1))
        baos.write(shortLittleEndian(1))
        baos.write(intLittleEndian(SAMPLE_RATE))
        baos.write(intLittleEndian(SAMPLE_RATE * 2))
        baos.write(shortLittleEndian(2))
        baos.write(shortLittleEndian(16))
        baos.write("data".toByteArray())
        baos.write(intLittleEndian(byteCount))
        for (sample in pcm) {
            val v = sample.toInt()
            baos.write(v and 0xFF)
            baos.write((v shr 8) and 0xFF)
        }
        return baos.toByteArray()
    }

    private fun intLittleEndian(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte()
    )

    private fun shortLittleEndian(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun readRate(connection: HttpURLConnection): ServerRate? {
        val limit = headerInt(connection, "x-ratelimit-limit-requests")
            ?: headerInt(connection, "x-ratelimit-limit") ?: return null
        val remaining = headerInt(connection, "x-ratelimit-remaining-requests")
            ?: headerInt(connection, "x-ratelimit-remaining") ?: 0
        val reset = headerInt(connection, "x-ratelimit-reset")?.toLong()
        return ServerRate(limit, remaining, reset)
    }

    private fun headerInt(connection: HttpURLConnection, name: String): Int? =
        connection.getHeaderField(name)?.trim()?.toIntOrNull()

    private fun errorBody(connection: HttpURLConnection): String {
        return runCatching {
            (connection.errorStream ?: connection.inputStream)?.bufferedReader()?.use { it.readText() }
        }.getOrNull().orEmpty().take(300)
    }

    private fun retryAfterMillis(connection: HttpURLConnection): Long? =
        connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.let { seconds ->
            (seconds * 1000).coerceIn(1_000, 60_000)
        }
}
