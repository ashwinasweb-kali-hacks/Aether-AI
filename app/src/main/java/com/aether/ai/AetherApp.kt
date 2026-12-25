package com.aether.ai

import android.app.Application
import com.aether.ai.di.AppContainer

class AetherApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.aiRuntime.pruneAttachments()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) container.aiRuntime.releaseIdleEmbedding()
    }
}
