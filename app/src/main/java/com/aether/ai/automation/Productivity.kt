package com.aether.ai.automation

import android.app.Notification
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject

class Productivity(private val context: Context) {
    private val prefs = context.getSharedPreferences("automation_productivity", Context.MODE_PRIVATE)
    private val work = WorkManager.getInstance(context)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private fun pending(id: UUID) = PendingIntent.getBroadcast(context, 0,
        Intent(context, ProductivityReceiver::class.java).setData(Uri.parse("aether://schedule/$id")),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun schedule(id: UUID, due: Long): Boolean {
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pending(id))
            return true
        }
        val delay = (due - System.currentTimeMillis()).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<ProductivityWorker>()
            .setInputData(Data.Builder().putString("schedule_id", id.toString()).build())
            .setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
        work.enqueueUniqueWork("aether-schedule-$id", ExistingWorkPolicy.REPLACE, request)
        return false
    }

    private fun unschedule(id: UUID) {
        alarms.cancel(pending(id))
        work.cancelUniqueWork("aether-schedule-$id")
    }

    fun restore() {
        if (Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) return
        prefs.all.filterKeys { it.startsWith("schedule_") }.forEach { (key, raw) ->
            val item = JSONObject(raw as String)
            if (item.optBoolean("exact") && !item.optBoolean("paused")) schedule(UUID.fromString(key.removePrefix("schedule_")), item.getLong("due"))
        }
    }

    fun run(action: Action): String = when(action.tool) {
        "timer", "reminder" -> {
            val seconds = action.value.toLong()
            require(seconds in 1..31_536_000) { "Time must be between 1 second and 365 days." }
            check(context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED || Build.VERSION.SDK_INT < 33) { "Allow notification permission to receive timers and reminders." }
            val label = action.target.ifBlank { if (action.tool == "timer") "Timer" else "Reminder" }
            val id = UUID.randomUUID()
            val item = JSONObject().put("label", label).put("due", System.currentTimeMillis() + seconds * 1000).put("kind", action.tool)
                .put("duration", seconds * 1000)
                .put("exact", Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms())
            check(prefs.edit().putString("schedule_$id", item.toString()).commit())
            val exact = schedule(id, item.getLong("due"))
            "$label scheduled for ${java.util.Date(item.getLong("due"))}. ID: $id." + if (exact) "" else " Android may defer background delivery."
        }
        "timers" -> prefs.all.filterKeys { it.startsWith("schedule_") }.map { (key, raw) ->
            val item = JSONObject(raw as String)
            val remaining = if (item.optBoolean("paused")) item.optLong("remaining") / 1000 else ((item.getLong("due") - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            "${key.removePrefix("schedule_")} · ${item.getString("label")} · ${remaining}s remaining" + if (item.optBoolean("paused")) " (paused)" else ""
        }.joinToString("\n").ifBlank { "No scheduled timers or reminders." }
        "cancel_timer" -> {
            val id = UUID.fromString(action.value)
            require(prefs.contains("schedule_$id")) { "No matching timer or reminder." }
            prefs.edit().remove("schedule_$id").commit()
            unschedule(id)
            "Cancelled timer or reminder."
        }
        "pause_timer", "resume_timer", "reset_timer" -> {
            val id = UUID.fromString(action.value)
            val key = "schedule_$id"
            val item = JSONObject(prefs.getString(key, null) ?: error("No matching timer or reminder."))
            val now = System.currentTimeMillis()
            when (action.tool) {
                "pause_timer" -> {
                    check(!item.optBoolean("paused")) { "Timer is already paused." }
                    item.put("remaining", (item.getLong("due") - now).coerceAtLeast(0)).put("paused", true)
                    prefs.edit().putString(key, item.toString()).commit()
                    unschedule(id)
                    "Timer paused."
                }
                else -> {
                    if (action.tool == "resume_timer") check(item.optBoolean("paused")) { "Timer is already running." }
                    val remaining = if (action.tool == "reset_timer") item.getLong("duration") else item.getLong("remaining")
                    item.put("due", now + remaining).put("paused", false)
                        .put("exact", Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms())
                    unschedule(id)
                    prefs.edit().putString(key, item.toString()).commit()
                    schedule(id, item.getLong("due"))
                    if (action.tool == "reset_timer") "Timer reset." else "Timer resumed."
                }
            }
        }
        "tv_routine" -> {
            val seconds = action.value.toLong()
            require(seconds in 1..31_536_000 && action.target in setOf("sleep", "pause"))
            val tv = TvTools(context)
            check(tv.address.isNotBlank()) { "Save and authorize a TV in Settings first." }
            val request = OneTimeWorkRequestBuilder<TvRoutineWorker>()
                .setInitialDelay(seconds, TimeUnit.SECONDS)
                .setInputData(Data.Builder().putString("address", tv.address).putString("action", action.target).build())
                .build()
            check(prefs.edit().putString("routine_${request.id}", "TV ${action.target} at ${java.util.Date(System.currentTimeMillis() + seconds * 1000)}").commit())
            work.enqueue(request)
            "TV ${action.target} scheduled in $seconds seconds. Routine ID: ${request.id}. Android may defer execution."
        }
        "cancel_routine" -> {
            val id = UUID.fromString(action.value)
            val key = "routine_$id"
            require(prefs.contains(key)) { "No matching routine." }
            prefs.edit().remove(key).commit()
            work.cancelWorkById(id)
            "Routine cancellation requested."
        }
        "routines" -> prefs.all.filterKeys { it.startsWith("routine_") }.entries.joinToString("\n") {
            "${it.key.removePrefix("routine_")} · ${it.value}"
        }.ifBlank { "No saved routines." }
        "task" -> {
            require(action.value.isNotBlank())
            val id = UUID.randomUUID().toString()
            prefs.edit().putString("task_$id", action.value).commit()
            "Added task: ${action.value}. ID: $id."
        }
        "tasks" -> prefs.all.filterKeys { it.startsWith("task_") }.entries.joinToString("\n") {
            "${it.key.removePrefix("task_")} · ${it.value}"
        }.ifBlank { "No pending tasks." }
        "complete_task" -> {
            val key = "task_${UUID.fromString(action.value)}"
            require(prefs.contains(key)) { "No matching task." }
            val label = prefs.getString(key, "").orEmpty()
            prefs.edit().remove(key).putString("completed_$key", label).commit()
            "Completed $label."
        }
        else -> error("Unsupported productivity action.")
    }

    companion object {
        val tools = setOf("timer", "reminder", "timers", "cancel_timer", "pause_timer", "resume_timer", "reset_timer",
            "task", "tasks", "complete_task", "tv_routine", "cancel_routine", "routines")
    }
}

class ProductivityWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val schedule = inputData.getString("schedule_id") ?: return Result.failure()
        ProductivityReceiver.deliver(applicationContext, UUID.fromString(schedule))
        return Result.success()
    }
}

class ProductivityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> Productivity(context).restore()
            else -> intent.data?.lastPathSegment?.let { value ->
                runCatching { deliver(context, UUID.fromString(value)) }
            }
        }
    }
    companion object {
        @Synchronized fun deliver(context: Context, id: UUID) {
        val prefs = context.getSharedPreferences("automation_productivity", Context.MODE_PRIVATE)
        val key = "schedule_$id"
        val raw = prefs.getString(key, null) ?: return
        val item = JSONObject(raw)
        if (item.optBoolean("paused") || item.getLong("due") > System.currentTimeMillis() + 1000) return
        val label = item.optString("label", "Reminder")
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("aether_reminders", "Aether reminders", NotificationManager.IMPORTANCE_HIGH))
        manager.notify(id.hashCode(), Notification.Builder(context, "aether_reminders")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle(label)
            .setContentText("Scheduled reminder is due.").setAutoCancel(true).build())
        prefs.edit().remove(key).commit()
        }
    }
}

class TvRoutineWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val tv = TvTools(applicationContext)
        val prefs = applicationContext.getSharedPreferences("automation_productivity", Context.MODE_PRIVATE)
        val key = "routine_$id"
        if (!prefs.contains(key)) return Result.success()
        if (tv.address != inputData.getString("address")) return Result.failure()
        val action = when(inputData.getString("action")) {
            "sleep" -> Action("tv_key", "sleep", device = "tv")
            "pause" -> Action("media", "pause", device = "tv")
            else -> return Result.failure()
        }
        return try {
            tv.run(action)
            prefs.edit().remove(key).commit()
            Result.success()
        }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { if (runAttemptCount < 2) Result.retry() else Result.failure() }
    }
}
