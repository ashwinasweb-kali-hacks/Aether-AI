package com.aether.ai.live

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

internal class LiveAudio(private val context: Context) {
    private val captureWorker = Dispatchers.IO.limitedParallelism(1)
    private val speechWorker = Dispatchers.IO.limitedParallelism(1)
    private val playbackLock = Any()
    private var track: AudioTrack? = null
    @Volatile private var recording: AudioRecord? = null
    @Volatile var muted = false
    private var synthesizer: OfflineTts? = null

    /**
     * Offline STT loop: Silero VAD + Zipformer streaming transducer.
     */
    suspend fun listen(
        onReady: () -> Unit,
        onVoice: () -> Unit,
        onText: (String, Boolean) -> Unit,
        onLevel: (Float) -> Unit
    ) = withContext(captureWorker) {
        val asr = OnlineRecognizer(context.assets, OnlineRecognizerConfig(
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "live/asr/encoder-epoch-99-avg-1.int8.onnx",
                    decoder = "live/asr/decoder-epoch-99-avg-1.onnx",
                    joiner = "live/asr/joiner-epoch-99-avg-1.int8.onnx"
                ),
                tokens = "live/asr/tokens.txt", numThreads = 2, modelType = "zipformer"
            )
        ))
        try {
            val stream = asr.createStream()
            try {
                val decoderTail = FloatArray(RATE * 3 / 10)
                var heard = false
                var previous = ""
                var silence = 0
                var utterance = 0

                withMicrophoneVad(
                    onReady = onReady,
                    onMutedReset = { vad ->
                        vad.reset()
                        asr.reset(stream)
                        heard = false
                        previous = ""
                        silence = 0
                        utterance = 0
                        onLevel(0f)
                    },
                    onFrame = { _, samples, speech, level ->
                        onLevel(level)
                        stream.acceptWaveform(samples, RATE)
                        while (asr.isReady(stream)) asr.decode(stream)
                        if (speech && !heard) {
                            heard = true
                            onVoice()
                        }
                        silence = if (speech) 0 else silence + 1
                        utterance = if (heard) utterance + 1 else 0
                        val result = if (heard) asr.getResult(stream).text.trim() else ""
                        val ended = heard && ((!speech && (asr.isEndpoint(stream) || silence >= 7)) || utterance >= 500)
                        if (ended) {
                            stream.acceptWaveform(decoderTail, RATE)
                            while (asr.isReady(stream)) asr.decode(stream)
                            val finalText = asr.getResult(stream).text.trim()
                            val words = finalText.filter { it.isLetterOrDigit() }
                            if (words.length > 1 || words.singleOrNull()?.isDigit() == true) onText(finalText, true)
                            else onText("", false)
                            asr.reset(stream)
                            heard = false
                            previous = ""
                            utterance = 0
                            silence = 0
                        } else if (result != previous) {
                            previous = result
                            onText(result, false)
                        } else if (!heard && silence >= 30) {
                            asr.reset(stream)
                            silence = 0
                        }
                    }
                )
            } finally {
                stream.release()
            }
        } finally {
            asr.release()
        }
    }

    /**
     * Online microphone capture: Silero VAD + pre-roll buffer + AcousticEchoCanceler
     * + NoiseSuppressor. Delivers clean 16 kHz mono PCM utterances to Groq Whisper,
     * and fires [onBargeIn] when sustained speech starts while the assistant speaks.
     */
    suspend fun listenOnline(
        onReady: () -> Unit,
        onVoice: () -> Unit,
        onBargeIn: () -> Unit,
        onUtterance: (ShortArray) -> Unit,
        onLevel: (Float) -> Unit
    ) = withContext(captureWorker) {
        val preRoll = ArrayDeque<ShortArray>(PRE_ROLL_FRAMES)
        val collected = ArrayList<ShortArray>()
        var heard = false
        var speechFrames = 0
        var consecutiveSpeech = 0
        var silence = 0
        var utterance = 0

        withMicrophoneVad(
            onReady = onReady,
            onMutedReset = { vad ->
                vad.reset()
                preRoll.clear()
                collected.clear()
                heard = false
                speechFrames = 0
                consecutiveSpeech = 0
                silence = 0
                utterance = 0
                onLevel(0f)
            },
            onFrame = { pcm, _, speech, level ->
                onLevel(level)
                if (speech) {
                    consecutiveSpeech++
                    if (consecutiveSpeech == BARGE_IN_FRAMES) {
                        onBargeIn()
                    }
                } else {
                    consecutiveSpeech = 0
                }

                if (!heard) {
                    if (preRoll.size >= PRE_ROLL_FRAMES) preRoll.removeFirst()
                    preRoll.addLast(pcm.copyOf())
                    if (speech) {
                        heard = true
                        speechFrames = 1
                        silence = 0
                        utterance = preRoll.size
                        collected.addAll(preRoll)
                        preRoll.clear()
                        onVoice()
                    }
                    return@withMicrophoneVad
                }

                collected += pcm.copyOf()
                utterance++
                if (speech) {
                    speechFrames++
                    silence = 0
                } else {
                    silence++
                }

                val ended = (!speech && silence >= ONLINE_END_SILENCE_FRAMES) || utterance >= ONLINE_MAX_FRAMES
                if (ended) {
                    if (speechFrames >= MIN_SPEECH_FRAMES) {
                        val totalSize = collected.sumOf { it.size }
                        val merged = ShortArray(totalSize)
                        var offset = 0
                        for (arr in collected) {
                            arr.copyInto(merged, offset)
                            offset += arr.size
                        }
                        onUtterance(merged)
                    }
                    collected.clear()
                    preRoll.clear()
                    heard = false
                    speechFrames = 0
                    silence = 0
                    utterance = 0
                }
            }
        )
    }

    /** Shared AudioRecord + AEC + NS + Silero VAD loop used by both online and offline STT. */
    @SuppressLint("MissingPermission")
    private suspend fun withMicrophoneVad(
        onReady: () -> Unit,
        onMutedReset: (Vad) -> Unit,
        onFrame: (pcm: ShortArray, floatSamples: FloatArray, speech: Boolean, level: Float) -> Unit
    ) {
        currentCoroutineContext().ensureActive()
        val vad = Vad(context.assets, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "live/silero_vad.onnx", minSilenceDuration = 0.32f
            ), numThreads = 1
        ))
        try {
            currentCoroutineContext().ensureActive()
            val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0) { "Microphone format unavailable" }
            val input = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minimum.coerceAtLeast(4096)
            )
            try {
                check(input.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
                recording = input
                val echo = runCatching { AcousticEchoCanceler.create(input.audioSessionId)?.apply { enabled = true } }.getOrNull()
                val noise = runCatching { NoiseSuppressor.create(input.audioSessionId)?.apply { enabled = true } }.getOrNull()
                try {
                    currentCoroutineContext().ensureActive()
                    input.startRecording()
                    check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone could not start" }
                    onReady()

                    val pcm = ShortArray(FRAME_SAMPLES)
                    val samples = FloatArray(FRAME_SAMPLES)
                    var wasMuted = false
                    while (currentCoroutineContext().isActive) {
                        if (muted) {
                            if (!wasMuted) {
                                input.stop()
                                onMutedReset(vad)
                                wasMuted = true
                            }
                            delay(35)
                            continue
                        }
                        if (wasMuted) {
                            input.startRecording()
                            wasMuted = false
                        }
                        var offset = 0
                        while (offset < pcm.size && currentCoroutineContext().isActive) {
                            val count = input.read(pcm, offset, pcm.size - offset)
                            if (count <= 0) break
                            offset += count
                        }
                        if (!currentCoroutineContext().isActive) break
                        check(offset == pcm.size) { "Microphone disconnected" }
                        if (muted) continue

                        var power = 0f
                        for (i in pcm.indices) {
                            val sample = pcm[i] / 32768f
                            samples[i] = sample
                            power += sample * sample
                        }
                        val level = (sqrt(power / pcm.size) * 7f).coerceIn(0f, 1f)
                        vad.acceptWaveform(samples)
                        val speech = vad.isSpeechDetected()
                        while (!vad.empty()) vad.pop()
                        onFrame(pcm, samples, speech, level)
                    }
                } finally {
                    runCatching { input.stop() }
                    noise?.release()
                    echo?.release()
                }
            } finally {
                recording = null
                input.release()
            }
        } finally {
            vad.release()
        }
    }

    suspend fun prepareVoice() = withContext(speechWorker) {
        if (synthesizer == null) {
            // Sherpa loads the model assets while eSpeak reads a private on-disk data directory.
            synthesizer = OfflineTts(context.assets, OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = "live/tts/model.int8.onnx", voices = "live/tts/voices.bin",
                        tokens = "live/tts/tokens.txt", dataDir = phonemizerPath()
                    ), numThreads = 2
                ), maxNumSentences = 1
            ))
            check(synthesizer?.sampleRate()?.let { it > 0 } == true) { "Offline voice could not load" }
        }
    }

    private fun phonemizerPath(): String {
        val source = "live/tts/espeak-ng-data"
        val destination = File(context.filesDir, source)
        val ready = File(destination, ".aether-ready")
        fun copy(path: String, to: File) {
            val children = context.assets.list(path).orEmpty()
            if (children.isEmpty()) context.assets.open(path).use { input ->
                to.outputStream().use { input.copyTo(it) }
            } else {
                to.mkdirs()
                children.forEach { copy("$path/$it", File(to, it)) }
            }
        }
        if (!ready.isFile) {
            copy(source, destination)
            ready.createNewFile()
        }
        return destination.absolutePath
    }

    suspend fun speak(text: String, onLevel: (Float) -> Unit) {
        prepareVoice()
        withContext(speechWorker) {
            val voice = checkNotNull(synthesizer)
            val samples = voice.generate(text, 0, 1.05f)
            ensureActive()
            val size = AudioTrack.getMinBufferSize(samples.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            check(size > 0)
            val output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(samples.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                .setBufferSizeInBytes(size).setTransferMode(AudioTrack.MODE_STREAM).build()
            try {
                synchronized(playbackLock) {
                    ensureActive()
                    track = output
                    output.play()
                }
                var offset = 0
                while (offset < samples.samples.size && isActive) {
                    val count = minOf(samples.sampleRate / 30, samples.samples.size - offset)
                    val written = synchronized(playbackLock) {
                        if (track !== output) -1
                        else output.write(samples.samples, offset, count, AudioTrack.WRITE_NON_BLOCKING)
                    }
                    if (written < 0) break
                    if (written == 0) {
                        delay(8)
                    } else {
                        var power = 0f
                        for (i in offset until offset + written) power += samples.samples[i] * samples.samples[i]
                        onLevel((sqrt(power / written) * 4).coerceIn(0f, 1f))
                        offset += written
                    }
                }
                val drainDeadline = SystemClock.elapsedRealtime() + 1_500L
                while (isActive && output.playbackHeadPosition < offset && SystemClock.elapsedRealtime() < drainDeadline) {
                    if (synchronized(playbackLock) { track !== output }) break
                    delay(8)
                }
            } finally {
                synchronized(playbackLock) { if (track === output) track = null }
                output.release()
                onLevel(0f)
            }
        }
    }

    fun cutPlayback() {
        synchronized(playbackLock) {
            val current = track ?: return
            track = null
            runCatching { current.pause(); current.flush() }
        }
    }

    fun stopRecording() {
        runCatching { recording?.stop() }
    }

    suspend fun releaseVoice() = withContext(speechWorker) {
        synthesizer?.release()
        synthesizer = null
    }

    private companion object {
        const val RATE = 16_000
        const val FRAME_SAMPLES = 512 // 32 ms at 16 kHz
        const val PRE_ROLL_FRAMES = 8 // ~256 ms pre-roll
        const val BARGE_IN_FRAMES = 4 // ~128 ms sustained speech to interrupt playback
        const val MIN_SPEECH_FRAMES = 5 // ~160 ms speech minimum
        const val ONLINE_END_SILENCE_FRAMES = 12 // ~384 ms trailing silence
        const val ONLINE_MAX_FRAMES = 480 // ~15.4 s max utterance
    }
}
