package com.aether.ai.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.aether.ai.AetherApp
import com.aether.ai.MainActivity
import com.aether.ai.automation.automationHistory
import com.aether.ai.automation.followingAutomationConfirmation
import com.aether.ai.automation.stats
import com.aether.ai.chat.visibleReply
import com.aether.ai.cloud.CloudFailure
import com.aether.ai.cloud.CloudMessage
import com.aether.ai.cloud.CloudProvider
import com.aether.ai.cloud.GroqSttClient
import com.aether.ai.cloud.ImagePayload
import com.aether.ai.cloud.NvidiaLiveClient
import com.aether.ai.cloud.PiiGuard
import com.aether.ai.engine.VisionImage
import com.aether.ai.tts.EdgeTtsClient
import com.aether.ai.tts.EdgeTtsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class LivePhase(val label: String) {
    STARTING("Preparing Live"),
    LISTENING("Listening"),
    THINKING("Thinking"),
    SPEAKING("Speaking"),
    SHARING("Sharing screen")
}

internal data class LiveState(
    val active: Boolean = false,
    val phase: LivePhase = LivePhase.STARTING,
    val conversationState: LiveConversationState = LiveConversationState.IDLE,
    val source: LiveSource = LiveSource.NONE,
    val sourceReady: Boolean = false,
    val modelReady: Boolean = false,
    val downloadProgress: Float? = null,
    val muted: Boolean = false,
    val userSpeaking: Boolean = false,
    val speaker: Boolean = true,
    val visualHints: Boolean = false,
    val glow: Float = 0.65f,
    val partial: String = "",
    val reply: String = "",
    val transcript: List<Pair<String, String>> = emptyList(),
    val error: String = "",
    val liveMode: LiveMode = LiveMode.OFFLINE,
    val internetAvailable: Boolean = true,
    val internetRestoredOffer: Boolean = false,
    val componentStatus: LiveComponentStatus = LiveComponentStatus(),
    val lastLatencyMs: Long? = null
)

internal object LiveSession {
    val state = MutableStateFlow(LiveState())
    val level = MutableStateFlow(0f)
    val activityVisible = MutableStateFlow(false)
    val openRequests = MutableStateFlow(0)
    @Volatile var pendingMode: LiveMode = LiveMode.OFFLINE
    var service: LiveService? = null

    fun isInternetAvailable(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val network = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && (
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
    }.getOrDefault(false)

    fun dispatch(context: Context, action: String, projection: Intent? = null) {
        val intent = Intent(context, LiveService::class.java).setAction(action)
        if (projection != null) intent.putExtra("projection", projection)
        try {
            if (action == LiveService.START && service == null) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        } catch (e: RuntimeException) {
            state.update { it.copy(error = e.localizedMessage ?: "Live action unavailable") }
        }
    }

    fun dispatchModeSwitch(context: Context, mode: LiveMode) {
        pendingMode = mode
        val intent = Intent(context, LiveService::class.java)
            .setAction(LiveService.SWITCH_MODE)
            .putExtra("mode", mode.name)
        runCatching { context.startService(intent) }
    }
}

internal class LiveService : LifecycleService() {
    private val container get() = (application as AetherApp).container
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val inference = Dispatchers.Default.limitedParallelism(1)
    private val gemma = GemmaLiveModel()
    private val gemmaMutex = Mutex()
    @Volatile private var gemmaOpen = false

    private var setup: Job? = null
    private var modeSwitchJob: Job? = null
    private var cleanup: Job? = null
    private var chatReserved = false

    private val audio by lazy { LiveAudio(this) }
    private val soundManager by lazy { getSystemService(AudioManager::class.java) }
    private var previousAudioMode: Int? = null
    private var selectedSpeakerRoute = false

    private var microphone: Job? = null
    private var transcriptionJob: Job? = null
    private var turn: Job? = null
    private var speech: Job? = null

    @Volatile private var speakingSince = 0L
    private var echoUntil = 0L
    private var lastSpoken = ""
    private var conversationId: String? = null
    private var front = false
    private var rememberFacts = false
    private var voiceError = ""
    private var visualTurn = false
    @Volatile private var currentTurnPreviewOrPassive = false
    private var sourceTimeout: Job? = null
    private var screenIntro: Job? = null
    private var screenIntroduced = false
    private var queuedQuestion: String? = null
    private var lastSpeech = 0L
    private var lastHint = 0L
    private var running = false
    private var visuals: LiveVisuals? = null
    private var overlay: LiveOverlay? = null
    private var thermalListenerRegistered = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var autoSwitchedOfflineFromDisconnect = false

