package com.pravesh.btcgoldoi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            OiSyncWatchdogWorker.schedule(context)
            SyncScheduler.schedule(context)
            try {
                val svcIntent = Intent(context, OiSyncService::class.java)
                context.startForegroundService(svcIntent)
            } catch (_: Exception) {
                // WorkManager watchdog remains active even if OEM blocks FGS on boot
            }
        }
    }
}
