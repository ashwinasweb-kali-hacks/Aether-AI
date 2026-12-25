package com.aether.ai.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.aether.ai.data.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class VoiceState { IDLE, LISTENING, FINALISING }

/**
 * Speech input on top of the platform APIs. Speech recognition may run
 * on-device (Android 12+ with an installed language pack) or through the
 * device's configured recognition service. The UI shows which one is in use;
 * we never claim offline capability we do not have.
 */
class VoiceController(private val context: Context, private val settings: SettingsStore) {

    companion object {
        private const val TAG = "VoiceController"
    }

    private val main = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(VoiceState.IDLE)
    val state: StateFlow<VoiceState> = _state

    /** Real microphone RMS level for the waveform, 0..1. */
    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude

    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var onFinalResult: ((String) -> Unit)? = null

    fun recognitionAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun onDeviceRecognitionAvailable(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) SpeechRecognizer.isOnDeviceRecognitionAvailable(context) else false

    fun recognitionServiceName(): String {
        val resolve = context.packageManager.resolveService(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0
        )
        return resolve?.serviceInfo?.packageName ?: "unknown"
    }

    // ------------------------------------------------------------------ input

    fun startListening(localeTag: String = settings.sttLocale) {
        if (!recognitionAvailable()) {
            _error.value = "No speech recognition service is installed on this device."
            return
        }
        _error.value = null
        _partial.value = ""
        _state.value = VoiceState.LISTENING

        main.post {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(listener)
                startListening(buildIntent(localeTag))
            }
        }
    }

    fun stopListening() {
        main.post {
            try {
                recognizer?.stopListening()
            } catch (t: Throwable) {
                Log.w(TAG, "stopListening: ${t.message}")
            }
        }
        if (_state.value == VoiceState.LISTENING) _state.value = VoiceState.FINALISING
    }

    fun cancelListening() {
        main.post {
            try {
                recognizer?.cancel()
            } catch (t: Throwable) {
                Log.w(TAG, "cancel: ${t.message}")
            }
        }
        _partial.value = ""
        _amplitude.value = 0f
        _state.value = VoiceState.IDLE
        onFinalResult = null
    }

    fun setFinalCallback(cb: ((String) -> Unit)?) {
        onFinalResult = cb
    }

    private fun buildIntent(localeTag: String): Intent {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            if (Build.VERSION.SDK_INT >= 23) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            if (Build.VERSION.SDK_INT >= 31) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY)
            }
        }
        return intent
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            _state.value = VoiceState.LISTENING
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            // Recognizer reports roughly -2..10 dB; map to a 0..1 bar.
            val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            _amplitude.value = norm
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            _amplitude.value = 0f
            if (_state.value == VoiceState.LISTENING) _state.value = VoiceState.FINALISING
        }

        override fun onError(error: Int) {
            _amplitude.value = 0f
            _state.value = VoiceState.IDLE
            val msg = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                SpeechRecognizer.ERROR_CLIENT -> "Recogniser client error"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission denied"
                SpeechRecognizer.ERROR_NETWORK -> "Recognition needs a network connection right now"
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Recognition network timeout"
                SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recogniser busy"
                SpeechRecognizer.ERROR_SERVER -> "Recognition service error"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected"
                else -> "Speech error $error"
            }
            if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                _error.value = msg
            }
        }

        override fun onResults(results: Bundle?) {
            _amplitude.value = 0f
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            _partial.value = text
            _state.value = VoiceState.IDLE
            if (text.isNotEmpty()) onFinalResult?.invoke(text)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.let { _partial.value = it }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

}
