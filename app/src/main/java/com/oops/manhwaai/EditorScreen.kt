package com.oops.manhwaai

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.ContentScale
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun EditorScreen(uri: Uri, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var original by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var extracted by remember { mutableStateOf("") }
    var arabic by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("اختاري أداة للبدء") }
    var busy by remember { mutableStateOf(false) }
    var detected by remember { mutableStateOf<List<Rect>>(emptyList()) }
    var textSize by remember { mutableFloatStateOf(25f) }
    var bubble by remember { mutableStateOf("بيضاء") }
    var bubbleWidth by remember { mutableFloatStateOf(0.72f) }
    var brushSize by remember { mutableFloatStateOf(0.018f) }
    var textX by remember { mutableFloatStateOf(0.5f) }
    var textY by remember { mutableFloatStateOf(0.72f) }
    var tool by remember { mutableStateOf("move") }
    var maskStrokes by remember { mutableStateOf<List<List<Offset>>>(emptyList()) }

    LaunchedEffect(uri) {
        try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)?.let { loaded ->
                    original = loaded.copy(Bitmap.Config.ARGB_8888, true)
                    bitmap = loaded.copy(Bitmap.Config.ARGB_8888, true)
                }
            }
        } catch (e: Exception) { status = "تعذر فتح الصورة: ${e.localizedMessage}" }
    }

    fun runOcr() {
        val src = bitmap ?: return
        busy = true
        status = "جاري اكتشاف النصوص…"
        val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        client.process(InputImage.fromBitmap(src, 0))
            .addOnSuccessListener { result ->
                extracted = result.text
                detected = result.textBlocks.flatMap { block -> block.lines.mapNotNull { it.boundingBox } }
                status = "اكتُشفت ${detected.size} منطقة نصية. Auto Clean سيستخدمها كقناع للمحو."
                busy = false
                client.close()
            }
            .addOnFailureListener { e -> status = "فشل OCR: ${e.localizedMessage}"; busy = false; client.close() }
    }

    suspend fun inpaint(rectangles: List<Rect>, strokes: List<List<Offset>>) {
        val src = bitmap ?: return
        bitmap = LamaInpaintingEngine.inpaint(context, src, rectangles, strokes, brushSize)
    }

    fun autoClean() {
        if (detected.isEmpty()) { status = "اضغطي اكتشاف النص OCR أولًا."; return }
        busy = true
        status = "LaMa: تجهيز النموذج أو تنزيله أول مرة، ثم ترميم مناطق النص…"
        scope.launch {
            try {
                inpaint(detected, emptyList())
                status = "اكتمل Auto Clean باستخدام نموذج LaMa على الجهاز. راجعي النتيجة قبل اعتمادها."
            } catch (e: Exception) { status = "تعذر التنظيف: ${e.localizedMessage}" }
            busy = false
        }
    }

    fun manualInpaint() {
        if (maskStrokes.isEmpty()) { status = "اختاري أداة Inpainting اليدوي وارسمي فوق النص الذي تريدين إزالته."; return }
        busy = true
        status = "LaMa يرمّم المنطقة المحددة… قد يستغرق تجهيز النموذج أول مرة بعض الوقت."
        scope.launch {
            try {
                inpaint(emptyList(), maskStrokes)
                maskStrokes = emptyList()
                tool = "move"
                status = "اكتمل ترميم المنطقة المحددة باستخدام LaMa."
            } catch (e: Exception) { status = "تعذر الترميم: ${e.localizedMessage}" }
            busy = false
        }
    }

    fun translateText() {
        if (extracted.isBlank()) { status = "استخرجي النص أولًا."; return }
        busy = true; status = "جاري تجهيز نموذج الترجمة…"
        val options = TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(TranslateLanguage.ARABIC).build()
        val client = Translation.getClient(options)
        client.downloadModelIfNeeded().addOnSuccessListener {
            client.translate(extracted).addOnSuccessListener { translated ->
                arabic = translated; status = "اكتملت الترجمة إلى العربية."; busy = false; client.close()
            }.addOnFailureListener { e -> status = "تعذرت الترجمة: ${e.localizedMessage}"; busy = false; client.close() }
        }.addOnFailureListener { e -> status = "تعذر تنزيل نموذج الترجمة (يلزم الإنترنت أول مرة): ${e.localizedMessage}"; busy = false; client.close() }
    }

    fun addArabicText() {
        val src = bitmap ?: return
        if (arabic.isBlank()) { status = "اكتبي الترجمة أو نفذي الترجمة أولًا."; return }
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = android.graphics.Canvas(out)
        val cx = textX * out.width
        val cy = textY * out.height
        val boxW = out.width * bubbleWidth
        val lines = arabic.split('\n').take(7)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            textSize = textSize * (out.width / 360f).coerceAtLeast(1f)
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
            textDirection = android.graphics.Paint.TEXT_DIRECTION_RTL
        }
        val lineH = p.textSize * 1.2f
        val boxH = (lineH * lines.size + p.textSize * 1.2f).coerceAtLeast(p.textSize * 2.5f)
        if (bubble != "شفافة") {
            val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
            if (bubble == "بيضاء") canvas.drawOval(cx-boxW/2, cy-boxH/2, cx+boxW/2, cy+boxH/2, bg)
            else canvas.drawRoundRect(cx-boxW/2, cy-boxH/2, cx+boxW/2, cy+boxH/2, 18f, 18f, bg)
        }
        lines.forEachIndexed { i, line -> canvas.drawText(line, cx, cy + (i-(lines.size-1)/2f)*lineH + p.textSize/3f, p) }
        bitmap = out
        status = "تم تثبيت النص في موضعه الحالي. يمكنك تحريكه قبل الإضافة التالية أو حفظ الصفحة."
    }

    fun savePng() {
        val src = bitmap ?: return
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "oops_edited_${System.currentTimeMillis()}.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/oops Manhwa AI")
            }
            val dest = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("تعذر إنشاء الملف")
            context.contentResolver.openOutputStream(dest)?.use { src.compress(Bitmap.CompressFormat.PNG, 100, it) }
            status = "تم حفظ PNG في Pictures/oops Manhwa AI"
        } catch (e: Exception) { status = "فشل الحفظ: ${e.localizedMessage}" }
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF17151D)).verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("PAGE EDITOR", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Black, modifier = Modifier.weight(1f))
            TextButton(onClick = onBack) { Text("رجوع") }
        }
        Text("اسحبي النص لتحديد مكان الفقاعة، أو اختاري Inpainting وارسمي فوق الكتابة.", color = Color(0xFFAAA4B5), fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        val current = bitmap
        if (current != null) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val imageHeight = maxWidth * current.height.toFloat() / current.width.toFloat()
                Box(
                    Modifier.fillMaxWidth().height(imageHeight)
                        .pointerInput(tool, current.width, current.height) {
                            detectDragGestures(
                                onDragStart = { point ->
                                    val normalized = Offset((point.x / size.width).coerceIn(0f, 1f), (point.y / size.height).coerceIn(0f, 1f))
                                    if (tool == "mask") maskStrokes = maskStrokes + listOf(listOf(normalized))
                                    else { textX = normalized.x; textY = normalized.y }
                                },
                                onDrag = { change, _ ->
                                    val normalized = Offset((change.position.x / size.width).coerceIn(0f, 1f), (change.position.y / size.height).coerceIn(0f, 1f))
                                    if (tool == "mask") {
                                        val updated = maskStrokes.toMutableList()
                                        if (updated.isNotEmpty()) updated[updated.lastIndex] = updated.last() + normalized
                                        maskStrokes = updated
                                    } else { textX = normalized.x; textY = normalized.y }
                                    change.consume()
                                }
                            )
                        }
                ) {
                    Image(current.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    if (tool == "move" && arabic.isNotBlank()) {
                        val bubbleShape = if (bubble == "صندوق") RoundedCornerShape(8.dp) else RoundedCornerShape(50)
                        Box(Modifier.align(Alignment.TopStart).offset(x = maxWidth * textX - maxWidth * bubbleWidth / 2, y = imageHeight * textY - 32.dp)
                            .width(maxWidth * bubbleWidth).background(if (bubble == "شفافة") Color.Transparent else Color.White, bubbleShape).border(1.dp, Color(0xFF9B78D4), bubbleShape).padding(8.dp), contentAlignment = Alignment.Center) {
                            Text(arabic, color = Color.Black, fontSize = (textSize * 0.65f).sp, fontWeight = FontWeight.Bold, maxLines = 5)
                        }
                    }
                    if (maskStrokes.isNotEmpty()) ComposeCanvas(Modifier.fillMaxSize()) {
                        val strokePx = (brushSize * size.width * 2f).coerceAtLeast(8f)
                        maskStrokes.forEach { stroke ->
                            stroke.zipWithNext().forEach { (a, b) -> drawLine(Color.Red.copy(alpha = 0.55f), Offset(a.x * size.width, a.y * size.height), Offset(b.x * size.width, b.y * size.height), strokePx) }
                            stroke.forEach { drawCircle(Color.Red.copy(alpha = 0.55f), strokePx / 2, Offset(it.x * size.width, it.y * size.height)) }
                        }
                    }
                }
            }
        } else Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = { runOcr() }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("اكتشاف النص OCR") }
            OutlinedButton(onClick = { autoClean() }, enabled = !busy && detected.isNotEmpty(), modifier = Modifier.weight(1f)) { Text("Auto Clean") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = { tool = "mask"; status = "ارسمي فوق النص أو الرسم غير المرغوب فيه، ثم اضغطي ترميم المنطقة." }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("فرشاة Inpainting") }
            OutlinedButton(onClick = { manualInpaint() }, enabled = !busy && maskStrokes.isNotEmpty(), modifier = Modifier.weight(1f)) { Text("ترميم المنطقة") }
        }
        if (tool == "mask") {
            Text("حجم الفرشاة", color = Color.White)
            Slider(value = brushSize, onValueChange = { brushSize = it }, valueRange = 0.006f..0.05f)
            TextButton(onClick = { maskStrokes = emptyList() }) { Text("مسح التحديد") }
        }
        if (extracted.isNotBlank()) {
            Text("النص المكتشف", color = Color.White, fontWeight = FontWeight.Bold)
            Text(extracted, color = Color(0xFFBEB7C9), fontSize = 12.sp)
            Button(onClick = { translateText() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("ترجمة إلى العربية") }
        }
        Text("تحرير الفقاعة والنص", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
        OutlinedTextField(value = arabic, onValueChange = { arabic = it }, modifier = Modifier.fillMaxWidth(), minLines = 2, label = { Text("النص العربي") })
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("الشكل", color = Color.White)
            listOf("بيضاء", "شفافة", "صندوق").forEach { label -> FilterChip(selected = bubble == label, onClick = { bubble = label }, label = { Text(label) }) }
        }
        Text("عرض الفقاعة: ${(bubbleWidth * 100).toInt()}%", color = Color.White)
        Slider(value = bubbleWidth, onValueChange = { bubbleWidth = it }, valueRange = 0.25f..0.95f)
        Text("حجم الخط: ${textSize.toInt()}", color = Color.White)
        Slider(value = textSize, onValueChange = { textSize = it }, valueRange = 18f..48f)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = { tool = "move"; status = "اسحبي النص على الصورة لتغيير موضعه، ثم اضغطي إضافة النص." }, modifier = Modifier.weight(1f)) { Text("تحريك النص") }
            Button(onClick = { addArabicText() }, modifier = Modifier.weight(1f)) { Text("تثبيت النص") }
        }
        Button(onClick = { savePng() }, modifier = Modifier.fillMaxWidth()) { Text("حفظ الصورة PNG") }
        Button(onClick = { bitmap = original?.copy(Bitmap.Config.ARGB_8888, true); maskStrokes = emptyList(); status = "تمت استعادة الصورة الأصلية." }, modifier = Modifier.fillMaxWidth()) { Text("إعادة الأصل") }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(status, color = Color(0xFFB99AFF), fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        Text("Auto Clean يستخدم OCR لتحديد النص ثم نموذج LaMa ONNX محليًا لترميمه. يتم تنزيل النموذج (نحو 106 ميغابايت) عند أول استخدام، ويحتاج اتصال إنترنت ومساحة تخزين. تُعالج الصور على أجزاء 512×512 للحفاظ على دقة الصفحة؛ راجعي النتائج لأن الترميم قد لا يكون مثالياً في كل الخلفيات.", color = Color(0xFFAAA4B5), fontSize = 10.sp, lineHeight = 14.sp, modifier = Modifier.padding(top = 10.dp))
    }
}
