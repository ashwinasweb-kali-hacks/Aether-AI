package com.aether.ai.memory

import android.content.ContentValues
import android.database.Cursor
import android.util.Log
import com.aether.ai.data.AetherDb
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.exp
import kotlin.math.sqrt

data class MemoryRecord(
    val id: String,
    val category: String,
    val content: String,
    val createdAt: Long,
    val lastAccessed: Long,
    val lastUpdated: Long,
    val importance: Double,
    val confidence: Double,
    val retrievalCount: Int,
    val sensitivity: String,
    val confirmed: Boolean,
    val pinned: Boolean,
    val status: String,
    val version: Int,
    val entities: String,
    val userProvided: Boolean,
    val sourceConversation: String?,
    val sourceMessage: String?,
    val similarity: Double = 0.0,
    val score: Double = 0.0
)

data class GraphEdge(
    val src: String,
    val dst: String,
    val relation: String,
    val weight: Double,
    val confidence: Double,
    val evidence: String
)

data class Procedure(
    val id: String,
    val name: String,
    val trigger: String,
    val steps: String,
    val useCount: Int,
    val enabled: Boolean
)

data class PendingAction(
    val id: String,
    val description: String,
    val payload: String,
    val createdAt: Long,
    val expiresAt: Long?
)

data class VisualRecord(
    val id: String,
    val imagePath: String?,
    val description: String,
    val ocrText: String,
    val conversationId: String?,
    val createdAt: Long
)

/**
 * Local memory store. Structurally: one row per memory + FTS5 lexical index +
 * int8-quantised embedding column + entities/graph tables + visual/procedural/
 * working-memory tables.
 */
class MemoryStore(private val db: AetherDb) {

    companion object {
        private const val TAG = "MemoryStore"
        private val RECALL_STOP_WORDS = setOf(
            "about", "and", "answer", "can", "could", "does", "for", "from", "have",
            "hello", "how", "just", "only", "please", "remember", "reply", "say",
            "tell", "that", "the", "their", "them", "there", "this", "was", "were",
            "what", "when", "where", "which", "who", "will", "with", "word", "would",
            "you", "your", "user"
        )
        val CATEGORIES = listOf(
            "semantic", "episodic", "long_term", "procedural",
            "associative", "visual", "working", "short_term"
        )
    }

    private val crypto = MemoryCrypto()
    private val fts = db.ftsAvailable()

    // ------------------------------------------------------------ write

    fun insert(
        category: String,
        content: String,
        embedding: FloatArray?,
        importance: Double = 0.5,
        confidence: Double = 0.6,
        sensitivity: String = "normal",
        confirmed: Boolean = false,
        userProvided: Boolean = false,
        sourceConversation: String? = null,
        sourceMessage: String? = null,
        entities: List<String> = emptyList(),
        pinned: Boolean = false
    ): String? {
        val normalized = normalize(content)
        if (normalized.isEmpty()) return null
        if (!userProvided && isDeletedFingerprint(normalized)) return null

        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val enc = if (sensitivity == "sensitive") crypto.encrypt(content) else content
        val vec = embedding?.let { encodeVector(it) }

        val cv = ContentValues().apply {
            put("id", id)
            put("category", category)
            put("content", enc)
            put("normalized", normalized.take(4000))
            put("embedding", vec?.first)
            put("embedding_scale", vec?.second)
            put("dims", embedding?.size ?: 0)
            put("source_conversation", sourceConversation)
            put("source_message", sourceMessage)
            put("created_at", now)
            put("last_accessed", now)
            put("last_updated", now)
            put("importance", importance.coerceIn(0.0, 1.0))
            put("confidence", confidence.coerceIn(0.0, 1.0))
            put("sensitivity", sensitivity)
            put("confirmed", if (confirmed) 1 else 0)
            put("pinned", if (pinned) 1 else 0)
            put("status", "active")
            put("version", 1)
            put("entities", entities.joinToString(","))
            put("user_provided", if (userProvided) 1 else 0)
        }
        val rowId = db.db().insert("memories", null, cv)
        if (rowId < 0) return null

        entities.forEach { name ->
            val eid = upsertEntity(name, guessEntityType(name))
            linkMemoryEntity(id, eid)
            entities.filter { it != name }.forEach { other ->
                addEdge(name, other, "co_occurs", 0.3, 0.4, "memory:$id")
            }
        }
        return id
    }

