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
    private val webView: WebView,
    private val readerWebView: WebView,
    private val extractionProgress: ((Int, String) -> Unit)? = null,
    private val extractionResult: ((JSONObject) -> Unit)? = null
) {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var readerLoadLatch: CountDownLatch? = null

    fun onReaderPageFinished() {
        readerLoadLatch?.countDown()
    }

    private data class ReaderSnapshot(
        val imageUrls: List<String>,
        val anchors: List<Pair<String, String>>,
        val bodyText: String
    )

    private fun evaluateReader(script: String): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>(null)
        readerWebView.post {
            readerWebView.evaluateJavascript(script) { value ->
                result.set(value)
                latch.countDown()
            }
        }
        check(latch.await(20, TimeUnit.SECONDS)) { "Reader page script timed out" }
        val raw = result.get() ?: error("Reader page returned no data")
        return runCatching { JSONTokener(raw).nextValue() as? String ?: raw }.getOrDefault(raw)
    }

    private fun snapshotReaderPage(address: String): ReaderSnapshot {
        val loaded = CountDownLatch(1)
        readerLoadLatch = loaded
        readerWebView.post {
            readerWebView.stopLoading()
            readerWebView.loadUrl(address)
        }
        val finished = loaded.await(45, TimeUnit.SECONDS)
        if (!finished) {
            // Some readers keep loading resources after the usable DOM appears.
            val ready = runCatching {
                JSONObject(evaluateReader(
                    """(function(){
                        const t=(document.body&&document.body.innerText||'').toLowerCase();
                        const blocked=/checking your browser|verify you are human|just a moment|attention required|enable javascript and cookies/.test(t);
                        const imgs=Array.from(document.querySelectorAll('img,[data-src],[data-original-src],[data-full-src]'));
                        const valid=imgs.some(i=>['currentSrc','src','data-src','data-original-src','data-full-src'].some(k=>{
                            const v=i[k]||i.getAttribute(k)||'';
                            return /^https?:/i.test(v);
                        }));
                        return JSON.stringify({ready:!blocked&&document.readyState!=='loading'&&valid});
                    })()"""
                )).optBoolean("ready")
            }.getOrDefault(false)
            check(ready) { "Reader page did not finish loading in time; no usable reader DOM was found" }
        }

        val imageUrls = LinkedHashSet<String>()
        val anchors = LinkedHashMap<String, String>()
        var bodyText = ""
        var stableAtBottom = 0
        var lastHeight = -1

        // Scan while scrolling, not just after the initial DOM load. Virtualized readers
        // often remove earlier images from the DOM as later pages enter the viewport.
        for (iteration in 0 until 180) {
            val raw = evaluateReader(
                """(function(){
                    const root=document.scrollingElement||document.documentElement;
                    const urls=new Set();
                    const add=u=>{if(!u)return;try{const v=new URL(String(u).trim(),location.href).href;if(/^https?:/i.test(v))urls.add(v)}catch(e){}};
                    const bestSrcset=raw=>{
                      const entries=String(raw||'').split(',').map(s=>s.trim().split(/\s+/)).filter(p=>p[0]);
                      if(!entries.length)return;
                      entries.sort((a,b)=>{
                        const score=p=>{const d=p[1]||'1x',n=parseFloat(d)||1;return d.endsWith('w')?n:n*10000};
                        return score(b)-score(a);
                      });
                      add(entries[0][0]);
                    };
                    const nodes=Array.from(document.querySelectorAll('img,source,[data-src],[data-original],[data-original-src],[data-lazy-src],[data-lazy],[data-url],[data-image-src],[data-page-src],[data-full-src],[data-zoom-image],[data-ll-src],[data-actualsrc],[data-bg],[data-background],[data-background-image],[data-page-url],[data-image-url]'));
                    nodes.forEach(i=>{
                      ['currentSrc','src'].forEach(k=>{try{add(i[k])}catch(e){}});
                      ['src','data-src','data-original','data-original-src','data-lazy-src','data-lazy','data-url','data-echo','data-ks-lazyload','data-cfsrc','data-image-src','data-page-src','data-full','data-full-src','data-zoom-image','data-ll-src','data-actualsrc','data-bg','data-background','data-background-image','data-page','data-image','data-page-url','data-image-url'].forEach(k=>add(i.getAttribute(k)));
                      ['srcset','data-srcset','data-lazy-srcset'].forEach(k=>bestSrcset(i.getAttribute(k)));
                    });
                    document.querySelectorAll('[style]').forEach(e=>{
                      const bg=getComputedStyle(e).backgroundImage||e.style.backgroundImage||'';
                      const matches=bg.match(/url\(["']?([^"')]+)["']?\)/g)||[];
                      matches.forEach(v=>add(v.slice(4,-1).replace(/^["']|["']$/g,'')));
                    });
                    const links=Array.from(document.querySelectorAll('a[href]')).map(a=>({url:a.href||'',text:(a.innerText||a.textContent||'').trim()})).filter(x=>x.url);
                    const images=Array.from(urls).map(url=>({url}));
                    return JSON.stringify({
                      height:Math.max(root.scrollHeight,document.body?document.body.scrollHeight:0),
                      top:root.scrollTop,viewport:window.innerHeight,
                      pending:Array.from(document.images).filter(i=>!i.complete).length,
                      broken:Array.from(document.images).filter(i=>i.complete&&i.naturalWidth===0).length,
                      images:images,links:links,text:document.body?document.body.innerText:''
                    });
                })()"""
            )
            val snapshot = JSONObject(raw)
            bodyText = snapshot.optString("text", bodyText)
            val imageArray = snapshot.optJSONArray("images") ?: JSONArray()
            for (i in 0 until imageArray.length()) {
                val url = imageArray.optJSONObject(i)?.optString("url").orEmpty()
                if (url.startsWith("http://") || url.startsWith("https://")) imageUrls.add(url)
            }
            val linkArray = snapshot.optJSONArray("links") ?: JSONArray()
            for (i in 0 until linkArray.length()) {
                val link = linkArray.optJSONObject(i) ?: continue
                val url = link.optString("url")
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    anchors.putIfAbsent(url, link.optString("text"))
                }
            }

            val height = snapshot.optInt("height", 0)
            val top = snapshot.optInt("top", 0)
            val viewport = snapshot.optInt("viewport", 0).coerceAtLeast(1)
            val atBottom = top + viewport >= height - 8
            if (atBottom && height == lastHeight && snapshot.optInt("pending", 0) == 0) stableAtBottom++ else stableAtBottom = 0
            lastHeight = height
            if (stableAtBottom >= 4) break

            evaluateReader(
                """(function(){
                  const root=document.scrollingElement||document.documentElement;
                  const step=Math.max(window.innerHeight*.72,360);
                  if(root.scrollTop+window.innerHeight<root.scrollHeight-4)root.scrollTop=Math.min(root.scrollHeight,root.scrollTop+step);
                  document.querySelectorAll('*').forEach(e=>{
                    if(e.clientHeight>80&&e.scrollHeight>e.clientHeight+120){
                      const s=getComputedStyle(e);
                      if(s.overflowY==='auto'||s.overflowY==='scroll')e.scrollTop=Math.min(e.scrollHeight,e.scrollTop+Math.max(e.clientHeight*.72,320));
                    }
                  });
                  window.dispatchEvent(new Event('scroll'));
                  return true;
                })()"""
            )
            Thread.sleep(260)
        }
        readerLoadLatch = null
        return ReaderSnapshot(imageUrls.toList(), anchors.map { it.key to it.value }, bodyText)
    }

    private fun anchorsAsHtml(anchors: List<Pair<String, String>>): String {
        fun esc(value: String) = value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
        return buildString {
            append("<html><body>")
            anchors.forEach { (url, label) -> append("<a href=\"").append(esc(url)).append("\">").append(esc(label)).append("</a>") }
            append("</body></html>")
        }
    }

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


    @JavascriptInterface
    fun fetchRange(indexUrl: String, from: Int, to: Int, callbackId: String) {
        if (extractionResult == null) {
            val intent = android.content.Intent(context, ExtractionService::class.java).apply {
                putExtra("url", indexUrl); putExtra("from", from); putExtra("to", to); putExtra("id", callbackId)
            }
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
            return
        }
        worker.execute {
            fun progress(value: Int, message: String) { extractionProgress?.invoke(value.coerceIn(0, 99), message) }
            progress(1, "Reading chapter list")
            try {
                require(from >= 0 && to >= from && to - from <= 80) { "Invalid chapter range (maximum 81 chapters)" }
                val indexHtml = runCatching { fetchHtml(indexUrl) }.getOrDefault("")
                if (indexHtml.isNotBlank() && PublicChapterParser.looksRestricted(indexHtml)) error("This page appears to be restricted or paid")

                // Use a real WebView render as well as the raw HTML. Many readers create
                // their chapter list and page images only after their JavaScript runs.
                val renderedIndex = snapshotReaderPage(indexUrl)
                if (PublicChapterParser.looksRestricted(renderedIndex.bodyText)) {
                    error("This page appears to be restricted or paid")
                }
                val staticChapters = PublicChapterParser.parseIndex(indexUrl, indexHtml)
                val renderedChapters = PublicChapterParser.parseIndex(indexUrl, anchorsAsHtml(renderedIndex.anchors))
                val chapters = (staticChapters + renderedChapters)
                    .distinctBy { it.url }
                    .filter { it.number != null && it.number >= from && it.number <= to }
                    .sortedWith(compareBy<PublicChapterParser.Chapter> { it.number ?: Double.MAX_VALUE }.thenBy { it.title })

                // A reader URL can itself be the chapter; it need not link to itself.
                val directMatch = Regex("(?i)(?:chapter|chap|episode|ep)[-_/ .]*([0-9]+(?:\\.[0-9]+)?)")
                    .find(runCatching { java.net.URI(indexUrl).path }.getOrNull().orEmpty())
                val directNumber = directMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                val selectedChapters = if (chapters.isEmpty() && directNumber != null && directNumber >= from && directNumber <= to) {
                    listOf(PublicChapterParser.Chapter("Chapter ${directMatch.groupValues[1]}", indexUrl, directNumber))
                } else chapters
                require(selectedChapters.isNotEmpty()) {
                    "No public chapter links were found in the requested range. For a direct chapter URL, choose its chapter number."
                }

                progress(5, "Found ${selectedChapters.size} chapters")
                val output = JSONArray()
                var totalBytes = 0L
                var rejectedImages = 0
                var emptyChapters = 0
                selectedChapters.forEachIndexed { chapterIndex, chapter ->
                    fun chapterProgress(fraction: Double, message: String) {
                        progress(5 + ((chapterIndex + fraction) / selectedChapters.size * 90).toInt(), message)
                    }
                    chapterProgress(0.0, "Reading ${chapter.title}")
                    val rawChapter = runCatching { fetchHtml(chapter.url) }.getOrDefault("")
                    if (rawChapter.isNotBlank() && PublicChapterParser.looksRestricted(rawChapter)) {
                        rejectedImages++
                        return@forEachIndexed
                    }
                    val rendered = snapshotReaderPage(chapter.url)
                    if (PublicChapterParser.looksRestricted(rendered.bodyText)) {
                        rejectedImages++
                        return@forEachIndexed
                    }

                    val staticPages = if (rawChapter.isNotBlank()) {
                        PublicChapterParser.parsePages(chapter.url, rawChapter).map { it.url }
                    } else emptyList()
                    val staticCandidates = staticPages.distinct().filterNot(::isDecorativeCandidate)
                    val renderedCandidates = rendered.imageUrls.distinct().filterNot(::isDecorativeCandidate)
                    // Keep a coherent source order. Appending missing static URLs after the
                    // rendered list can put earlier pages at the end of the chapter.
                    val candidateUrls = if (staticCandidates.size >= renderedCandidates.size) staticCandidates else renderedCandidates
                    require(candidateUrls.size <= 250) {
                        "A chapter contains more than 250 image candidates. Split the import into smaller parts."
                    }
                    check(candidateUrls.isNotEmpty()) { "No image candidates found for ${chapter.title}; the reader may require access or use an unsupported layout." }
                    val pageArray = JSONArray()
                    // Consume completed downloads immediately, then restore DOM order.
                    // A slow first URL must not block the other page images.
                    data class IndexedImage(val index: Int, val image: FetchedImage?)
                    val pool = Executors.newFixedThreadPool(4)
                    val completion = java.util.concurrent.ExecutorCompletionService<IndexedImage>(pool)
                    val chapterDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(145)
                    val downloaded = arrayOfNulls<FetchedImage>(candidateUrls.size)
                    var finished = 0
                    try {
                        candidateUrls.forEachIndexed { index, imageUrl ->
                            completion.submit(Callable {
                                IndexedImage(index, runCatching {
                                    val image = fetchImage(imageUrl, chapter.url)
                                    if (image.width < 80 || image.height < 80) null else image
                                }.getOrNull())
                            })
                        }
                        while (finished < candidateUrls.size) {
                            val remaining = chapterDeadline - System.nanoTime()
                            if (remaining <= 0L) break
                            val future = completion.poll(remaining, TimeUnit.NANOSECONDS) ?: break
                            finished++
                            chapterProgress(finished.toDouble() / candidateUrls.size, "Downloading ${chapter.title}: $finished/${candidateUrls.size}")
                            val result = runCatching { future.get() }.getOrNull()
                            if (result?.image == null) rejectedImages++
                            else downloaded[result.index] = result.image
                        }
                        val failedPages = candidateUrls.indices.filter { downloaded[it] == null }
                        rejectedImages += failedPages.size
                        // Never silently import a truncated chapter as if it were complete.
                        // The caller receives an actionable error and can retry the chapter.
                        check(failedPages.isEmpty()) {
                            "Incomplete chapter ${chapter.title}: ${failedPages.size} of ${candidateUrls.size} pages failed (pages ${failedPages.joinToString(",") { (it + 1).toString() }}). Retry import."
                        }
                        downloaded.filterNotNull().forEach { image ->
                            totalBytes += image.bytes.size
                            require(totalBytes <= 80L * 1024 * 1024) {
                                "Import reached the 80 MB safety limit. Import fewer chapters at a time."
                            }
                            pageArray.put(JSONObject().apply {
                                put("name", "Page ${pageArray.length() + 1}")
                                put("width", image.width)
                                put("height", image.height)
                                put("dataUrl", "data:${image.mime};base64," + Base64.encodeToString(image.bytes, Base64.NO_WRAP))
                            })
                        }
                    } finally {
                        pool.shutdownNow()
                    }
                    if (pageArray.length() > 0) {
                        output.put(JSONObject().apply {
                            put("name", chapter.title)
                            put("pages", pageArray)
                            put("pageCount", pageArray.length())
                        })
                    } else emptyChapters++
                }
                require(output.length() > 0) {
                    "No readable chapter pages were found. The site may require access that this app does not provide."
                }
                progress(96, "Preparing extracted pages")
                deliver(callbackId, JSONObject().apply {
                    put("ok", true)
                    put("chapters", output)
                    put("rejectedImages", rejectedImages)
                    put("emptyChapters", emptyChapters)
                    put("totalBytes", totalBytes)
                })
            } catch (e: Exception) {
                deliver(callbackId, error(e))
            }
        }
    }

    private fun isDecorativeCandidate(address: String): Boolean {
        val fileName = runCatching { java.net.URI(address).path.orEmpty().substringAfterLast('/') }
            .getOrDefault("").lowercase()
        return Regex("^(logo|avatar|icon|banner|sprite|placeholder|loading|profile|blank|spacer|pixel|tracking)([-_.].*)?$")
            .matches(fileName)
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
            connectTimeout = 10000
            readTimeout = 15000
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
    fun extractionStatus(): String = ExtractionService.status()

    @JavascriptInterface
    fun extractionChunk(id: String, offset: Int): String = ExtractionService.chunk(context, id, offset)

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
