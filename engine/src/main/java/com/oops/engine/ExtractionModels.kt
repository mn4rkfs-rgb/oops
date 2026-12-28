package com.oops.engine
import org.json.JSONObject
data class Chapter(val number: Double?, val title: String, val url: String)
data class Status(val state: String = "idle", val chapter: Double? = null, val chaptersDone: Int = 0, val chaptersTotal: Int = 0,
  val pagesDone: Int = 0, val pagesTotal: Int = 0, val error: String? = null, val detail: JSONObject? = null) {
  val percent: Int? get() = when {
    state == "completed" -> 100
    chaptersTotal == 0 || (chaptersDone == 0 && pagesTotal == 0) -> null
    else -> (100 * (chaptersDone + if (pagesTotal > 0) pagesDone.toDouble() / pagesTotal else 0.0) / chaptersTotal).toInt().coerceAtMost(99)
  }
  fun json() = JSONObject().put("state", state).put("percent", percent ?: JSONObject.NULL).put("chapter", chapter ?: JSONObject.NULL)
    .put("chaptersDone", chaptersDone).put("chaptersTotal", chaptersTotal).put("pagesDone", pagesDone).put("pagesTotal", pagesTotal)
    .put("error", error ?: JSONObject.NULL).put("errorDetail", detail ?: JSONObject.NULL).toString()
}
