package com.aether.ai.memory

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.aether.ai.AetherApp
import java.util.concurrent.TimeUnit

/**
 * Background consolidation. The worker only touches SQLite and, when it is
 * already resident, the embedding model — it never loads the 2.5 GB chat model.
 */
class ConsolidationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "ConsolidationWorker"
        private const val UNIQUE_PERIODIC = "aether.memory.periodic"
        private const val UNIQUE_ONCE = "aether.memory.once"

        fun cancel(context: Context) {
            WorkManager.getInstance(context).apply {
                cancelUniqueWork(UNIQUE_ONCE)
                cancelUniqueWork(UNIQUE_PERIODIC)
            }
        }

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<ConsolidationWorker>(12, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }

        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<ConsolidationWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(false).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_ONCE, ExistingWorkPolicy.REPLACE, request
            )
        }
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as? AetherApp ?: return Result.failure()
        val container = app.container
        if (container.aiRuntime.stopped.value) return Result.success()
        if (com.aether.ai.live.LiveSession.state.value.active) return Result.retry()
        kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.let(container.aiRuntime::track)
        return try {
            val report = container.memory.consolidate()
            Log.i(TAG, "done: ${report.notes}")
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Exception) {
            Log.e(TAG, "consolidation failed", t)
            Result.retry()
        }
    }
}
