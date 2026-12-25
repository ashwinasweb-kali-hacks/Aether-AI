package com.aether.ai.engine

import android.os.Build
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Incremental UTF-8 decoder: llama.cpp emits raw token bytes that may split a
 * multi-byte sequence across tokens.
 */
class Utf8StreamDecoder {
    private val pending = ByteArrayOutputStream()

    fun feed(bytes: ByteArray): String {
        pending.write(bytes)
        val buf = pending.toByteArray()
        var cut = buf.size
        var i = buf.size - 1
        var cont = 0
        while (i >= 0 && cont < 4) {
            val b = buf[i].toInt() and 0xFF
            if (b and 0xC0 == 0x80) {
                cont++
                i--
            } else {
                val need = when {
                    b and 0x80 == 0x00 -> 1
                    b and 0xE0 == 0xC0 -> 2
                    b and 0xF0 == 0xE0 -> 3
                    b and 0xF8 == 0xF0 -> 4
                    else -> 1
                }
                if (need > 1 && cont < need - 1) cut = i else cut = i + need
                break
            }
        }
        if (cut < 0) cut = 0
        if (cut > buf.size) cut = buf.size
        pending.reset()
        if (cut < buf.size) pending.write(buf, cut, buf.size - cut)
        return String(buf, 0, cut, Charsets.UTF_8)
    }

    fun flush(): String {
        val s = String(pending.toByteArray(), Charsets.UTF_8)
        pending.reset()
        return s
    }
}

data class SamplingParams(
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val topK: Int = 40,
    val minP: Float = 0.05f,
    val maxTokens: Int = 1024,
    val seed: Int = 0
)

data class GenerationStats(
    val promptMs: Double,
    val genMs: Double,
    val promptTokens: Int,
    val genTokens: Int,
    val stop: String
) {
    val tokensPerSecond: Double get() = if (genMs > 0) genTokens * 1000.0 / genMs else 0.0
    val promptTokensPerSecond: Double get() = if (promptMs > 0) promptTokens * 1000.0 / promptMs else 0.0
}

class ModelInfo(
    val desc: String,
    val nParams: Double,
    val sizeBytes: Long,
    val nCtxTrain: Int,
    val nEmbd: Int,
    val nLayer: Int,
    val vision: Boolean,
    val hasChatTemplate: Boolean
)

data class VisionImage(val pixels: IntArray, val width: Int, val height: Int)

class LlamaEngine {
    private val operations = ReentrantLock(true)
    private val lifetime = Any()
    @Volatile private var paused = false

    fun resume() { paused = false }

    fun requestShutdown() {
        paused = true
        synchronized(lifetime) {
            if (handle != 0L) NativeBridge.nativeBlockGeneration(handle)
        }
    }
    @Volatile
    private var handle: Long = 0L

    val isLoaded: Boolean get() = handle != 0L
    var contextLength: Int = 4096
        private set

    @Volatile
    var info: ModelInfo? = null
        private set

    @Volatile
    var lastStats: GenerationStats? = null
        private set

    object ProgressSink {
        @JvmStatic
        var onProgress: ((Float) -> Boolean)? = null
    }

    @Suppress("unused")
    private object JniProgress {
        @JvmStatic
        fun onProgress(fraction: Float): Boolean = ProgressSink.onProgress?.invoke(fraction) ?: false
    }

    @Suppress("unused")
    private inner class TokenSink(private val onToken: (String) -> Unit) {
        private val decoder = Utf8StreamDecoder()
        fun onToken(bytes: ByteArray) {
            val s = decoder.feed(bytes)
            if (s.isNotEmpty()) onToken(s)
        }
        fun flush(): String = decoder.flush()
    }

    suspend fun load(
        path: String,
        mmproj: String = "",
        nCtx: Int = 4096,
        nThreads: Int = defaultThreads(),
        nBatch: Int = 512,
        onProgress: (Float) -> Unit = {}
    ): Result<ModelInfo> = withContext(Dispatchers.IO) { operations.withLock {
        if (paused) return@withLock Result.failure(IllegalStateException("AI is stopped"))
        try {
            unload()
            ProgressSink.onProgress = { fraction ->
                if (!paused) onProgress(fraction)
                !paused
            }
            val h = NativeBridge.nativeLoadModel(path, mmproj, nCtx, nThreads, nBatch, JniProgress)
            ProgressSink.onProgress = null
            if (h == 0L) return@withLock Result.failure(IllegalStateException("Model load failed"))
            if (paused) {
                NativeBridge.nativeFreeModel(h)
                return@withLock Result.failure(IllegalStateException("AI is stopped"))
            }
            contextLength = nCtx
            handle = h
            info = parseInfo(NativeBridge.nativeModelInfo(h))
            Result.success(info!!)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            ProgressSink.onProgress = null
        }
    } }

