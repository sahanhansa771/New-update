package com.senara.cloud

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.webkit.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.work.*
import com.google.firebase.messaging.FirebaseMessaging
import java.io.File
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private var fileUploadCb: ValueCallback<Array<Uri>>? = null
    private var dlId: Long = -1L

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val uris = WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
        fileUploadCb?.onReceiveValue(uris)
        fileUploadCb = null
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ -> }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)

        requestNeededPermissions()
        scheduleProactiveWorker()
        fetchFcmTokenSafe()

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.allowFileAccess = true
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(SenaraBridge(), "SenaraAndroid")
        webView.addJavascriptInterface(SenaraNativeBridge(), "SenaraNative")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread { request.grant(request.resources) }
            }
            override fun onShowFileChooser(wv: WebView?, cb: ValueCallback<Array<Uri>>?, params: FileChooserParams?): Boolean {
                fileUploadCb?.onReceiveValue(null)
                fileUploadCb = cb
                return try {
                    fileChooser.launch(params?.createIntent())
                    true
                } catch (_: Exception) {
                    fileUploadCb = null
                    false
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                if (u.startsWith("https://wa.me/") || u.startsWith("mailto:") || u.startsWith("tel:")) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
                    return true
                }
                return false
            }
        }

        if (!handleAuthIntent(intent)) {
            webView.loadUrl("https://senara-cloud-app.pages.dev/")
        }
    }

    private fun fetchFcmTokenSafe() {
        try {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { tok ->
                if (!tok.isNullOrEmpty()) {
                    getSharedPreferences("senara_prefs", Context.MODE_PRIVATE).edit().putString("fcm_token", tok).apply()
                }
            }
        } catch (_: Exception) {}
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
    }

    private fun scheduleProactiveWorker() {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val req = PeriodicWorkRequestBuilder<ProactiveWorker>(4, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "senara_proactive_q", ExistingPeriodicWorkPolicy.KEEP, req
        )
    }


    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthIntent(intent)
    }

    private fun handleAuthIntent(intent: Intent?): Boolean {
        val u = intent?.data ?: return false
        if (u.scheme == "senara" && u.host == "auth") {
            val sess = u.getQueryParameter("session") ?: return false
            val cm = CookieManager.getInstance()
            cm.setCookie("https://senara-cloud-app.onrender.com", "senara_session=$sess; Path=/; Secure; SameSite=None")
            cm.setCookie("https://senara-cloud-app.pages.dev", "senara_session=$sess; Path=/; Secure; SameSite=None")
            cm.flush()
            webView.loadUrl("https://senara-cloud-app.pages.dev/")
            return true
        }
        return false
    }

    inner class SenaraNativeBridge {
        @JavascriptInterface
        fun openGoogleLogin() {
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://senara-cloud-app.onrender.com/app-login")))
                } catch (_: Exception) {}
            }
        }
    }

    inner class SenaraBridge {
        @JavascriptInterface
        fun getVersionCode(): Int = 4

        @JavascriptInterface
        fun getFcmToken(): String = getSharedPreferences("senara_prefs", Context.MODE_PRIVATE).getString("fcm_token", "") ?: ""

        @JavascriptInterface
        fun saveUser(uid: String) {
            getSharedPreferences("senara_prefs", Context.MODE_PRIVATE).edit().putString("uid", uid).apply()
            CookieManager.getInstance().flush()
        }

        @JavascriptInterface
        fun showNotification(title: String, body: String) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val chId = "senara_messages_v3"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(NotificationChannel(chId, "SENARA Messages", NotificationManager.IMPORTANCE_HIGH))
            }
            val intent = Intent(this@MainActivity, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(this@MainActivity, 303, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notif = NotificationCompat.Builder(this@MainActivity, chId)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify((System.currentTimeMillis() % 10000).toInt(), notif)
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(apkUrl: String) {
            runOnUiThread {
                try {
                    val dest = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "SENARA_update.apk")
                    if (dest.exists()) dest.delete()
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    val req = DownloadManager.Request(Uri.parse(apkUrl))
                        .setTitle("SENARA Update")
                        .setDescription("Downloading latest SENARA app...")
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationUri(Uri.fromFile(dest))
                    dlId = dm.enqueue(req)
                    Toast.makeText(this@MainActivity, "Downloading SENARA update...", Toast.LENGTH_SHORT).show()
                    registerReceiver(object : BroadcastReceiver() {
                        override fun onReceive(c: Context?, i: Intent?) {
                            val id = i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
                            if (id == dlId) {
                                try { unregisterReceiver(this) } catch (_: Exception) {}
                                installApk(dest)
                            }
                        }
                    }, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), RECEIVER_EXPORTED)
                } catch (e: Exception) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)))
                }
            }
        }
    }

    private fun installApk(file: File) {
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
