package com.aether.ai.memory

import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.aether.ai.cloud.PiiGuard
import com.aether.ai.data.SettingsStore
import com.aether.ai.engine.LlamaEngine
import com.aether.ai.engine.SamplingParams
import org.json.JSONArray
import java.util.UUID

/**
 * Memory orchestration: retrieval -> context building -> post-turn extraction ->
 * conflict resolution -> consolidation. Storage and retrieval are model
 * independent: the local engine is preferred and the optional cloud generator is
 * used only when the local model is released (NEMETRON chat mode).
 */
class MemoryOrchestrator(
    private val store: MemoryStore,
    private val embedder: EmbeddingEngine,
    private val settings: SettingsStore,
    private val engineProvider: () -> LlamaEngine,
    private val cloudGenerator: (suspend (system: String, prompt: String, maxTokens: Int) -> String?)? = null
) {
    companion object {
        private const val TAG = "MemoryOrchestrator"
        private const val MAX_CONTEXT_TOKENS = 900
        private val OUTPUT_REQUEST = Regex(
            """^(?:please\s+)?(?:reply|respond|answer|say|print|output|return)\s+(?:with\s+)?(?:only|just|exactly)\b""",
            RegexOption.IGNORE_CASE
        )
        private val QUESTION_START = Regex(
            """^(?:what|who|where|when|which|why|how|is|are|do|does|did|can|could|would|will|have|has)\b""",
            RegexOption.IGNORE_CASE
        )
    }

    data class RetrievedContext(
        val block: String,
        val items: List<MemoryRecord>,
        val approxTokens: Int,
        val hadEmbeddings: Boolean
    )

    // ------------------------------------------------------------- retrieval

    /**
     * Hybrid retrieval + a compact prompt block. Returns an empty block when
     * memory is disabled or nothing relevant exists. [excludeSensitive] is set
     * for cloud turns so confirmed sensitive records never leave the phone.
     */
    suspend fun retrieve(query: String, conversationId: String?, excludeSensitive: Boolean = false): RetrievedContext {
        if (!settings.memoryEnabled || query.isBlank()) return RetrievedContext("", emptyList(), 0, false)

        val qvec = embedder.embed(query, query = true)
        val candidates = store.hybridSearch(
            query, qvec, limit = 6, conversationId = conversationId,
            includeOtherConversations = settings.crossConversationRecall
        )
        if (candidates.isEmpty()) return RetrievedContext("", emptyList(), 0, false)

        val sb = StringBuilder()
        sb.append("Known context about the user (retrieved from long-term memory):\n")
        val chosen = ArrayList<MemoryRecord>()
        var approx = 0
        for (r in candidates) {
            val text = store.decrypt(r)
            if (r.sensitivity == "sensitive" && (!r.confirmed || excludeSensitive)) continue
            val label = when (r.category) {
                "semantic" -> "Fact"
                "episodic" -> "Event"
                "long_term" -> "Goal"
                "procedural" -> "Preference/How-to"
                "associative" -> "Relationship"
                "visual" -> "Seen"
                "working" -> "Working"
                "short_term" -> "Recent"
                else -> "Note"
            }
            val line = "- [$label] $text"
            val tok = (line.length / 4) + 1
            if (approx + tok > MAX_CONTEXT_TOKENS) continue
            sb.append(line).append('\n')
            approx += tok
            chosen.add(r)
        }
        if (chosen.isEmpty()) return RetrievedContext("", emptyList(), 0, qvec != null)
        store.markAccessed(chosen.map { it.id })
        sb.append("\nThese records are background facts. Follow the latest user message.\n")
        return RetrievedContext(sb.toString(), chosen, approx, qvec != null)
    }

    // ------------------------------------------------------------- extraction

    data class Candidate(
        val category: String,
        val content: String,
        val importance: Double,
        val confidence: Double
    )

    /**
     * Extracts durable memories from a completed turn and stores them.
     * Returns how many were written (0 when memory is off or the model output
     * was unusable — this never invents records).
     */
    suspend fun extractFromTurn(
        userText: String,
        conversationId: String,
        messageId: String?,
        generateFacts: (suspend (system: String, prompt: String) -> String)? = null
    ): Int {
        if (!settings.memoryEnabled || !settings.autoExtraction) return 0
        if (userText.isBlank() || isTransientRequest(userText)) return 0
        val system = MemoryPrompts.EXTRACTION_SYSTEM
        val request = MemoryPrompts.extractionUser(userText)
        val output = when {
            generateFacts != null -> generateFacts(system, request)
            else -> generateLocalOrCloud(system, request, maxTokens = 400) ?: return 0
        }
        val candidates = parseCandidates(output)
        if (candidates.isEmpty()) return 0

        var written = 0
        for (c in candidates) {
            val vec = embedder.embed(c.content, query = false)
            val duplicate = findNearDuplicate(vec, c.content, conversationId)
            if (duplicate != null) {
                when (resolveConflict(duplicate, c)) {
                    Conflict.DUPLICATE -> {
                        store.setConfirmed(duplicate.id)
                    }
                    Conflict.UPDATE -> {
                        val id = store.insert(
                            category = c.category,
                            content = c.content,
                            embedding = vec,
                            importance = c.importance,
                            confidence = c.confidence,
                            sourceConversation = conversationId,
                            sourceMessage = messageId,
                            entities = extractEntities(c.content)
                        )
                        if (id != null) {
                            store.supersede(duplicate.id, id)
                            written++
                        }
                    }
                    Conflict.CONTRADICT -> {
                        // Keep both, flag for the user; retrieval shows both.
                        val id = store.insert(
                            category = c.category,
                            content = c.content,
                            embedding = vec,
                            importance = c.importance,
                            confidence = (c.confidence * 0.7),
                            sourceConversation = conversationId,
                            sourceMessage = messageId,
                            entities = extractEntities(c.content)
                        )
                        if (id != null) {
                            store.addEdge(id, duplicate.id, "conflicts_with", 0.5, 0.5, "auto")
                            written++
                        }
                    }
                    Conflict.UNRELATED -> {
                        // Similarity was misleading; store as a separate memory.
                        if (store.insert(
                                category = c.category,
                                content = c.content,
                                embedding = vec,
                                importance = c.importance,
                                confidence = c.confidence,
                                sourceConversation = conversationId,
                                sourceMessage = messageId,
                                entities = extractEntities(c.content)
                            ) != null
                        ) written++
                    }
                }
            } else {
                val id = store.insert(
                    category = c.category,
                    content = c.content,
                    embedding = vec,
                    importance = c.importance,
                    confidence = c.confidence,
                    sourceConversation = conversationId,
                    sourceMessage = messageId,
                    entities = extractEntities(c.content)
                )
                if (id != null) written++
            }
        }
        Log.i(TAG, "extracted $written memories from turn (${candidates.size} candidates)")
        return written
    }

    /**
     * Local model first; the cloud model only when the local engine is released.
     * Cloud requests are redacted because extraction includes the user's words.
     */
    private suspend fun generateLocalOrCloud(
        system: String,
        request: String,
        maxTokens: Int,
        temperature: Float = 0.1f
    ): String? {
        val engine = engineProvider()
        if (engine.isLoaded) {
            val prompt = engine.applyTemplate(
                listOf("system" to system, "user" to request),
                addAssistant = true
            )
            if (prompt.isBlank()) return null
            val sb = StringBuilder()
            val res = engine.generate(
                prompt,
                SamplingParams(temperature = temperature, topP = 0.9f, topK = 20, minP = 0.02f, maxTokens = maxTokens)
            ) { sb.append(it) }
            if (res.isFailure) {
                Log.w(TAG, "local generation failed: ${res.exceptionOrNull()?.message}")
                return null
            }
            return sb.toString()
        }
        val cloud = cloudGenerator ?: return null
        return cloud(system, PiiGuard.redact(request), maxTokens)
    }

    private fun findNearDuplicate(vec: FloatArray?, content: String, conversationId: String): MemoryRecord? {
        val pool = store.recent(600)
        var best: MemoryRecord? = null
        var bestScore = 0.0
        for (r in pool) {
            if (r.category == "visual") continue
            if (r.sensitivity == "sensitive" && !r.confirmed) continue
            if (!settings.crossConversationRecall && r.sourceConversation != conversationId) continue
            if (normalize(store.decrypt(r)) == normalize(content)) return r
            if (vec == null) continue
            val rv = store.loadEmbedding(r.id) ?: continue
            val sim = EmbeddingEngine.cosine(vec, rv)
            if (sim > bestScore) {
                bestScore = sim
                best = r
            }
        }
        return if (bestScore >= 0.90) best else null
    }

    private enum class Conflict { DUPLICATE, UPDATE, CONTRADICT, UNRELATED }

    private suspend fun resolveConflict(existing: MemoryRecord, candidate: Candidate): Conflict {
        val oldText = store.decrypt(existing)
        // Cheap path: near-identical text is a duplicate.
        if (normalize(oldText) == normalize(candidate.content)) return Conflict.DUPLICATE

        val answer = generateLocalOrCloud(
            MemoryPrompts.CONFLICT_SYSTEM,
            MemoryPrompts.conflictUser(oldText, candidate.content),
            maxTokens = 8,
            temperature = 0f
        )?.substringAfterLast("</think>")?.trim()?.uppercase() ?: return Conflict.UNRELATED
        return when {
            answer.contains("DUPLICATE") -> Conflict.DUPLICATE
            answer.contains("UPDATE") -> Conflict.UPDATE
            answer.contains("CONTRADICT") -> Conflict.CONTRADICT
            else -> Conflict.UNRELATED
        }
    }

    // ------------------------------------------------------------- consolidation

    data class ConsolidationReport(
        val merged: Int,
        val expired: Int,
        val edgesDecayed: Boolean,
        val notes: String
    )

    /**
     * Runs locally (called by WorkManager): expiry, dedupe/merge, graph decay.
     */
    suspend fun consolidate(): ConsolidationReport {
        if (!settings.consolidationEnabled) return ConsolidationReport(0, 0, false, "disabled")

        var merged = 0
        var expired = 0

        // Expire short-term / working memories.
        val now = System.currentTimeMillis()
        for (r in store.recent(2000)) {
            currentCoroutineContext().ensureActive()
            if (r.pinned) continue
            val age = now - r.lastUpdated
            val ttl = when (r.category) {
                "short_term" -> 3L * 86_400_000
                "working" -> 36L * 3_600_000
                else -> Long.MAX_VALUE
            }
            if (age > ttl) {
                store.delete(r.id)
                expired++
            }
        }

        // Merge near-duplicates within the same category.
        val engine = engineProvider()
        val pool = store.recent(800).filter { !it.pinned && it.status == "active" }
        val used = HashSet<String>()
        for (i in pool.indices) {
            currentCoroutineContext().ensureActive()
            val a = pool[i]
            if (a.id in used) continue
            val av = store.loadEmbedding(a.id) ?: continue
            val group = arrayListOf(a)
            for (j in i + 1 until pool.size) {
                val b = pool[j]
                if (b.id in used || b.category != a.category) continue
                val bv = store.loadEmbedding(b.id) ?: continue
                if (EmbeddingEngine.cosine(av, bv) > 0.95) group.add(b)
            }
            if (group.size < 2) continue
            group.forEach { used.add(it.id) }

            if (engine.isLoaded && group.size <= 4) {
                val texts = group.map { store.decrypt(it) }
                val prompt = engine.applyTemplate(
                    listOf(
                        "system" to MemoryPrompts.CONSOLIDATION_SYSTEM,
                        "user" to MemoryPrompts.consolidationUser(texts)
                    ),
                    addAssistant = true
                )
                val sb = StringBuilder()
                val res = engine.generate(
                    prompt,
                    SamplingParams(temperature = 0.1f, topP = 0.9f, topK = 20, minP = 0.02f, maxTokens = 300)
                ) { sb.append(it) }
                val mergedTexts = if (res.isSuccess) parseStringArray(sb.toString()) else emptyList()
                if (mergedTexts.isNotEmpty()) {
                    // Keep the strongest row, rewrite it, remove the rest.
                    val keeper = group.maxByOrNull { it.importance }!!
                    val newText = mergedTexts.joinToString(" ")
                    val vec = embedder.embed(newText, query = false)
                    store.update(keeper.id, newText, vec, reason = "consolidation")
                    group.filter { it.id != keeper.id }.forEach { store.delete(it.id) }
                    merged += group.size - 1
                }
            } else {
                // No model available: do a lossless text join instead of deleting.
                val keeper = group.maxByOrNull { it.importance }!!
                val joined = group.map { store.decrypt(it) }.distinct().joinToString(" ")
                val vec = embedder.embed(joined, query = false)
                store.update(keeper.id, joined, vec, reason = "consolidation_no_model")
                group.filter { it.id != keeper.id }.forEach { store.delete(it.id) }
                merged += group.size - 1
            }
            if (merged > 40) break
        }

        store.decayAssociations()
        val notes = buildString {
            append("merged=").append(merged)
            append(", expired=").append(expired)
            append(", embeddings=").append(if (embedder.isLoaded) "loaded" else "cold")
        }
        Log.i(TAG, "consolidation finished: $notes")
        return ConsolidationReport(merged, expired, true, notes)
    }

    // ------------------------------------------------------------- parsing

    private fun parseCandidates(raw: String): List<Candidate> {
        val json = extractJsonArray(raw) ?: return emptyList()
        val out = ArrayList<Candidate>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val category = o.optString("category", "").lowercase()
                val content = o.optString("content", "").trim()
                if (content.length < 6 || content.length > 500) continue
                if (category !in MemoryStore.CATEGORIES) continue
                if (category == "visual" || category == "working" || category == "short_term") continue
                val importance = o.optDouble("importance", 0.5).coerceIn(0.0, 1.0)
                val confidence = o.optDouble("confidence", 0.6).coerceIn(0.0, 1.0)
                if (confidence < 0.3) continue
                if (looksLikeNoise(content)) continue
                out.add(Candidate(category, content, importance, confidence))
                if (out.size >= 8) break
            }
        } catch (t: Throwable) {
            Log.w(TAG, "candidate JSON parse failed: ${t.message}")
        }
        return out
    }

    private fun isTransientRequest(text: String): Boolean {
        val message = text.trim()
        if (OUTPUT_REQUEST.containsMatchIn(message)) {
            // An output request can be followed by a separate personal statement.
            val remainder = message.substringAfter('.', "").trim()
            return remainder.isEmpty()
        }
        val questionEnd = message.indexOf('?')
        if (questionEnd < 0 || !QUESTION_START.containsMatchIn(message)) return false
        val remainder = message.substring(questionEnd + 1).trim()
        return remainder.isEmpty() || OUTPUT_REQUEST.containsMatchIn(remainder)
    }

    private fun parseStringArray(raw: String): List<String> {
        val json = extractJsonArray(raw) ?: return emptyList()
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { s -> s.length > 4 } }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    private fun extractJsonArray(raw: String): String? {
        val answer = raw.substringAfterLast("</think>")
        val start = answer.indexOf('[')
        val end = answer.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return answer.substring(start, end + 1)
    }

    private fun looksLikeNoise(content: String): Boolean {
        val l = content.lowercase()
        val noise = listOf("as an ai", "i cannot", "here is", "json", "example", "the assistant")
        return noise.any { l.contains(it) }
    }

    private fun normalize(s: String) = s.lowercase().replace(Regex("\\s+"), " ").trim()

    /** Lightweight entity hinting without a model: capitalised words + known relations. */
    fun extractEntities(content: String): List<String> {
        val words = content.split(Regex("[^\\p{L}\\p{N}']+"))
        val ents = LinkedHashSet<String>()
        for (w in words) {
            if (w.length < 2) continue
            val first = w.firstOrNull() ?: continue
            if (first.isUpperCase() && w !in setOf("The", "A", "An", "I", "My", "User")) {
                ents.add(w)
            }
        }
        return ents.take(8).toList()
    }

    /** Stable id for working memory rows. */
    fun workingId(): String = UUID.randomUUID().toString()

    suspend fun deleteAll() {
        store.clearAll()
    }
}
