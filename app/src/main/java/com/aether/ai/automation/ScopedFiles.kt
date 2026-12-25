package com.aether.ai.automation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ScopedFiles(private val context: Context) {
    private val prefs = context.getSharedPreferences("automation_files", Context.MODE_PRIVATE)
    val folder: String get() = prefs.getString("tree", "").orEmpty()
    fun authorize(uri: Uri) {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        prefs.edit().putString("tree", uri.toString()).commit()
    }
    private data class Entry(val name: String, val uri: Uri, val mime: String, val size: Long, val parent: Uri)
    private fun root(): Uri {
        check(folder.isNotBlank()) { "Choose a folder in Settings > Device management first." }
        val tree = Uri.parse(folder)
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    }
    private fun children(parent: Uri): List<Entry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        return context.contentResolver.query(uri, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE), null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext() && size < 1000)
                    add(Entry(cursor.getString(1), DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(0)), cursor.getString(2), cursor.getLong(3), parent))
            }
        }.orEmpty()
    }
    private fun all(): List<Entry> {
        val queue = ArrayDeque<Uri>()
        queue.add(root())
        val result = mutableListOf<Entry>()
        val visited = mutableSetOf<Uri>()
        while (queue.isNotEmpty() && result.size < 1000) {
            val parent = queue.removeFirst()
            if (!visited.add(parent)) continue
            children(parent).take(1000 - result.size).forEach {
                result.add(it)
                if (it.mime == Document.MIME_TYPE_DIR) queue.add(it.uri)
            }
        }
        return result
    }
    private fun find(name: String): Entry {
        require(name.isNotBlank())
        val matches = all().filter { it.name.equals(name, true) }
        require(matches.size == 1) { "File unavailable or multiple files share that name." }
        return matches.single()
    }
    private fun safeName(name: String): String {
        require(name.isNotBlank() && name.length <= 200 && name !in setOf(".", "..") && !name.contains('/') && !name.contains('\\') && !name.contains('\u0000'))
        return name
    }
    suspend fun run(action: Action): String = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        when(action.tool) {
            "file_search" -> all().filter { it.name.contains(action.value, true) }.take(100).joinToString("\n") { "${it.name} · ${it.size} bytes" }.ifBlank { "No matching files." }
            "file_folder" -> {
                val parent = if (action.target.isBlank()) root() else find(action.target).uri
                check(DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, safeName(action.value)) != null)
                "Folder created."
            }
            "file_rename" -> {
                val entry = find(action.target)
                check(DocumentsContract.renameDocument(resolver, entry.uri, safeName(action.value)) != null)
                "Renamed file."
            }
            "file_delete" -> {
                val entry = find(action.value)
                check(DocumentsContract.deleteDocument(resolver, entry.uri))
                "Deleted ${entry.name}."
            }
            "file_copy", "file_move" -> {
                val entry = find(action.target)
                val dest = find(action.value)
                require(dest.mime == Document.MIME_TYPE_DIR && entry.uri != dest.uri)
                val changed = if (action.tool == "file_copy") DocumentsContract.copyDocument(resolver, entry.uri, dest.uri)
                    else DocumentsContract.moveDocument(resolver, entry.uri, entry.parent, dest.uri)
                check(changed != null) { "The document provider does not support this operation." }
                "File operation accepted by the document provider."
            }
            "file_open", "file_share" -> {
                val entry = find(action.value)
                require(entry.mime != Document.MIME_TYPE_DIR)
                val intent = if (action.tool == "file_open") Intent(Intent.ACTION_VIEW).setDataAndType(entry.uri, entry.mime)
                    else Intent.createChooser(Intent(Intent.ACTION_SEND).setType(entry.mime).putExtra(Intent.EXTRA_STREAM, entry.uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)
                withContext(Dispatchers.Main) { context.startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)) }
                "Opened the Android ${if (action.tool == "file_open") "viewer" else "share sheet"}."
            }
            else -> error("Unsupported file operation.")
        }
    }
    companion object {
        val tools = setOf("file_search", "file_folder", "file_rename", "file_delete", "file_copy", "file_move", "file_open", "file_share")
    }
}
