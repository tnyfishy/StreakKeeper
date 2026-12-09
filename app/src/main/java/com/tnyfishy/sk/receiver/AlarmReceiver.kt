package com.tnyfishy.sk.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.tnyfishy.sk.AppConstants
import com.tnyfishy.sk.service.StreakScheduler
import com.tnyfishy.sk.service.StreakService

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AppConstants.ACTION_STREAK_ALARM) return
        val serviceIntent = Intent(context, StreakService::class.java)
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }.onFailure { err ->
            Log.e("AlarmReceiver", "startForegroundService blocked: ${err.message}")
            StreakScheduler.tryScheduleRetryOrGiveUp(context, AppConstants.FAILURE_REASON_SEND_ERROR)
            StreakScheduler.enqueueFallbackWorker(context, delayMillis = 30_000L)
        }
    }
}
