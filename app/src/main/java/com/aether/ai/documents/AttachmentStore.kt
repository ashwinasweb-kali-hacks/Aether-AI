package com.aether.ai.documents

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import com.aether.ai.data.AetherDb
import com.aether.ai.engine.VisionImage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.UUID

class PendingFile internal constructor(
    val id: String,
    val name: String,
    val thumbnail: Bitmap?,
    internal val file: File,
    internal val parsed: ParsedDocument?
)

data class DocumentContext(
    val excerpts: String,
    val images: List<VisionImage>,
    val imageSources: List<String>,
    val textSources: List<String> = emptyList()
)

internal data class SummaryBatch(val evidence: String, val sources: List<String>)
internal data class SummaryPlan(val batches: List<SummaryBatch>, val complete: Boolean)

class AttachmentStore(private val context: Context, private val database: AetherDb) {
    private val folder by lazy { File(context.filesDir, "chat-attachments").apply { mkdirs() } }
    private val parser = DocumentParser(context)
    private val fts by lazy {
        val db = database.db()
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS chat_files (
                id TEXT PRIMARY KEY, message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                name TEXT NOT NULL, file TEXT NOT NULL, kind TEXT NOT NULL, pages INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS chat_files_msg ON chat_files(message_id)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS chat_file_chunks (
                id INTEGER PRIMARY KEY, file_id TEXT NOT NULL REFERENCES chat_files(id) ON DELETE CASCADE,
                locator TEXT NOT NULL, page INTEGER NOT NULL, body TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS chat_chunks_file ON chat_file_chunks(file_id)")
        try {
            db.beginTransaction()
            try {
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS chat_file_search USING fts5(body, content='chat_file_chunks', content_rowid='id')")
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS chat_chunk_insert AFTER INSERT ON chat_file_chunks BEGIN
                        INSERT INTO chat_file_search(rowid,body) VALUES (new.id,new.body);
                    END
                """.trimIndent())
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS chat_chunk_delete AFTER DELETE ON chat_file_chunks BEGIN
                        INSERT INTO chat_file_search(chat_file_search,rowid,body) VALUES ('delete',old.id,old.body);
                    END
                """.trimIndent())
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: android.database.sqlite.SQLiteException) {
            false
        }
    }

    suspend fun stage(uri: Uri, camera: Boolean = false): PendingFile {
        val resolver = context.contentResolver
        val name = if (camera) "Camera photo.jpg" else {
            val displayName = if (uri.scheme == "content") resolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) else null } else null
            displayName ?: uri.lastPathSegment.orEmpty()
        }
        val safeName = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\p{Cntrl}]"), "").take(160)
        val extension = safeName.substringAfterLast('.', "").lowercase()
        val image = extension in setOf("jpg", "jpeg", "png", "webp", "heic", "heif")
        require(image || extension in setOf("pdf", "docx", "xlsx", "pptx", "txt", "md", "markdown", "csv", "json", "html", "htm")) {
            "Unsupported attachment format."
        }
        val id = UUID.randomUUID().toString()
        val file = File(folder, "$id.$extension")
        try {
            requireNotNull(resolver.openInputStream(uri)) { "Cannot open attachment." }.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var length = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        length += count
                        require(length <= 32L * 1024 * 1024) { "Attachments are limited to 32 MB." }
                        output.write(buffer, 0, count)
                    }
                    require(length > 0) { "The attachment is empty." }
                }
            }
            return if (image) PendingFile(id, safeName, decode(file, 192), file, null)
            else PendingFile(id, safeName, null, file, parser.parse(file, extension))
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    private fun decode(file: File, max: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        val size = info.size
        val scale = (max.toFloat() / maxOf(size.width, size.height)).coerceAtMost(1f)
        decoder.setTargetSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    fun discard(file: PendingFile) {
        file.file.delete()
    }

    fun prepare() { fts }

    internal fun save(messageId: String, files: List<PendingFile>) {
        if (files.isEmpty()) return
        val db = database.db()
        fts
        for (file in files) {
            val parsed = file.parsed
            db.insertOrThrow("chat_files", null, ContentValues().apply {
                put("id", file.id)
                put("message_id", messageId)
                put("name", file.name)
                put("file", file.file.name)
                put("kind", if (parsed == null) "image" else "document")
                put("pages", parsed?.pages ?: 0)
            })
            for (section in parsed?.sections.orEmpty()) {
                val parts = chunks(section.text)
                for ((index, body) in parts.withIndex()) {
                    db.insertOrThrow("chat_file_chunks", null, ContentValues().apply {
                        put("file_id", file.id)
                        put("locator", if (parts.size == 1) section.locator else "${section.locator}, part ${index + 1}")
                        put("page", section.page)
                        put("body", body)
                    })
                }
            }
        }
    }

    private fun chunks(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val result = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val limit = (start + 1150).coerceAtMost(text.length)
            val end = if (limit == text.length) limit else {
                text.lastIndexOf('\n', limit).takeIf { it > start + 600 } ?: limit
            }
            result += text.substring(start, end).trim()
            start = if (end == text.length) end else (end - 110).coerceAtLeast(start + 1)
        }
        return result.filter(String::isNotBlank)
    }

    fun names(conversation: String): Map<String, List<String>> {
        fts
        val result = linkedMapOf<String, MutableList<String>>()
        database.db().rawQuery("""
            SELECT f.message_id, f.name FROM chat_files f JOIN messages m ON m.id=f.message_id
            WHERE m.conversation_id=? ORDER BY f.rowid
        """.trimIndent(), arrayOf(conversation)).use { cursor ->
            while (cursor.moveToNext()) result.getOrPut(cursor.getString(0)) { arrayListOf() }.add(cursor.getString(1))
        }
        return result
    }

    internal fun summaryPlan(conversation: String, prompt: String, current: List<PendingFile>): SummaryPlan? {
        if (!Regex("(?i)\\b(summarize|summarise|summary|study guide)\\b").containsMatchIn(prompt)) return null
        fts
        val selected = current.filter { it.parsed != null }.map { it.id }
        val scope = if (selected.isEmpty()) "(m.conversation_id=? OR instr(lower(?),lower(f.name))>0)"
            else "f.id IN (${selected.joinToString(",") { "?" }})"
        val args = if (selected.isEmpty()) arrayOf(conversation, prompt) else selected.toTypedArray()
        val batches = ArrayList<SummaryBatch>()
        var sourceLabels = linkedSetOf<String>()
        var body = StringBuilder()
        var complete = true
        fun flush() {
            if (body.isNotEmpty()) batches += SummaryBatch(body.toString(), sourceLabels.toList())
            body = StringBuilder()
            sourceLabels = linkedSetOf()
        }
        val db = database.db()
        db.rawQuery("""
            SELECT f.name,c.locator,c.body FROM chat_file_chunks c JOIN chat_files f ON f.id=c.file_id
                JOIN messages m ON m.id=f.message_id WHERE $scope ORDER BY f.rowid,c.id
        """.trimIndent(), args).use { rows ->
            while (rows.moveToNext()) {
                val label = "${clean(rows.getString(0))} · ${clean(rows.getString(1))}".take(210)
                val chunk = "[$label]\n${clean(rows.getString(2))}\n\n"
                if (body.length + chunk.length > 5100) flush()
                if (batches.size >= 12) { complete = false; break }
                body.append(chunk)
                sourceLabels.add(label)
            }
        }
        flush()
        if (batches.isEmpty()) return null

        // A text-only summary cannot account for PDF pages with no text layer.
        if (complete) db.rawQuery("""
            SELECT 1 FROM chat_files f JOIN messages m ON m.id=f.message_id WHERE $scope AND f.pages>0 AND
              f.pages>(SELECT COUNT(DISTINCT c.page) FROM chat_file_chunks c WHERE c.file_id=f.id) LIMIT 1
        """.trimIndent(), args).use { complete = !it.moveToFirst() }
        return SummaryPlan(batches, complete)
    }

    suspend fun contextFor(conversation: String, prompt: String, current: List<PendingFile>, vision: Boolean): DocumentContext {
        val useFts = fts
        val db = database.db()
        val currentIds = current.map { it.id }.toSet()
        val terms = Regex("[\\p{L}\\p{N}]{3,}").findAll(prompt.lowercase()).map { it.value }
            .filterNot { it in setOf("the", "what", "about", "please", "this", "with", "from", "and", "document", "file") }
            .distinct().take(16).toList()
        val page = Regex("(?i)\\b(?:page|pág(?:ina)?)\\s*(\\d{1,3})").find(prompt)?.groupValues?.get(1)?.toIntOrNull()
        data class FileRow(val id: String, val name: String, val file: File, val image: Boolean, val pages: Int)
        val files = ArrayList<FileRow>()
        db.rawQuery("""
            SELECT f.id,f.name,f.file,f.kind,f.pages FROM chat_files f JOIN messages m ON m.id=f.message_id
            WHERE m.conversation_id=? OR instr(lower(?),lower(f.name))>0
            ORDER BY f.rowid DESC LIMIT 32
        """.trimIndent(), arrayOf(conversation, prompt)).use { rows ->
            while (rows.moveToNext()) files += FileRow(rows.getString(0), rows.getString(1), File(folder, rows.getString(2)),
                rows.getString(3) == "image", rows.getInt(4))
        }
        files.addAll(0, current.filter { draft -> files.none { it.id == draft.id } }
            .map { FileRow(it.id, it.name, it.file, it.parsed == null, it.parsed?.pages ?: 0) })
        if (files.isEmpty()) return DocumentContext("", emptyList(), emptyList())

        val summarize = Regex("(?i)\\b(summarize|summarise|summary|overview|compare)\\b").containsMatchIn(prompt)
        val sections = ArrayList<String>()
        val sources = ArrayList<String>()
        var contextRemaining = 2800
        val documents = files.filterNot { it.image }
        val relevant = documents.sortedWith(compareByDescending<FileRow> { it.id in currentIds }
            .thenByDescending { row -> terms.count { row.name.contains(it, true) } })
        for (row in relevant.take(4)) {
            currentCoroutineContext().ensureActive()
            val found = ArrayList<Pair<String, String>>()
            fun collect(sql: String, args: Array<String>) {
                db.rawQuery(sql, args).use { result ->
                    while (result.moveToNext()) {
                        val part = result.getString(0) to result.getString(1)
                        if (part !in found) found.add(part)
                    }
                }
            }
            if (page != null) collect(
                "SELECT locator,body FROM chat_file_chunks WHERE file_id=? AND page=? ORDER BY id LIMIT 2",
                arrayOf(row.id, page.toString())
            )
            if (found.isEmpty() && !summarize && terms.isNotEmpty()) {
                if (useFts) collect("""
                    SELECT c.locator,c.body FROM chat_file_search s JOIN chat_file_chunks c ON c.id=s.rowid
                    WHERE chat_file_search MATCH ? AND c.file_id=? ORDER BY bm25(chat_file_search) LIMIT 2
                """.trimIndent(), arrayOf(terms.joinToString(" OR ") { "\"$it\"" }, row.id))
                else collect(
                    "SELECT locator,body FROM chat_file_chunks WHERE file_id=? AND (${terms.joinToString(" OR ") { "lower(body) LIKE ?" }}) ORDER BY id LIMIT 2",
                    (listOf(row.id) + terms.map { "%$it%" }).toTypedArray()
                )
            }
            if (summarize && found.isEmpty()) collect("""
                SELECT locator,body FROM chat_file_chunks WHERE file_id=? AND id IN (
                    SELECT min(id) FROM chat_file_chunks WHERE file_id=?
                    UNION SELECT max(id) FROM chat_file_chunks WHERE file_id=?
                ) ORDER BY id LIMIT 2
            """.trimIndent(), arrayOf(row.id, row.id, row.id))
            if (found.isEmpty() && page == null) collect(
                "SELECT locator,body FROM chat_file_chunks WHERE file_id=? ORDER BY id LIMIT 1", arrayOf(row.id)
            )
            for ((locator, body) in found) {
                val label = clean(row.name).take(110) + " · " + clean(locator).take(90)
                val max = if (relevant.size > 1) 440 else 850
                val usable = minOf(max, contextRemaining - label.length - 5)
                if (usable < 100) break
                val selection = "[$label]\n${clean(body).take(usable)}"
                sections += selection
                sources += label
                contextRemaining -= selection.length + 2
            }
        }

        val visuals = ArrayList<VisionImage>()
        val imageSources = ArrayList<String>()
        if (vision) {
            val images = files.filter { it.image }.sortedByDescending { it.id in currentIds }
            val askForImage = Regex("(?i)\\b(images?|pictures?|photos?|screenshots?|compare|diagrams?|charts?|graphics?|figures?|colou?rs?)\\b").containsMatchIn(prompt)
            val includeImages = when {
                current.any { it.thumbnail != null } -> images.filter { it.id in currentIds || askForImage }
                current.isEmpty() && (askForImage || documents.isEmpty()) -> images
                else -> emptyList()
            }
            for (row in includeImages.take(3).asReversed()) {
                currentCoroutineContext().ensureActive()
                if (!row.file.isFile) continue
                addVisual(visuals, decode(row.file, if (includeImages.size > 1) 672 else 1024))
                imageSources += clean(row.name)
            }
            for (row in relevant.filter { it.pages > 0 }) {
                currentCoroutineContext().ensureActive()
                if (visuals.size >= 3) break
                val candidatePage = page?.takeIf { it in 1..row.pages } ?: 1
                val hasPageText = db.rawQuery(
                    "SELECT 1 FROM chat_file_chunks WHERE file_id=? AND page=? LIMIT 1",
                    arrayOf(row.id, candidatePage.toString())
                ).use { it.moveToFirst() }
                if (hasPageText && (page == null || !askForImage)) continue
                val scannedPage = candidatePage
                if (!row.file.isFile) continue
                parser.renderPage(row.file, scannedPage, if (visuals.isEmpty()) 1024 else 704)?.let {
                    addVisual(visuals, it)
                    imageSources += "${clean(row.name)} · Page $scannedPage"
                }
            }
            if (askForImage) for (row in relevant) {
                if (visuals.size >= 3) break
                currentCoroutineContext().ensureActive()
                if (!row.file.isFile) continue
                for ((name, bitmap) in parser.embeddedGraphics(row.file, 3 - visuals.size)) {
                    addVisual(visuals, bitmap)
                    imageSources += "${clean(row.name)} · Embedded graphic ${clean(name)}"
                }
            }
        }
        return DocumentContext(sections.joinToString("\n\n"), visuals, imageSources, sources)
    }

    fun prune() {
        fts
        val active = hashSetOf<String>()
        database.db().rawQuery("SELECT file FROM chat_files", null).use { rows ->
            while (rows.moveToNext()) active.add(rows.getString(0))
        }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        folder.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in active && file.lastModified() < cutoff) file.delete()
        }
    }

    private fun addVisual(target: MutableList<VisionImage>, bitmap: Bitmap) {
        try {
            val array = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(array, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            target += VisionImage(array, bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun clean(text: String) = text.replace("<__", "〈__").replace("<|", "〈|").replace("|>", "|〉")
}
