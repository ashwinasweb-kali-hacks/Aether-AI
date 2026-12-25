package com.aether.ai.di

import android.content.Context
import com.aether.ai.chat.ChatBackend
import com.aether.ai.cloud.CloudChatClient
import com.aether.ai.cloud.CloudCredentials
import com.aether.ai.cloud.CloudProvider
import com.aether.ai.cloud.CloudUsage
import com.aether.ai.cloud.GroqSttClient
import com.aether.ai.cloud.RateLimiter
import com.aether.ai.data.AetherDb
import com.aether.ai.data.ConversationRepository
import com.aether.ai.data.SettingsStore
import com.aether.ai.engine.ModelManager
import com.aether.ai.memory.EmbeddingEngine
import com.aether.ai.memory.MemoryOrchestrator
import com.aether.ai.memory.MemoryStore
import com.aether.ai.voice.VoiceController

/**
 * Manual dependency graph. One instance per process. Local inference, storage
 * and memory stay on the phone; the cloud clients are optional chat brains that
 * reuse the same memory service.
 */
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val automation = com.aether.ai.automation.AutomationEngine(appContext)

    val settings: SettingsStore = SettingsStore(appContext)
    val db: AetherDb = AetherDb.get(appContext)
    val conversations: ConversationRepository = ConversationRepository(db)
    val attachments = com.aether.ai.documents.AttachmentStore(appContext, db)
    val memoryStore: MemoryStore = MemoryStore(db)

    val modelManager: ModelManager = ModelManager(appContext, settings)
    val engine = modelManager.engine
    val embedder: EmbeddingEngine = EmbeddingEngine { modelManager.findDefaultEmbedder()?.absolutePath }

    val credentials: CloudCredentials = CloudCredentials(appContext)
    val cloudUsage: CloudUsage = CloudUsage(appContext)
    val nvidiaLimiter: RateLimiter = RateLimiter(settings.nvidiaRpm)
    val inferwayLimiter: RateLimiter = RateLimiter(settings.inferwayRpm)
    val groqLimiter: RateLimiter = RateLimiter(settings.groqRpm)
    val nemotron: CloudChatClient = CloudChatClient(CloudProvider.NVIDIA, credentials, nvidiaLimiter)
    val inferway: CloudChatClient = CloudChatClient(CloudProvider.INFERWAY, credentials, inferwayLimiter)
    val groqStt: GroqSttClient = GroqSttClient(credentials, groqLimiter, cloudUsage)

    fun cloudClient(provider: CloudProvider): CloudChatClient? = when (provider) {
        CloudProvider.NVIDIA -> nemotron
        CloudProvider.INFERWAY -> inferway
        CloudProvider.GROQ -> null
    }

    fun cloudLimiter(provider: CloudProvider): RateLimiter = when (provider) {
        CloudProvider.NVIDIA -> nvidiaLimiter
        CloudProvider.INFERWAY -> inferwayLimiter
        CloudProvider.GROQ -> groqLimiter
    }

    /** Client for the backend the user selected, or null for AETHER. */
    fun cloudClientFor(backend: ChatBackend): CloudChatClient? =
        backend.provider?.let(::cloudClient)

    val memory: MemoryOrchestrator = MemoryOrchestrator(memoryStore, embedder, settings, { engine }) {
        system, prompt, maxTokens ->
        // Memory extraction follows the selected cloud brain; AETHER never
        // reaches this lambda because the local engine is loaded in that mode.
        val client = cloudClientFor(ChatBackend.from(settings.chatBackend))
        if (client?.hasKey == true) {
            runCatching { client.complete(system, prompt, maxTokens) }.getOrNull()
        } else {
            null
        }
    }
    val voice: VoiceController = VoiceController(appContext, settings)
    val aiRuntime = com.aether.ai.engine.AiRuntime(this)
}
