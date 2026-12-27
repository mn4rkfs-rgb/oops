package com.oops.manhwaai

import android.annotation.SuppressLint
import android.webkit.*
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
class ChapterExtractor(
    private val web: WebView,
    private val onFound: (page: String, images: List<String>) -> Unit
) {
    init {
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(this, "OopsBridge")
    }

    fun extract() {
        val js = web.context.assets.open("extractor.js").bufferedReader().use { it.readText() }
        web.evaluateJavascript(js, null)
    }

    @JavascriptInterface
    fun onResult(json: String) {
        val o = JSONObject(json)
        val a = o.getJSONArray("images")
        val list = List(a.length()) { a.getString(it) }
        web.post { onFound(o.getString("page"), list) }
    }
}

/** Blocking: call from Dispatchers.IO. */
fun downloadPages(urls: List<String>, pageUrl: String, userAgent: String, dir: File): List<File> {
    dir.mkdirs()
    return urls.mapIndexed { i, u ->
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("User-Agent", userAgent)
        c.setRequestProperty("Referer", pageUrl)
        CookieManager.getInstance().getCookie(u)?.let { c.setRequestProperty("Cookie", it) }
        try {
            check(c.responseCode == 200) { "HTTP ${c.responseCode}: $u" }
            val ext = when (c.contentType?.substringBefore(';')) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/avif" -> "avif"
                else -> "jpg"
            }
            File(dir, "page_%03d.%s".format(i + 1, ext)).also { f ->
                c.inputStream.use { input -> f.outputStream().use { input.copyTo(it) } }
            }
        } finally { c.disconnect() }
    }
}