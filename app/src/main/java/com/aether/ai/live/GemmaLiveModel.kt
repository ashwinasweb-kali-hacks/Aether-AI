package com.aether.ai.live

import android.graphics.Bitmap
import android.util.Log
import com.aether.ai.engine.VisionImage
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(ExperimentalApi::class)
internal class GemmaLiveModel {
    private val operations = Mutex()
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val cancellationLock = Any()
    private var engine: Engine? = null
    private var activeConversation: Conversation? = null

    suspend fun open(model: File, cache: File, allowGpu: Boolean) = withContext(worker) {
        operations.withLock {
            check(engine == null)
            val cpu = Backend.CPU(threadCount = 4)
            val backends = if (allowGpu) listOf(Backend.GPU(), cpu) else listOf(cpu)
            var failure: Exception? = null
            for (backend in backends) {
                currentCoroutineContext().ensureActive()
                val candidate = Engine(EngineConfig(
                    modelPath = model.absolutePath,
                    backend = backend,
                    visionBackend = cpu,
                    maxNumTokens = 4096,
                    maxNumImages = 2,
                    cacheDir = cache.absolutePath
                ))
                val priorBudget = ExperimentalFlags.visualTokenBudget
                ExperimentalFlags.visualTokenBudget = 280
                try {
                    candidate.initialize()
                    currentCoroutineContext().ensureActive()
                    engine = candidate
                    Log.i("AetherGemma", "Gemma Live initialized with ${backend.javaClass.simpleName}")
                    return@withLock
                } catch (e: kotlinx.coroutines.CancellationException) {
                    runCatching { candidate.close() }
                    throw e
                } catch (e: Exception) {
                    runCatching { candidate.close() }
                    Log.w("AetherGemma", "Gemma setup failed with ${backend.javaClass.simpleName}", e)
                    failure = e
                } finally {
                    ExperimentalFlags.visualTokenBudget = priorBudget
                }
            }
            throw IllegalStateException("Gemma could not start on this device.", failure)
        }
    }

    suspend fun generate(
        system: String,
        history: List<Pair<String, String>>,
        text: String,
        images: List<VisionImage>,
        maxTokens: Int,
        visualTokens: Int = 280,
        onToken: (String) -> Unit
    ) = withContext(worker) {
        operations.withLock {
            val loaded = checkNotNull(engine) { "Gemma is still starting." }
            val prior = history.dropWhile { it.first != "user" }.map { (role, content) ->
                if (role == "user") Message.user(content) else Message.model(content)
            }
            loaded.createConversation(ConversationConfig(
                systemInstruction = Contents.of(system),
                initialMessages = prior,
                samplerConfig = SamplerConfig(topK = 32, topP = .90, temperature = .45),
                maxOutputToken = maxTokens,
                thinkingConfig = ThinkingConfig(enableThinking = false)
            )).use { conversation ->
                val input = Contents.of(images.map { Content.ImageBytes(encode(it)) } + Content.Text(text))
                val priorBudget = ExperimentalFlags.visualTokenBudget
                if (images.isNotEmpty()) ExperimentalFlags.visualTokenBudget = visualTokens
                synchronized(cancellationLock) { activeConversation = conversation }
                try {
                    stream(conversation, input, onToken)
                } finally {
                    synchronized(cancellationLock) { activeConversation = null }
                    ExperimentalFlags.visualTokenBudget = priorBudget
                }
            }
        }
    }

    private suspend fun stream(conversation: Conversation, input: Contents, onToken: (String) -> Unit) {
        val tokens = Channel<String>(Channel.UNLIMITED)
        val finished = CompletableDeferred<Unit>()
        conversation.sendMessageAsync(input, object : MessageCallback {
            override fun onMessage(message: Message) {
                message.contents.contents.filterIsInstance<Content.Text>().forEach { tokens.trySend(it.text) }
            }

            override fun onDone() {
                finished.complete(Unit)
                tokens.close()
            }

            override fun onError(throwable: Throwable) {
                finished.complete(Unit)
                tokens.close(throwable)
            }
        })
        try {
            for (token in tokens) onToken(token)
        } finally {
            // The SDK Flow wrapper does not stop its native task when collection is cancelled.
            // Keep the conversation alive until the native callback acknowledges cancellation.
            if (!finished.isCompleted) {
                runCatching { conversation.cancelProcess() }
                withContext(NonCancellable) { finished.await() }
            }
            tokens.cancel()
        }
    }

    fun cancel() {
        synchronized(cancellationLock) { runCatching { activeConversation?.cancelProcess() } }
    }

    suspend fun close() = withContext(worker) {
        operations.withLock {
            val loaded = engine ?: return@withLock
            engine = null
            loaded.close()
            Log.i("AetherGemma", "Gemma Live resources released")
        }
    }

    private fun encode(image: VisionImage): ByteArray {
        val bitmap = Bitmap.createBitmap(image.pixels, image.width, image.height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) { "Could not prepare the Live frame." }
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
