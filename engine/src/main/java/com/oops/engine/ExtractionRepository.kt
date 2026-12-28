package com.oops.engine
import android.content.Context
import android.util.Base64
import org.json.*
import java.io.File
class ExtractionRepository(c: Context) {
  val root = File(c.filesDir, "oops_chapters").apply { mkdirs() }
  fun id(url: String) = "ch_" + java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).take(10).joinToString("") { "%02x".format(it) }
  private val validator = object : ImageDownloader.Job {
    override fun cancelled() = false
    override fun page(done: Int, total: Int) {}
    override fun headers(url: String) = emptyMap<String, String>()
    override fun decodes(f: File) = android.graphics.BitmapFactory.Options().let { it.inJustDecodeBounds = true; android.graphics.BitmapFactory.decodeFile(f.path, it); it.outWidth > 0 }
  }
  fun isDone(url: String) = File(root, id(url)).let { File(it, "manifest.json").exists() && ImageDownloader.verified(it, validator) }
  fun manifest(dir: File, ch: Chapter, series: String) {
    val pages = File(dir, "pages.txt").readLines()
    val part = File(dir, "manifest.part")
    part.writeText(JSONObject().put("id", dir.name).put("number", ch.number ?: JSONObject.NULL).put("title", ch.title)
      .put("url", ch.url).put("series", series).put("pageCount", pages.size).put("pages", JSONArray(pages)).toString())
    check(part.renameTo(File(dir, "manifest.json"))) { "storage" }
  }
  fun completed() = JSONArray(root.listFiles().orEmpty().map { File(it, "manifest.json") }.filter { it.exists() && ImageDownloader.verified(it.parentFile!!, validator) }
    .map { JSONObject(it.readText()) }.sortedBy { it.optDouble("number", 0.0) }).toString()
  fun page(chapterId: String, index: Int): String {
    require(Regex("ch_[0-9a-f]{20}").matches(chapterId))
    val dir = File(root, chapterId)
    val name = JSONObject(File(dir, "manifest.json").readText()).getJSONArray("pages").getString(index)
    val mime = name.substringAfterLast('.').let { if (it == "jpg") "jpeg" else it }
    return "data:image/$mime;base64," + Base64.encodeToString(File(dir, name).readBytes(), Base64.NO_WRAP)
  }
}
