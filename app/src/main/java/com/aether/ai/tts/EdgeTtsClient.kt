package com.aether.ai.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlin.math.sqrt

class EdgeTtsException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Microsoft Edge Neural TTS client for live conversation.
 *
 * Connects directly to Microsoft Edge's ReadAloud WebSocket endpoint using the
 * open-source `edge-tts` protocol (no external backend or API key required), and
 * also supports an optional custom HTTP endpoint override if configured in Settings.
 *
 * Features:
 * - Tamil (ta-IN-PallaviNeural / ta-IN-ValluvarNeural) and Indian English
 *   (en-IN-NeerjaNeural / en-IN-PrabhatNeural) voices.
 * - Automatic response-language detection & smart clause-level segmentation for
 *   mixed Tamil-English responses (avoids rapid mid-phrase voice flips).
 * - Streaming MP3 download -> MediaExtractor/MediaCodec decode -> AudioTrack
 *   streaming playback with low-latency buffering and live RMS amplitude.
 * - Immediate cancellation when interrupted.
 */
class EdgeTtsClient(private val context: Context) {
    companion object {
        private const val TAG = "EdgeTts"
        const val VOICE_TA_FEMALE = "ta-IN-PallaviNeural"
        const val VOICE_TA_MALE = "ta-IN-ValluvarNeural"
        const val VOICE_EN_FEMALE = "en-IN-NeerjaNeural"
        const val VOICE_EN_MALE = "en-IN-PrabhatNeural"

        private const val EDGE_HOST = "speech.platform.bing.com"
        private const val EDGE_PORT = 443
        private const val EDGE_PATH = "/consumer/speech/synthesize/readaloud/edge/v1"
        private const val EDGE_ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 25_000
    }

    data class SpeechSegment(val text: String, val isTamil: Boolean, val voice: String)

    private val playbackLock = Any()
    private val socketLock = Any()
    private val random = SecureRandom()
    private val requestsCount = AtomicInteger(0)
    private val failuresCount = AtomicInteger(0)

    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeHttp: HttpURLConnection? = null
    @Volatile private var activeSource: StreamingMp3Source? = null
    @Volatile private var cancelled = false

    var endpoint: String = "" // Optional custom HTTP edge-tts compatible override
    var voiceTamil: String = VOICE_TA_FEMALE
    var voiceEnglish: String = VOICE_EN_FEMALE
    var rate: Float = 1.0f
    var pitch: Float = 1.0f
    var volume: Float = 1.0f

    val totalRequests: Int get() = requestsCount.get()
    val totalFailures: Int get() = failuresCount.get()

    /** Direct Edge Neural TTS needs no endpoint or API key. */
    val isAvailable: Boolean get() = true

    /**
     * Segment [text] into Tamil and English runs while merging short 1-2 word
     * borrowed tokens into the surrounding language to avoid jarring switches.
     */
    fun segmentByLanguage(text: String): List<SpeechSegment> {
        val cleaned = cleanText(text)
        if (cleaned.isBlank()) return emptyList()

        // Split on clause punctuation first, keeping punctuation attached.
        val rawClauses = Regex("[^,.;:!?\\n]+[,.;:!?\\n]*").findAll(cleaned).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
        val clauses = if (rawClauses.isEmpty()) listOf(cleaned) else rawClauses

        val classified = mutableListOf<Pair<String, Boolean>>()
        for (clause in clauses) {
            val tamilChars = clause.count { it.isTamilChar() }
            val latinChars = clause.count { it in 'a'..'z' || it in 'A'..'Z' }
            if (tamilChars > 0 && latinChars > 0) {
                // Sub-split mixed clause by script runs, merging tiny runs.
                classified += splitMixedClause(clause)
            } else {
                val isTamil = tamilChars > 0 && tamilChars >= latinChars / 2
                classified += clause to isTamil
            }
        }

        // Merge adjacent segments of the same language.
        val merged = mutableListOf<SpeechSegment>()
        for ((segText, isTamil) in classified) {
            val voice = if (isTamil) voiceTamil else voiceEnglish
            val last = merged.lastOrNull()
            if (last != null && last.isTamil == isTamil) {
                merged[merged.lastIndex] = last.copy(text = "${last.text} $segText")
            } else {
                merged += SpeechSegment(segText, isTamil, voice)
            }
        }
        return merged
    }

