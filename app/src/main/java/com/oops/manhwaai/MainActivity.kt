package com.oops.manhwaai

import android.net.Uri
import android.os.Bundle
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Ink = Color(0xFF17151D)
private val Panel = Color(0xFF24212C)
private val Accent = Color(0xFFB99AFF)
private val Muted = Color(0xFFAAA4B5)
private val Paper = Color(0xFFF4F0FA)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { OopsApp() }
    }
}

data class Chapter(val name: String, val pages: MutableList<String> = mutableListOf(), var cleanedPages: MutableList<String>? = mutableListOf())
data class Folder(val name: String, val chapters: MutableList<Chapter> = mutableListOf())

@Composable
private fun OopsApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("oops_data", 0) }
    val gson = remember { Gson() }
    val type = remember { object : TypeToken<MutableList<Folder>>() {}.type }
    val folders = remember {
        val raw = prefs.getString("folders", null)
        val loaded = try { if (raw.isNullOrBlank()) mutableListOf() else gson.fromJson<MutableList<Folder>>(raw, type) } catch (_: Exception) { mutableListOf() }
        mutableStateListOf<Folder>().apply { addAll(loaded ?: mutableListOf()) }
    }
    fun persist() { prefs.edit().putString("folders", gson.toJson(folders)).apply() }

    var selectedFolder by remember { mutableStateOf<Int?>(null) }
    var selectedChapter by remember { mutableStateOf<Int?>(null) }
    var showFolderDialog by remember { mutableStateOf(false) }
    var showChapterDialog by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("المساعد جاهز. اختاري فصلًا للبدء.") }
    var extractedText by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var editorUri by remember { mutableStateOf<Uri?>(null) }
    var batchJob by remember { mutableStateOf<Job?>(null) }
    var batchProgress by remember { mutableIntStateOf(0) }
    var batchTotal by remember { mutableIntStateOf(0) }
    var showCleaned by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val fi = selectedFolder; val ci = selectedChapter
        if (fi != null && ci != null && uris.isNotEmpty()) {
            uris.forEach { uri ->
                try { context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                folders[fi].chapters[ci].pages.add(uri.toString())
            }
            persist()
            status = "تمت إضافة ${uris.size} صورة إلى الفصل."
        }
    }

    suspend fun saveCleanedPage(bitmap: Bitmap): Uri = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "oops_lama_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/oops Manhwa AI/Cleaned")
        }
        val outputUri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("تعذر إنشاء ملف الصفحة المنظّفة")
        context.contentResolver.openOutputStream(outputUri)?.use { stream ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) error("فشل حفظ PNG")
        } ?: error("تعذر فتح ملف الحفظ")
        outputUri
    }

    fun cleanWholeChapter(chapter: Chapter) {
        if (chapter.pages.isEmpty() || working) return
        batchProgress = 0
        batchTotal = chapter.pages.size
        showCleaned = true
        working = true
        status = "سيتم تنزيل نموذج LaMa أول مرة ثم تنظيف صفحات الفصل بالتتابع…"
        batchJob = scope.launch {
            try {
                chapter.pages.forEachIndexed { index, pageString ->
                    val alreadySaved = chapter.cleanedPages.orEmpty().getOrNull(index).orEmpty()
                    if (alreadySaved.isNotBlank()) {
                        val existing = runCatching {
                            val stream = context.contentResolver.openInputStream(Uri.parse(alreadySaved))
                            if (stream == null) false else { stream.close(); true }
                        }.getOrDefault(false)
                        if (existing) {
                            batchProgress = index + 1
                            return@forEachIndexed
                        }
                    }
                    status = "LaMa يعالج الصفحة ${index + 1} من ${chapter.pages.size}…"
                    val pageUri = Uri.parse(pageString)
                    val boxes = recognizeTextBoxes(context, pageUri)
                    val sourceBitmap = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(pageUri)?.use { BitmapFactory.decodeStream(it) }
                    } ?: error("تعذر قراءة الصفحة ${index + 1}")
                    val cleanedBitmap = try {
                        if (boxes.isEmpty()) sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
                        else LamaInpaintingEngine.inpaint(context, sourceBitmap, boxes, emptyList(), 0.018f)
                    } finally {
                        sourceBitmap.recycle()
                    }
                    try {
                        val savedUri = saveCleanedPage(cleanedBitmap)
                        val results = chapter.cleanedPages ?: mutableListOf<String>().also { chapter.cleanedPages = it }
                        while (results.size <= index) results.add("")
                        results[index] = savedUri.toString()
                        persist()
                    } finally {
                        cleanedBitmap.recycle()
                    }
                    batchProgress = index + 1
                }
                status = "اكتمل تبييض الفصل: ${batchProgress} صفحة. الصور الأصلية محفوظة كما هي."
            } catch (cancelled: CancellationException) {
                status = "تم إيقاف تبييض الفصل. الصفحات التي اكتملت محفوظة ويمكنك المتابعة لاحقًا."
                throw cancelled
            } catch (error: Exception) {
                status = "توقف التبييض عند الصفحة ${batchProgress + 1}: ${error.localizedMessage ?: "خطأ غير معروف"}. الصفحات المكتملة محفوظة."
            } finally {
                working = false
                batchJob = null
            }
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Ink, surface = Panel)) {
        Surface(Modifier.fillMaxSize(), color = Ink) {
            if (editorUri != null) {
                EditorScreen(uri = editorUri!!, onBack = { editorUri = null })
            } else Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("oops!", color = Paper, fontSize = 30.sp, fontWeight = FontWeight.Black)
                        Text("MANHWA AI WORKSPACE", color = Muted, fontSize = 10.sp, letterSpacing = 2.sp)
                    }
                    Text("✦", color = Accent, fontSize = 27.sp)
                }
                Spacer(Modifier.height(18.dp))
                if (selectedFolder == null) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("مجلداتي", color = Paper, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Button(onClick = { newName = ""; showFolderDialog = true }) { Text("＋ مجلد") }
                    }
                    Spacer(Modifier.height(12.dp))
                    if (folders.isEmpty()) {
                        EmptyState("ما عندك مجلدات حتى الآن", "أنشئي مجلدًا ثم أضيفي فصول المانهوا.")
                    } else {
                        LazyVerticalGrid(columns = GridCells.Fixed(2), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(folders.indices.toList()) { index ->
                                val folder = folders[index]
                                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).clickable { selectedFolder = index }.padding(14.dp)) {
                                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(Color(0xFF393244)), contentAlignment = Alignment.Center) {
                                        val cover = folder.chapters.firstOrNull()?.pages?.firstOrNull()
                                        if (cover != null) AsyncImage(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Text("▤", color = Accent, fontSize = 42.sp)
                                    }
                                    Spacer(Modifier.height(9.dp))
                                    Text(folder.name, color = Paper, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${folder.chapters.size} فصول", color = Muted, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                } else {
                    val fi = selectedFolder!!
                    val folder = folders[fi]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("‹", color = Accent, fontSize = 32.sp, modifier = Modifier.clickable { selectedFolder = null; selectedChapter = null }.padding(end = 10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(folder.name, color = Paper, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("الفصول", color = Muted, fontSize = 12.sp)
                        }
                        Button(onClick = { newName = ""; showChapterDialog = true }) { Text("＋ فصل") }
                    }
                    Spacer(Modifier.height(14.dp))
                    if (selectedChapter == null) {
                        if (folder.chapters.isEmpty()) EmptyState("لا توجد فصول بعد", "أضيفي أول فصل للبدء.")
                        else LazyVerticalGrid(columns = GridCells.Fixed(2), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(folder.chapters.indices.toList()) { ci ->
                                val chapter = folder.chapters[ci]
                                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Panel).clickable { selectedChapter = ci }.padding(12.dp)) {
                                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(Color(0xFF393244)), contentAlignment = Alignment.Center) {
                                        val cover = chapter.pages.firstOrNull()
                                        if (cover != null) AsyncImage(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Text("${ci + 1}", color = Accent, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    Text(chapter.name, color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                                    Text("${chapter.pages.size} pages", color = Muted, fontSize = 12.sp)
                                }
                            }
                        }
                    } else {
                        val ci = selectedChapter!!
                        val chapter = folder.chapters[ci]
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(chapter.name, color = Paper, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Button(onClick = { imagePicker.launch(arrayOf("image/*")) }, enabled = !working) { Text("＋ صور") }
                        }
                        Spacer(Modifier.height(8.dp))
                        if (chapter.pages.isNotEmpty()) {
                            Button(onClick = { cleanWholeChapter(chapter) }, enabled = !working, modifier = Modifier.fillMaxWidth()) {
                                Text("✦ تبييض الفصل بالكامل بـ LaMa")
                            }
                            Text("يعالج الصفحات بالتتابع ويحفظ نسخة منفصلة؛ راجعي المؤثرات الصوتية بعد التنظيف لأن OCR قد يلتقطها أيضاً.", color = Muted, fontSize = 10.sp, lineHeight = 14.sp)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(selected = !showCleaned, onClick = { showCleaned = false }, label = { Text("الأصل") })
                                FilterChip(selected = showCleaned, onClick = { showCleaned = true }, label = { Text("النسخ المنظّفة (${chapter.cleanedPages.orEmpty().count { it.isNotBlank() }})") })
                                if (batchJob != null) TextButton(onClick = { batchJob?.cancel() }) { Text("إيقاف") }
                            }
                            if (working && batchTotal > 0) {
                                LinearProgressIndicator(progress = { batchProgress.toFloat() / batchTotal.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth())
                                Text("${batchProgress} / ${batchTotal} صفحة", color = Muted, fontSize = 11.sp)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        val pageUris = if (showCleaned) chapter.cleanedPages.orEmpty() else chapter.pages
                        val visiblePages = pageUris.mapIndexedNotNull { index, value -> if (value.isNotBlank()) index to value else null }
                        if (chapter.pages.isEmpty()) EmptyState("الفصل فارغ", "استوردي صور الصفحات للبدء.")
                        else if (showCleaned && visiblePages.isEmpty()) EmptyState("لا توجد صفحات منظّفة بعد", "اضغطي تبييض الفصل بالكامل بـ LaMa.")
                        else LazyVerticalGrid(columns = GridCells.Fixed(2), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(visiblePages) { (pi, pageUriString) ->
                                Column(Modifier.clip(RoundedCornerShape(14.dp)).background(Panel).clickable { editorUri = Uri.parse(pageUriString) }.padding(8.dp)) {
                                    AsyncImage(pageUriString, "صفحة ${pi + 1}", Modifier.fillMaxWidth().aspectRatio(0.68f).clip(RoundedCornerShape(9.dp)), contentScale = ContentScale.Crop)
                                    Text("صفحة ${pi + 1}", color = Paper, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                                    TextButton(onClick = {
                                        working = true; status = "جاري استخراج النص من الصفحة ${pi + 1}…"
                                        try {
                                            val image = InputImage.fromFilePath(context, Uri.parse(chapter.pages[pi]))
                                            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                                            recognizer.process(image).addOnSuccessListener { result ->
                                                if (result.text.isNotBlank()) {
                                                    extractedText = result.text
                                                    status = "اكتمل استخراج النص من الصفحة ${pi + 1}."
                                                    working = false
                                                    recognizer.close()
                                                } else {
                                                    recognizer.close()
                                                    val koreanRecognizer = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                                                    koreanRecognizer.process(image).addOnSuccessListener { koreanResult ->
                                                        extractedText = koreanResult.text.ifBlank { "لم يتم العثور على نص واضح." }
                                                        status = "اكتمل فحص الصفحة ${pi + 1}."
                                                        working = false
                                                        koreanRecognizer.close()
                                                    }.addOnFailureListener { error ->
                                                        status = "تعذر استخراج النص: ${error.localizedMessage ?: "خطأ غير معروف"}"
                                                        working = false
                                                        koreanRecognizer.close()
                                                    }
                                                }
                                            }.addOnFailureListener { error ->
                                                status = "تعذر استخراج النص: ${error.localizedMessage ?: "خطأ غير معروف"}"; working = false; recognizer.close()
                                            }
                                        } catch (e: Exception) { status = "تعذر فتح الصورة: ${e.localizedMessage}"; working = false }
                                    }, enabled = !working) { Text("استخراج النص") }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Panel).padding(13.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("✦ مساعد oops", color = Accent, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        if (working) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
                    }
                    Text(status, color = Muted, fontSize = 12.sp)
                    if (extractedText.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text("النص المستخرج", color = Paper, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text(extractedText, color = Paper, fontSize = 12.sp, maxLines = 5, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("اضغطي على أي صفحة لفتح المحرر: OCR وAuto Clean وInpainting بالفرشاة وتحرير الفقاعات والكتابة العربية.", color = Muted, fontSize = 10.sp, lineHeight = 14.sp)
                }
            }
        }
    }

    if (showFolderDialog) NameDialog("مجلد جديد", newName, { newName = it }, {
        if (newName.isNotBlank()) { folders.add(Folder(newName.trim())); persist() }; showFolderDialog = false
    }) { showFolderDialog = false }
    if (showChapterDialog) NameDialog("فصل جديد", newName, { newName = it }, {
        if (newName.isNotBlank() && selectedFolder != null) { folders[selectedFolder!!].chapters.add(Chapter(newName.trim())); persist() }; showChapterDialog = false
    }) { showChapterDialog = false }
}

@Composable
private fun EmptyState(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("✧", color = Accent, fontSize = 42.sp)
        Spacer(Modifier.height(10.dp))
        Text(title, color = Paper, fontWeight = FontWeight.Bold)
        Text(subtitle, color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun NameDialog(title: String, value: String, onValue: (String) -> Unit, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        OutlinedTextField(value = value, onValueChange = onValue, singleLine = true, label = { Text("الاسم") })
    }, confirmButton = { TextButton(onClick = onConfirm) { Text("حفظ") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } })
}
