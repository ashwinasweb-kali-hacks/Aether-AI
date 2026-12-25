package com.aether.ai.data

import android.content.ContentValues
import android.database.Cursor
import java.util.UUID

data class Conversation(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pinned: Boolean,
    val temporary: Boolean,
    val model: String?
)

data class Message(
    val id: String,
    val conversationId: String,
    val role: String,
    val content: String,
    val imagePath: String?,
    val createdAt: Long,
    val tokens: Int,
    val stats: String?
)

class ConversationRepository(private val db: AetherDb) {

    fun conversations(): List<Conversation> {
        val out = ArrayList<Conversation>()
        db.db().rawQuery(
            "SELECT id,title,created_at,updated_at,pinned,temporary,model FROM conversations ORDER BY pinned DESC, updated_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) out.add(c.toConversation())
        }
        return out
    }

    fun conversation(id: String): Conversation? {
        db.db().rawQuery("SELECT id,title,created_at,updated_at,pinned,temporary,model FROM conversations WHERE id=?", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) c.toConversation() else null
        }
    }

    fun create(title: String = "New conversation", temporary: Boolean = false, model: String? = null): Conversation {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        db.db().insertOrThrow("conversations", null, ContentValues().apply {
            put("id", id)
            put("title", title)
            put("created_at", now)
            put("updated_at", now)
            put("pinned", 0)
            put("temporary", if (temporary) 1 else 0)
            put("model", model)
        })
        return Conversation(id, title, now, now, false, temporary, model)
    }

    fun rename(id: String, title: String) {
        db.db().update("conversations", ContentValues().apply { put("title", title) }, "id=?", arrayOf(id))
    }

    fun setPinned(id: String, pinned: Boolean) {
        db.db().update("conversations", ContentValues().apply { put("pinned", if (pinned) 1 else 0) }, "id=?", arrayOf(id))
    }

    fun delete(id: String) {
        db.db().delete("conversations", "id=?", arrayOf(id))
        db.db().delete("memories", "source_conversation=?", arrayOf(id))
    }

    fun markUsed(id: String) {
        db.db().update("conversations", ContentValues().apply { put("updated_at", System.currentTimeMillis()) }, "id=?", arrayOf(id))
    }

    fun searchConversations(query: String): List<Conversation> {
        val q = "%${query.replace("%", "").replace("_", "")}%"
        val out = ArrayList<Conversation>()
        db.db().rawQuery(
            """
            SELECT DISTINCT c.id,c.title,c.created_at,c.updated_at,c.pinned,c.temporary,c.model
            FROM conversations c LEFT JOIN messages m ON m.conversation_id=c.id
            WHERE c.title LIKE ? OR m.content LIKE ?
            ORDER BY c.updated_at DESC LIMIT 60
            """.trimIndent(), arrayOf(q, q)
        ).use { c -> while (c.moveToNext()) out.add(c.toConversation()) }
        return out
    }

    fun addMessage(conversationId: String, role: String, content: String, imagePath: String? = null, stats: String? = null): Message {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        db.db().insertOrThrow("messages", null, ContentValues().apply {
            put("id", id)
            put("conversation_id", conversationId)
            put("role", role)
            put("content", content)
            put("image_path", imagePath)
            put("created_at", now)
            put("tokens", 0)
            put("stats", stats)
        })
        touch(conversationId)
        return Message(id, conversationId, role, content, imagePath, now, 0, stats)
    }

    fun updateMessage(id: String, content: String) {
        db.db().update("messages", ContentValues().apply { put("content", content) }, "id=?", arrayOf(id))
    }

    fun markAutomation(id: String, stats: String = AUTOMATION_STATS) {
        db.db().update("messages", ContentValues().apply { put("stats", stats) }, "id=?", arrayOf(id))
    }

    companion object {
        const val AUTOMATION_STATS = "{\"automation\":true}"
        const val AUTOMATION_CLARIFICATION_STATS = "{\"automation\":true,\"clarification\":true}"
        const val AUTOMATION_CONFIRMATION_STATS = "{\"automation\":true,\"confirmation\":true}"
        fun isAutomation(stats: String?): Boolean = stats in setOf(AUTOMATION_STATS, AUTOMATION_CLARIFICATION_STATS, AUTOMATION_CONFIRMATION_STATS)
    }

    fun deleteMessage(id: String) {
        db.db().delete("messages", "id=?", arrayOf(id))
    }

    fun message(id: String): Message? {
        db.db().rawQuery(
            "SELECT id,conversation_id,role,content,image_path,created_at,tokens,stats FROM messages WHERE id=?",
            arrayOf(id)
        ).use { c -> return if (c.moveToFirst()) c.toMessage() else null }
    }

    fun messages(conversationId: String, limit: Int = 500): List<Message> {
        val out = ArrayList<Message>()
        db.db().rawQuery(
            """
            SELECT id,conversation_id,role,content,image_path,created_at,tokens,stats FROM (
                SELECT rowid AS insertion_order, * FROM messages WHERE conversation_id=?
                ORDER BY created_at DESC, rowid DESC LIMIT ?
            ) ORDER BY created_at ASC, insertion_order ASC
            """.trimIndent(),
            arrayOf(conversationId, limit.toString())
        ).use { c -> while (c.moveToNext()) out.add(c.toMessage()) }
        return out
    }

    private fun touch(conversationId: String) {
        val now = System.currentTimeMillis()
        db.db().update("conversations", ContentValues().apply { put("updated_at", now) }, "id=?", arrayOf(conversationId))
        // Auto-title from the first user message — but skip very short or
        // synthetic prompts (e.g. "Reply with only the word X") so they
        // don't become permanent conversation titles.
        db.db().rawQuery("SELECT title FROM conversations WHERE id=?", arrayOf(conversationId)).use { c ->
            if (c.moveToFirst() && (c.getString(0) == "New conversation")) {
                db.db().rawQuery(
                    "SELECT content FROM messages WHERE conversation_id=? AND role='user' ORDER BY created_at ASC LIMIT 1",
                    arrayOf(conversationId)
                ).use { m ->
                    if (m.moveToFirst()) {
                        val raw = m.getString(0)
                        // Skip if too short to be a meaningful title.
                        val trimmed = raw.replace('\n', ' ').trim()
                        if (trimmed.length >= 12) {
                            // Also skip the "Reply with only the word X" pattern.
                            val lower = trimmed.lowercase()
                            if (!lower.startsWith("reply with only the word ")) {
                                val t = trimmed.take(52)
                                if (t.isNotEmpty()) rename(conversationId, t)
                            }
                        }
                    }
                }
            }
        }
    }

    fun allMessagesForExport(): List<Pair<Conversation, List<Message>>> =
        conversations().map { it to messages(it.id, 10_000) }

    fun clearAll() {
        db.db().delete("messages", null, null)
        db.db().delete("conversations", null, null)
    }

    private fun Cursor.toConversation() = Conversation(
        getString(0), getString(1), getLong(2), getLong(3), getInt(4) == 1, getInt(5) == 1,
        if (isNull(6)) null else getString(6)
    )

    private fun Cursor.toMessage() = Message(
        getString(0), getString(1), getString(2), getString(3),
        if (isNull(4)) null else getString(4), getLong(5), getInt(6),
        if (isNull(7)) null else getString(7)
    )
}
