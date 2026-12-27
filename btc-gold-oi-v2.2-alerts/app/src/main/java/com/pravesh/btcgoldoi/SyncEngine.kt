package com.pravesh.btcgoldoi

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The one place that does a background sync: fetch, save, alert, notify the UI. */
object SyncEngine {
    private val mutex = Mutex()
    private var lastSuccess = 0L
    private const val WAKELOCK_MAX_MS = 45_000L

    /** Returns a short status text for the ongoing notification. */
    suspend fun runCycle(context: Context, force: Boolean = false): String? = mutex.withLock {
        // Several triggers can arrive together (alarm, screen on, app open)
        if (!force && lastSuccess != 0L && SystemClock.elapsedRealtime() - lastSuccess < 60_000L) return@withLock null

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BtcGoldOi::Sync")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(WAKELOCK_MAX_MS)
            if (!isOnline(context)) {
                AlertCenter.onFailure(context)
                return@withLock "No internet - data is old"
            }
            val snap = NativeOiFetcher.fetchCompactSnapshot()
            if (snap == null) {
                AlertCenter.onFailure(context)
                return@withLock "Exchanges not reachable - data is old"
            }
            val db = OiDatabase.get(context)
            db.saveSnapshot(snap.optString("timestamp"), snap.toString())
            lastSuccess = SystemClock.elapsedRealtime()
            try {
                AlertCenter.onSnapshot(context, db, snap)
            } catch (_: Exception) {
                // An alert problem must not stop data saving or the screen update
            }
            context.sendBroadcast(Intent(OiSyncService.ACTION_SNAPSHOT_SAVED).setPackage(context.packageName))
            val venues = snap.optJSONObject("btc")?.optJSONObject("futures")?.length() ?: 0
            "Synced ${snap.optString("label")} - $venues/5 exchanges"
        } catch (_: Exception) {
            "Sync error - will retry"
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
