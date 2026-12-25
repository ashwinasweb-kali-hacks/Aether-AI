package com.aether.ai.memory

import com.aether.ai.engine.NativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.sqrt
import java.io.File
import java.util.LinkedHashMap

/**
 * Offline multilingual embedding engine backed by multilingual-e5-small (GGUF, Q8_0)
 * running through the same llama.cpp build as the chat model.
 *
 * e5 models are asymmetric: documents are embedded with a "passage: " prefix and
 * queries with "query: ". Vectors are L2-normalised by the native layer.
 */
class EmbeddingEngine(private val modelPathProvider: () -> String?) {

    private val mutex = Mutex()
    @Volatile private var paused = false
    @Volatile private var loadedDimensions = 384
    @Volatile
    private var handle: Long = 0L
    @Volatile
    private var lastUsed: Long = 0L

    val isModelPresent: Boolean
        get() = modelPathProvider()?.let { File(it).exists() } == true

    val isLoaded: Boolean get() = handle != 0L

    private val cache = object : LinkedHashMap<String, FloatArray>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean = size > 128
    }

    val dims: Int
        get() = loadedDimensions

    suspend fun embed(text: String, query: Boolean): FloatArray? = withContext(Dispatchers.Default) {
        if (paused || !isModelPresent) return@withContext null
        val key = (if (query) "q:" else "p:") + text
        synchronized(cache) { cache[key] }?.let { return@withContext it }

        mutex.withLock {
            if (paused) return@withLock null
            if (handle == 0L) {
                val path = modelPathProvider() ?: return@withLock null
                handle = NativeBridge.nativeLoadEmbedder(path, 2)
                if (handle != 0L) loadedDimensions = NativeBridge.nativeEmbeddingDim(handle)
            }
            if (handle == 0L) return@withLock null
            val prefixed = if (query) "query: $text" else "passage: $text"
            val vec = NativeBridge.nativeEmbed(handle, prefixed) ?: return@withLock null
            lastUsed = System.currentTimeMillis()
            synchronized(cache) { cache[key] = vec }
            vec
        }
    }

    /** Free ~130 MB when the device is under pressure / app is backgrounded. */
    suspend fun releaseIfIdle(idleMs: Long = 120_000) = mutex.withLock {
        if (handle != 0L && System.currentTimeMillis() - lastUsed > idleMs) free()
    }

    fun resume() { paused = false }
    fun pause() { paused = true }
    suspend fun unload() = mutex.withLock { free() }

    private fun free() {
        val h = handle
        handle = 0L
        synchronized(cache) { cache.clear() }
        if (h != 0L) NativeBridge.nativeFreeEmbedder(h)
    }

    companion object {
        fun cosine(a: FloatArray, b: FloatArray): Double {
            if (a.size != b.size) return 0.0
            var dot = 0.0
            var aSquared = 0.0
            var bSquared = 0.0
            for (i in a.indices) {
                val x = a[i].toDouble()
                val y = b[i].toDouble()
                dot += x * y
                aSquared += x * x
                bSquared += y * y
            }
            val norm = sqrt(aSquared * bSquared)
            return if (norm > 0) dot / norm else 0.0
        }
    }
}