    fun update(id: String, newContent: String?, embedding: FloatArray?, reason: String = "user_edit") {
        val record = get(id) ?: return
        if (newContent != null) {
            db.db().insert("memory_history", null, ContentValues().apply {
                put("memory_id", id)
                put("content", record.content)
                put("version", record.version)
                put("changed_at", System.currentTimeMillis())
                put("reason", reason)
            })
            val enc = if (record.sensitivity == "sensitive") crypto.encrypt(newContent) else newContent
            val vec = embedding?.let { encodeVector(it) }
            db.db().update("memories", ContentValues().apply {
                put("content", enc)
                put("normalized", normalize(newContent).take(4000))
                put("last_updated", System.currentTimeMillis())
                put("version", record.version + 1)
                if (vec != null) {
                    put("embedding", vec.first)
                    put("embedding_scale", vec.second)
                    put("dims", embedding.size)
                }
            }, "id=?", arrayOf(id))
        }
    }

    fun supersede(oldId: String, newId: String) {
        db.db().update("memories", ContentValues().apply {
            put("status", "superseded")
            put("valid_to", System.currentTimeMillis())
        }, "id=?", arrayOf(oldId))
        val old = get(oldId)
        if (old != null) addEdge(newId, oldId, "supersedes", 0.8, 0.7, "conflict_resolution")
    }

    fun setPinned(id: String, pinned: Boolean) {
        db.db().update("memories", ContentValues().apply { put("pinned", if (pinned) 1 else 0) }, "id=?", arrayOf(id))
    }

    fun setConfirmed(id: String) {
        db.db().update("memories", ContentValues().apply { put("confirmed", 1) }, "id=?", arrayOf(id))
    }

