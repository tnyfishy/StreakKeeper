package com.tnyfishy.sk.service

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.tnyfishy.sk.data.StreakRepository
import java.time.LocalDate
import java.time.ZoneId

/**
 * Backup resilient runner backed by WorkManager (NetworkType.CONNECTED).
 * Rescues missed runs when HyperOS/Android OEM Doze suppresses AlarmManager,
 * when the device was offline at alarm time, or when background FGS start was temporarily blocked.
 */
class StreakFallbackWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repo = StreakRepository.getInstance(applicationContext)
        if (!repo.isScheduled()) return Result.success()
        if (StreakService.isRunning) return Result.success()
        if (!repo.isSessionValid()) return Result.success()

        val enabled = repo.getEnabledFriends()
        if (enabled.isEmpty()) return Result.success()

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val todayIso = today.toString()
        val skipLit = repo.getSkipIfStreakLitToday()

        val anyPending = enabled.any { friend ->
            !friend.isSentOn(today, zone) && !friend.shouldSkipAsAlreadyLit(todayIso, skipLit)
        }
        if (!anyPending) {
            Log.d(TAG, "All enabled friends already kept streak today; skipping fallback run")
            return Result.success()
        }

        val started = StreakScheduler.runNow(applicationContext)
        if (started) {
            Log.d(TAG, "WorkManager fallback rescued streak run successfully")
            return Result.success()
        }

        return if (runAttemptCount < 3) {
            Log.w(TAG, "Fallback FGS start blocked (attempt ${runAttemptCount + 1}/3); will retry")
            Result.retry()
        } else {
            Log.w(TAG, "Fallback exhausted retries; AlarmManager schedule remains armed")
            Result.failure()
        }
    }

    companion object {
        private const val TAG = "StreakFallbackWorker"
    }
}
