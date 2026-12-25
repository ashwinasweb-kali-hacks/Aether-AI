package com.aether.ai.cloud

import android.graphics.Bitmap
import android.util.Base64
import com.aether.ai.engine.VisionImage
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * Encodes the same pixels the local projector receives into JPEG data URIs for
 * the cloud vision endpoint. Supports custom resolution/quality caps and fast
 * frame similarity checking to prevent duplicate frame uploads.
 */
object ImagePayload {
    private const val DEFAULT_MAX_EDGE = 1280
    private const val DEFAULT_QUALITY = 85

    fun dataUris(
        images: List<VisionImage>,
        limit: Int = 3,
        maxEdge: Int = DEFAULT_MAX_EDGE,
        quality: Int = DEFAULT_QUALITY
    ): List<String> {
        if (images.isEmpty()) return emptyList()
        val out = ArrayList<String>(minOf(images.size, limit))
        for (image in images.take(limit)) {
            val uri = runCatching { encode(image, maxEdge, quality) }.getOrNull() ?: continue
            out += uri
        }
        return out
    }

    /** Fast sampled RGB difference check (0..255 average channel delta). */
    fun averageDelta(a: VisionImage, b: VisionImage): Int {
        if (a.width != b.width || a.height != b.height || a.pixels.isEmpty()) return 255
        var diff = 0
        var samples = 0
        val step = (a.pixels.size / 256).coerceAtLeast(1)
        for (i in a.pixels.indices step step) {
            val p1 = a.pixels[i]
            val p2 = b.pixels[i]
            diff += abs(((p1 ushr 16) and 0xFF) - ((p2 ushr 16) and 0xFF)) +
                abs(((p1 ushr 8) and 0xFF) - ((p2 ushr 8) and 0xFF)) +
                abs((p1 and 0xFF) - (p2 and 0xFF))
            samples++
        }
        return if (samples == 0) 255 else diff / (samples * 3)
    }

    private fun encode(image: VisionImage, maxEdge: Int, quality: Int): String {
        require(image.width > 0 && image.height > 0) { "Empty image" }
        val source = Bitmap.createBitmap(image.pixels, image.width, image.height, Bitmap.Config.ARGB_8888)
        val scale = (maxEdge.toFloat() / maxOf(image.width, image.height)).coerceAtMost(1f)
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(
            source,
            (image.width * scale).toInt().coerceAtLeast(1),
            (image.height * scale).toInt().coerceAtLeast(1),
            true
        ) else source
        return try {
            val bytes = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), bytes)
            "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (scaled !== source) scaled.recycle()
            source.recycle()
        }
    }
}
