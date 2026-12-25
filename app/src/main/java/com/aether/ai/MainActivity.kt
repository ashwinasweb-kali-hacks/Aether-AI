package com.aether.ai

import android.os.Bundle
import android.os.Build
import android.os.PowerManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.aether.ai.engine.AiResidentService
import com.aether.ai.live.LiveService
import com.aether.ai.live.LiveSession
import com.aether.ai.ui.AetherRoot
import com.aether.ai.ui.AetherTheme

class MainActivity : ComponentActivity() {
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { updateRefreshRate() }
    private val powerListener = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = updateRefreshRate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (intent.action == LiveService.OPEN) LiveSession.openRequests.value++
        val container = (application as AetherApp).container

        setContent {
            var theme by remember { mutableStateOf(container.settings.theme) }
            var accent by remember { mutableStateOf(container.settings.accent) }
            var fullScreen by remember { mutableStateOf(container.settings.fullScreen) }
            val dark = when (theme) {
                "light" -> false
                "system" -> isSystemInDarkTheme()
                else -> true
            }
            LaunchedEffect(dark, fullScreen) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    if (fullScreen) hide(WindowInsetsCompat.Type.systemBars())
                    else show(WindowInsetsCompat.Type.systemBars())
                }
            }
            AetherTheme(accent = Color(accent), dark = dark) {
                AetherRoot(
                    container,
                    onThemeChange = { container.settings.theme = it; theme = it },
                    onAccentChange = { container.settings.accent = it; accent = it },
                    fullScreen = fullScreen,
                    onFullScreenChange = { container.settings.fullScreen = it; fullScreen = it },
                    onKeepAi = {
                        if (AiResidentService.keep(this)) moveTaskToBack(true) else false
                    },
                    onStopAi = { container.aiRuntime.stop { finish() } }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        LiveSession.activityVisible.value = true
        (application as AetherApp).container.aiRuntime.resume()
        power.addThermalStatusListener(mainExecutor, thermalListener)
        androidx.core.content.ContextCompat.registerReceiver(this, powerListener,
            IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        updateRefreshRate()
    }

    override fun onStop() {
        LiveSession.activityVisible.value = false
        power.removeThermalStatusListener(thermalListener)
        unregisterReceiver(powerListener)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == LiveService.OPEN) LiveSession.openRequests.value++
    }

    private fun updateRefreshRate() {
        @Suppress("DEPRECATION")
        val activeDisplay = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
        val mode = activeDisplay?.mode ?: return
        val highRate = activeDisplay.supportedModes.filter {
            it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight && it.refreshRate <= 120.5f
        }.maxOfOrNull { it.refreshRate } ?: 0f
        val preferred = if (power.isPowerSaveMode || power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) 0f else highRate
        val attributes = window.attributes
        if (attributes.preferredRefreshRate != preferred) {
            attributes.preferredRefreshRate = preferred
            window.attributes = attributes
        }
    }
}