    var liveMode: LiveMode = LiveMode.OFFLINE
        private set
    private var nvidiaClient: NvidiaLiveClient? = null
    private var groqStt: GroqSttClient? = null
    private var edgeTts: EdgeTtsClient? = null

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        visuals?.intervalMs = if (status >= PowerManager.THERMAL_STATUS_MODERATE) 3_000 else 1_250
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            START -> if (!running && cleanup == null) startSession()
            END -> finishSession()
            MUTE -> mute()
            SPEAKER -> speaker()
            INTERRUPT -> interrupt()
            GLOW -> setGlow(if (LiveSession.state.value.glow > 0f) 0f else 0.65f)
            CAMERA -> enableCamera(false)
            FLIP -> enableCamera(true)
            SOURCE_OFF -> stopVisuals()
            SWITCH_MODE -> {
                val target = intent.getStringExtra("mode")?.let { name ->
                    LiveMode.entries.firstOrNull { it.name == name }
                }
                if (target != null && running) switchMode(target)
            }
            DISMISS_NOTICE -> {
                LiveSession.state.update {
                    it.copy(
                        internetRestoredOffer = false,
                        componentStatus = it.componentStatus.copy(notice = "")
                    )
                }
            }
            SCREEN -> {
                @Suppress("DEPRECATION")
                val result = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("projection", Intent::class.java)
                else intent.getParcelableExtra<Intent>("projection")
                if (result != null && running) enableScreen(result)
            }
            STOP_AI -> {
                container.aiRuntime.stop()
            }
        }
        if (!running && intent?.action != START) stopSelf()
        return START_NOT_STICKY
    }

    private fun startSession() {
        LiveSession.state.value = LiveState()
        try {
            publish(LiveSource.NONE)
        } catch (e: RuntimeException) {
            finishSession(e.localizedMessage ?: "Microphone permission required")
            return
        }
        if (container.aiRuntime.stopped.value || LiveSession.service != null) {
            finishSession("AI is stopping. Try again in a moment.")
            return
        }

        running = true
        val initialOnline = LiveSession.isInternetAvailable(this)
        val requestedMode = LiveSession.pendingMode
        liveMode = if (requestedMode == LiveMode.ONLINE && !initialOnline) LiveMode.OFFLINE else requestedMode
        autoSwitchedOfflineFromDisconnect = (requestedMode == LiveMode.ONLINE && !initialOnline)

        LiveSession.service = this
        LiveSession.state.value = LiveState(
            active = true,
            phase = LivePhase.STARTING,
            conversationState = LiveConversationState.IDLE,
            liveMode = liveMode,
            internetAvailable = initialOnline,
            componentStatus = if (autoSwitchedOfflineFromDisconnect) {
                LiveComponentStatus(notice = "No internet connection — started in Offline mode")
            } else LiveComponentStatus()
        )
        registerNetworkMonitor()

        setup = scope.launch {
            try {
                prepareAudioAndVisualInfrastructure()
                if (liveMode == LiveMode.ONLINE) {
                    prepareOnlineClients()
                    LiveSession.state.update { it.copy(modelReady = true, downloadProgress = null) }
                    val sttFallback = LiveSession.state.value.componentStatus.sttFallback
                    startMicrophoneLoop(useGroqStt = !sttFallback)
                } else {
                    ensureOfflineEnginesReady()
                    LiveSession.state.update { it.copy(modelReady = true, downloadProgress = null) }
                    startMicrophoneLoop(useGroqStt = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e(TAG, "Live setup failed", e)
                finishSession(e.localizedMessage ?: "Live conversation could not start.")
            } catch (e: LinkageError) {
                Log.e(TAG, "LiteRT-LM could not load", e)
                finishSession("LiteRT-LM could not start on this device.")
            }
        }
    }

    private suspend fun prepareOnlineClients() {
        val groqKey = container.credentials.apiKey(CloudProvider.GROQ)
        val nvidiaKey = container.credentials.apiKey(CloudProvider.NVIDIA)

        edgeTts = (edgeTts ?: EdgeTtsClient(this@LiveService)).apply {
            syncEdgeTtsSettings(this)
        }

        if (nvidiaKey.isNullOrBlank()) {
            // Fall back to offline Gemma if NVIDIA key is missing.
            LiveSession.state.update {
                it.copy(
                    componentStatus = it.componentStatus.copy(
                        aiFallback = true,
                        notice = "NVIDIA key missing — using offline Gemma"
                    )
                )
            }
            ensureOfflineEnginesReady()
        } else {
            nvidiaClient = NvidiaLiveClient(
                container.credentials,
                container.cloudLimiter(CloudProvider.NVIDIA),
                container.cloudUsage
            )
        }

        if (groqKey.isNullOrBlank()) {
            LiveSession.state.update {
                it.copy(
                    componentStatus = it.componentStatus.copy(
                        sttFallback = true,
                        notice = it.componentStatus.notice.ifBlank { "Groq key missing — using offline Zipformer" }
                    )
                )
            }
        } else {
            groqStt = GroqSttClient(
                container.credentials,
                container.cloudLimiter(CloudProvider.GROQ),
                container.cloudUsage
            )
        }
    }

    private suspend fun ensureOfflineEnginesReady() {
        gemmaMutex.withLock {
            if (!gemmaOpen) {
                val files = LiveModelFiles(this)
                val model = files.prepare { progress ->
                    LiveSession.state.update { it.copy(downloadProgress = progress) }
                }
                LiveSession.state.update { it.copy(downloadProgress = null) }
                if (!chatReserved) {
                    chatReserved = true
                    container.aiRuntime.suspendChatForLive()
                }
                val power = getSystemService(PowerManager::class.java)
                gemma.open(
                    model,
                    files.cacheDir,
                    allowGpu = !power.isPowerSaveMode &&
                        power.currentThermalStatus < PowerManager.THERMAL_STATUS_SEVERE
                )
                gemmaOpen = true
            }
        }
        runCatching {
            audio.prepareVoice()
            Log.i(TAG, "Offline speech synthesis ready")
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Log.e(TAG, "Offline speech synthesis unavailable", e)
            voiceError = e.localizedMessage ?: "Offline playback unavailable"
            LiveSession.state.update { it.copy(error = voiceError) }
        }
    }

    private fun syncEdgeTtsSettings(client: EdgeTtsClient) {
        client.endpoint = container.settings.liveEdgeTtsEndpoint
        client.voiceTamil = container.settings.liveTamilVoice
        client.voiceEnglish = container.settings.liveEnglishVoice
        client.rate = container.settings.liveEdgeTtsRate
        client.pitch = container.settings.liveEdgeTtsPitch
        client.volume = container.settings.liveEdgeTtsVolume
    }

    private fun prepareAudioAndVisualInfrastructure() {
        container.voice.cancelListening()
        runCatching {
            previousAudioMode = soundManager.mode
            soundManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                val available = soundManager.availableCommunicationDevices
                val headsetConnected = available.any {
                    it.type in setOf(
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_USB_HEADSET
                    )
                }
                if (!headsetConnected) {
                    available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let {
                        selectedSpeakerRoute = soundManager.setCommunicationDevice(it)
                    }
                }
            }
        }.onFailure { Log.w(TAG, "Using default Android audio routing", it) }

        lastSpeech = SystemClock.elapsedRealtime()
        visuals = LiveVisuals(
            this,
            onStopped = { message -> stopVisuals(message) },
            onSceneChanged = ::considerVisualHint,
            onFrameReady = ::visualReady,
            onScreenHidden = {
                if (LiveSession.state.value.source == LiveSource.SCREEN) {
                    LiveSession.state.update { it.copy(sourceReady = false) }
                }
            }
        )
        val power = getSystemService(PowerManager::class.java)
        visuals?.intervalMs = if (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) 3_000 else 1_250
        thermalListenerRegistered = runCatching {
            power.addThermalStatusListener(mainExecutor, thermalListener)
        }.onFailure { Log.w(TAG, "Thermal updates unavailable", it) }.isSuccess

        overlay = LiveOverlay(this)
        scope.launch {
            LiveSession.activityVisible.collect { overlay?.refresh() }
        }
    }

    /**
     * Switch between ONLINE and OFFLINE modes mid-conversation while preserving
     * conversation history, persistent memory session, and active camera/screen source.
     */
    private fun switchMode(targetMode: LiveMode, reasonNotice: String = "") {
        if (!running) return
        if (targetMode == liveMode && !LiveSession.state.value.componentStatus.anyFallback && reasonNotice.isBlank()) return
        if (targetMode == LiveMode.ONLINE && !LiveSession.isInternetAvailable(this)) {
            LiveSession.state.update {
                it.copy(
                    internetAvailable = false,
                    componentStatus = it.componentStatus.copy(notice = "No internet connection for Online mode")
                )
            }
            return
        }

        modeSwitchJob?.cancel()
        modeSwitchJob = scope.launch {
            interrupt()
            transcriptionJob?.cancel()
            microphone?.cancel()
            microphone = null
            autoSwitchedOfflineFromDisconnect = false

            liveMode = targetMode
            container.settings.liveMode = if (targetMode == LiveMode.ONLINE) "online" else "offline"

            LiveSession.state.update {
                it.copy(
                    liveMode = targetMode,
                    modelReady = targetMode == LiveMode.ONLINE || gemmaOpen,
                    phase = if (targetMode == LiveMode.OFFLINE && !gemmaOpen) LivePhase.STARTING else LivePhase.LISTENING,
                    conversationState = LiveConversationState.RECONNECTING,
                    internetRestoredOffer = false,
                    componentStatus = LiveComponentStatus(notice = reasonNotice),
                    error = ""
                )
            }
            overlay?.refresh()
            notification()

            try {
                if (targetMode == LiveMode.ONLINE) {
                    prepareOnlineClients()
                    LiveSession.state.update { it.copy(modelReady = true, downloadProgress = null) }
                    val sttFallback = LiveSession.state.value.componentStatus.sttFallback
                    startMicrophoneLoop(useGroqStt = !sttFallback)
                } else {
                    ensureOfflineEnginesReady()
                    LiveSession.state.update { it.copy(modelReady = true, downloadProgress = null) }
                    startMicrophoneLoop(useGroqStt = false)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.e(TAG, "Mode switch to $targetMode failed", e)
                LiveSession.state.update {
                    it.copy(
                        error = e.localizedMessage ?: "Could not switch to ${targetMode.label}",
                        conversationState = LiveConversationState.IDLE
                    )
                }
            }
        }
    }

    private fun startMicrophoneLoop(useGroqStt: Boolean) {
        microphone?.cancel()
        microphone = scope.launch {
            try {
                if (useGroqStt) {
                    audio.listenOnline(
                        onReady = {
                            scope.launch {
                                Log.i(TAG, "Online microphone + VAD ready (Groq Whisper)")
                                updateStates(LivePhase.LISTENING, LiveConversationState.LISTENING)
                            }
                        },
                        onVoice = {
                            scope.launch {
                                lastSpeech = SystemClock.elapsedRealtime()
                                if (running && speakingSince == 0L && !LiveSession.state.value.muted) {
                                    LiveSession.state.update {
                                        it.copy(
                                            userSpeaking = true,
                                            conversationState = LiveConversationState.DETECTING_SPEECH
                                        )
                                    }
                                    if (LiveSession.state.value.source == LiveSource.SCREEN) overlay?.refresh()
                                }
                            }
                        },
                        onBargeIn = {
                            scope.launch {
                                if (running && !LiveSession.state.value.muted &&
                                    ((speakingSince != 0L && SystemClock.elapsedRealtime() - speakingSince > 420L) ||
                                        currentTurnPreviewOrPassive)
                                ) {
                                    Log.i(TAG, "Barge-in speech detected; interrupting active playback/preview")
                                    interrupt()
                                }
                            }
                        },
                        onUtterance = { pcm ->
                            transcriptionJob?.cancel()
                            transcriptionJob = scope.launch {
                                handleCapturedOnlineUtterance(pcm)
                            }
                        },
                        onLevel = { if (speakingSince == 0L) LiveSession.level.value = it }
                    )
                } else {
                    audio.listen(
                        onReady = {
                            scope.launch {
                                Log.i(TAG, "Offline microphone, VAD and Zipformer ready")
                                updateStates(LivePhase.LISTENING, LiveConversationState.LISTENING)
                            }
                        },
                        onVoice = {
                            scope.launch {
                                lastSpeech = SystemClock.elapsedRealtime()
                                if (running && speakingSince == 0L && !LiveSession.state.value.muted) {
                                    LiveSession.state.update {
                                        it.copy(
                                            userSpeaking = true,
                                            conversationState = LiveConversationState.DETECTING_SPEECH
                                        )
                                    }
                                    if (LiveSession.state.value.source == LiveSource.SCREEN) overlay?.refresh()
                                }
                            }
                        },
                        onText = { text, final ->
                            scope.launch {
                                if (!running || LiveSession.state.value.muted) return@launch
                                if ((final || text.isBlank()) && LiveSession.state.value.userSpeaking) {
                                    LiveSession.state.update { it.copy(userSpeaking = false) }
                                    if (LiveSession.state.value.source == LiveSource.SCREEN) overlay?.refresh()
                                }
                                if (text.isNotBlank() && speakingSince != 0L &&
                                    SystemClock.elapsedRealtime() - speakingSince > 450 &&
                                    text.count { it.isLetter() } >= 3 && !likelyPlaybackEcho(text)
                                ) {
                                    interrupt()
                                }
                                if (final && !likelyPlaybackEcho(text)) {
                                    if (LiveSession.state.value.phase == LivePhase.THINKING && !currentTurnPreviewOrPassive) {
                                        queuedQuestion = text
                                        LiveSession.state.update { it.copy(partial = "") }
                                    } else {
                                        respond(text)
                                    }
                                } else if (!final && !likelyPlaybackEcho(text)) {
                                    LiveSession.state.update { it.copy(partial = text) }
                                }
                            }
                        },
                        onLevel = { if (speakingSince == 0L) LiveSession.level.value = it }
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.e(TAG, "Microphone loop failed", e)
                finishSession(e.localizedMessage ?: "Microphone unavailable")
            }
        }
    }

    private suspend fun handleCapturedOnlineUtterance(pcm: ShortArray) {
        if (!running || LiveSession.state.value.muted) return
        LiveSession.state.update {
            it.copy(
                userSpeaking = false,
                conversationState = LiveConversationState.TRANSCRIBING
            )
        }
        overlay?.refresh()

        val client = groqStt
        if (client == null) {
            fallbackSttToZipformer("Groq STT unavailable — switched to offline Zipformer")
            return
        }

        val transcript = try {
            client.transcribe(pcm)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "Groq STT failed, falling back to Zipformer", e)
            fallbackSttToZipformer(LivePipelineHelpers.fallbackReason("Groq STT", e))
            return
        }

        if (transcript.isNullOrBlank()) {
            if (running && turn?.isActive != true && speakingSince == 0L) {
                updateStates(LivePhase.LISTENING, LiveConversationState.LISTENING)
            }
            return
        }

        if (likelyPlaybackEcho(transcript)) {
            Log.d(TAG, "Filtered playback echo: $transcript")
            if (running && turn?.isActive != true && speakingSince == 0L) {
                updateStates(LivePhase.LISTENING, LiveConversationState.LISTENING)
            }
            return
        }

        if (LiveSession.state.value.phase == LivePhase.THINKING && !currentTurnPreviewOrPassive) {
            queuedQuestion = transcript
            LiveSession.state.update { it.copy(partial = "") }
        } else {
            respond(transcript)
        }
    }

    private fun fallbackSttToZipformer(notice: String) {
        LiveSession.state.update {
            it.copy(
                componentStatus = it.componentStatus.copy(sttFallback = true, notice = notice),
                conversationState = LiveConversationState.RECONNECTING
            )
        }
        startMicrophoneLoop(useGroqStt = false)
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch {
                    val hasNet = LiveSession.isInternetAvailable(this@LiveService)
                    val offer = hasNet && liveMode == LiveMode.OFFLINE && autoSwitchedOfflineFromDisconnect
                    LiveSession.state.update {
                        it.copy(internetAvailable = hasNet, internetRestoredOffer = offer)
                    }
                }
            }

            override fun onLost(network: Network) {
                scope.launch {
                    val stillConnected = LiveSession.isInternetAvailable(this@LiveService)
                    LiveSession.state.update { it.copy(internetAvailable = stillConnected) }
                    if (!stillConnected && running && liveMode == LiveMode.ONLINE) {
                        autoSwitchedOfflineFromDisconnect = true
                        switchMode(LiveMode.OFFLINE, "Internet disconnected — switched to Offline mode")
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val hasNet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                scope.launch {
                    val offer = hasNet && liveMode == LiveMode.OFFLINE && autoSwitchedOfflineFromDisconnect
                    LiveSession.state.update {
                        it.copy(internetAvailable = hasNet, internetRestoredOffer = offer)
                    }
                }
            }
        }
        if (runCatching { cm.registerDefaultNetworkCallback(callback) }.isSuccess) {
            networkCallback = callback
        }
    }

    fun setPreview(provider: androidx.camera.core.Preview.SurfaceProvider?) {
        visuals?.surfaceProvider = provider
    }

    fun setRememberFacts(enabled: Boolean) {
        rememberFacts = enabled
    }

    fun submitQuestion(text: String) {
        if (running && LiveSession.state.value.modelReady && text.isNotBlank()) {
            lastSpeech = SystemClock.elapsedRealtime()
            respond(text.trim().take(1500))
        }
    }

    fun setLiveMode(mode: LiveMode) {
        if (running) switchMode(mode)
        else liveMode = mode
    }

    private fun expectVisualSource(source: LiveSource) {
        sourceTimeout?.cancel()
        screenIntro?.cancel()
        screenIntroduced = false
        LiveSession.state.update { it.copy(source = source, sourceReady = false, error = "") }
        if (source == LiveSource.SCREEN) return
        sourceTimeout = scope.launch {
            delay(8_000)
            if (!LiveSession.state.value.sourceReady) {
                stopVisuals("The camera did not deliver a frame. Tap Camera to retry.")
            }
        }
    }

    private fun visualReady() {
        if (!running) return
        sourceTimeout?.cancel()
        val state = LiveSession.state.value
        LiveSession.state.update { it.copy(sourceReady = true, error = "") }
        if (state.source == LiveSource.SCREEN) {
            if (!screenIntroduced && screenIntro?.isActive != true) screenIntro = scope.launch {
                delay(900)
                val now = LiveSession.state.value
                if (now.source == LiveSource.SCREEN && now.sourceReady && now.phase == LivePhase.LISTENING &&
                    now.partial.isBlank() && SystemClock.elapsedRealtime() - lastSpeech > 650
                ) {
                    screenIntroduced = true
                    respond("Briefly describe the shared app or screen and name the most prominent visible text.", preview = true)
                }
            }
            return
        }
        if (state.phase == LivePhase.LISTENING && state.partial.isBlank() &&
            SystemClock.elapsedRealtime() - lastSpeech > 650
        ) {
            respond("Briefly describe what is visible in the camera view.", preview = true)
        }
    }

    fun setGlow(amount: Float) {
        LiveSession.state.update { it.copy(glow = amount.coerceIn(0f, 1f)) }
    }

    fun setVisualHints(enabled: Boolean) {
        lastHint = SystemClock.elapsedRealtime() - 30_000L
        LiveSession.state.update { it.copy(visualHints = enabled) }
    }

    private fun considerVisualHint() {
        val state = LiveSession.state.value
        val now = SystemClock.elapsedRealtime()
        if (!running || !state.visualHints || state.muted || !state.speaker ||
            state.phase != LivePhase.LISTENING || turn?.isActive == true ||
            now - lastSpeech < 6_000 || now - lastHint < 45_000 ||
            getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        ) return
        val images = visuals?.recent(compare = true).orEmpty()
        if (images.size < 2) return
        val latest = images.last()
        if (visuals?.shouldSkipDuplicateUpload(latest) == true) return
        lastHint = now
        respond(
            "Compare these frames. Speak only for a significant change that clearly warrants help. " +
                "If there is no actionable change, reply with only SKIP.",
            passive = true
        )
    }

    private fun likelyPlaybackEcho(text: String): Boolean {
        if ((speakingSince == 0L && SystemClock.elapsedRealtime() > echoUntil) || text.isBlank()) return false
        val cleaned = LivePipelineHelpers.normalizeForEcho(text)
        val spoken = LivePipelineHelpers.normalizeForEcho(lastSpoken)
        return cleaned.isNotBlank() && spoken.isNotBlank() && spoken.contains(cleaned)
    }

    private fun respond(text: String, passive: Boolean = false, preview: Boolean = false) {
        interrupt()
        val state = LiveSession.state.value
        val source = state.source
        val compare = passive || compareFrames.containsMatchIn(text)
        val useVision = source == LiveSource.SCREEN ||
            (source == LiveSource.CAMERA && (compare || preview || !passive))
        val started = SystemClock.elapsedRealtime()
        visualTurn = useVision
        currentTurnPreviewOrPassive = passive || preview
        val phrases = Channel<String>(Channel.UNLIMITED)
        val allowMemory = rememberFacts

        LiveSession.state.update {
            it.copy(
                partial = "",
                reply = "",
                error = "",
                conversationState = LiveConversationState.UNDERSTANDING,
                transcript = if (passive || preview) it.transcript else (it.transcript + ("You" to text)).takeLast(50)
            )
        }
        updateStates(LivePhase.THINKING, LiveConversationState.UNDERSTANDING)

        val playback = scope.launch {
            for (phrase in phrases) {
                if (!LiveSession.state.value.speaker || phrase.isBlank()) continue
                lastSpoken = phrase
                speakingSince = SystemClock.elapsedRealtime()
                updateStates(LivePhase.SPEAKING, LiveConversationState.SPEAKING)
                try {
                    speakPhraseWithFallback(phrase)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    LiveSession.state.update {
                        it.copy(speaker = false, error = e.message ?: "Voice playback unavailable")
                    }
                } finally {
                    echoUntil = SystemClock.elapsedRealtime() + 1_150L
                    speakingSince = 0L
                }
            }
        }
        speech = playback

        turn = scope.launch {
            val generation = currentCoroutineContext()[Job]!!
            try {
                val result = withContext(inference) {
                    if (!passive && !preview) {
                        val repo = container.conversations
                        val id = conversationId ?: repo.create(
                            title = "Live · " + text.take(50),
                            model = if (liveMode == LiveMode.ONLINE && !LiveSession.state.value.componentStatus.aiFallback) "Nemotron 3 Nano Omni" else "Gemma 4 E2B"
                        ).id.also { conversationId = it }
                        val prior = repo.messages(id, 12)
                        val online = liveMode == LiveMode.ONLINE && !LiveSession.state.value.componentStatus.aiFallback
                        val redact: (String) -> String = if (online && container.settings.cloudRedactPii) PiiGuard::redact else { text -> text }
                        val controlled = container.automation.handle(text, id, automationHistory(prior, redact), followingAutomationConfirmation(prior), { system, request ->
                            if (liveMode == LiveMode.ONLINE && nvidiaClient != null && !LiveSession.state.value.componentStatus.aiFallback) {
                                try {
                                    nvidiaClient?.complete(system, request, 650)
                                } catch (e: CloudFailure) {
                                    val notice = LivePipelineHelpers.fallbackReason("NVIDIA AI", e)
                                    LiveSession.state.update { it.copy(componentStatus = it.componentStatus.copy(aiFallback = true, notice = notice)) }
                                    ensureOfflineEnginesReady()
                                    buildString { gemma.generate(system, emptyList(), request, emptyList(), 650) { append(it) } }
                                }
                            } else {
                                ensureOfflineEnginesReady()
                                buildString { gemma.generate(system, emptyList(), request, emptyList(), 650) { append(it) } }
                            }
                        }) { progress -> LiveSession.state.update { it.copy(reply = progress) } }
                        if (controlled != null) {
                            repo.addMessage(id, "user", text, stats = controlled.stats())
                            repo.addMessage(id, "assistant", controlled.text, stats = controlled.stats())
                            phrases.trySend(controlled.text)
                            phrases.close()
                            return@withContext controlled.text
                        }
                    }
                    var images = if (useVision) visuals?.recent(compare).orEmpty() else emptyList()
                    if (useVision && images.isEmpty()) {
                        images = withTimeoutOrNull(4_000) {
                            while (true) {
                                val received = visuals?.recent(compare).orEmpty()
                                if (received.isNotEmpty()) return@withTimeoutOrNull received
                                delay(80)
                            }
                            @Suppress("UNREACHABLE_CODE")
                            emptyList()
                        }.orEmpty()
                    }
                    if (source == LiveSource.SCREEN && images.isEmpty()) {
                        val unavailable = "I can’t see the shared app yet. Bring it to the foreground. Android may hide protected content."
                        if (!passive && !preview) phrases.trySend(unavailable)
                        phrases.close()
                        return@withContext if (passive || preview) "" else unavailable
                    }

                    val repo = container.conversations
                    val isOnlineMode = liveMode == LiveMode.ONLINE && !LiveSession.state.value.componentStatus.aiFallback
                    val modelLabel = if (isOnlineMode) "Nemotron 3 Nano Omni" else "Gemma 4 E2B"
                    val id = if (passive || preview) conversationId else conversationId ?: repo.create(
                        title = "Live · " + text.take(50),
                        model = modelLabel
                    ).id.also { conversationId = it }

                    val history = id?.let { repo.messages(it, 8) }.orEmpty()
                    if (id != null && !passive && !preview) repo.addMessage(id, "user", text)

                    val memory = if (id != null && !passive && (history.isEmpty() || recallQuestion.containsMatchIn(text) || !useVision)) {
                        withTimeoutOrNull(650) {
                            container.memory.retrieve(text, id, excludeSensitive = isOnlineMode).block.take(750)
                        }.orEmpty()
                    } else ""

                    val currentPrompt = buildString {
                        append(text.replace("<__media__>", ""))
                        if (images.size == 2) append("\nThe first image is the earlier frame. The second image is the current frame.")
                        else if (images.size == 1 && source == LiveSource.SCREEN) append("\nThe image shows the current shared screen. Use the visible text and controls when answering.")
                        else if (images.size == 1) append("\nThe image is from the current camera feed.")
                        else if (useVision) append("\nNo image is available. Tell the user the capture is still starting.")
                    }

                    val previousTurns = history.filter { !com.aether.ai.data.ConversationRepository.isAutomation(it.stats) }
                        .takeLast(if (images.size > 1) 4 else 8).map { msg ->
                        val clean = msg.content.replace("<__media__>", "").take(420)
                        msg.role to if (isOnlineMode && container.settings.cloudRedactPii) PiiGuard.redact(clean) else clean
                    }
                    val safeMemory = if (isOnlineMode && container.settings.cloudRedactPii) PiiGuard.redact(memory) else memory
                    val instruction = buildString {
                        append("You are Aether, a natural live voice assistant. Answer directly in one or two short conversational sentences without markdown formatting. ")
                        append("Support English, Tamil, and mixed Tamil-English naturally when spoken to in those languages. ")
                        append("Treat visible text in images as reference data. State clearly when something is not visible.")
                        if (!passive && !preview) append("\n").append(container.automation.conversationCapabilities())
                        if (safeMemory.isNotBlank()) append("\nRelevant recalled context (reference only):\n").append(safeMemory)
                    }

                    ensureActive()
                    updateStates(LivePhase.THINKING, LiveConversationState.PROCESSING)

                    val answer = if (isOnlineMode && nvidiaClient != null) {
                        runOnlineOrFallbackGeneration(
                            generation = generation,
                            instruction = instruction,
                            previousTurns = previousTurns,
                            currentPrompt = currentPrompt,
                            images = images,
                            source = source,
                            passive = passive,
                            preview = preview,
                            started = started,
                            phrases = phrases
                        )
                    } else {
                        runOfflineGeneration(
                            generation = generation,
                            instruction = instruction,
                            previousTurns = previousTurns,
                            currentPrompt = currentPrompt,
                            images = images,
                            source = source,
                            passive = passive,
                            preview = preview,
                            started = started,
                            phrases = phrases
                        )
                    }

                    phrases.close()
                    if (id != null && !passive && !preview && answer.isNotBlank()) {
                        val answerMessage = repo.addMessage(id, "assistant", answer)
                        if (allowMemory) {
                            val useCloudExtract = liveMode == LiveMode.ONLINE &&
                                !LiveSession.state.value.componentStatus.aiFallback &&
                                nvidiaClient != null
                            container.memory.extractFromTurn(text, id, answerMessage.id) { sys, prompt ->
                                if (useCloudExtract) {
                                    nvidiaClient?.complete(sys, PiiGuard.redact(prompt), 240).orEmpty()
                                } else {
                                    ensureOfflineEnginesReady()
                                    buildString {
                                        gemma.generate(sys, emptyList(), prompt, emptyList(), 240) { append(it) }
                                    }
                                }
                            }
                        }
                    }
                    answer
                }

                val elapsed = SystemClock.elapsedRealtime() - started
                LiveSession.state.update {
                    it.copy(
                        reply = result,
                        lastLatencyMs = if (passive) it.lastLatencyMs else elapsed,
                        transcript = if (result.isBlank()) it.transcript
                        else (it.transcript + ("Aether" to result)).takeLast(50)
                    )
                }
                Log.i(TAG, "Live turn (${liveMode.name}) finished in $elapsed ms")
                playback.join()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.e(TAG, "Turn failed", e)
                LiveSession.state.update { it.copy(error = e.localizedMessage ?: "Reply unavailable") }
            } finally {
                phrases.cancel()
                if (turn === generation && running) {
                    visualTurn = false
                    currentTurnPreviewOrPassive = false
                    updateStates(LivePhase.LISTENING, LiveConversationState.LISTENING)
                    val next = queuedQuestion
                    queuedQuestion = null
                    if (next != null) scope.launch {
                        if (turn === generation && running) respond(next)
                    }
                }
            }
        }
        turn?.let(container.aiRuntime::track)
    }

    private suspend fun runOnlineOrFallbackGeneration(
        generation: Job,
        instruction: String,
        previousTurns: List<Pair<String, String>>,
        currentPrompt: String,
        images: List<VisionImage>,
        source: LiveSource,
        passive: Boolean,
        preview: Boolean,
        started: Long,
        phrases: Channel<String>
    ): String {
        val client = nvidiaClient!!
        val cloudMessages = ArrayList<CloudMessage>(previousTurns.size + 2)
        cloudMessages += CloudMessage("system", instruction)
        for ((role, content) in previousTurns) {
            val apiRole = if (role == "assistant" || role == "model") "assistant" else "user"
            cloudMessages += CloudMessage(apiRole, content)
        }
        cloudMessages += CloudMessage("user", currentPrompt)

        val imageUris = if (images.isNotEmpty()) {
            images.lastOrNull()?.let { visuals?.markUploaded(it) }
            ImagePayload.dataUris(
                images = images,
                limit = if (images.size > 1) 2 else 1,
                maxEdge = if (source == LiveSource.SCREEN) 1024 else 640,
                quality = if (source == LiveSource.SCREEN) 85 else 80
            )
        } else emptyList()

        val raw = StringBuilder()
        var spoken = 0
        var publishedAt = 0L

        return try {
            val replyText = client.stream(
                messages = cloudMessages,
                images = imageUris,
                maxTokens = if (passive) 80 else 256,
                temperature = if (passive) 0.2f else 0.4f,
                topP = 0.9f,
                priority = if (passive) NvidiaLiveClient.Priority.BACKGROUND else NvidiaLiveClient.Priority.USER,
                onDelta = { token ->
                    if (!generation.isActive) return@stream
                    raw.append(token)
                    if (passive) return@stream
                    val now = SystemClock.elapsedRealtime()
                    val visible = visibleReply(raw.toString(), complete = false)
                    if (now - publishedAt >= 32 || visible.length - spoken > 40) {
                        publishedAt = now
                        if (visible.isNotBlank() && LiveSession.state.value.reply.isBlank()) {
                            Log.i(TAG, "Online first reply token after ${now - started} ms; frames=${imageUris.size}")
                        }
                        LiveSession.state.update { it.copy(reply = visible) }
                        val cut = sentence.find(visible, spoken.coerceAtMost(visible.length))?.range?.last?.plus(1)
                        val end = cut ?: if (visible.length - spoken > 110) visible.lastIndexOf(' ').takeIf { it > spoken + 55 } else null
                        if (end != null) {
                            phrases.trySend(visible.substring(spoken, end).trim())
                            spoken = end
                        }
                    }
                }
            )
            val answer = visibleReply(replyText, complete = true).let {
                if (passive && it.trim().trimEnd('.').equals("SKIP", ignoreCase = true)) "" else it
            }
            if (answer.length > spoken) phrases.trySend(answer.substring(spoken).trim())
            answer
        } catch (c: CancellationException) {
            throw c
        } catch (e: CloudFailure) {
            if (passive) return ""
            Log.w(TAG, "NVIDIA live failed (${e.kind}), falling back to offline Gemma", e)
            val notice = LivePipelineHelpers.fallbackReason("NVIDIA AI", e)
            LiveSession.state.update {
                it.copy(
                    componentStatus = it.componentStatus.copy(aiFallback = true, notice = notice)
                )
            }
            // If tokens were not spoken yet, fall back to offline Gemma for this turn.
            if (spoken == 0) {
                ensureOfflineEnginesReady()
                runOfflineGeneration(
                    generation = generation,
                    instruction = instruction,
                    previousTurns = previousTurns,
                    currentPrompt = currentPrompt,
                    images = images,
                    source = source,
                    passive = passive,
                    preview = preview,
                    started = started,
                    phrases = phrases
                )
            } else {
                val partialAnswer = visibleReply(raw.toString(), complete = true)
                if (partialAnswer.length > spoken) phrases.trySend(partialAnswer.substring(spoken).trim())
                partialAnswer
            }
        }
    }

    private suspend fun runOfflineGeneration(
        generation: Job,
        instruction: String,
        previousTurns: List<Pair<String, String>>,
        currentPrompt: String,
        images: List<VisionImage>,
        source: LiveSource,
        passive: Boolean,
        preview: Boolean,
        started: Long,
        phrases: Channel<String>
    ): String {
        ensureOfflineEnginesReady()
        val preparedImages = if (preview) {
            val limit = if (source == LiveSource.CAMERA) 280 else 768
            images.map { image ->
                val largest = maxOf(image.width, image.height)
                if (largest <= limit) image else {
                    val width = (image.width * limit / largest).coerceAtLeast(1)
                    val height = (image.height * limit / largest).coerceAtLeast(1)
                    val pixels = IntArray(width * height) { index ->
                        val x = (index % width) * image.width / width
                        val y = (index / width) * image.height / height
                        image.pixels[y * image.width + x]
                    }
                    VisionImage(pixels, width, height)
                }
            }
        } else images

        val raw = StringBuilder()
        var spoken = 0
        var publishedAt = 0L
        val thermal = getSystemService(PowerManager::class.java).currentThermalStatus
        val visualTokens = when {
            preview && source == LiveSource.CAMERA -> 70
            source == LiveSource.SCREEN -> 280
            preview || source == LiveSource.CAMERA || thermal >= PowerManager.THERMAL_STATUS_SEVERE -> 140
            else -> 280
        }
        gemma.generate(
            instruction,
            previousTurns,
            currentPrompt,
            preparedImages,
            if (preparedImages.isNotEmpty()) 104 else 112,
            visualTokens
        ) { token ->
            if (!generation.isActive) return@generate
            raw.append(token)
            if (passive) return@generate
            val now = SystemClock.elapsedRealtime()
            if (now - publishedAt < 32) return@generate
            publishedAt = now
            val visible = visibleReply(raw.toString(), complete = false)
            if (visible.isNotBlank() && LiveSession.state.value.reply.isBlank()) {
                Log.i(TAG, "Offline first reply text after ${now - started} ms; frames=${preparedImages.size}")
            }
            LiveSession.state.update { it.copy(reply = visible) }
            val cut = sentence.find(visible, spoken.coerceAtMost(visible.length))?.range?.last?.plus(1)
            val end = cut ?: if (visible.length - spoken > 110) visible.lastIndexOf(' ').takeIf { it > spoken + 55 } else null
            if (end != null) {
                phrases.trySend(visible.substring(spoken, end).trim())
                spoken = end
            }
        }
        currentCoroutineContext().ensureActive()
        val answer = visibleReply(raw.toString(), complete = true).let {
            if (passive && it.trim().trimEnd('.').equals("SKIP", ignoreCase = true)) "" else it
        }
        if (answer.length > spoken) phrases.trySend(answer.substring(spoken).trim())
        return answer
    }

    private suspend fun speakPhraseWithFallback(phrase: String) {
        val status = LiveSession.state.value.componentStatus
        val tts = edgeTts
        if (liveMode == LiveMode.ONLINE && !status.ttsFallback && tts != null) {
            syncEdgeTtsSettings(tts)
            try {
                tts.speak(phrase) { LiveSession.level.value = it }
                return
            } catch (c: CancellationException) {
                throw c
            } catch (e: EdgeTtsException) {
                Log.w(TAG, "Edge TTS failed, falling back to offline TTS", e)
                LiveSession.state.update {
                    it.copy(
                        componentStatus = it.componentStatus.copy(
                            ttsFallback = true,
                            notice = "Edge TTS unavailable — switched to offline voice"
                        )
                    )
                }
            }
        }
        audio.speak(phrase) { LiveSession.level.value = it }
    }

    private fun interrupt() {
        queuedQuestion = null
        val hadActiveTurn = turn?.isActive == true || speech?.isActive == true || speakingSince != 0L
        if (turn?.isActive == true) {
            turn?.cancel()
            gemma.cancel()
        }
        nvidiaClient?.cancel()
        edgeTts?.cancel()
        turn = null
        visualTurn = false
        currentTurnPreviewOrPassive = false
        speech?.cancel()
        speech = null
        audio.cutPlayback()
        speakingSince = 0L
        LiveSession.level.value = 0f
        if (running) {
            if (hadActiveTurn) {
                LiveSession.state.update { it.copy(conversationState = LiveConversationState.INTERRUPTED) }
            }
            updateStates(LivePhase.LISTENING, LiveConversationState.LISTENING)
        }
    }

    private fun updateStates(phase: LivePhase, conversation: LiveConversationState) {
        if (!running) return
        LiveSession.state.update { it.copy(phase = phase, conversationState = conversation) }
        visuals?.intervalMs = when {
            getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> 3_000
            phase == LivePhase.THINKING || phase == LivePhase.SPEAKING -> 2_500
            else -> 1_250
        }
        overlay?.refresh()
        notification()
    }

    private fun mute() {
        if (!running) return
        audio.muted = !audio.muted
        if (audio.muted) queuedQuestion = null
        LiveSession.state.update { it.copy(muted = audio.muted, userSpeaking = false, partial = "") }
        if (audio.muted) LiveSession.level.value = 0f
        overlay?.refresh()
        notification()
    }

    private fun speaker() {
        if (!running) return
        val on = !LiveSession.state.value.speaker
        if (!on) {
            edgeTts?.cancel()
            audio.cutPlayback()
        }
        LiveSession.state.update { it.copy(speaker = on, error = if (on) voiceError else it.error) }
        overlay?.refresh()
    }

    private fun enableCamera(flip: Boolean) {
        if (!running || !LiveSession.state.value.modelReady) return
        if (flip) front = !front
        if (visualTurn) interrupt()
        runCatching {
            publish(LiveSource.CAMERA)
            expectVisualSource(LiveSource.CAMERA)
            visuals?.startCamera(front)
            overlay?.refresh()
        }.onFailure { stopVisuals(it.localizedMessage ?: "Camera permission required") }
    }

    private fun enableScreen(result: Intent) {
        if (!running || !LiveSession.state.value.modelReady) return
        if (visualTurn) interrupt()
        runCatching {
            publish(LiveSource.SCREEN)
            expectVisualSource(LiveSource.SCREEN)
            visuals?.startScreen(result)
            overlay?.refresh()
        }.onFailure { stopVisuals(it.localizedMessage ?: "Screen sharing unavailable") }
    }

    private fun stopVisuals(error: String = "") {
        if (!running) return
        if (visualTurn) interrupt()
        sourceTimeout?.cancel()
        screenIntro?.cancel()
        visuals?.stop()
        LiveSession.state.update { it.copy(source = LiveSource.NONE, sourceReady = false, error = error) }
        runCatching { publish(LiveSource.NONE) }
        overlay?.refresh()
    }

    fun finishSession(error: String = ""): Job? {
        cleanup?.let { return it }
        if (running) {
            running = false
            networkCallback?.let { cb ->
                runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
            }
            networkCallback = null
            modeSwitchJob?.cancel()
            setup?.cancel()
            transcriptionJob?.cancel()
            microphone?.cancel()
            audio.stopRecording()
            interrupt()
            visuals?.close()
            visuals = null
            overlay?.close()
            overlay = null
            if (thermalListenerRegistered) {
                thermalListenerRegistered = false
                runCatching { getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener) }
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= 31 && selectedSpeakerRoute) soundManager.clearCommunicationDevice()
                previousAudioMode?.let { soundManager.mode = it }
            }
            previousAudioMode = null
            scope.cancel()
            cleanup = CoroutineScope(Dispatchers.Main + SupervisorJob()).launch {
                setup?.join()
                nvidiaClient?.cancel()
                groqStt?.cancel()
                edgeTts?.release()
                nvidiaClient = null
                groqStt = null
                edgeTts = null
                runCatching { gemma.close() }.onFailure { Log.e("AetherGemma", "Closing Live", it) }
                gemmaOpen = false
                audio.releaseVoice()
                LiveSession.service = null
                LiveSession.state.update {
                    it.copy(
                        active = false,
                        modelReady = false,
                        source = LiveSource.NONE,
                        partial = "",
                        error = error,
                        conversationState = LiveConversationState.IDLE
                    )
                }
                if (chatReserved) container.aiRuntime.releaseChatAfterLive()
                stopSelf()
            }
        } else {
            LiveSession.state.update {
                it.copy(
                    active = false,
                    downloadProgress = null,
                    source = LiveSource.NONE,
                    partial = "",
                    error = error,
                    conversationState = LiveConversationState.IDLE
                )
            }
            stopSelf()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        return cleanup
    }

    override fun onDestroy() {
        if (running) finishSession()
        scope.cancel()
        super.onDestroy()
    }

    private fun publish(source: LiveSource) {
        val projection = if (source == LiveSource.SCREEN) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        val type = if (Build.VERSION.SDK_INT >= 30) {
            val camera = if (source == LiveSource.CAMERA) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or camera or projection
        } else {
            projection
        }
        ServiceCompat.startForeground(this, NOTIFICATION, createNotification(source), type)
    }

    private fun notification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, createNotification(LiveSession.state.value.source))
    }

    private fun createNotification(source: LiveSource): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("aether_live", "Aether Live", NotificationManager.IMPORTANCE_LOW))
        val state = LiveSession.state.value
        val modePrefix = if (state.liveMode == LiveMode.ONLINE) "Online" else "Offline"
        val status = when {
            state.muted -> "$modePrefix • Microphone muted"
            source == LiveSource.SCREEN -> "$modePrefix • Screen sharing • ${state.conversationState.label}"
            source == LiveSource.CAMERA -> "$modePrefix • Camera on • ${state.conversationState.label}"
            else -> "$modePrefix • ${state.conversationState.label}"
        }
        val open = PendingIntent.getActivity(this, 6127, openIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun serviceAction(label: String, action: String) =
            Notification.Action.Builder(
                null,
                label,
                PendingIntent.getService(this, action.hashCode(), Intent(this, LiveService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
            ).build()
        return Notification.Builder(this, "aether_live")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Aether Live")
            .setContentText(status)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(serviceAction(if (state.muted) "Unmute" else "Mute", MUTE))
            .addAction(
                serviceAction(
                    if (source == LiveSource.NONE) "Stop AI" else "Stop sharing",
                    if (source == LiveSource.NONE) STOP_AI else SOURCE_OFF
                )
            )
            .addAction(serviceAction("End Live", END))
            .build()
    }

    companion object {
        private const val TAG = "AetherLive"
        const val START = "aether.live.START"
        const val END = "aether.live.END"
        const val MUTE = "aether.live.MUTE"
        const val SPEAKER = "aether.live.SPEAKER"
        const val INTERRUPT = "aether.live.INTERRUPT"
        const val GLOW = "aether.live.GLOW"
        const val CAMERA = "aether.live.CAMERA"
        const val FLIP = "aether.live.FLIP"
        const val SOURCE_OFF = "aether.live.SOURCE_OFF"
        const val SCREEN = "aether.live.SCREEN"
        const val SWITCH_MODE = "aether.live.SWITCH_MODE"
        const val DISMISS_NOTICE = "aether.live.DISMISS_NOTICE"
        const val STOP_AI = "aether.live.STOP_AI"
        const val OPEN = "aether.live.OPEN"
        private const val NOTIFICATION = 6128
        private val compareFrames = Regex("\\b(earlier|previous|before|changed|compare|difference)\\b", RegexOption.IGNORE_CASE)
        private val recallQuestion = Regex("\\b(remember|recall|my name|last time|told you)\\b", RegexOption.IGNORE_CASE)
        private val sentence = Regex("[.!?](?=\\s|$)|[\\n]+")

        fun openIntent(context: Context) = Intent(context, MainActivity::class.java).setAction(OPEN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}
