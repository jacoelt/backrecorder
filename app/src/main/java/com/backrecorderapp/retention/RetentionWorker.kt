package com.backrecorderapp.retention

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Resolves its dependencies through [EntryPointAccessors], as `BootReceiver` does and for the same
 * reason: the app has no Hilt worker factory, and a run that lands while no component exists
 * (instrumentation, before the first test) must do nothing rather than crash.
 */
class RetentionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface RetentionWorkerEntryPoint {
        fun retentionScheduler(): RetentionScheduler
    }

    override suspend fun doWork(): Result {
        val scheduler = try {
            EntryPointAccessors
                .fromApplication(applicationContext, RetentionWorkerEntryPoint::class.java)
                .retentionScheduler()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Retention ran with no Hilt component; skipping", e)
            return Result.success()
        }
        return try {
            scheduler.runDue()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Retention run failed; retrying", e)
            Result.retry()
        }
    }

    private companion object {
        const val TAG = "RetentionWorker"
    }
}

class WorkManagerRetentionWork @Inject constructor(
    @ApplicationContext private val context: Context
) : RetentionWork {

    private companion object {
        const val UNIQUE_WORK_NAME = "buffer_retention"
    }

    override fun scheduleAt(time: Long) {
        val delay = (time - System.currentTimeMillis()).coerceAtLeast(0L)
        val request = OneTimeWorkRequestBuilder<RetentionWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    override fun cancel() {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
    }
}
