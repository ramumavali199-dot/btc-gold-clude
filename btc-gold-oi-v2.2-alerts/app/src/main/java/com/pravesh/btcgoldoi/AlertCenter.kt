package com.pravesh.btcgoldoi

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Alert settings, cooldowns, history and notifications. */
object AlertCenter {
    private const val PREFS = "oi_alerts"
    private const val CHANNEL_ID = "oi_alert_channel"
    private const val HISTORY_LIMIT = 30
    private const val STALE_KEY = "DATA_STALE"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun config(context: Context): AlertConfig {
        val p = prefs(context)
        return AlertConfig(p.getBoolean("btc", true), p.getBoolean("gold", true), p.getString("level", "normal") ?: "normal")
    }

    fun saveConfig(context: Context, btc: Boolean, gold: Boolean, level: String) {
        prefs(context).edit().putBoolean("btc", btc).putBoolean("gold", gold).putString("level", level).apply()
    }

    fun historyJson(context: Context): String = prefs(context).getString("history", "[]") ?: "[]"

    /** Call after a snapshot has been saved. */
    @Synchronized
    fun onSnapshot(context: Context, db: OiDatabase, snapshot: JSONObject) {
        val cur = SnapshotParser.parse(snapshot) ?: return
        if (cur.btc.size < 2) {
            onFailure(context)
            return
        }
        prefs(context).edit().putInt("failures", 0).apply()
        val rows = JSONArray(db.getSnapshotsSinceMs(cur.timeMs - 26 * 60_000L))
        val history = (0 until rows.length()).mapNotNull { SnapshotParser.parse(rows.getJSONObject(it)) }
        for (alert in AlertEngine.evaluate(history, cur, config(context))) post(context, alert)
    }

    /** Two failed cycles in a row: warn, so old data is not traded on. */
    @Synchronized
    fun onFailure(context: Context) {
        val p = prefs(context)
        val failures = p.getInt("failures", 0) + 1
        p.edit().putInt("failures", failures).apply()
        val cfg = config(context)
        if (failures >= 2 && (cfg.btc || cfg.gold)) {
            post(context, Alert(STALE_KEY, "OI data not updating", "Last $failures syncs failed. Do not trade on app data until it updates.", 60))
        }
    }

    fun test(context: Context) {
        post(context, Alert("TEST_" + System.currentTimeMillis(), "Test alert", "Alerts are working.", 0))
    }

    private fun post(context: Context, alert: Alert) {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        if (now - p.getLong("cd_" + alert.key, 0L) < alert.cooldownMin * 60_000L) return

        val time = SimpleDateFormat("dd MMM hh:mm a", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("Asia/Kolkata") }
            .format(Date(now))
        val old = try { JSONArray(historyJson(context)) } catch (_: Exception) { JSONArray() }
        val history = JSONArray().put(JSONObject().put("time", time).put("title", alert.title).put("text", alert.text))
        for (i in 0 until minOf(old.length(), HISTORY_LIMIT - 1)) history.put(old.get(i))
        val editor = p.edit().putString("history", history.toString())
        if (alert.cooldownMin > 0) editor.putLong("cd_" + alert.key, now)
        editor.apply()

        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "OI Alerts", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            context, 1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(alert.title)
            .setContentText(alert.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.text))
            .setWhen(now)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            nm.notify(alert.key.hashCode(), notification)
        } catch (_: SecurityException) {
            // Notification permission denied; the alert stays in the in-app history
        }
    }
}