    fun unload() = operations.withLock {
        val h = synchronized(lifetime) {
            val previous = handle
            handle = 0L
            info = null
            previous
        }
        if (h != 0L) NativeBridge.nativeFreeModel(h)
    }

    fun chatTemplate(): String = operations.withLock {
        if (handle != 0L && !paused) NativeBridge.nativeChatTemplate(handle) else ""
    }

    fun applyTemplate(messages: List<Pair<String, String>>, addAssistant: Boolean = true): String = operations.withLock {
        if (handle == 0L || paused) return@withLock ""
        NativeBridge.nativeApplyTemplate(
            handle,
            messages.map { it.first }.toTypedArray(),
            messages.map { it.second }.toTypedArray(),
            addAssistant
        )
    }

    fun countTokens(text: String): Int = operations.withLock {
        if (handle != 0L && !paused) NativeBridge.nativeCountTokens(handle, text) else -1
    }

    fun cancel() = synchronized(lifetime) {
        if (handle != 0L) NativeBridge.nativeCancel(handle)
    }

    fun resetContext() = operations.withLock {
        if (handle != 0L) NativeBridge.nativeResetContext(handle)
    }

    fun generate(
        prompt: String,
        params: SamplingParams,
        images: List<VisionImage> = emptyList(),
        onToken: (String) -> Unit
    ): Result<GenerationStats> = operations.withLock {
        if (handle == 0L || paused) return@withLock Result.failure(IllegalStateException("ERROR:NO_MODEL"))
        val sink = TokenSink(onToken)
        val raw = if (images.isNotEmpty()) {
            NativeBridge.nativeGenerateImages(
                handle, prompt, images.map { it.pixels }.toTypedArray(),
                images.flatMap { listOf(it.width, it.height) }.toIntArray(),
                params.maxTokens, params.temperature, params.topP, params.topK, params.minP,
                params.seed, sink
            )
        } else {
            NativeBridge.nativeGenerate(
                handle, prompt, params.maxTokens, params.temperature, params.topP, params.topK,
                params.minP, params.seed, sink
            )
        }
        val tail = sink.flush()
        if (tail.isNotEmpty()) onToken(tail)
        if (raw.startsWith("ERROR:")) return@withLock Result.failure(EngineException(raw))
        try {
            val stats = parseStats(raw)
            lastStats = stats
            Result.success(stats)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun parseStats(json: String): GenerationStats {
        fun num(key: String): Double =
            Regex("\"$key\":(-?[0-9.]+)").find(json)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val stop = Regex("\"stop\":\"([^\"]*)\"").find(json)?.groupValues?.get(1) ?: "?"
        return GenerationStats(
            promptMs = num("promptMs"),
            genMs = num("genMs"),
            promptTokens = num("promptTokens").toInt(),
            genTokens = num("genTokens").toInt(),
            stop = stop
        )
    }

    private fun parseInfo(json: String): ModelInfo {
        fun str(key: String): String = Regex("\"$key\":\"([^\"]*)\"").find(json)?.groupValues?.get(1) ?: ""
        fun num(key: String): Double = Regex("\"$key\":(-?[0-9.eE+]+)").find(json)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        fun bool(key: String): Boolean = json.contains("\"$key\":true")
        return ModelInfo(
            desc = str("desc"),
            nParams = num("nParams"),
            sizeBytes = num("sizeBytes").toLong(),
            nCtxTrain = num("nCtxTrain").toInt(),
            nEmbd = num("nEmbd").toInt(),
            nLayer = num("nLayer").toInt(),
            vision = bool("vision"),
            hasChatTemplate = bool("chatTemplate")
        )
    }

    companion object {
        fun defaultThreads(): Int {
            val cores = Runtime.getRuntime().availableProcessors()
            // Snapdragon 7+ Gen 3: 1 prime + 3 performance + 4 efficiency. Prefer the big cluster.
            return (cores / 2).coerceIn(3, 6)
        }

        fun socModel(): String = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
    }
}

class EngineException(message: String) : Exception(message)
