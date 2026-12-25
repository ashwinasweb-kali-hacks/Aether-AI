package com.aether.ai.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import com.aether.ai.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class LocalModel(
    val file: File,
    val kind: Kind,
    val sizeBytes: Long,
    val displayName: String
) {
    enum class Kind { CHAT, VISION_PROJECTOR, EMBEDDER, OTHER }
}

/**
 * Filesystem-level model manager. Models live in the app's external files dir
 * (no root, no cloud). Import is a real SAF copy with progress and a free-space
 * check; nothing is faked.
 */
class ModelManager(private val context: Context, private val settings: SettingsStore) {

    companion object {
        private const val TAG = "ModelManager"
        const val DIR = "models"
        private const val ORIGINAL_CHAT = "qwen3-vl-4b-heretic-Q4_K_M.gguf"
        private const val ORIGINAL_PROJECTOR = "mmproj-Qwen3VL-4B-Q8_0.gguf"
    }

    val engine = LlamaEngine()
    @Volatile var initializedMs: Long? = null
        private set

    suspend fun initialize(chat: File, projector: File?, onProgress: (Float) -> Unit): Result<ModelInfo> {
        val started = android.os.SystemClock.elapsedRealtime()
        val memory = android.app.ActivityManager.MemoryInfo().also {
            context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it)
        }
        val constrained = memory.lowMemory || memory.availMem < 2L * 1024 * 1024 * 1024
        val contextLength = if (settings.developerMode) settings.contextLength.coerceIn(2048, 8192) else 4096
        return engine.load(chat.absolutePath, projector?.absolutePath.orEmpty(),
            if (constrained) contextLength.coerceAtMost(4096) else contextLength,
            if (settings.developerMode && settings.threads > 0) settings.threads else LlamaEngine.defaultThreads(),
            nBatch = if (constrained) 256 else 512,
            onProgress = onProgress
        ).onSuccess { initializedMs = android.os.SystemClock.elapsedRealtime() - started }
    }

    fun isOriginal(model: LocalModel): Boolean =
        model.file.name.equals(ORIGINAL_CHAT, true) || model.file.name.equals(ORIGINAL_PROJECTOR, true)

    fun restoreOriginal() {
        settings.installedModelPath = ""
        settings.installedMmprojPath = ""
        settings.activeModelName = ""
    }

    val modelsDir: File
        get() = File(context.getExternalFilesDir(null), DIR).apply { if (!exists()) mkdirs() }

    fun classify(file: File): LocalModel.Kind {
        val n = file.name.lowercase()
        return when {
            n.contains("mmproj") -> LocalModel.Kind.VISION_PROJECTOR
            n.contains("e5") || n.contains("embed") -> LocalModel.Kind.EMBEDDER
            n.endsWith(".gguf") -> LocalModel.Kind.CHAT
            else -> LocalModel.Kind.OTHER
        }
    }

    fun list(): List<LocalModel> =
        modelsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
            ?.map { LocalModel(it, classify(it), it.length(), it.name) }
            ?.sortedBy { it.displayName.lowercase() }
            ?: emptyList()

    fun chatModels(): List<LocalModel> = list().filter { it.kind == LocalModel.Kind.CHAT }
    fun projectors(): List<LocalModel> = list().filter { it.kind == LocalModel.Kind.VISION_PROJECTOR }
    fun embedders(): List<LocalModel> = list().filter { it.kind == LocalModel.Kind.EMBEDDER }

    fun findDefaultChat(): File? {
        val original = chatModels().firstOrNull { it.file.name.equals(ORIGINAL_CHAT, true) }?.file
        if (!settings.developerMode) return original
        val explicit = settings.installedModelPath
        if (explicit.isNotBlank()) {
            val f = File(explicit)
            if (f.exists()) return f
        }
        return original
    }

    fun findDefaultProjector(chat: File?): File? {
        if (chat?.name.equals(ORIGINAL_CHAT, true)) {
            return projectors().firstOrNull { it.file.name.equals(ORIGINAL_PROJECTOR, true) }?.file
        }
        if (!settings.developerMode) return null
        val explicit = settings.installedMmprojPath
        if (explicit.isNotBlank()) {
            val f = File(explicit)
            if (f.exists()) return f
        }
        // Prefer a projector whose name shares the model family token.
        val projs = projectors()
        if (projs.isEmpty()) return null
        val chatName = chat?.name?.lowercase()?.filter { it.isLetterOrDigit() } ?: ""
        projs.firstOrNull { p ->
            val base = p.file.name.lowercase().filter { it.isLetterOrDigit() }.removePrefix("mmproj")
            var matched = false
            for (len in 8 downTo 4) {
                if (base.length >= len && chatName.contains(base.take(len))) {
                    matched = true; break
                }
            }
            matched
        }?.let { return it.file }
        return projs.first().file
    }

    fun findDefaultEmbedder(): File? = embedders().firstOrNull()?.file

    fun freeSpaceBytes(): Long = modelsDir.usableSpace

    /**
     * Copies a document Uri into the models dir. Returns the stored file.
     * Never overwrites silently: appends a numeric suffix instead.
     */
    suspend fun import(uri: Uri, displayName: String?, onProgress: (Float) -> Unit = {}): Result<File> =
        withContext(Dispatchers.IO) {
            try {
                val name = sanitizeName(
                    displayName
                        ?: uri.lastPathSegment?.substringAfterLast('/')
                        ?: "model-${System.currentTimeMillis()}.gguf"
                )
                if (!name.endsWith(".gguf", ignoreCase = true)) {
                    return@withContext Result.failure(IllegalArgumentException("Only .gguf files are supported"))
                }
                val target = uniqueTarget(name)

                val resolver = context.contentResolver
                val total = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                if (total > 0 && total > modelsDir.usableSpace) {
                    return@withContext Result.failure(IllegalStateException("Not enough free storage"))
                }
                resolver.openInputStream(uri)?.use { input ->
                    target.outputStream().buffered(1 shl 20).use { out ->
                        val buf = ByteArray(1 shl 20)
                        var copied = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            if (total > 0) {
                                val pct = ((copied * 100) / total).toInt()
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(copied.toFloat() / total)
                                }
                            }
                        }
                        out.flush()
                    }
                } ?: return@withContext Result.failure(IllegalStateException("Cannot open file"))

                if (target.length() < 1024) {
                    target.delete()
                    return@withContext Result.failure(IllegalStateException("Import produced an empty file"))
                }
                Log.i(TAG, "imported ${target.name} (${target.length()} bytes)")
                Result.success(target)
            } catch (t: Throwable) {
                Log.e(TAG, "import failed", t)
                Result.failure(t)
            }
        }

    suspend fun delete(model: LocalModel): Boolean = withContext(Dispatchers.IO) {
        if (isOriginal(model)) return@withContext false
        val ok = model.file.delete()
        if (File(settings.installedModelPath).absolutePath == model.file.absolutePath) {
            settings.installedModelPath = ""
            settings.activeModelName = ""
        }
        if (File(settings.installedMmprojPath).absolutePath == model.file.absolutePath) {
            settings.installedMmprojPath = ""
        }
        ok
    }

    fun activate(chat: File, projector: File?, name: String) {
        settings.installedModelPath = chat.absolutePath
        settings.installedMmprojPath = projector?.absolutePath ?: ""
        settings.activeModelName = name
    }

    private fun uniqueTarget(name: String): File {
        var f = File(modelsDir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.')
        var i = 2
        while (f.exists()) {
            f = File(modelsDir, "$base-$i.$ext")
            i++
        }
        return f
    }

    private fun sanitizeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").take(180)
}
