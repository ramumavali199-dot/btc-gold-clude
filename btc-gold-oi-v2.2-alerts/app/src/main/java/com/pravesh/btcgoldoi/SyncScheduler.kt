package com.pravesh.btcgoldoi

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager

/** One pending alarm at a time: every 5 min with screen on, 15 min with screen off. */
object SyncScheduler {
    const val SCREEN_ON_MS = 5 * 60_000L
    const val SCREEN_OFF_MS = 15 * 60_000L

    /** Next clock boundary (:00, :15 ...) plus 5s, so data lines up with chart candles. */
    fun nextSlot(now: Long, interval: Long): Long {
        var next = (now / interval) * interval + 5_000L
        while (next - now < 30_000L) next += interval
        return next
    }

    fun nextSyncTime(context: Context): Long {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return nextSlot(System.currentTimeMillis(), if (pm.isInteractive) SCREEN_ON_MS else SCREEN_OFF_MS)
    }

    fun schedule(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = PendingIntent.getBroadcast(
            context, 7, Intent(context, AlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val at = nextSyncTime(context)
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
                return
            }
        } catch (_: SecurityException) {}
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
    }
}
