package com.oops.manhwaai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Native image/OCR bridge for the approved WebView UI.
 * All expensive work is performed off the WebView/UI thread.
 */
class OopsBridge(
    private val context: Context,
    private val webView: WebView
) {
    private val worker = Executors.newSingleThreadExecutor()

    @JavascriptInterface
    fun recognize(dataUrl: String, callbackId: String) {
        worker.execute {
            try {
                val bitmap = decode(dataUrl)
                val input = InputImage.fromBitmap(bitmap, 0)
                val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                val korean = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                val japanese = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                val results = JSONArray()
                try {
                    val a = Tasks.await(latin.process(input))
                    val b = Tasks.await(korean.process(input))
                    val c = Tasks.await(japanese.process(input))
                    val seen = HashSet<String>()
                    (a.textBlocks.flatMap { it.lines } + b.textBlocks.flatMap { it.lines } + c.textBlocks.flatMap { it.lines }).forEach { line ->
                        val box = line.boundingBox ?: return@forEach
                        val key = "${box.left}:${box.top}:${box.right}:${box.bottom}"
                        if (line.text.isNotBlank() && seen.add(key)) {
                            results.put(JSONObject().apply {
                                put("text", line.text)
                                put("left", box.left.coerceAtLeast(0))
                                put("top", box.top.coerceAtLeast(0))
                                put("right", box.right.coerceAtMost(bitmap.width))
                                put("bottom", box.bottom.coerceAtMost(bitmap.height))
                            })
                        }
                    }
                } finally {
                    latin.close()
                    korean.close()
                    japanese.close()
                }
                val payload = JSONObject().apply {
                    put("ok", true); put("width", bitmap.width); put("height", bitmap.height); put("items", results)
                }
                bitmap.recycle()
                deliver(callbackId, payload)
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            }
        }
    }

    @JavascriptInterface
    fun translate(text: String, callbackId: String) {
        worker.execute {
            var translator: com.google.mlkit.nl.translate.Translator? = null
            try {
                val source = when {
                    text.any { it in '\uAC00'..'\uD7A3' } -> TranslateLanguage.KOREAN
                    text.any { it in '\u3040'..'\u30FF' } -> TranslateLanguage.JAPANESE
                    else -> TranslateLanguage.ENGLISH
                }
                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(source)
                    .setTargetLanguage(TranslateLanguage.ARABIC)
                    .build()
                translator = Translation.getClient(options)
                Tasks.await(translator.downloadModelIfNeeded())
                val translated = Tasks.await(translator.translate(text))
                deliver(callbackId, JSONObject().apply { put("ok", true); put("text", translated) })
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            } finally {
                translator?.close()
            }
        }
    }

    @JavascriptInterface
    fun clean(dataUrl: String, rectanglesJson: String, callbackId: String) {
        worker.execute {
            try {
                val source = decode(dataUrl)
                val array = JSONArray(rectanglesJson)
                val rectangles = (0 until array.length()).map { index ->
                    val item = array.getJSONObject(index)
                    Rect(item.getInt("left"), item.getInt("top"), item.getInt("right"), item.getInt("bottom"))
                }
                require(rectangles.isNotEmpty()) { "لم يتم تحديد مناطق نص للتنظيف" }
                val cleaned = runBlocking {
                    LamaInpaintingEngine.inpaint(context, source, rectangles, emptyList(), 0.018f)
                }
                val output = ByteArrayOutputStream()
                cleaned.compress(Bitmap.CompressFormat.PNG, 100, output)
                val encoded = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                deliver(callbackId, JSONObject().apply {
                    put("ok", true); put("dataUrl", "data:image/png;base64,$encoded")
                })
                source.recycle()
                cleaned.recycle()
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            }
        }
    }

    @JavascriptInterface
    fun saveFile(base64: String, fileName: String, mimeType: String, callbackId: String) {
        worker.execute {
            try {
                val bytes = Base64.decode(base64.substringAfter(','), Base64.DEFAULT)
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    if (android.os.Build.VERSION.SDK_INT >= 29) put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/oops")
                }
                val uri = context.contentResolver.insert(android.provider.MediaStore.Files.getContentUri("external"), values)
                    ?: error("تعذر إنشاء ملف التصدير")
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: error("تعذر كتابة ملف التصدير")
                deliver(callbackId, JSONObject().apply { put("ok", true); put("saved", true) })
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            }
        }
    }


    @JavascriptInterface
    fun fetchRange(indexUrl: String, from: Int, to: Int, callbackId: String) {
        worker.execute {
            try {
                require(from >= 0 && to >= from && to - from <= 80) { "Invalid chapter range (maximum 81 chapters)" }
                val indexHtml = fetchHtml(indexUrl)
                if (PublicChapterParser.looksRestricted(indexHtml)) error("This page appears to be restricted or paid")
                val chapters = PublicChapterParser.parseIndex(indexUrl, indexHtml)
                    .filter { it.number != null && it.number >= from && it.number <= to }
                require(chapters.isNotEmpty()) { "No public chapter links found in this page. This site may need a dedicated parser." }
                val output = JSONArray()
                var totalBytes = 0L
                var rejectedImages = 0
                chapters.forEach { chapter ->
                    val html = fetchHtml(chapter.url)
                    if (PublicChapterParser.looksRestricted(html)) return@forEach
                    val pages = PublicChapterParser.parsePages(chapter.url, html)
                    val pageArray = JSONArray()
                    pages.take(100).forEachIndexed { index, page ->
                        try {
                            val image = fetchImage(page.url, chapter.url)
                            totalBytes += image.bytes.size
                            require(totalBytes <= 80L * 1024 * 1024) { "This range is too large to transfer safely (80 MB limit). Import fewer chapters at a time." }
                            pageArray.put(JSONObject().apply {
                                put("name", "Page ${index + 1}")
                                put("width", image.width)
                                put("height", image.height)
                                put("dataUrl", "data:${image.mime};base64," + Base64.encodeToString(image.bytes, Base64.NO_WRAP))
                            })
                        } catch (_: Exception) {
                            rejectedImages++
                        }
                    }
                    if (pageArray.length() > 0) output.put(JSONObject().apply {
                        put("name", chapter.title)
                        put("pages", pageArray)
                        put("pageCount", pageArray.length())
                    })
                }
                require(output.length() > 0) { "No valid page images were found. This reader may load pages dynamically or require a site-specific public parser." }
                deliver(callbackId, JSONObject().apply {
                    put("ok", true)
                    put("chapters", output)
                    put("rejectedImages", rejectedImages)
                    put("totalBytes", totalBytes)
                })
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            }
        }
    }

    private fun fetchHtml(address: String): String {
        val url = java.net.URL(address)
        require(url.protocol == "https" || url.protocol == "http") { "Only HTTP(S) URLs are supported" }
        val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("User-Agent", "oops-Reader/1.0 (public-page retrieval)")
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
        }
        try {
            require(connection.responseCode in 200..299) { "Website returned HTTP ${connection.responseCode}" }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { connection.disconnect() }
    }

    private data class FetchedImage(val bytes: ByteArray, val mime: String, val width: Int, val height: Int)

    private fun fetchImage(address: String, referer: String): FetchedImage {
        val url = java.net.URL(address)
        require(url.protocol == "https" || url.protocol == "http") { "Unsupported image URL" }
        val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15000
            readTimeout = 25000
            setRequestProperty("User-Agent", "oops-Reader/1.0")
            setRequestProperty("Referer", referer)
            setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
        }
        try {
            require(connection.responseCode in 200..299) { "Image request failed: HTTP ${connection.responseCode}" }
            val declaredMime = connection.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            require(declaredMime.startsWith("image/") || declaredMime == "application/octet-stream") {
                "Reader returned a non-image resource"
            }
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 15 * 1024 * 1024) { "Image is larger than 15 MB" }
                    out.write(buffer, 0, count)
                }
            }
            val bytes = out.toByteArray()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Downloaded resource is not a readable image" }
            val mime = when {
                bounds.outMimeType != null -> bounds.outMimeType
                declaredMime.startsWith("image/") -> declaredMime
                else -> "image/jpeg"
            }
            return FetchedImage(bytes, mime, bounds.outWidth, bounds.outHeight)
        } finally { connection.disconnect() }
    }

    @JavascriptInterface
    fun shutdown() { worker.shutdown() }

    private fun decode(dataUrl: String): Bitmap {
        val comma = dataUrl.indexOf(',')
        val raw = if (comma >= 0) dataUrl.substring(comma + 1) else dataUrl
        val bytes = Base64.decode(raw, Base64.DEFAULT)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("تعذر قراءة الصورة")
    }

    private fun error(e: Exception) = JSONObject().apply {
        put("ok", false)
        put("error", e.localizedMessage ?: e.javaClass.simpleName)
    }

    private fun deliver(callbackId: String, payload: JSONObject) {
        val safeId = JSONObject.quote(callbackId)
        webView.post {
            webView.evaluateJavascript(
                "window.__oopsResult && window.__oopsResult($safeId, $payload)",
                null
            )
        }
    }
}
