package com.oops.engine
import java.util.concurrent.TimeUnit
import okhttp3.*

/** Shared client: pooled connections, cancellable through dispatcher.cancelAll(). */
object OkHttpTransport {
  val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
    .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES)).build()
  fun open(url: String, headers: Map<String, String>): ImageDownloader.Response {
    val request = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
    val r = client.newCall(request).execute()
    return object : ImageDownloader.Response {
      override fun code() = r.code
      override fun header(name: String) = r.header(name)
      override fun length() = r.body?.contentLength() ?: -1L
      override fun body() = r.body!!.byteStream()
      override fun close() = r.close()
    }
  }
}
