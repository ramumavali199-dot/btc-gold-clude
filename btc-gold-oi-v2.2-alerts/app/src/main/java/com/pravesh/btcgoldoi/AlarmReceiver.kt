package com.pravesh.btcgoldoi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Arm the next alarm first, so a failure below never stops the chain
        SyncScheduler.schedule(context)
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        // Keeps the CPU awake while the service is starting; releases itself
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BtcGoldOi::Alarm").acquire(10_000L)
        try {
            context.startForegroundService(
                Intent(context, OiSyncService::class.java).setAction(OiSyncService.ACTION_ALARM)
            )
        } catch (_: Exception) {
            val result = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    SyncEngine.runCycle(context.applicationContext)
                } finally {
                    result.finish()
                }
            }
        }
    }
}