    fun delete(id: String) {
        val record = get(id) ?: return
        val fp = sha256(normalize(record.content))
        db.db().insertWithOnConflict("deleted_fingerprints", null, ContentValues().apply {
            put("fingerprint", fp)
            put("deleted_at", System.currentTimeMillis())
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
        db.db().delete("memory_entities", "memory_id=?", arrayOf(id))
        db.db().delete("memories", "id=?", arrayOf(id))
    }

    fun clearAll() {
        db.db().delete("memory_entities", null, null)
        db.db().delete("edges", null, null)
        db.db().delete("entities", null, null)
        db.db().delete("memory_history", null, null)
        db.db().delete("visual_memory", null, null)
        db.db().delete("procedures", null, null)
        db.db().delete("pending_actions", null, null)
        db.db().delete("memories", null, null)
    }

    // ------------------------------------------------------------ read

    fun get(id: String): MemoryRecord? {
        db.db().rawQuery("SELECT * FROM memories WHERE id=?", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) c.toRecord() else null
        }
    }

    fun recent(limit: Int = 200, category: String? = null): List<MemoryRecord> {
        val sql = if (category == null)
            "SELECT * FROM memories WHERE status='active' ORDER BY pinned DESC, last_updated DESC LIMIT ?"
        else
            "SELECT * FROM memories WHERE status='active' AND category=? ORDER BY pinned DESC, last_updated DESC LIMIT ?"
        val args = if (category == null) arrayOf(limit.toString()) else arrayOf(category, limit.toString())
        val out = ArrayList<MemoryRecord>()
        db.db().rawQuery(sql, args).use { c -> while (c.moveToNext()) out.add(c.toRecord()) }
        return out
    }

    fun searchText(query: String, limit: Int = 60): List<MemoryRecord> {
        val out = ArrayList<MemoryRecord>()
        if (fts) {
            val ftsQuery = buildFtsQuery(query)
            if (ftsQuery.isNotEmpty()) {
                try {
                    db.db().rawQuery(
                        """
                        SELECT m.* FROM memory_fts f JOIN memories m ON m.rowid = f.rowid
                        WHERE memory_fts MATCH ? AND m.status='active'
                        ORDER BY bm25(memory_fts) LIMIT ?
                        """.trimIndent(), arrayOf(ftsQuery, limit.toString())
                    ).use { c -> while (c.moveToNext()) out.add(c.toRecord()) }
                } catch (t: Throwable) {
                    Log.w(TAG, "FTS query failed: ${t.message}")
                }
            }
        }
        if (out.isEmpty()) {
            db.db().rawQuery(
                "SELECT * FROM memories WHERE status='active' AND normalized LIKE ? ORDER BY pinned DESC, last_updated DESC LIMIT ?",
                arrayOf("%${query.lowercase().take(80)}%", limit.toString())
            ).use { c -> while (c.moveToNext()) out.add(c.toRecord()) }
        }
        return out
    }

    /**
     * Hybrid retrieval from text matches and a bounded semantic candidate pool.
     */
    fun hybridSearch(
        query: String,
        queryEmbedding: FloatArray?,
        limit: Int = 8,
        categories: Set<String>? = null,
        conversationId: String? = null,
        includeOtherConversations: Boolean = true
    ): List<MemoryRecord> {
        val candidates = LinkedHashMap<String, MemoryRecord>()
        if (!includeOtherConversations && conversationId == null) return emptyList()

        val terms = recallTerms(query).take(24).toSet()
        if (terms.isEmpty()) return emptyList()
        val scope = if (includeOtherConversations) "" else " AND source_conversation=?"
        val scopeArgs = if (includeOtherConversations) emptyArray() else arrayOf(requireNotNull(conversationId))
        val matches = terms.joinToString(" OR ") { "normalized LIKE ?" }
        db.db().rawQuery(
            "SELECT * FROM memories WHERE status='active'$scope AND ($matches) ORDER BY last_updated DESC LIMIT 120",
            scopeArgs + terms.map { "%$it%" }
        ).use { c -> while (c.moveToNext()) c.toRecord().let { candidates[it.id] = it } }

        if (queryEmbedding != null) {
            db.db().rawQuery(
                "SELECT * FROM memories WHERE status='active'$scope ORDER BY last_updated DESC LIMIT 800",
                scopeArgs
            ).use { c -> while (c.moveToNext()) c.toRecord().let { candidates.putIfAbsent(it.id, it) } }
        }

        val now = System.currentTimeMillis()
        val scored = ArrayList<MemoryRecord>()
        for (r in candidates.values) {
            if (categories != null && r.category !in categories) continue
            if (r.sensitivity == "sensitive" && !r.confirmed) continue
            val lexical = recallTerms(decrypt(r)).count { it in terms }
            val sim = if (queryEmbedding != null) {
                val vec = loadEmbedding(r.id)
                if (vec != null) EmbeddingEngine.cosine(queryEmbedding, vec).coerceAtLeast(0.0) else 0.0
            } else 0.0
            if (lexical == 0 && sim < 0.86) continue
            val ageDays = (now - r.lastUpdated) / 86_400_000.0
            val recency = exp(-ageDays / 90.0)
            val freq = (r.retrievalCount.coerceAtMost(20) / 20.0)
            val score = 0.52 * sim + 0.32 * lexical / terms.size + 0.18 * r.importance + 0.12 * recency + 0.10 * r.confidence + 0.04 * freq +
                (if (r.pinned) 0.08 else 0.0) + (if (r.confirmed) 0.04 else 0.0)
            scored.add(r.copy(similarity = sim, score = score))
        }
        scored.sortByDescending { it.score }

        // Diversity: no more than 50% of results from a single category.
        val cap = (limit / 2).coerceAtLeast(1)
        val perCat = HashMap<String, Int>()
        val picked = ArrayList<MemoryRecord>()
        for (r in scored) {
            val n = perCat[r.category] ?: 0
            if (n >= cap && picked.size >= limit / 2) continue
            perCat[r.category] = n + 1
            picked.add(r)
            if (picked.size >= limit) break
        }
        return picked
    }

    private fun recallTerms(text: String): Set<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 3 && it !in RECALL_STOP_WORDS }.toSet()

