package com.oops.engine
import android.content.*
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
class ExtractionBridge(private val c: Context) {
  private val prefs = c.getSharedPreferences("oops_engine", 0)
  private val repo = ExtractionRepository(c)
  private val service get() = Intent(c, ExtractionForegroundService::class.java)
  private fun go(url: String, from: Double, to: Double): Boolean {
    if (!Regex("https?://.+").matches(url) || ExtractionForegroundService.status.state in listOf("discovering", "loading", "downloading", "verifying", "saving")) return false
    prefs.edit().putString("url", url).putString("from", "$from").putString("to", "$to").apply()
    ContextCompat.startForegroundService(c, service.putExtra("url", url).putExtra("from", from).putExtra("to", to))
    return true
  }
  @JavascriptInterface fun startRange(seriesUrl: String, fromChapter: Double, toChapter: Double) =
    fromChapter >= 0 && toChapter >= fromChapter && go(seriesUrl, fromChapter, toChapter)
  @JavascriptInterface fun startChapter(chapterUrl: String) = go(chapterUrl, -1.0, -1.0)
  @JavascriptInterface fun retry() = prefs.getString("url", null)?.let { go(it, prefs.getString("from", "-1")!!.toDouble(), prefs.getString("to", "-1")!!.toDouble()) } ?: false
  @JavascriptInterface fun cancel() { c.startService(service.setAction("cancel")) }
  @JavascriptInterface fun getStatus() = ExtractionForegroundService.status.json()
  @JavascriptInterface fun getCompletedChapters() = repo.completed()
  @JavascriptInterface fun readPage(chapterId: String, pageIndex: Int) = repo.page(chapterId, pageIndex)
}
