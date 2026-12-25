package com.aether.ai.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.aether.ai.AetherApp
import com.aether.ai.MainActivity
import com.aether.ai.di.AppContainer
import com.aether.ai.memory.ConsolidationWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AiRuntime(private val app: AppContainer) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val transition = Mutex()
    private val stoppedState = MutableStateFlow(false)
    val stopped = stoppedState.asStateFlow()
    private val chatSuspendedState = MutableStateFlow(false)
    val chatSuspended = chatSuspendedState.asStateFlow()
    private val jobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()

    fun track(job: Job) {
        jobs.add(job)
        if (stoppedState.value) job.cancel()
        job.invokeOnCompletion { jobs.remove(job) }
    }

    fun resume() {
        scope.launch {
            transition.withLock {
                if (stoppedState.value) {
                    app.engine.resume()
                    app.embedder.resume()
                    stoppedState.value = false
                }
                if (app.settings.consolidationEnabled) ConsolidationWorker.schedulePeriodic(app.appContext)
            }
        }
    }

    internal suspend fun suspendChatForLive() = transition.withLock {
        check(!stoppedState.value) { "Restart AI before starting Live." }
        chatSuspendedState.value = true
        app.engine.requestShutdown()
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            app.engine.unload()
            app.embedder.releaseIfIdle(0)
        }
    }

    internal fun releaseChatAfterLive() {
        if (!stoppedState.value) app.engine.resume()
        chatSuspendedState.value = false
    }

    fun stop(after: () -> Unit = {}) {
        scope.launch {
            transition.withLock {
                val liveCleanup = com.aether.ai.live.LiveSession.service?.finishSession()
                app.engine.requestShutdown()
                app.embedder.pause()
                stoppedState.value = true
                app.automation.stop()
                app.voice.cancelListening()
                ConsolidationWorker.cancel(app.appContext)
                val work = jobs.toList()
                work.forEach { it.cancel() }
                work.joinAll()
                liveCleanup?.join()
                withContext(Dispatchers.IO) {
                    app.engine.unload()
                    app.embedder.unload()
                }
                app.appContext.stopService(Intent(app.appContext, AiResidentService::class.java))
                after()
            }
        }
    }

    fun releaseIdleEmbedding() {
        scope.launch(Dispatchers.IO) { app.embedder.releaseIfIdle(0) }
    }

    fun pruneAttachments() {
        scope.launch(Dispatchers.IO) { app.attachments.prune() }
    }
}

class AiResidentService : Service() {
    companion object {
        private const val CHANNEL = "aether_ai_residency"
        private const val ACTION_STOP = "com.aether.ai.STOP_AI"
        fun keep(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, AiResidentService::class.java))
            true
        } catch (failure: RuntimeException) {
            Log.w("AiResidentService", "Android declined foreground residency", failure)
            false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            (application as AetherApp).container.aiRuntime.stop { stopSelf() }
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Background AI", NotificationManager.IMPORTANCE_LOW))
        val pendingFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), pendingFlags)
        val stop = PendingIntent.getService(this, 2, Intent(this, AiResidentService::class.java).setAction(ACTION_STOP), pendingFlags)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Aether AI")
            .setContentText("On-device model kept ready")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop AI", stop).build())
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(21, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(21, notification)
        } catch (failure: RuntimeException) {
            Log.w("AiResidentService", "Foreground residency unavailable", failure)
            stopSelf()
        }
        return START_NOT_STICKY
    }
}
