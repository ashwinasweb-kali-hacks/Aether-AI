package com.aether.ai.live

import android.app.Activity
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.aether.ai.engine.VisionImage
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class LiveSource { NONE, CAMERA, SCREEN }

internal class LiveVisuals(
    private val service: LiveService,
    private val onStopped: (String) -> Unit,
    private val onSceneChanged: () -> Unit,
    private val onFrameReady: () -> Unit,
    private val onScreenHidden: () -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val screenThread = HandlerThread("Aether screen sampling").apply { start() }
    private val screenWorker = Handler(screenThread.looper)
    private val main = Handler(service.mainLooper)
    private val frames = Any()
    private var latest: VisionImage? = null
    private var previous: VisionImage? = null
    private val keyframeHistory = ArrayDeque<VisionImage>(4)
    private var lastUploadedFrame: VisionImage? = null
    private var revision = 0L
    private var acceptedAt = 0L
    private var screenVisible = true
    private var screenSurface = 0L
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var cameraState: androidx.lifecycle.LiveData<androidx.camera.core.CameraState>? = null
    private var cameraObserver: androidx.lifecycle.Observer<androidx.camera.core.CameraState>? = null
    var surfaceProvider: Preview.SurfaceProvider? = null
        set(value) {
            field = value
            preview?.setSurfaceProvider(value)
        }
    private var analysis: ImageAnalysis? = null
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    @Volatile var intervalMs: Long = 1_250

    fun recent(compare: Boolean): List<VisionImage> = synchronized(frames) {
        val current = latest ?: return emptyList()
        if (compare) listOfNotNull(previous ?: keyframeHistory.firstOrNull()?.takeIf { it !== current }, current)
        else listOf(current)
    }

    /** Returns true if [image] is visually unchanged from the last uploaded frame. */
    fun shouldSkipDuplicateUpload(image: VisionImage): Boolean = synchronized(frames) {
        val last = lastUploadedFrame ?: return@synchronized false
        com.aether.ai.cloud.ImagePayload.averageDelta(last, image) < 5
    }

    fun markUploaded(image: VisionImage) = synchronized(frames) {
        lastUploadedFrame = image
    }

    fun startCamera(front: Boolean) {
        stop()
        val version = synchronized(frames) { revision }
        val future = ProcessCameraProvider.getInstance(service)
        future.addListener({
            if (!current(version)) return@addListener
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                val cameraPreview = Preview.Builder().build()
                cameraPreview.setSurfaceProvider(surfaceProvider)
                preview = cameraPreview
                val analyzer = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).build()
                analysis = analyzer
                analyzer.setAnalyzer(executor) { image ->
                    image.use {
                        if (!sample(version)) return@use
                        val plane = image.planes.first()
                        save(version, scale(plane.buffer, plane.rowStride, plane.pixelStride,
                            image.width, image.height, image.imageInfo.rotationDegrees, maximum = 480))
                    }
                }
                val preferred = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                val fallback = if (front) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                val selector = if (cameraProvider.hasCamera(preferred)) preferred else fallback
                val camera = cameraProvider.bindToLifecycle(service, selector, cameraPreview, analyzer)
                val observer = androidx.lifecycle.Observer<androidx.camera.core.CameraState> { state ->
                    if (!current(version)) return@Observer
                    val error = state.error ?: return@Observer
                    if (error.type == androidx.camera.core.CameraState.ErrorType.CRITICAL) {
                        onStopped("Camera could not open. Try again after closing other camera apps.")
                    }
                }
                cameraState = camera.cameraInfo.cameraState
                cameraObserver = observer
                camera.cameraInfo.cameraState.observe(service, observer)
            } catch (e: Exception) {
                onStopped(e.message ?: "Camera unavailable")
            }
        }, ContextCompat.getMainExecutor(service))
    }

    fun startScreen(result: Intent) {
        stop()
        val version = synchronized(frames) { revision }
        try {
            val manager = service.getSystemService(MediaProjectionManager::class.java)
            val session = checkNotNull(manager.getMediaProjection(Activity.RESULT_OK, result))
            projection = session
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (current(version)) onStopped("Screen sharing ended")
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (width > 0 && height > 0 && current(version) && virtualDisplay != null) {
                        runCatching { setScreenSize(version, width, height, false) }.onFailure {
                            onStopped("Could not resize screen sharing")
                        }
                    }
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    if (!current(version)) return
                    synchronized(frames) {
                        screenVisible = isVisible
                        acceptedAt = 0
                        if (!isVisible) {
                            latest = null
                            previous = null
                        }
                    }
                    if (!isVisible) onScreenHidden()
                }
            }
            projectionCallback = callback
            session.registerCallback(callback, main)
            val windows = service.getSystemService(WindowManager::class.java)
            val bounds = if (Build.VERSION.SDK_INT >= 30) windows.maximumWindowMetrics.bounds else {
                val size = android.graphics.Point()
                @Suppress("DEPRECATION")
                windows.defaultDisplay.getRealSize(size)
                android.graphics.Rect(0, 0, size.x, size.y)
            }
            setScreenSize(version, bounds.width(), bounds.height(), true)
        } catch (e: Exception) {
            onStopped(e.message ?: "Screen sharing unavailable")
        }
    }

    private fun setScreenSize(version: Long, width: Int, height: Int, create: Boolean) {
        val factor = minOf(1f, 1_080f / maxOf(width, height))
        val w = (width * factor).roundToInt().coerceAtLeast(2)
        val h = (height * factor).roundToInt().coerceAtLeast(2)
        if (!create && reader?.width == w && reader?.height == h) return
        val next = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val old = reader
        reader = next
        val surface = synchronized(frames) {
            acceptedAt = 0
            ++screenSurface
        }
        next.setOnImageAvailableListener({ input ->
            val image = runCatching { input.acquireLatestImage() }.getOrNull()
            image?.use {
                if (!sample(version, surface)) return@use
                val plane = image.planes.first()
                val shared = scale(plane.buffer, plane.rowStride, plane.pixelStride, image.width, image.height, 0, 960)
                // A protected or hidden window may produce black buffers during a transition.
                if (shared.pixels.indices.step(31).none { (shared.pixels[it] and 0x00f8f8f8) != 0 }) {
                    clearScreenFrame(version, surface)
                    return@use
                }
                save(version, shared, surface)
            }
        }, screenWorker)
        val dpi = service.resources.configuration.densityDpi
        try {
            if (create) {
                virtualDisplay = checkNotNull(projection?.createVirtualDisplay(
                    "Aether Live", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    next.surface, null, null
                ))
            } else {
                virtualDisplay?.resize(w, h, dpi)
                virtualDisplay?.surface = next.surface
            }
        } finally {
            old?.let { screenWorker.post { it.close() } }
        }
    }

    fun stop() {
        synchronized(frames) {
            revision++
            latest = null
            previous = null
            keyframeHistory.clear()
            lastUploadedFrame = null
            acceptedAt = 0
            screenVisible = true
            screenSurface++
        }
        cameraObserver?.let { cameraState?.removeObserver(it) }
        cameraObserver = null
        cameraState = null
        preview?.let { provider?.unbind(it) }
        analysis?.let { it.clearAnalyzer(); provider?.unbind(it) }
        preview = null
        analysis = null
        virtualDisplay?.release()
        virtualDisplay = null
        reader?.let { old -> screenWorker.post { old.close() } }
        reader = null
        projectionCallback?.let { projection?.unregisterCallback(it) }
        projectionCallback = null
        projection?.stop()
        projection = null
    }

    fun close() {
        stop()
        executor.shutdown()
        screenThread.quitSafely()
    }

    private fun current(version: Long) = synchronized(frames) { version == revision }

    private fun matches(version: Long, surface: Long?) =
        version == revision && (surface == null || (screenVisible && surface == screenSurface))

    private fun sample(version: Long, surface: Long? = null): Boolean = synchronized(frames) {
        val now = SystemClock.elapsedRealtime()
        // Once a screen buffer has been accepted, allow quicker updates than the camera cadence.
        val interval = if (surface != null) (if (latest == null) 70L else 350L) else intervalMs
        if (!matches(version, surface) || now - acceptedAt < interval) return false
        acceptedAt = now
        true
    }

    private fun clearScreenFrame(version: Long, surface: Long) {
        synchronized(frames) {
            if (!matches(version, surface) || latest == null) return
            latest = null
            previous = null
        }
        main.post {
            if (synchronized(frames) { matches(version, surface) && latest == null }) onScreenHidden()
        }
    }

    private fun save(version: Long, image: VisionImage, surface: Long? = null): Unit = synchronized(frames) {
        if (!matches(version, surface)) return
        val old = latest
        if (old != null && changed(old, image)) {
            previous = old
            if (keyframeHistory.size >= 3) keyframeHistory.removeFirst()
            keyframeHistory.addLast(old)
            main.post { if (current(version)) onSceneChanged() }
        }
        latest = image
        if (old == null) main.post {
            if (synchronized(frames) { matches(version, surface) && latest != null }) onFrameReady()
        }
    }

    private fun changed(a: VisionImage, b: VisionImage): Boolean {
        if (a.width != b.width || a.height != b.height) return true
        var difference = 0
        var count = 0
        for (i in a.pixels.indices step 137) {
            val first = a.pixels[i]
            val second = b.pixels[i]
            difference += abs((first shr 16 and 255) - (second shr 16 and 255)) +
                abs((first shr 8 and 255) - (second shr 8 and 255)) + abs((first and 255) - (second and 255))
            count++
        }
        return difference > count * 105
    }

    private fun scale(data: ByteBuffer, row: Int, pixel: Int, width: Int, height: Int, rotation: Int,
                      maximum: Int = 336): VisionImage {
        val swapped = rotation == 90 || rotation == 270
        val sourceW = if (swapped) height else width
        val sourceH = if (swapped) width else height
        val factor = minOf(1f, maximum.toFloat() / maxOf(sourceW, sourceH))
        val outW = (sourceW * factor).roundToInt().coerceAtLeast(1)
        val outH = (sourceH * factor).roundToInt().coerceAtLeast(1)
        val pixels = IntArray(outW * outH)
        for (y in 0 until outH) for (x in 0 until outW) {
            val px = x * sourceW / outW
            val py = y * sourceH / outH
            val sx = when (rotation) { 90 -> py; 180 -> width - 1 - px; 270 -> width - 1 - py; else -> px }
            val sy = when (rotation) { 90 -> height - 1 - px; 180 -> height - 1 - py; 270 -> px; else -> py }
            val index = sy * row + sx * pixel
            pixels[y * outW + x] = (255 shl 24) or ((data.get(index).toInt() and 255) shl 16) or
                ((data.get(index + 1).toInt() and 255) shl 8) or (data.get(index + 2).toInt() and 255)
        }
        return VisionImage(pixels, outW, outH)
    }
}
