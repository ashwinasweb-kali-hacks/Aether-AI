package com.aether.ai.live

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

internal class LiveModelFiles(context: Context) {
    private val directory = File(context.noBackupFilesDir, "live-gemma")
    val cacheDir = File(context.cacheDir, "live-gemma").apply { mkdirs() }

    suspend fun prepare(progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        directory.mkdirs()
        val model = File(directory, NAME)
        // Only a size- and digest-verified file is ever renamed to this path.
        if (model.length() == BYTES) return@withContext model
        val part = File(directory, "$NAME.part")
        if (part.length() > BYTES) part.delete()
        val reclaimed = model.length()
        if (directory.usableSpace + reclaimed < BYTES - part.length() + 128L * 1024L * 1024L) {
            throw IOException("Free at least 2.6 GB for the offline Live model.")
        }
        if (model.exists() && !model.delete()) throw IOException("Could not replace the incomplete Live model.")
        if (part.length() < BYTES) download(part, progress)
        if (part.length() != BYTES || digest(part) != SHA256) {
            part.delete()
            throw IOException("The Live model could not be verified. Start Live again to retry.")
        }
        if (!part.renameTo(model)) throw IOException("Could not save the verified Live model.")
        model
    }

    private suspend fun download(part: File, progress: (Float) -> Unit) {
        val offset = part.length()
        var connection: HttpURLConnection? = null
        var target = URI(URL)
        try {
            repeat(6) {
                if (connection != null) return@repeat
                val candidate = target.toURL().openConnection() as HttpURLConnection
                candidate.instanceFollowRedirects = false
                candidate.connectTimeout = 20_000
                candidate.readTimeout = 20_000
                candidate.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) candidate.setRequestProperty("Range", "bytes=$offset-")
                val status = try { candidate.responseCode } catch (failure: IOException) {
                    candidate.disconnect()
                    throw failure
                }
                if (status in 300..399) {
                    val location = candidate.getHeaderField("Location")
                    candidate.disconnect()
                    target = target.resolve(location ?: throw IOException("Missing model download redirect."))
                    if (!target.scheme.equals("https", ignoreCase = true)) throw IOException("Invalid model download redirect.")
                } else {
                    connection = candidate
                }
            }
            val response = connection ?: throw IOException("Too many model download redirects.")
            val append = response.responseCode == HttpURLConnection.HTTP_PARTIAL &&
                response.getHeaderField("Content-Range").orEmpty().startsWith("bytes $offset-")
            if (!append && response.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Live model download failed (HTTP ${response.responseCode}).")
            }
            var received = if (append) offset else 0L
            var lastProgress = 0L
            response.inputStream.use { input ->
                FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        if (received > BYTES) throw IOException("The download exceeded the expected model size.")
                        output.write(buffer, 0, count)
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastProgress >= 400) {
                            progress(received.toFloat() / BYTES)
                            lastProgress = now
                        }
                    }
                    output.fd.sync()
                }
            }
        } finally {
            connection?.disconnect()
        }
    }

    private suspend fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val NAME = "gemma-4-E2B-it.litertlm"
        const val BYTES = 2_588_147_712L
        const val SHA256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c"
        const val URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/0cf3bf1bda4b23e529296ca85ea8ba97807e027c/$NAME"
    }
}
