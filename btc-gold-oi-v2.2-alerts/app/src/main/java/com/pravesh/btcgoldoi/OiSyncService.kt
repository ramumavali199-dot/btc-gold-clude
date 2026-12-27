package com.pravesh.btcgoldoi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class OiSyncService : Service() {

    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + serviceJob + CoroutineExceptionHandler { _, _ -> })
    private var status = "Starting..."

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            SyncScheduler.schedule(context) // switches between 5 min and 15 min
            if (intent.action == Intent.ACTION_SCREEN_ON) {
                val last = OiDatabase.get(context).getLastSnapshotEpochMs()
                if (System.currentTimeMillis() - last > SyncScheduler.SCREEN_ON_MS) sync(false)
            } else {
                showStatus()
            }
        }
    }

    companion object {
        const val ACTION_SNAPSHOT_SAVED = "com.pravesh.btcgoldoi.SNAPSHOT_SAVED"
        const val ACTION_SYNC_NOW = "com.pravesh.btcgoldoi.SYNC_NOW"
        const val ACTION_ALARM = "com.pravesh.btcgoldoi.ALARM"
        private const val CHANNEL_ID = "oi_sync_channel"
        private const val NOTIF_ID = 101
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        goForeground()
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        SyncScheduler.schedule(this)
        sync(intent?.action == ACTION_SYNC_NOW)
        return START_STICKY
    }

    private fun sync(force: Boolean) {
        scope.launch {
            SyncEngine.runCycle(applicationContext, force)?.let { status = it }
            showStatus()
        }
    }

    private fun goForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }
        } catch (_: Exception) {
            // Some phones refuse a background restart; the alarm chain still works
        }
    }

    private fun showStatus() {
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification())
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "BTC & Gold OI Background Sync", NotificationManager.IMPORTANCE_LOW)
        channel.description = "Keeps OI snapshots updating in background"
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val next = SimpleDateFormat("hh:mm a", Locale.US).format(Date(SyncScheduler.nextSyncTime(this)))
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("BTC & Gold OI Analyzer")
            .setContentText("$status - next $next")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {}
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
