package com.aether.ai.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log

/**
 * Single local SQLite database: conversations, messages, the 8-type cognitive
 * memory store, knowledge graph, visual memory and working-memory state.
 * All data stays on device.
 */
class AetherDb(context: Context) : SQLiteOpenHelper(context.applicationContext, NAME, null, VERSION) {

    companion object {
        const val NAME = "aether.db"
        const val VERSION = 1
        private const val TAG = "AetherDb"

        @Volatile
        private var instance: AetherDb? = null

        fun get(context: Context): AetherDb =
            instance ?: synchronized(this) {
                instance ?: AetherDb(context).also { instance = it }
            }
    }

    fun db(): SQLiteDatabase = writableDatabase

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE conversations(
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                model TEXT,
                temporary INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE messages(
                id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                image_path TEXT,
                created_at INTEGER NOT NULL,
                tokens INTEGER NOT NULL DEFAULT 0,
                stats TEXT,
                FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_messages_conv ON messages(conversation_id, created_at)")

        db.execSQL(
            """
            CREATE TABLE memories(
                id TEXT PRIMARY KEY,
                category TEXT NOT NULL,
                content TEXT NOT NULL,
                normalized TEXT NOT NULL,
                embedding BLOB,
                embedding_scale REAL,
                dims INTEGER NOT NULL DEFAULT 0,
                source_conversation TEXT,
                source_message TEXT,
                created_at INTEGER NOT NULL,
                last_accessed INTEGER NOT NULL,
                last_updated INTEGER NOT NULL,
                importance REAL NOT NULL DEFAULT 0.5,
                confidence REAL NOT NULL DEFAULT 0.6,
                retrieval_count INTEGER NOT NULL DEFAULT 0,
                sensitivity TEXT NOT NULL DEFAULT 'normal',
                confirmed INTEGER NOT NULL DEFAULT 0,
                pinned INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'active',
                valid_from INTEGER,
                valid_to INTEGER,
                version INTEGER NOT NULL DEFAULT 1,
                entities TEXT NOT NULL DEFAULT '',
                user_provided INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_mem_cat ON memories(category, status)")
        db.execSQL("CREATE INDEX idx_mem_updated ON memories(last_updated)")

        db.execSQL(
            """
            CREATE TABLE memory_history(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                memory_id TEXT NOT NULL,
                content TEXT NOT NULL,
                version INTEGER NOT NULL,
                changed_at INTEGER NOT NULL,
                reason TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE entities(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                type TEXT NOT NULL DEFAULT 'thing',
                created_at INTEGER NOT NULL,
                UNIQUE(name, type)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE edges(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                src TEXT NOT NULL,
                dst TEXT NOT NULL,
                relation TEXT NOT NULL,
                weight REAL NOT NULL DEFAULT 0.5,
                confidence REAL NOT NULL DEFAULT 0.5,
                evidence TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                UNIQUE(src, dst, relation)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_edges_src ON edges(src)")
        db.execSQL("CREATE INDEX idx_edges_dst ON edges(dst)")

        db.execSQL(
            """
            CREATE TABLE memory_entities(
                memory_id TEXT NOT NULL,
                entity_id INTEGER NOT NULL,
                PRIMARY KEY(memory_id, entity_id)
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE procedures(
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                trigger_text TEXT NOT NULL,
                steps TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                use_count INTEGER NOT NULL DEFAULT 0,
                enabled INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )

        // Working memory: pending confirmations / unfinished tasks.
        db.execSQL(
            """
            CREATE TABLE pending_actions(
                id TEXT PRIMARY KEY,
                description TEXT NOT NULL,
                payload TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                expires_at INTEGER,
                resolved INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        // Visual memory: description + OCR for previously shared images.
        db.execSQL(
            """
            CREATE TABLE visual_memory(
                id TEXT PRIMARY KEY,
                image_path TEXT,
                description TEXT NOT NULL,
                ocr_text TEXT NOT NULL DEFAULT '',
                embedding BLOB,
                embedding_scale REAL,
                dims INTEGER NOT NULL DEFAULT 0,
                conversation_id TEXT,
                created_at INTEGER NOT NULL,
                keep_original INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        // Deleted-memory fingerprints so consolidation cannot silently relearn them.
        db.execSQL(
            """
            CREATE TABLE deleted_fingerprints(
                fingerprint TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE kv(
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )

        try {
            db.execSQL(
                "CREATE VIRTUAL TABLE memory_fts USING fts5(content, category, entities, content='memories', content_rowid='rowid')"
            )
            db.execSQL(
                """
                CREATE TRIGGER memory_ai AFTER INSERT ON memories BEGIN
                    INSERT INTO memory_fts(rowid, content, category, entities)
                    VALUES (new.rowid, new.content, new.category, new.entities);
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER memory_ad AFTER DELETE ON memories BEGIN
                    INSERT INTO memory_fts(memory_fts, rowid, content, category, entities)
                    VALUES ('delete', old.rowid, old.content, old.category, old.entities);
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER memory_au AFTER UPDATE ON memories BEGIN
                    INSERT INTO memory_fts(memory_fts, rowid, content, category, entities)
                    VALUES ('delete', old.rowid, old.content, old.category, old.entities);
                    INSERT INTO memory_fts(rowid, content, category, entities)
                    VALUES (new.rowid, new.content, new.category, new.entities);
                END
                """.trimIndent()
            )
        } catch (t: Throwable) {
            Log.w(TAG, "FTS5 unavailable, falling back to LIKE search", t)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1: initial schema. Future migrations append here, never destructive.
        Log.i(TAG, "onUpgrade $oldVersion -> $newVersion")
    }

    /** Cheap integrity verification used by the reliability layer. */
    fun integrityOk(): Boolean = try {
        readableDatabase.rawQuery("PRAGMA quick_check", null).use { c ->
            c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)
        }
    } catch (t: Throwable) {
        false
    }

    fun ftsAvailable(): Boolean = try {
        readableDatabase.rawQuery("SELECT count(*) FROM memory_fts", null).use { it.moveToFirst() }
        true
    } catch (t: Throwable) {
        false
    }

    fun putKv(key: String, value: String) {
        writableDatabase.execSQL(
            "INSERT INTO kv(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v",
            arrayOf(key, value)
        )
    }

    fun getKv(key: String): String? =
        readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
}