    fun markAccessed(ids: List<String>) {
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis()
        val dbx = db.db()
        dbx.beginTransaction()
        try {
            ids.forEach {
                dbx.execSQL("UPDATE memories SET last_accessed=?, retrieval_count=retrieval_count+1 WHERE id=?", arrayOf<Any>(now, it))
            }
            dbx.setTransactionSuccessful()
        } finally {
            dbx.endTransaction()
        }
    }

    fun loadEmbedding(id: String): FloatArray? = loadEmbeddingByMemoryId(id)

    private fun loadEmbeddingByMemoryId(id: String): FloatArray? {
        db.db().rawQuery("SELECT embedding, embedding_scale, dims FROM memories WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return decodeVector(c.getBlob(0), c.getDouble(1).toFloat(), c.getInt(2))
        }
        return null
    }

    // ------------------------------------------------------------ graph

    fun upsertEntity(name: String, type: String): Long {
        val now = System.currentTimeMillis()
        db.db().insertWithOnConflict("entities", null, ContentValues().apply {
            put("name", name)
            put("type", type)
            put("created_at", now)
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
        db.db().rawQuery("SELECT id FROM entities WHERE name=? AND type=?", arrayOf(name, type)).use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return -1
    }

    private fun linkMemoryEntity(memoryId: String, entityId: Long) {
        if (entityId < 0) return
        db.db().insertWithOnConflict("memory_entities", null, ContentValues().apply {
            put("memory_id", memoryId)
            put("entity_id", entityId)
        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun addEdge(src: String, dst: String, relation: String, weight: Double = 0.5, confidence: Double = 0.5, evidence: String = "") {
        if (src.isBlank() || dst.isBlank() || src == dst) return
        val now = System.currentTimeMillis()
        val existing = db.db().rawQuery(
            "SELECT weight, confidence FROM edges WHERE src=? AND dst=? AND relation=?", arrayOf(src, dst, relation)
        ).use { c -> if (c.moveToFirst()) c.getDouble(0) to c.getDouble(1) else null }
        if (existing == null) {
            db.db().insert("edges", null, ContentValues().apply {
                put("src", src); put("dst", dst); put("relation", relation)
                put("weight", weight); put("confidence", confidence); put("evidence", evidence)
                put("created_at", now); put("updated_at", now)
            })
        } else {
            // Reinforcement, bounded at 1.0.
            val w = (existing.first + 0.15 * (1 - existing.first)).coerceAtMost(1.0)
            val cf = (existing.second + 0.1 * (1 - existing.second)).coerceAtMost(1.0)
            db.db().update("edges", ContentValues().apply {
                put("weight", w); put("confidence", cf); put("updated_at", now)
                if (evidence.isNotBlank()) put("evidence", evidence)
            }, "src=? AND dst=? AND relation=?", arrayOf(src, dst, relation))
        }
    }

    fun neighbors(name: String, hops: Int = 1, limit: Int = 24): List<GraphEdge> {
        val out = ArrayList<GraphEdge>()
        var frontier = setOf(name)
        val seen = hashSetOf(name)
        repeat(hops) {
            if (frontier.isEmpty() || out.size >= limit) return@repeat
            val placeholders = frontier.joinToString(",") { "?" }
            val args = frontier.toTypedArray()
            db.db().rawQuery(
                "SELECT src,dst,relation,weight,confidence,evidence FROM edges WHERE src IN ($placeholders) OR dst IN ($placeholders) ORDER BY weight DESC LIMIT ?",
                args + args + arrayOf((limit - out.size).toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val e = GraphEdge(c.getString(0), c.getString(1), c.getString(2), c.getDouble(3), c.getDouble(4), c.getString(5))
                    out.add(e)
                    seen.add(e.src); seen.add(e.dst)
                }
            }
            frontier = seen - frontier
        }
        return out.distinctBy { listOf(it.src, it.dst, it.relation) }.take(limit)
    }

    fun decayAssociations(factor: Double = 0.98) {
        db.db().execSQL("UPDATE edges SET weight = max(0.05, weight * ?)", arrayOf(factor))
        db.db().execSQL("DELETE FROM edges WHERE weight < 0.06 AND confidence < 0.3")
    }

    fun edgesFor(entity: String): List<GraphEdge> = neighbors(entity, 1, 50)

    // ------------------------------------------------------------ procedures / working memory

    fun saveProcedure(name: String, trigger: String, steps: String): String {
        val id = UUID.randomUUID().toString()
        db.db().insert("procedures", null, ContentValues().apply {
            put("id", id); put("name", name); put("trigger_text", trigger)
            put("steps", steps); put("created_at", System.currentTimeMillis()); put("use_count", 0)
            put("enabled", 1)
        })
        return id
    }

    fun procedures(): List<Procedure> {
        val out = ArrayList<Procedure>()
        db.db().rawQuery("SELECT id,name,trigger_text,steps,use_count,enabled FROM procedures ORDER BY use_count DESC", null).use { c ->
            while (c.moveToNext()) out.add(Procedure(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4), c.getInt(5) == 1))
        }
        return out
    }

    fun matchProcedure(query: String): Procedure? {
        val q = query.lowercase()
        return procedures().firstOrNull { p ->
            p.enabled && (p.trigger.lowercase().split(',').any { it.isNotBlank() && q.contains(it.trim().lowercase()) })
        }
    }

    fun bumpProcedure(id: String) {
        db.db().execSQL("UPDATE procedures SET use_count=use_count+1 WHERE id=?", arrayOf(id))
    }

    fun addPending(description: String, payload: String, ttlMs: Long = 10 * 60_000): String {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        db.db().insert("pending_actions", null, ContentValues().apply {
            put("id", id); put("description", description); put("payload", payload)
            put("created_at", now); put("expires_at", now + ttlMs); put("resolved", 0)
        })
        return id
    }

    fun pending(): PendingAction? {
        val now = System.currentTimeMillis()
        db.db().rawQuery(
            "SELECT id,description,payload,created_at,expires_at FROM pending_actions WHERE resolved=0 AND (expires_at IS NULL OR expires_at > ?) ORDER BY created_at DESC LIMIT 1",
            arrayOf(now.toString())
        ).use { c ->
            if (c.moveToFirst()) return PendingAction(c.getString(0), c.getString(1), c.getString(2), c.getLong(3), if (c.isNull(4)) null else c.getLong(4))
        }
        return null
    }

    fun resolvePending(id: String) {
        db.db().update("pending_actions", ContentValues().apply { put("resolved", 1) }, "id=?", arrayOf(id))
    }

    // ------------------------------------------------------------ visual memory

    fun addVisual(imagePath: String?, description: String, ocr: String, imageEmbedding: FloatArray?, conversationId: String?): String {
        val id = UUID.randomUUID().toString()
        val vec = imageEmbedding?.let { encodeVector(it) }
        db.db().insert("visual_memory", null, ContentValues().apply {
            put("id", id); put("image_path", imagePath); put("description", description)
            put("ocr_text", ocr); put("embedding", vec?.first); put("embedding_scale", vec?.second)
            put("dims", imageEmbedding?.size ?: 0); put("conversation_id", conversationId)
            put("created_at", System.currentTimeMillis()); put("keep_original", if (imagePath != null) 1 else 0)
        })
        insert(
            category = "visual",
            content = "Image: $description" + (if (ocr.isNotBlank()) " (text in image: ${ocr.take(300)})" else ""),
            embedding = imageEmbedding,
            importance = 0.55,
            confidence = 0.75,
            sourceConversation = conversationId,
            entities = emptyList()
        )
        return id
    }

    fun visual(limit: Int = 40): List<VisualRecord> {
        val out = ArrayList<VisualRecord>()
        db.db().rawQuery(
            "SELECT id,image_path,description,ocr_text,conversation_id,created_at FROM visual_memory ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(VisualRecord(c.getString(0), if (c.isNull(1)) null else c.getString(1), c.getString(2), c.getString(3), if (c.isNull(4)) null else c.getString(4), c.getLong(5)))
        }
        return out
    }

    // ------------------------------------------------------------ stats

    fun stats(): Map<String, Int> {
        val m = LinkedHashMap<String, Int>()
        m["total"] = count("SELECT COUNT(*) FROM memories WHERE status='active'")
        CATEGORIES.forEach { cat ->
            m[cat] = count("SELECT COUNT(*) FROM memories WHERE status='active' AND category=?", arrayOf(cat))
        }
        m["superseded"] = count("SELECT COUNT(*) FROM memories WHERE status='superseded'")
        m["entities"] = count("SELECT COUNT(*) FROM entities")
        m["edges"] = count("SELECT COUNT(*) FROM edges")
        m["visual"] = count("SELECT COUNT(*) FROM visual_memory")
        m["procedures"] = count("SELECT COUNT(*) FROM procedures")
        m["pending"] = count("SELECT COUNT(*) FROM pending_actions WHERE resolved=0")
        return m
    }

    fun databaseSizeBytes(): Long = db.db().path?.let { java.io.File(it).length() } ?: 0L

    fun count(sql: String, args: Array<String>? = null): Int =
        db.db().rawQuery(sql, args).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun history(id: String): List<Pair<Int, String>> {
        val out = ArrayList<Pair<Int, String>>()
        db.db().rawQuery("SELECT version, content FROM memory_history WHERE memory_id=? ORDER BY version DESC", arrayOf(id)).use { c ->
            while (c.moveToNext()) out.add(c.getInt(0) to c.getString(1))
        }
        return out
    }

    // ------------------------------------------------------------ helpers

    fun decrypt(record: MemoryRecord): String = crypto.decrypt(record.content)

    fun normalize(text: String): String = text.lowercase().replace(Regex("\\s+"), " ").trim()

    private fun isDeletedFingerprint(normalized: String): Boolean {
        db.db().rawQuery("SELECT 1 FROM deleted_fingerprints WHERE fingerprint=?", arrayOf(sha256(normalized))).use {
            return it.moveToFirst()
        }
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun buildFtsQuery(query: String): String =
        query.lowercase().replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .split(Regex("\\s+")).filter { it.length > 1 }.distinct().take(8)
            .joinToString(" OR ") { "\"$it\"" }

    private fun encodeVector(v: FloatArray): Pair<ByteArray, Float> {
        var max = 1e-9f
        for (x in v) max = maxOf(max, kotlin.math.abs(x))
        val scale = max / 127f
        val out = ByteArray(v.size)
        for (i in v.indices) out[i] = (v[i] / scale).toInt().coerceIn(-127, 127).toByte()
        return out to scale
    }

    private fun decodeVector(bytes: ByteArray, scale: Float, dims: Int): FloatArray? {
        if (dims <= 0 || bytes.size != dims) return null
        val out = FloatArray(dims)
        for (i in 0 until dims) out[i] = bytes[i] * scale
        // Re-normalise after quantisation.
        var n = 0.0
        for (x in out) n += x.toDouble() * x
        n = sqrt(n)
        if (n > 1e-9) for (i in 0 until dims) out[i] = (out[i] / n).toFloat()
        return out
    }

    private fun guessEntityType(name: String): String = when {
        name.firstOrNull()?.isUpperCase() == true -> "person_or_place"
        else -> "concept"
    }

    private fun Cursor.toRecord() = MemoryRecord(
        id = getString(getColumnIndexOrThrow("id")),
        category = getString(getColumnIndexOrThrow("category")),
        content = getString(getColumnIndexOrThrow("content")),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        lastAccessed = getLong(getColumnIndexOrThrow("last_accessed")),
        lastUpdated = getLong(getColumnIndexOrThrow("last_updated")),
        importance = getDouble(getColumnIndexOrThrow("importance")),
        confidence = getDouble(getColumnIndexOrThrow("confidence")),
        retrievalCount = getInt(getColumnIndexOrThrow("retrieval_count")),
        sensitivity = getString(getColumnIndexOrThrow("sensitivity")),
        confirmed = getInt(getColumnIndexOrThrow("confirmed")) == 1,
        pinned = getInt(getColumnIndexOrThrow("pinned")) == 1,
        status = getString(getColumnIndexOrThrow("status")),
        version = getInt(getColumnIndexOrThrow("version")),
        entities = getString(getColumnIndexOrThrow("entities")),
        userProvided = getInt(getColumnIndexOrThrow("user_provided")) == 1,
        sourceConversation = getString(getColumnIndexOrThrow("source_conversation")),
        sourceMessage = getString(getColumnIndexOrThrow("source_message"))
    )
}
