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
    private val readerWebView: WebView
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

    /**
     * MangaHub keeps the complete page manifest in its chapter GraphQL response.
     * The rendered DOM may expose only the first lazy-loaded images, so prefer the
     * site's own public chapter manifest when it is available. This uses the
     * current WebView session cookies and does not bypass sign-in/paywall checks.
     */
    private fun fetchMangaHubImageManifest(address: String): List<String> {
        val uri = runCatching { java.net.URI(address) }.getOrNull() ?: return emptyList()
        if (!uri.host.orEmpty().lowercase().endsWith("mangahub.io")) return emptyList()
        val parts = uri.path.trim('/').split('/')
        if (parts.size < 3 || parts[0] != "chapter") return emptyList()

        val launch = """(function(){
            if (window.__oopsMhubManifestState === 'pending' || window.__oopsMhubManifestState === 'done') return true;
            window.__oopsMhubManifestState = 'pending';
            const slug = window.CURRENT_MANGA_SLUG || location.pathname.split('/')[2];
            const rawNumber = location.pathname.split('/')[3] || '';
            const number = rawNumber.replace(/^chapter-/, '');
            if (!slug || !/^\\d+(?:\\.\\d+)?$/.test(number)) {
                window.__oopsMhubManifestState = 'error';
                return true;
            }
            const cookie = document.cookie.match(/(?:^|;\\s*)mhub_access=([^;]+)/);
            const access = cookie ? decodeURIComponent(cookie[1]) : '';
            const query = '{chapter(x:m01,slug:"' + slug.replace(/["\\\\]/g,'') + '",number:' + number + '){pages}}';
            fetch('https://api.mghcdn.com/graphql', {
                method:'POST',
                credentials:'include',
                headers:{'Content-Type':'application/json','x-mhub-access':access},
                body:JSON.stringify({query})
            }).then(r=>{if(!r.ok) throw new Error('HTTP '+r.status); return r.json();})
              .then(data=>{
                const raw = data && data.data && data.data.chapter && data.data.chapter.pages;
                const manifest = typeof raw === 'string' ? JSON.parse(raw) : (typeof raw === 'object' ? raw : null);
                if (!manifest || !Array.isArray(manifest.i) || !manifest.p) throw new Error('No page manifest');
                window.__oopsMhubManifest = manifest.i.map(name=>'https://imgx.mghcdn.com/'+manifest.p+name);
                window.__oopsMhubManifestState = 'done';
              }).catch(()=>{window.__oopsMhubManifestState='error';});
            return true;
        })()"""
        runCatching { evaluateReader(launch) }.getOrNull() ?: return emptyList()
        repeat(24) {
            val raw = runCatching {
                evaluateReader("""(function(){return JSON.stringify({state:window.__oopsMhubManifestState||'',urls:window.__oopsMhubManifest||[]})})()""")
            }.getOrNull()
            if (!raw.isNullOrBlank()) {
                val state = runCatching { JSONObject(raw) }.getOrNull()
                if (state?.optString("state") == "done") {
                    val array = state.optJSONArray("urls") ?: JSONArray()
                    return (0 until array.length()).mapNotNull { index ->
                        array.optString(index).takeIf { it.startsWith("https://imgx.mghcdn.com/") }
                    }.distinct()
                }
                if (state?.optString("state") == "error") return emptyList()
            }
            Thread.sleep(250)
        }
        return emptyList()
    }

    private fun snapshotReaderPage(address: String): ReaderSnapshot {
        val loaded = CountDownLatch(1)
        readerLoadLatch = loaded
        readerWebView.post {
            readerWebView.stopLoading()
            readerWebView.loadUrl(address)
        }
        check(loaded.await(45, TimeUnit.SECONDS)) { "Reader page did not finish loading in time" }

        val imageUrls = LinkedHashSet<String>()
        // Fetch the authoritative page list first for MangaHub; DOM lazy-loading
        // can otherwise expose only the first handful of chapter images.
        imageUrls.addAll(fetchMangaHubImageManifest(address))
        val anchors = LinkedHashMap<String, String>()
        var bodyText = ""
        var stableAtBottom = 0
        var lastHeight = -1

        for (iteration in 0 until 120) {
            val raw = evaluateReader(
                """(function(){
                    const root=document.scrollingElement||document.documentElement;
                    const urls=new Set();
                    const add=u=>{if(!u)return;try{const v=new URL(u,location.href).href;if(/^https?:/i.test(v))urls.add(v)}catch(e){}};
                    const nodes=Array.from(document.querySelectorAll('img,source,[data-src],[data-original],[data-lazy-src],[data-url],[data-image],[data-image-url],[data-page-url]'));
                    nodes.forEach(i=>{
                      ['currentSrc','src'].forEach(k=>{try{add(i[k])}catch(e){}});
                      ['src','data-src','data-original','data-lazy-src','data-url','data-image','data-image-url','data-page-url'].forEach(k=>add(i.getAttribute(k)));
                      ['srcset','data-srcset'].forEach(k=>(i.getAttribute(k)||'').split(',').forEach(v=>add(v.trim().split(/\s+/)[0])));
                    });
                    document.querySelectorAll('*').forEach(e=>{
                      const bg=getComputedStyle(e).backgroundImage||'';
                      const matches=bg.match(/url\(["']?([^"')]+)["']?\)/g)||[];
                      matches.forEach(v=>add(v.slice(4,-1).replace(/^["']|["']$/g,'')));
                    });
                    const images=Array.from(urls).map(url=>({url}));
                    const links=Array.from(document.querySelectorAll('a[href]')).map(a=>({
                      url:a.href||'',text:(a.innerText||a.textContent||'').trim()
                    })).filter(x=>x.url);
                    return JSON.stringify({
                      height:Math.max(root.scrollHeight,document.body?document.body.scrollHeight:0),
                      top:root.scrollTop,viewport:window.innerHeight,
                      pending:Array.from(document.images).filter(i=>!i.complete).length,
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
            if (top + viewport >= height - 8 && height == lastHeight && snapshot.optInt("pending", 0) == 0) stableAtBottom++ else stableAtBottom = 0
            lastHeight = height
            if (stableAtBottom >= 3) break
            evaluateReader(
                """(function(){
                  const root=document.scrollingElement||document.documentElement;
                  root.scrollTop=Math.min(root.scrollHeight,root.scrollTop+Math.max(window.innerHeight*.85,500));
                  document.querySelectorAll('*').forEach(e=>{
                    if(e.clientHeight>80&&e.scrollHeight>e.clientHeight+120){
                      const s=getComputedStyle(e);
                      if(s.overflowY==='auto'||s.overflowY==='scroll') e.scrollTop=Math.min(e.scrollHeight,e.scrollTop+Math.max(e.clientHeight*.8,400));
                    }
                  });
                  window.dispatchEvent(new Event('scroll'));
                  return true;
                })()"""
            )
            Thread.sleep(320)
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

    /** Full automatic OCR -> bubble-aware mask -> LaMa cleaning for one page. */
    @JavascriptInterface
    fun cleanAuto(dataUrl: String, callbackId: String) {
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
        worker.execute {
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

                require(chapters.isNotEmpty()) {
                    "No public chapter links were found. Check that the page lists free chapters without requiring sign-in."
                }

                val output = JSONArray()
                var totalBytes = 0L
                var rejectedImages = 0
                var emptyChapters = 0
                chapters.forEach { chapter ->
                    val rawChapter = runCatching { fetchHtml(chapter.url) }.getOrDefault("")
                    if (rawChapter.isNotBlank() && PublicChapterParser.looksRestricted(rawChapter)) {
                        rejectedImages++
                        return@forEach
                    }
                    val rendered = snapshotReaderPage(chapter.url)
                    if (PublicChapterParser.looksRestricted(rendered.bodyText)) {
                        rejectedImages++
                        return@forEach
                    }

                    val staticPages = if (rawChapter.isNotBlank()) {
                        PublicChapterParser.parsePages(chapter.url, rawChapter).map { it.url }
                    } else emptyList()
                    val candidateUrls = (rendered.imageUrls + staticPages).distinct()
                        .filterNot { url ->
                            val lower = url.lowercase()
                            listOf("logo", "avatar", "icon", "banner", "sprite", "placeholder", "loading", "profile", "cover", "blank", "spacer", "pixel", "tracking")
                                .any(lower::contains)
                        }
                    require(candidateUrls.size <= 250) {
                        "A chapter contains more than 250 image candidates. Split the import into smaller parts."
                    }
                    val pageArray = JSONArray()
                    // Fetch concurrently, but enforce one chapter-wide deadline (not 20 seconds per image).
                    val pool = Executors.newFixedThreadPool(4)
                    val chapterDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(145)
                    try {
                        val futures = candidateUrls.map { imageUrl ->
                            pool.submit(Callable {
                                runCatching {
                                    val image = fetchImage(imageUrl, chapter.url)
                                    if (image.width < 80 || image.height < 80) null else image
                                }.getOrNull()
                            })
                        }
                        futures.forEach { future ->
                            try {
                                val remaining = chapterDeadline - System.nanoTime()
                                if (remaining <= 0L) {
                                    future.cancel(true)
                                    rejectedImages++
                                    return@forEach
                                }
                                val image = future.get(minOf(remaining, TimeUnit.SECONDS.toNanos(20)), TimeUnit.NANOSECONDS)
                                if (image == null) {
                                    rejectedImages++
                                } else {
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
                            } catch (_: Exception) {
                                future.cancel(true)
                                rejectedImages++
                            }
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