    /**
     * Synthesize and stream-play [text] synchronously on IO threads; suspends until
     * playback finishes or is cancelled. Throws [EdgeTtsException] on service failure
     * so callers can immediately fall back to offline TTS.
     */
    suspend fun speak(
        text: String,
        onLevel: (Float) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val segments = segmentByLanguage(text)
        if (segments.isEmpty()) return@withContext
        cancelled = false
        try {
            for (segment in segments) {
                currentCoroutineContext().ensureActive()
                if (cancelled) throw CancellationException("Edge TTS cancelled")
                speakSegment(segment, onLevel)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: EdgeTtsException) {
            failuresCount.incrementAndGet()
            throw e
        } catch (t: Throwable) {
            failuresCount.incrementAndGet()
            throw EdgeTtsException(t.message ?: "Edge TTS synthesis failed", t)
        } finally {
            onLevel(0f)
        }
    }

    fun cancel() {
        cancelled = true
        activeSource?.abort()
        activeSource = null
        synchronized(socketLock) {
            runCatching { activeSocket?.close() }
            activeSocket = null
            runCatching { activeHttp?.disconnect() }
            activeHttp = null
        }
        synchronized(playbackLock) {
            val current = activeTrack
            activeTrack = null
            runCatching { current?.pause(); current?.flush() }
            runCatching { current?.release() }
        }
    }

    fun release() {
        cancel()
    }

    // ------------------------------------------------------------ internals

    private suspend fun speakSegment(segment: SpeechSegment, onLevel: (Float) -> Unit) {
        requestsCount.incrementAndGet()
        val source = StreamingMp3Source()
        activeSource = source
        val synthesisError = arrayOfNulls<Throwable>(1)

        val producer = thread(isDaemon = true, name = "EdgeTtsStream") {
            try {
                if (endpoint.isNotBlank()) {
                    streamFromCustomHttp(segment, source)
                } else {
                    streamFromEdgeWebSocket(segment, source)
                }
            } catch (t: Throwable) {
                synthesisError[0] = t
                source.fail(t)
            } finally {
                source.finish()
            }
        }

        try {
            // Wait for either enough MP3 header bytes to start decoding or early error.
            source.awaitInitialData(minBytes = 1024, timeoutMs = CONNECT_TIMEOUT_MS.toLong())
            if (cancelled) throw CancellationException("Edge TTS cancelled")
            synthesisError[0]?.let { throw it }
            if (source.currentSize() == 0) {
                throw EdgeTtsException("Edge TTS returned empty audio")
            }
            decodeAndPlayMp3Stream(source, onLevel)
            producer.join(2_000)
            synthesisError[0]?.let { err ->
                if (!cancelled && err !is CancellationException) throw err
            }
        } finally {
            source.abort()
            if (activeSource === source) activeSource = null
            runCatching { producer.interrupt() }
        }
    }

    private fun streamFromEdgeWebSocket(segment: SpeechSegment, sink: StreamingMp3Source) {
        var retriedSkew = false
        while (true) {
            if (cancelled) return
            val socket = openWebSocketWithRetryCheck(retriedSkew)
            if (socket == null) {
                retriedSkew = true
                continue
            }
            synchronized(socketLock) {
                if (cancelled) {
                    runCatching { socket.close() }
                    return
                }
                activeSocket = socket
            }
            try {
                val input = BufferedInputStream(socket.getInputStream(), 16_384)
                val out = socket.getOutputStream()

                // 1. Send speech.config
                val configPayload = buildString {
                    append("X-Timestamp:").append(edgeTimestamp()).append("\r\n")
                    append("Content-Type:application/json; charset=utf-8\r\n")
                    append("Path:speech.config\r\n\r\n")
                    append("{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{")
                    append("\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"")
                    append("},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n")
                }
                writeWsFrame(out, 0x1, configPayload.toByteArray(Charsets.UTF_8))

                // 2. Send SSML request
                val reqId = UUID.randomUUID().toString().replace("-", "")
                val ssml = buildSsml(segment)
                val ssmlPayload = buildString {
                    append("X-RequestId:").append(reqId).append("\r\n")
                    append("Content-Type:application/ssml+xml\r\n")
                    append("X-Timestamp:").append(edgeTimestamp()).append("Z\r\n")
                    append("Path:ssml\r\n\r\n")
                    append(ssml)
                }
                writeWsFrame(out, 0x1, ssmlPayload.toByteArray(Charsets.UTF_8))
                out.flush()

                // 3. Stream incoming WebSocket frames
                var receivedAudio = false
                var turnEnded = false
                val textAcc = ByteArrayOutputStream()
                val binAcc = ByteArrayOutputStream()
                var currentOpcode = -1

                while (!cancelled) {
                    val frame = readWsFrame(input) ?: break
                    val opcode = if (frame.opcode == 0x0) currentOpcode else frame.opcode
                    if (frame.opcode != 0x0) currentOpcode = frame.opcode

                    when (opcode) {
                        0x1 -> {
                            textAcc.write(frame.payload)
                            if (frame.fin) {
                                val msg = textAcc.toString("UTF-8")
                                textAcc.reset()
                                if (msg.contains("Path:turn.end")) {
                                    turnEnded = true
                                    break
                                }
                            }
                        }
                        0x2 -> {
                            binAcc.write(frame.payload)
                            if (frame.fin) {
                                val data = binAcc.toByteArray()
                                binAcc.reset()
                                if (data.size >= 2) {
                                    val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                                    val audioStart = 2 + headerLen
                                    if (audioStart in 2..data.size) {
                                        val headerText = String(data, 2, headerLen, Charsets.UTF_8)
                                        if (headerText.contains("Path:audio") && audioStart < data.size) {
                                            receivedAudio = true
                                            sink.append(data, audioStart, data.size - audioStart)
                                        }
                                    }
                                }
                            }
                        }
                        0x8 -> break // Close
                        0x9 -> writeWsFrame(out, 0xA, frame.payload) // Pong
                        0xA -> Unit // Pong
                    }
                }
                if (!cancelled && !receivedAudio) {
                    throw EdgeTtsException(
                        if (turnEnded) "Edge TTS returned no audio for this text"
                        else "Edge TTS connection closed before audio"
                    )
                }
                return
            } finally {
                synchronized(socketLock) {
                    if (activeSocket === socket) activeSocket = null
                }
                runCatching { socket.close() }
            }
        }
    }

    /** Returns null only when clock skew was adjusted and caller should retry once. */
    private fun openWebSocketWithRetryCheck(alreadyRetried: Boolean): SSLSocket? {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val raw = factory.createSocket() as SSLSocket
        raw.soTimeout = READ_TIMEOUT_MS
        raw.connect(InetSocketAddress(EDGE_HOST, EDGE_PORT), CONNECT_TIMEOUT_MS)
        raw.startHandshake()

        val connId = UUID.randomUUID().toString().replace("-", "")
        val gec = EdgeDrm.generateSecMsGecV2()
        val muid = EdgeDrm.generateMuid()
        val wsKeyBytes = ByteArray(16).also { random.nextBytes(it) }
        val wsKey = Base64.encodeToString(wsKeyBytes, Base64.NO_WRAP)

        val request = buildString {
            append("GET ").append(EDGE_PATH)
            append("?TrustedClientToken=").append(EdgeDrm.TRUSTED_CLIENT_TOKEN)
            append("&Sec-MS-GEC=").append(gec)
            append("&Sec-MS-GEC-Version=").append(EdgeDrm.SEC_MS_GEC_VERSION)
            append("&ConnectionId=").append(connId)
            append(" HTTP/1.1\r\n")
            append("Host: ").append(EDGE_HOST).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("Pragma: no-cache\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Origin: ").append(EDGE_ORIGIN).append("\r\n")
            append("Cookie: muid=").append(muid).append(";\r\n")
            append("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ")
            append("(KHTML, like Gecko) Chrome/").append(EdgeDrm.CHROMIUM_MAJOR)
            append(".0.0.0 Safari/537.36 Edg/").append(EdgeDrm.CHROMIUM_MAJOR).append(".0.0.0\r\n\r\n")
        }
        raw.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
        raw.getOutputStream().flush()

        val headers = readHttpHeaders(raw.getInputStream())
        val statusLine = headers.firstOrNull().orEmpty()
        if (statusLine.contains("101")) return raw

        val dateHeader = headers.firstOrNull { it.startsWith("Date:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()
        runCatching { raw.close() }
        if (!alreadyRetried && statusLine.contains("403") && EdgeDrm.adjustClockSkewFromDateHeader(dateHeader)) {
            Log.i(TAG, "Adjusted clock skew from Edge TTS 403 Date header; retrying")
            return null
        }
        throw EdgeTtsException("Edge TTS handshake failed: $statusLine")
    }

    private fun streamFromCustomHttp(segment: SpeechSegment, sink: StreamingMp3Source) {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        synchronized(socketLock) {
            if (cancelled) {
                connection.disconnect()
                return
            }
            activeHttp = connection
        }
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "audio/mpeg")
            connection.setRequestProperty("User-Agent", "AetherAI/1.0 (Android)")
            val payload = buildString {
                append("{\"text\":\"").append(escapeJson(segment.text)).append("\",")
                append("\"voice\":\"").append(segment.voice).append("\",")
                append("\"rate\":\"").append(formatRate(rate)).append("\",")
                append("\"pitch\":\"").append(formatPitch(pitch)).append("\",")
                append("\"volume\":\"").append(formatVolume(volume)).append("\"}")
            }
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw EdgeTtsException("Edge TTS HTTP $code")
            connection.inputStream.use { input ->
                val buf = ByteArray(8192)
                while (!cancelled) {
                    val count = input.read(buf)
                    if (count < 0) break
                    if (count > 0) sink.append(buf, 0, count)
                }
            }
        } finally {
            synchronized(socketLock) { if (activeHttp === connection) activeHttp = null }
            runCatching { connection.disconnect() }
        }
    }

    private fun decodeAndPlayMp3Stream(source: StreamingMp3Source, onLevel: (Float) -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        try {
            extractor.setDataSource(source)
            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = candidate
                    break
                }
            }
            val mediaFormat = format ?: throw EdgeTtsException("No audio track in Edge TTS stream")
            extractor.selectTrack(audioTrackIndex)
            val mime = mediaFormat.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = mediaFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = if (mediaFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                mediaFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(mediaFormat, null, null, 0)
                start()
            }

            val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) throw EdgeTtsException("Unsupported AudioTrack config ($sampleRate Hz)")
            val output = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minBuf.coerceAtLeast(8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            output.setVolume(volume.coerceIn(0f, 1f))
            synchronized(playbackLock) {
                if (cancelled) {
                    output.release()
                    return
                }
                activeTrack = output
                output.play()
            }
            track = output

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val totalFramesWritten = java.util.concurrent.atomic.AtomicLong(0)
            val bytesPerFrame = channels * 2
            while (!outputDone && !cancelled) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && !cancelled) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val pcm = ByteArray(info.size)
                        outBuf.get(pcm)
                        val writtenBytes = writePcmAndReportLevel(output, pcm, sampleRate * bytesPerFrame / 50, onLevel)
                        totalFramesWritten.addAndGet((writtenBytes / bytesPerFrame).toLong())
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
            val drainDeadline = android.os.SystemClock.elapsedRealtime() + 2_000L
            val targetFrames = totalFramesWritten.get()
            while (!cancelled && targetFrames > 0 &&
                output.playbackHeadPosition.toLong() < targetFrames &&
                android.os.SystemClock.elapsedRealtime() < drainDeadline
            ) {
                if (synchronized(playbackLock) { activeTrack !== output }) break
                Thread.sleep(10)
            }
        } finally {
            synchronized(playbackLock) { if (activeTrack === track) activeTrack = null }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { track?.pause(); track?.flush(); track?.release() }
            onLevel(0f)
        }
    }

    private fun writePcmAndReportLevel(
        output: AudioTrack,
        pcm: ByteArray,
        chunkBytes: Int,
        onLevel: (Float) -> Unit
    ): Int {
        val step = chunkBytes.coerceAtLeast(640) and -2
        var offset = 0
        while (offset < pcm.size && !cancelled) {
            val count = minOf(step, pcm.size - offset)
            val written = synchronized(playbackLock) {
                if (activeTrack !== output || cancelled) -1
                else output.write(pcm, offset, count, AudioTrack.WRITE_NON_BLOCKING)
            }
            if (written < 0) break
            if (written == 0) {
                Thread.sleep(6)
                continue
            }
            var sumSq = 0.0
            var sampleCount = 0
            var i = offset
            val end = offset + written - 1
            while (i < end) {
                val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble() / 32768.0
                sumSq += sample * sample
                sampleCount++
                i += 2
            }
            if (sampleCount > 0) {
                onLevel((sqrt(sumSq / sampleCount).toFloat() * 4.2f).coerceIn(0f, 1f))
            }
            offset += written
        }
        return offset
    }

    private fun buildSsml(segment: SpeechSegment): String {
        val lang = if (segment.isTamil) "ta-IN" else "en-IN"
        val escaped = escapeXml(segment.text)
        return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$lang'>" +
            "<voice name='${segment.voice}'>" +
            "<prosody pitch='${formatPitch(pitch)}' rate='${formatRate(rate)}' volume='${formatVolume(volume)}'>" +
            escaped +
            "</prosody></voice></speak>"
    }

    private fun splitMixedClause(clause: String): List<Pair<String, Boolean>> {
        val tokens = clause.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        data class Run(val words: MutableList<String>, val isTamil: Boolean)
        val runs = mutableListOf<Run>()
        for (token in tokens) {
            val tamil = token.count { it.isTamilChar() }
            val latin = token.count { it in 'a'..'z' || it in 'A'..'Z' }
            val tokenTamil = when {
                tamil > 0 -> true
                latin > 0 -> false
                else -> runs.lastOrNull()?.isTamil ?: false
            }
            val last = runs.lastOrNull()
            if (last != null && last.isTamil == tokenTamil) last.words += token
            else runs += Run(mutableListOf(token), tokenTamil)
        }
        // Absorb tiny 1-2 word foreign insertions into the neighboring run.
        if (runs.size >= 2) {
            val smoothed = mutableListOf<Run>()
            for (i in runs.indices) {
                val r = runs[i]
                if (r.words.size <= 2 && smoothed.isNotEmpty()) {
                    smoothed.last().words.addAll(r.words)
                } else {
                    val prev = smoothed.lastOrNull()
                    if (prev != null && prev.isTamil == r.isTamil) prev.words.addAll(r.words)
                    else smoothed += r
                }
            }
            return smoothed.map { it.words.joinToString(" ") to it.isTamil }
        }
        return runs.map { it.words.joinToString(" ") to it.isTamil }
    }

    private fun Char.isTamilChar(): Boolean = this in '\u0B80'..'\u0BFF'

    private fun cleanText(s: String): String = buildString(s.length) {
        for (ch in s) {
            val code = ch.code
            if (code in 0..8 || code in 11..12 || code in 14..31) append(' ')
            else append(ch)
        }
    }.trim()

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")

    private fun formatRate(value: Float): String {
        val pct = ((value - 1f) * 100f).roundToInt()
        return if (pct >= 0) "+$pct%" else "$pct%"
    }

    private fun formatPitch(value: Float): String {
        val hz = ((value - 1f) * 50f).roundToInt()
        return if (hz >= 0) "+${hz}Hz" else "${hz}Hz"
    }

    private fun formatVolume(value: Float): String {
        val pct = ((value - 1f) * 100f).roundToInt().coerceIn(-100, 100)
        return if (pct >= 0) "+$pct%" else "$pct%"
    }

    private fun edgeTimestamp(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun readHttpHeaders(input: InputStream): List<String> {
        val lines = mutableListOf<String>()
        val cur = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) break
            if (b == '\n'.code) {
                val line = cur.toString().trimEnd('\r')
                cur.clear()
                if (line.isEmpty()) break
                lines += line
            } else {
                cur.append(b.toChar())
            }
        }
        return lines
    }

    private data class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun writeWsFrame(out: OutputStream, opcode: Int, data: ByteArray) {
        val mask = ByteArray(4).also { random.nextBytes(it) }
        out.write(0x80 or (opcode and 0x0F))
        val len = data.size
        when {
            len <= 125 -> out.write(0x80 or len)
            len <= 65535 -> {
                out.write(0x80 or 126)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) out.write(((len.toLong() ushr shift) and 0xFFL).toInt())
            }
        }
        out.write(mask)
        val masked = ByteArray(len)
        for (i in data.indices) masked[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        out.write(masked)
    }

    private fun readWsFrame(input: BufferedInputStream): WsFrame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) throw EOFException("Truncated WebSocket frame")
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) {
            length = (((input.read() and 0xFF) shl 8) or (input.read() and 0xFF)).toLong()
        } else if (length == 127L) {
            length = 0L
            for (i in 0 until 8) {
                val v = input.read()
                if (v < 0) throw EOFException("Truncated frame length")
                length = (length shl 8) or (v and 0xFF).toLong()
            }
        }
        val maskKey = if (masked) readExact(input, 4) else null
        val payload = readExact(input, length.toInt())
        if (maskKey != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun readExact(input: InputStream, size: Int): ByteArray {
        val out = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = input.read(out, offset, size - offset)
            if (n < 0) throw EOFException("Unexpected end of WebSocket stream")
            offset += n
        }
        return out
    }

    /**
     * Thread-safe growing byte buffer allowing MediaExtractor to begin probing and
     * decoding MP3 chunks as they arrive over the WebSocket.
     */
    private class StreamingMp3Source : MediaDataSource() {
        private val lock = Object()
        private var buffer = ByteArray(32_768)
        private var length = 0
        private var finished = false
        private var aborted = false
        private var failure: Throwable? = null

        fun append(src: ByteArray, offset: Int, count: Int) {
            synchronized(lock) {
                if (aborted) return
                val needed = length + count
                if (needed > buffer.size) {
                    var nextCap = buffer.size * 2
                    while (nextCap < needed) nextCap *= 2
                    buffer = buffer.copyOf(nextCap)
                }
                src.copyInto(buffer, length, offset, offset + count)
                length = needed
                lock.notifyAll()
            }
        }

        fun finish() {
            synchronized(lock) {
                finished = true
                lock.notifyAll()
            }
        }

        fun fail(t: Throwable) {
            synchronized(lock) {
                failure = t
                finished = true
                lock.notifyAll()
            }
        }

        fun abort() {
            synchronized(lock) {
                aborted = true
                finished = true
                lock.notifyAll()
            }
        }

        fun currentSize(): Int = synchronized(lock) { length }

        fun awaitInitialData(minBytes: Int, timeoutMs: Long) {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (!aborted && !finished && length < minBytes) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    lock.wait(remaining)
                }
            }
        }

        override fun readAt(position: Long, out: ByteArray, offset: Int, size: Int): Int {
            if (position < 0) return -1
            val pos = position.toInt()
            synchronized(lock) {
                while (!aborted && !finished && pos >= length) {
                    lock.wait(200)
                }
                if (aborted || failure != null) return -1
                if (pos >= length) return -1
                val available = minOf(size, length - pos)
                buffer.copyInto(out, offset, pos, pos + available)
                return available
            }
        }

        override fun getSize(): Long = synchronized(lock) {
            if (finished) length.toLong() else -1L
        }

        override fun close() {
            abort()
        }
    }
}
