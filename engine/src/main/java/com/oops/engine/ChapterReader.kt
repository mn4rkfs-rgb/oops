package com.oops.engine
import android.content.Context
import android.os.*
import android.webkit.*
import org.json.JSONObject
import java.util.concurrent.*
class ChapterReader(private val c: Context) {
  private val main = Handler(Looper.getMainLooper())
  var userAgent = ""; private set
  fun run(url: String, mode: String, source: String): JSONObject {
    val result = CompletableFuture<String>()
    var web: WebView? = null
    main.post {
      val js = c.assets.open("engine.js").bufferedReader().use { it.readText() }
      web = WebView(c).apply {
        settings.javaScriptEnabled = true; settings.domStorageEnabled = true
        userAgent = settings.userAgentString
        measure(1080, 1920); layout(0, 0, 1080, 1920)
        addJavascriptInterface(object { @JavascriptInterface fun done(n: String, json: String) { result.complete(json) } }, "OopsCallback")
        var injected = false
        webViewClient = object : WebViewClient() {
          override fun onReceivedHttpError(v: WebView, q: WebResourceRequest, r: WebResourceResponse) {
            if (q.isForMainFrame) result.completeExceptionally(HttpFailure(if (r.responseHeaders?.keys?.any { it.equals("cf-mitigated", true) } == true) "cloudflare" else "http_${r.statusCode}", r.statusCode, q.url.toString(), source, 0))
          }
          override fun onReceivedError(v: WebView, q: WebResourceRequest, e: WebResourceError) {
            if (q.isForMainFrame) result.completeExceptionally(java.io.IOException("network: ${e.description}"))
          }
          override fun onPageFinished(v: WebView, u: String) {
            if (!injected) { injected = true; v.evaluateJavascript(js) { v.evaluateJavascript("OopsX.run('$mode')", null) } }
          }
        }
        loadUrl(url)
      }
    }
    try {
      val json = JSONObject(result.get(660, TimeUnit.SECONDS))
      check(!json.has("error")) { json.getString("error") }
      return json
    } catch (e: ExecutionException) { throw e.cause ?: e
    } finally { main.post { web?.destroy() } }
  }
}
