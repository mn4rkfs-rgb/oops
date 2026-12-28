package com.oops.engine
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.*
import android.webkit.CookieManager
import androidx.core.app.*
import java.io.File
import kotlin.concurrent.thread
class ExtractionForegroundService : Service() {
  companion object { @Volatile var status = Status() }
  @Volatile private var worker: Thread? = null
  @Volatile private var cancelled = false
  override fun onBind(i: Intent?): IBinder? = null
  override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
    if (i?.action == "cancel") { cancelled = true; worker?.interrupt(); if (worker == null) stopSelf(); return START_NOT_STICKY }
    val url = i?.getStringExtra("url")
    if (url == null || worker != null) return START_NOT_STICKY
    val from = i.getDoubleExtra("from", -1.0); val to = i.getDoubleExtra("to", -1.0)
    cancelled = false; status = Status("discovering")
    getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("oops", "Extraction", NotificationManager.IMPORTANCE_LOW))
    ServiceCompat.startForeground(this, 7, note(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
    val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "oops:extract")
    lock.acquire(3 * 60 * 60 * 1000L)
    worker = thread {
      try { extract(url, from, to); update(status.copy(state = "completed")) }
      catch (e: Exception) {
        val cause = e.message ?: e.javaClass.simpleName
        val h = e as? HttpFailure
        val detail = h?.let { org.json.JSONObject().put("code", it.code).put("url", it.url).put("source", it.source).put("page", it.page).put("chapter", status.chapter ?: org.json.JSONObject.NULL) }
        android.util.Log.e("OopsEngine", "$cause ${detail ?: ""}")
        status = status.copy(state = if (cancelled) "cancelled" else "failed", error = if (cancelled) null else cause, detail = if (cancelled) null else detail)
      } finally {
        worker = null
        if (lock.isHeld) lock.release()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
      }
    }
    return START_REDELIVER_INTENT
  }
  private fun extract(url: String, from: Double, to: Double) {
    val repo = ExtractionRepository(this); val reader = ChapterReader(applicationContext)
    val list = if (from < 0) listOf(Chapter(null, "Chapter", url)) else {
      val queue = ArrayDeque(listOf(url)); val seen = hashSetOf(url); val found = sortedMapOf<Double, Chapter>()
      var first = true
      while (queue.isNotEmpty()) {
        check(!cancelled) { "cancelled" }
        check(seen.size <= 200) { "index_too_long" }
        val r = reader.run(queue.removeFirst(), "index", if (first) "series" else "index"); first = false
        val a = r.getJSONArray("chapters")
        for (i in 0 until a.length()) a.getJSONObject(i).let { found.putIfAbsent(it.getDouble("number"), Chapter(it.getDouble("number"), it.getString("title"), it.getString("url"))) }
        val next = r.getJSONArray("next")
        for (i in 0 until next.length()) next.getString(i).let { if (seen.add(it)) queue.add(it) }
      }
      found.values.filter { it.number!! in from..to }
    }
    check(list.isNotEmpty()) { "no_chapters_in_range" }
    list.forEachIndexed { n, ch ->
      if (cancelled) error("cancelled")
      update(Status("discovering", ch.number, n, list.size))
      if (repo.isDone(ch.url)) { repo.manifest(File(repo.root, repo.id(ch.url)), ch, url); return@forEachIndexed }
      update(Status("loading", ch.number, n, list.size))
      val a = reader.run(ch.url, "read", "chapter").getJSONArray("pages")
      val dir = ImageDownloader.chapter(repo.root, repo.id(ch.url), List(a.length()) { a.getString(it) }, object : ImageDownloader.Job {
        override fun cancelled() = cancelled
        override fun stage(s: String) = update(status.copy(state = s))
        override fun page(done: Int, total: Int) = update(Status("downloading", ch.number, n, list.size, done, total))
        override fun headers(url_: String) = buildMap {
          put("User-Agent", reader.userAgent); put("Referer", ch.url)
          CookieManager.getInstance().getCookie(url_)?.let { put("Cookie", it) }
        }.toMutableMap()
        override fun decodes(f: File) = BitmapFactory.Options().let { it.inJustDecodeBounds = true; BitmapFactory.decodeFile(f.path, it); it.outWidth > 0 }
      })
      repo.manifest(dir, ch, url)
    }
    status = status.copy(chaptersDone = list.size)
  }
  private fun update(s: Status) { status = s; getSystemService(NotificationManager::class.java).notify(7, note()) }
  private fun note(): Notification {
    val p = status.percent
    val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("cancel"), PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Builder(this, "oops").setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("oops!")
      .setContentText(p?.let { "$it%" } ?: "…" }.setProgress(100, p ?: 0, p == null).setOnlyAlertOnce(true).setOngoing(true)
      .addAction(0, "Cancel", stop).build()
  }
  override fun onDestroy() { cancelled = true; worker?.interrupt(); super.onDestroy() }
}
