package com.oops.manhwaai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

class ExtractionService : Service() {
    companion object {
        @Volatile private var jobId = ""
        @Volatile private var percent = 0
        @Volatile private var message = ""
        @Volatile private var state = "idle"
        @Volatile private var length = 0
        private const val FILE = "extraction-result.txt"
        @Synchronized fun status(): String = JSONObject().apply {
            put("id", jobId); put("percent", percent); put("message", message)
            put("state", state); put("length", length)
        }.toString()
        @Synchronized fun chunk(context: Context, id: String, offset: Int): String {
            if (id != jobId || state != "done" || offset !in 0 until length) return ""
            return RandomAccessFile(File(context.filesDir, FILE), "r").use {
                it.seek(offset.toLong() * 2)
                val n = minOf(32768, length - offset)
                buildString(n) { repeat(n) { _ -> append(it.readChar()) } }
            }
        }
    }
    private var bridge: OopsBridge? = null
    private var reader: WebView? = null
    private var sink: WebView? = null
    private lateinit var manager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("extraction", "Chapter extraction", NotificationManager.IMPORTANCE_LOW))
    }
    private fun notification(): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)
        val pending = open?.let { android.app.PendingIntent.getActivity(this, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT) }
        return Notification.Builder(this, "extraction")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("oops! · Extracting chapters")
            .setContentText("$percent% · $message")
            .setProgress(100, percent, percent == 0)
            .setOngoing(state == "running")
            .setContentIntent(pending).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (state == "running") { startForeground(42, notification()); return START_NOT_STICKY }
        val id = intent?.getStringExtra("id") ?: return START_NOT_STICKY
        jobId = id; percent = 0; message = "Starting"; state = "running"; length = 0
        startForeground(42, notification())
        reader = WebView(applicationContext).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
        }
        sink = WebView(applicationContext)
        val b = OopsBridge(applicationContext, sink!!, reader!!,
            extractionProgress = { value, label ->
                percent = value; message = label
                manager.notify(42, notification())
            },
            extractionResult = { result ->
                try {
                    val file = File(filesDir, FILE)
                    RandomAccessFile(file, "rw").use { out ->
                        out.setLength(0)
                        val value = result.toString()
                        out.writeChars(value)
                        length = value.length
                    }
                    percent = 100
                    message = if (result.optBoolean("ok")) "Complete" else result.optString("error")
                    state = "done"
                } catch (e: Exception) {
                    message = e.message ?: "Could not save extraction"
                    state = "error"
                }
                manager.notify(42, notification())
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            })
        bridge = b
        reader!!.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) { b.onReaderPageFinished() }
        }
        b.fetchRange(intent.getStringExtra("url").orEmpty(), intent.getIntExtra("from", 0), intent.getIntExtra("to", 0), id)
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        bridge?.shutdown()
        reader?.destroy(); sink?.destroy()
        super.onDestroy()
    }
}
