package com.aether.ai.automation

import android.app.NotificationManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.TelephonyManager
import android.view.KeyEvent
import android.accessibilityservice.AccessibilityService as Global
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PhoneTools(private val context: Context) {
    private val audio get() = context.getSystemService(AudioManager::class.java)
    private val access get() = DeviceAccessibility.current ?: error("Enable Aether Accessibility in Android Settings.")
    private fun launch(intent: Intent) {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    private fun percent(value: String): Int = value.toInt().also { require(it in 0..100) }

    suspend fun run(action: Action): String = withContext(Dispatchers.Main) {
        val value = action.value
        val target = action.target
        when (action.tool) {
            "volume" -> {
                val stream = when (target) {
                    "ringtone" -> AudioManager.STREAM_RING
                    "alarm" -> AudioManager.STREAM_ALARM
                    "notification" -> AudioManager.STREAM_NOTIFICATION
                    else -> AudioManager.STREAM_MUSIC
                }
                val max = audio.getStreamMaxVolume(stream)
                val old = audio.getStreamVolume(stream)
                val next = when (value) {
                    "up" -> old + 1
                    "down" -> old - 1
                    "mute" -> 0
                    "unmute" -> max / 2
                    else -> (max * percent(value) + 50) / 100
                }.coerceIn(0, max)
                audio.setStreamVolume(stream, next, 0)
                "Volume is ${audio.getStreamVolume(stream) * 100 / max}%."
            }
            "brightness" -> {
                check(Settings.System.canWrite(context)) { "Grant Aether Modify system settings permission in Settings." }
                val resolver = context.contentResolver
                val old = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                val next = when(value) { "up" -> old + 26; "down" -> old - 26; else -> percent(value) * 255 / 100 }.coerceIn(1, 255)
                check(Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
                check(Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, next))
                "Brightness set to ${next * 100 / 255}%."
            }
            "flashlight" -> {
                val camera = context.getSystemService(CameraManager::class.java)
                val id = camera.cameraIdList.firstOrNull { camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                    ?: error("Flashlight unavailable.")
                camera.setTorchMode(id, value == "on")
                "Flashlight $value."
            }
            "ringer" -> {
                audio.ringerMode = when(value) { "silent" -> AudioManager.RINGER_MODE_SILENT; "vibrate" -> AudioManager.RINGER_MODE_VIBRATE; else -> AudioManager.RINGER_MODE_NORMAL }
                check(audio.ringerMode == when(value) { "silent" -> 0; "vibrate" -> 1; else -> 2 })
                "Ringer mode: $value."
            }
            "dnd" -> {
                val manager = context.getSystemService(NotificationManager::class.java)
                check(manager.isNotificationPolicyAccessGranted) { "Grant Aether Do Not Disturb access in Settings." }
                manager.setInterruptionFilter(if (value == "on") NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
                "Do Not Disturb change requested: $value."
            }
            "navigate" -> {
                val code = when (value) {
                    "home" -> Global.GLOBAL_ACTION_HOME
                    "back" -> Global.GLOBAL_ACTION_BACK
                    "recents" -> Global.GLOBAL_ACTION_RECENTS
                    "notifications" -> Global.GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> Global.GLOBAL_ACTION_QUICK_SETTINGS
                    "lock" -> Global.GLOBAL_ACTION_LOCK_SCREEN
                    "dismiss_notifications" -> Global.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
                    "screenshot" -> Global.GLOBAL_ACTION_TAKE_SCREENSHOT
                    else -> error("Unsupported navigation action.")
                }
                check(access.performGlobalAction(code)) { "Android rejected this navigation action." }
                "Android accepted $value."
            }
            "settings" -> {
                val setting = when(value) {
                    "wifi" -> Settings.ACTION_WIFI_SETTINGS
                    "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                    "hotspot" -> "android.settings.TETHER_SETTINGS"
                    "network" -> Settings.ACTION_WIRELESS_SETTINGS
                    "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                    "notifications" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                    "dnd" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
                    "brightness" -> Settings.ACTION_MANAGE_WRITE_SETTINGS
                    else -> Settings.ACTION_SETTINGS
                }
                launch(Intent(setting).apply { if (value == "brightness") data = Uri.parse("package:${context.packageName}") })
                "Opened $value settings."
            }
            "battery" -> "Battery: ${context.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%. Charging: ${context.getSystemService(BatteryManager::class.java).isCharging}."
            "storage" -> "Available storage: ${StatFs(context.filesDir.path).availableBytes / 1_048_576} MB."
            "device_info" -> "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}."
            "apps" -> installedApps().joinToString(", ") { it.first }.take(3000)
            "open_app" -> {
                val matches = installedApps().filter { it.first.equals(value, true) || it.second == value }
                require(matches.size == 1) { "App unavailable or ambiguous: $value." }
                val intent = context.packageManager.getLaunchIntentForPackage(matches.single().second) ?: error("App has no launcher.")
                launch(intent)
                "Requested opening ${matches.single().first}."
            }
            "ui_read" -> access.describe()
            "click", "long_press", "type", "scroll" -> access.interact(action.tool, target, value)
            "dial" -> {
                require(value.matches(Regex("[+0-9*# ]{1,30}"))) { "Specify a valid phone number." }
                launch(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", value, null)))
                "Opened dialer."
            }
            "sms" -> {
                require(target.matches(Regex("[+0-9 ]{1,30}"))) { "Specify a valid phone number." }
                launch(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", target, null)).putExtra("sms_body", value))
                "Opened SMS draft. Send it in your messaging app."
            }
            "email" -> {
                require(target.contains('@') && !target.contains('\n'))
                launch(Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", target, null)).putExtra(Intent.EXTRA_TEXT, value))
                "Opened email draft."
            }
            "media" -> {
                val key = when(value) { "play" -> KeyEvent.KEYCODE_MEDIA_PLAY; "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE; "next" -> KeyEvent.KEYCODE_MEDIA_NEXT; "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS; else -> error("Unsupported media action.") }
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                "Media command dispatched."
            }
            "youtube" -> {
                launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(value)}")))
                "Opened YouTube search."
            }
            "alarm" -> {
                val parts = value.split(":")
                require(parts.size == 2)
                val hour = parts[0].toInt(); val minute = parts[1].toInt()
                require(hour in 0..23 && minute in 0..59)
                launch(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute).putExtra(AlarmClock.EXTRA_MESSAGE, target))
                "Opened alarm creation for $value."
            }
            else -> error("Unsupported phone tool.")
        }
    }

    private fun installedApps(): List<Pair<String, String>> {
        val pm = context.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }.distinct()
    }
}
