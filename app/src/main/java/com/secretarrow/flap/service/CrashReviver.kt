package com.secretarrow.flap.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Schedules the crash-revive alarm: a one-shot, while-idle-tolerant alarm
 * that fires [ReviveReceiver] a couple of seconds after the process dies.
 * PendingIntent broadcasts survive process death, so the app self-heals even
 * when the crash happens with no user interaction. Uses exact alarms when the
 * system allows them (Android 12+ special access) and falls back to inexact
 * otherwise — the WorkManager backstop remains the final safety net either way.
 */
object CrashReviver {
    private const val REQUEST_CODE = 40_921

    /** Arms the revive alarm [delayMs] from now (crash handler: ~2 s). */
    fun schedule(
        context: Context,
        delayMs: Long = 2_000L,
    ) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi =
            PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                Intent(context, ReviveReceiver::class.java).setAction(ReviveReceiver.ACTION_REVIVE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val at = System.currentTimeMillis() + delayMs
        val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        if (exactAllowed) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }
}
