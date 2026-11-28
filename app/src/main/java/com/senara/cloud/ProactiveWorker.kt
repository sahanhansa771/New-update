package com.senara.cloud

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class ProactiveWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        return try {
            val prefs = applicationContext.getSharedPreferences("senara_prefs", Context.MODE_PRIVATE)
            val uid = prefs.getString("uid", "") ?: ""
            val cookies = try {
                CookieManager.getInstance().getCookie("https://senara-cloud-app.onrender.com") ?: ""
            } catch (_: Exception) { "" }

            if (uid.isEmpty() && cookies.isEmpty()) return Result.success()

            val url = URL("https://senara-cloud-app.onrender.com/api/proactive/question")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 15000
                setRequestProperty("Content-Type", "application/json")
                if (cookies.isNotEmpty()) setRequestProperty("Cookie", cookies)
                if (uid.isNotEmpty()) setRequestProperty("X-Senara-Uid", uid)
                doOutput = true
                outputStream.write("{}".toByteArray())
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(body)
                if (json.optBoolean("triggered", false)) {
                    val title = json.optString("title", "SENARA 💭")
                    val msg = json.optString("body", "")
                    if (msg.isNotEmpty()) showNotification(title, msg)
                }
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private fun showNotification(title: String, body: String) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "senara_proactive"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "SENARA Proactive Check-ins", NotificationManager.IMPORTANCE_DEFAULT)
            nm.createNotificationChannel(ch)
        }
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            applicationContext, 101, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(2026, notif)
    }
}
