package com.pravesh.btcgoldoi

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private companion object {
        val ALLOWED_HOSTS = setOf(
            "www.deribit.com", "api.india.delta.exchange", "fapi.binance.com",
            "eapi.binance.com", "api.bybit.com", "www.okx.com"
        )
    }

    private lateinit var webView: WebView
    private lateinit var db: OiDatabase
    private val activityJob = SupervisorJob()
    private val uiScope = CoroutineScope(Dispatchers.Main + activityJob)
    private var isPageLoaded = false
    private var isReceiverRegistered = false

    private var pendingFileContent: String? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val createFileLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val content = pendingFileContent
            pendingFileContent = null
            if (uri != null && content != null) {
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    Toast.makeText(this, "File saved", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                    Toast.makeText(this, "Save failed", Toast.LENGTH_SHORT).show()
                }
            }
        }

    private val openFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            fileChooserCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
            fileChooserCallback = null
        }

    private fun isAllowedUrl(url: String): Boolean {
        val uri = Uri.parse(url)
        return uri.scheme == "https" && uri.host in ALLOWED_HOSTS
    }

    private val snapshotReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isPageLoaded) {
                notifyWebViewSnapshotsUpdated()
            }
        }
    }

    inner class AndroidBridge {

        // Non-blocking async OkHttp fetch — zero UI/touch freeze & zero CORS issues
        @JavascriptInterface
        fun fetchUrlAsync(reqId: String, url: String) {
            uiScope.launch(Dispatchers.IO) {
                val body = if (isAllowedUrl(url)) NativeOiFetcher.fetchUrl(url) else null
                val ok = !body.isNullOrEmpty()
                val b64 = if (ok) {
                    Base64.encodeToString(body!!.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                } else {
                    ""
                }
                val safeId = JSONObject.quote(reqId)
                val js = "if (window.__onNativeFetchResult) window.__onNativeFetchResult($safeId, $ok, '$b64');"
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        webView.evaluateJavascript(js, null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun getSavedSnapshots(): String {
            return db.getRecentSnapshotsJson(288)
        }

        @JavascriptInterface
        fun getSnapshotsSince(timestamp: String): String {
            return db.getSnapshotsSinceJson(timestamp)
        }

        @JavascriptInterface
        fun saveTextFile(name: String, content: String) {
            runOnUiThread {
                pendingFileContent = content
                try { createFileLauncher.launch(name) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun getAllSavedSnapshots(): String {
            return db.getAllSnapshotsJson()
        }

        @JavascriptInterface
        fun saveSnapshot(timestamp: String, json: String): Boolean {
            return try {
                db.saveSnapshot(timestamp, json)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun clearSnapshots(): Boolean {
            return try {
                db.clearAll()
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getAlertSettings(): String {
            val cfg = AlertCenter.config(this@MainActivity)
            return JSONObject().put("btc", cfg.btc).put("gold", cfg.gold).put("level", cfg.level).toString()
        }

        @JavascriptInterface
        fun saveAlertSettings(btc: Boolean, gold: Boolean, level: String) {
            AlertCenter.saveConfig(this@MainActivity, btc, gold, level)
        }

        @JavascriptInterface
        fun getRecentAlerts(): String = AlertCenter.historyJson(this@MainActivity)

        @JavascriptInterface
        fun testAlert() {
            AlertCenter.test(this@MainActivity)
        }

        @JavascriptInterface
        fun getSnapshotCount(): Int {
            return db.getCount()
        }

        @JavascriptInterface
        fun triggerBackgroundSyncNow() {
            try {
                val intent = Intent(this@MainActivity, OiSyncService::class.java).apply {
                    action = OiSyncService.ACTION_SYNC_NOW
                }
                startForegroundService(intent)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun isBatteryUnrestricted(): Boolean {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            return pm.isIgnoringBatteryOptimizations(packageName)
        }

        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun requestBatteryUnrestricted() {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {}
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = OiDatabase.get(this)

        requestNotificationPermissionIfNeeded()
        OiSyncWatchdogWorker.schedule(this)
        startOiSyncService()

        webView = WebView(this)
        setContentView(webView)

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.loadsImagesAutomatically = true
        ws.allowFileAccess = true
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        ws.cacheMode = WebSettings.LOAD_DEFAULT

        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.isClickable = true

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Only the bundled page may load inside the app (it has the native bridge)
                return request?.url?.toString()?.startsWith("file:///android_asset/") != true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isPageLoaded = true
                notifyWebViewSnapshotsUpdated()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: WebChromeClient.FileChooserParams?
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = callback
                return try {
                    openFileLauncher.launch(arrayOf("*/*"))
                    true
                } catch (_: Exception) {
                    fileChooserCallback = null
                    false
                }
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        webView.resumeTimers()
        if (!isReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                snapshotReceiver,
                IntentFilter(OiSyncService.ACTION_SNAPSHOT_SAVED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isReceiverRegistered = true
        }
        if (isPageLoaded) {
            notifyWebViewSnapshotsUpdated()
        }
    }

    override fun onPause() {
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(snapshotReceiver)
            } catch (_: Exception) {}
            isReceiverRegistered = false
        }
        // No page timers in background: only the alarm schedule may use battery
        webView.onPause()
        webView.pauseTimers()
        super.onPause()
    }

    private fun notifyWebViewSnapshotsUpdated() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(
                    "if (window.onAndroidSnapshotsUpdated) window.onAndroidSnapshotsUpdated();",
                    null
                )
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    1001
                )
            }
        }
    }

    private fun startOiSyncService() {
        try {
            val intent = Intent(this, OiSyncService::class.java)
            startForegroundService(intent)
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        activityJob.cancel()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
