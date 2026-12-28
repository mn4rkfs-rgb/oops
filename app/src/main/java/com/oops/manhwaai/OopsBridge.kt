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
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONTokener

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
                val (mask, report) = TextCleaningPipeline.buildMask(source, rectangles)
                require(report.maskedPixels > 0) {
                    "لم يتم العثور على نص داخل فقاعة موثوقة. تم الحفاظ على النصوص الخارجية والمؤثرات بدل المخاطرة بالرسم."
                }
                val cleaned = try {
                    runBlocking {
                        LamaInpaintingEngine.inpaint(context, source, emptyList(), emptyList(), 0.018f, mask)
                    }
                } finally {
                    mask.recycle()
                }
                val output = ByteArrayOutputStream()
                cleaned.compress(Bitmap.CompressFormat.PNG, 100, output)
                val encoded = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                deliver(callbackId, JSONObject().apply {
                    put("ok", true)
                    put("dataUrl", "data:image/png;base64,$encoded")
                    put("cleaning", JSONObject().apply {
                        put("bubbleBlocks", report.acceptedBubbles)
                        put("preservedOutsideBlocks", report.preservedOutside)
                        put("uncertainBlocks", report.uncertain)
                        put("maskedPixels", report.maskedPixels)
                    })
                })
                source.recycle()
                cleaned.recycle()
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            }
        }
    }

    /**
     * Optional private service running the original Discord Python cleaner.
     * No token is embedded in the APK. Configure only a trusted HTTPS endpoint.
     */
    @JavascriptInterface
    fun configureBotCleaner(endpoint: String, callbackId: String) {
        try {
            val uri = java.net.URI(endpoint.trim())
            require(uri.scheme == "https" && !uri.host.isNullOrBlank() &&
                uri.userInfo == null && uri.fragment == null && uri.query == null) {
                "أدخلي رابط خدمة البوت الخاصة عبر HTTPS فقط"
            }
            context.getSharedPreferences("oops_bot_cleaner", Context.MODE_PRIVATE)
                .edit().putString("endpoint", endpoint.trim().trimEnd('/')).apply()
            deliver(callbackId, JSONObject().put("ok", true))
        } catch (e: Exception) {
            deliver(callbackId, error(e))
        }
    }

    private fun configuredBotEndpoint(): String =
        context.getSharedPreferences("oops_bot_cleaner", Context.MODE_PRIVATE)
            .getString("endpoint", "").orEmpty()

    private fun cleanWithBot(dataUrl: String, callbackId: String, endpoint: String) {
        worker.execute {
            var connection: java.net.HttpURLConnection? = null
            try {
                val bytes = Base64.decode(dataUrl.substringAfter(','), Base64.DEFAULT)
                require(bytes.isNotEmpty() && bytes.size <= 32 * 1024 * 1024) { "حجم الصورة غير مدعوم" }
                connection = (java.net.URL(endpoint + "/clean?lang=korean&sfx=0").openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    instanceFollowRedirects = false
                    connectTimeout = 20000
                    readTimeout = 900000
                    doOutput = true
                    setRequestProperty("Content-Type", "image/png")
                    setFixedLengthStreamingMode(bytes.size)
                }
                connection.outputStream.use { it.write(bytes) }
                val status = connection.responseCode
                if (status !in 200..299) {
                    val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    error("خدمة البوت لم تنجح (HTTP $status): $detail")
                }
                val png = connection.inputStream.use { it.readBytes() }
                require(png.size >= 8 && png.take(8).map { it.toInt() and 255 } == listOf(137,80,78,71,13,10,26,10)) {
                    "خدمة البوت لم ترجع PNG صالحًا"
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
                require(bounds.outWidth > 0 && bounds.outHeight > 0) { "نتيجة البوت غير قابلة للقراءة" }
                val original = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: error("تعذر قراءة الصورة الأصلية")
                val resultBitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
                    ?: error("تعذر قراءة صورة البوت")
                val changed: Int
                try {
                    require(original.width == resultBitmap.width && original.height == resultBitmap.height) {
                        "رفض النتيجة: أبعاد الصورة تغيرت"
                    }
                    var count = 0
                    val a = IntArray(original.width)
                    val b = IntArray(original.width)
                    for (y in 0 until original.height) {
                        original.getPixels(a, 0, original.width, 0, y, original.width, 1)
                        resultBitmap.getPixels(b, 0, original.width, 0, y, original.width, 1)
                        for (x in a.indices) if (a[x] != b[x]) count++
                    }
                    require(count > 0) { "فشل التنظيف: البوت أعاد صورة مطابقة للأصل" }
                    changed = count
                } finally {
                    original.recycle()
                    resultBitmap.recycle()
                }
                deliver(callbackId, JSONObject().apply {
                    put("ok", true)
                    put("dataUrl", "data:image/png;base64," + Base64.encodeToString(png, Base64.NO_WRAP))
                    put("engine", "original-discord-bot")
                    put("width", bounds.outWidth)
                    put("height", bounds.outHeight)
                    put("changedPixels", changed)
                })
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            } finally {
                connection?.disconnect()
            }
        }
    }

    /** Full automatic OCR -> bubble-aware mask -> LaMa cleaning for one page. */
    @JavascriptInterface
    fun cleanAuto(dataUrl: String, callbackId: String) {
        val botEndpoint = configuredBotEndpoint()
        if (botEndpoint.isNotEmpty()) {
            cleanWithBot(dataUrl, callbackId, botEndpoint)
            return
        }
        worker.execute {
            var source: Bitmap? = null
            var cleaned: Bitmap? = null
            var mask: Bitmap? = null
            val recognizers = mutableListOf<com.google.mlkit.vision.text.TextRecognizer>()
            try {
                val page = decode(dataUrl)
                source = page
                require(page.width.toLong() * page.height <= 20_000_000L) {
                    "هذه الصفحة أكبر من حد التنظيف الآمن (20 ميغابكسل)"
                }
                val boxes = ArrayList<TextCleaningPipeline.TextBox>()
                recognizers.add(TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS))
                recognizers.add(TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()))
                recognizers.add(TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()))
                val sliceHeight = 1400
                val overlap = 160
                val starts = LinkedHashSet<Int>()
                if (page.height <= sliceHeight) {
                    starts.add(0)
                } else {
                    var top = 0
                    while (top + sliceHeight < page.height) {
                        starts.add(top)
                        top += sliceHeight - overlap
                    }
                    starts.add((page.height - sliceHeight).coerceAtLeast(0))
                }
                for (top in starts) {
                    val height = minOf(sliceHeight, page.height - top)
                    val slice = Bitmap.createBitmap(page, 0, top, page.width, height)
                    try {
                        val input = InputImage.fromBitmap(slice, 0)
                        for (recognizer in recognizers) {
                            val result = Tasks.await(recognizer.process(input))
                            for (line in result.textBlocks.flatMap { it.lines }) {
                                if (line.text.isBlank()) continue
                                val r = line.boundingBox ?: continue
                                val clipped = Rect(
                                    r.left.coerceAtLeast(0),
                                    (r.top + top).coerceAtLeast(0),
                                    r.right.coerceAtMost(page.width),
                                    (r.bottom + top).coerceAtMost(page.height)
                                )
                                if (clipped.width() >= 4 && clipped.height() >= 4 &&
                                    boxes.none { old ->
                                        val previous = old.rect
                                        val left = maxOf(previous.left, clipped.left)
                                        val upper = maxOf(previous.top, clipped.top)
                                        val right = minOf(previous.right, clipped.right)
                                        val bottom = minOf(previous.bottom, clipped.bottom)
                                        val intersection = maxOf(0, right - left) * maxOf(0, bottom - upper)
                                        intersection.toFloat() / maxOf(1, minOf(
                                            previous.width() * previous.height(), clipped.width() * clipped.height()
                                        )) > 0.72f
                                    }
                                ) boxes.add(TextCleaningPipeline.TextBox(clipped, line.text))
                            }
                        }
                    } finally {
                        slice.recycle()
                    }
                }
                require(boxes.isNotEmpty()) {
                    "لم يتمكن OCR من اكتشاف نص في هذه الصفحة. جرّبي صورة أوضح."
                }
                val built = TextCleaningPipeline.buildMaskWithText(page, boxes)
                val pageMask = built.first
                mask = pageMask
                val report = built.second
                require(report.maskedPixels > 0) {
                    "لم يتم العثور على حروف قابلة للفصل بأمان. تم الحفاظ على الصفحة دون تغيير."
                }
                val resultBitmap = runBlocking {
                    LamaInpaintingEngine.inpaint(context, page, emptyList(), emptyList(), 0.018f, pageMask)
                }
                cleaned = resultBitmap
                val before = IntArray(page.width * page.height)
                val after = IntArray(resultBitmap.width * resultBitmap.height)
                page.getPixels(before, 0, page.width, 0, 0, page.width, page.height)
                resultBitmap.getPixels(after, 0, resultBitmap.width, 0, 0, resultBitmap.width, resultBitmap.height)
                val changedPixels = before.indices.count { before[it] != after[it] }
                require(changedPixels > 0) {
                    "تم اكتشاف النص لكن نتيجة التبييض لم تغيّر أي بكسل. لم تُحفظ الصفحة كمنظفة."
                }
                val output = ByteArrayOutputStream()
                check(resultBitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "تعذر حفظ نتيجة التنظيف" }
                val encoded = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                deliver(callbackId, JSONObject().apply {
                    put("ok", true)
                    put("dataUrl", "data:image/png;base64,$encoded")
                    put("detectedTextLines", boxes.size)
                    put("bubbleBlocks", report.acceptedBubbles)
                    put("preservedOutsideBlocks", report.preservedOutside)
                    put("uncertainBlocks", report.uncertain)
                    put("maskedPixels", report.maskedPixels)
                    put("changedPixels", changedPixels)
                })
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            } finally {
                recognizers.forEach { runCatching { it.close() } }
                mask?.recycle()
                cleaned?.recycle()
                source?.recycle()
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
        extractionResult?.let { it(payload); return }
        val safeId = JSONObject.quote(callbackId)
        webView.post {
            webView.evaluateJavascript(
                "window.__oopsResult && window.__oopsResult($safeId, $payload)",
                null
            )
        }
    }
}
