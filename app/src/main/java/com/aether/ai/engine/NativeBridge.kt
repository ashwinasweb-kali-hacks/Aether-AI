package com.aether.ai.engine

/**
 * Thin JNI surface. All heavy calls must stay off the main thread.
 */
object NativeBridge {
    init {
        System.loadLibrary("aether")
        nativeInit()
    }

    external fun nativeInit()
    external fun nativeVersion(): String

    external fun nativeLoadModel(
        path: String,
        mmproj: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        progress: Any?
    ): Long

    external fun nativeFreeModel(handle: Long)
    external fun nativeModelInfo(handle: Long): String
    external fun nativeChatTemplate(handle: Long): String
    external fun nativeApplyTemplate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
        addAssistant: Boolean
    ): String

    external fun nativeCountTokens(handle: Long, text: String): Int

    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        minP: Float,
        seed: Int,
        callback: Any?
    ): String

    external fun nativeGenerateImages(
        handle: Long,
        prompt: String,
        argb: Array<IntArray>,
        dimensions: IntArray,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        minP: Float,
        seed: Int,
        callback: Any?
    ): String

    external fun nativeCancel(handle: Long)
    external fun nativeBlockGeneration(handle: Long)
    external fun nativeResetContext(handle: Long)

    external fun nativeLoadEmbedder(path: String, threads: Int): Long
    external fun nativeFreeEmbedder(handle: Long)
    external fun nativeEmbeddingDim(handle: Long): Int
    external fun nativeEmbed(handle: Long, text: String): FloatArray?
}
