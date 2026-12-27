package com.oops.manhwaai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Color as AndroidColor
import android.net.Uri
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** On-device LaMa ONNX runner. The model is downloaded once and kept in app cache. */
object LamaInpaintingEngine {
    private const val MODEL_URL = "https://huggingface.co/HiggityPiggity/lama-onnx-fp16/resolve/main/lama_fp16w.onnx"
    private const val MODEL_NAME = "lama_fp16w.onnx"
    private const val MODEL_SHA256 = "e631637d760e3fa708c059ebc304c66a4867f00ad0891cf4fc0849966a42ecab"
    private const val SIZE = 512
    private const val STRIDE = 448

    @Volatile private var session: OrtSession? = null
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    suspend fun inpaint(
        context: Context,
        source: Bitmap,
        rectangles: List<Rect>,
        strokes: List<List<androidx.compose.ui.geometry.Offset>>,
        brushFraction: Float,
        prebuiltMask: Bitmap? = null
    ): Bitmap = withContext(Dispatchers.IO) {
        val width = source.width
        val height = source.height
        val sourcePixels = IntArray(width * height)
        source.getPixels(sourcePixels, 0, width, 0, 0, width, height)

        val maskBitmap = prebuiltMask ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val maskCanvas = if (prebuiltMask == null) Canvas(maskBitmap) else null
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            style = Paint.Style.FILL
        }
        require(maskBitmap.width == width && maskBitmap.height == height) { "قناع التنظيف لا يطابق أبعاد الصورة" }
        rectangles.forEach { rect ->
            val pad = max(4, (rect.height() * 0.18f).roundToInt())
            maskCanvas?.drawRect(
                (rect.left - pad).coerceAtLeast(0).toFloat(),
                (rect.top - pad).coerceAtLeast(0).toFloat(),
                (rect.right + pad).coerceAtMost(width).toFloat(),
                (rect.bottom + pad).coerceAtMost(height).toFloat(),
                maskPaint
            )
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = (brushFraction * width * 2f).coerceAtLeast(8f)
        }
        strokes.forEach { stroke ->
            if (stroke.isNotEmpty()) {
                val path = Path().apply {
                    moveTo(stroke.first().x * width, stroke.first().y * height)
                    stroke.drop(1).forEach { lineTo(it.x * width, it.y * height) }
                }
                maskCanvas?.drawPath(path, strokePaint)
                val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.WHITE; style = Paint.Style.FILL }
                stroke.forEach { maskCanvas?.drawCircle(it.x * width, it.y * height, strokePaint.strokeWidth / 2f, dotPaint) }
            }
        }
        val maskPixels = IntArray(width * height)
        maskBitmap.getPixels(maskPixels, 0, width, 0, 0, width, height)
        if (prebuiltMask == null) maskBitmap.recycle()

        // Fast analytical fill for truly flat patches, matching the bot's first
        // inpainting stage. Text over gradients/art remains for LaMa.
        fillFlatComponents(sourcePixels, maskPixels, width, height)
        val needsLama = maskPixels.any { (it ushr 24) > 0 && (it and 0x00FFFFFF) != 0 }
        val activeSession = if (needsLama) getSession(context) else null

        val outPixels = sourcePixels.copyOf()
        val xs = tileStarts(width)
        val ys = tileStarts(height)
        val imageData = FloatArray(3 * SIZE * SIZE)
        val maskData = FloatArray(SIZE * SIZE)
        val pixelCount = SIZE * SIZE

        for (top in ys) {
            for (left in xs) {
                var hasMask = false
                for (y in 0 until SIZE) {
                    val sy = (top + y).coerceAtMost(height - 1)
                    for (x in 0 until SIZE) {
                        val sx = (left + x).coerceAtMost(width - 1)
                        val index = sy * width + sx
                        val color = sourcePixels[index]
                        val p = y * SIZE + x
                        val masked = if ((maskPixels[index] ushr 24) > 0 && (maskPixels[index] and 0x00FFFFFF) != 0) 1f else 0f
                        maskData[p] = masked
                        // LaMa expects the masked image pixels to be zeroed before inference.
                        imageData[p] = if (masked > 0f) 0f else AndroidColor.red(color) / 255f
                        imageData[pixelCount + p] = if (masked > 0f) 0f else AndroidColor.green(color) / 255f
                        imageData[2 * pixelCount + p] = if (masked > 0f) 0f else AndroidColor.blue(color) / 255f
                        if (masked > 0f) hasMask = true
                    }
                }
                if (!hasMask) continue

                val imageTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(imageData), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()))
                val maskTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(maskData), longArrayOf(1, 1, SIZE.toLong(), SIZE.toLong()))
                try {
                    val inputs = mapOf("image" to imageTensor, "mask" to maskTensor)
                    (activeSession ?: error("LaMa session is unavailable")).run(inputs).use { result ->
                        val outputTensor = result[0] as OnnxTensor
                        val outputBuffer = outputTensor.floatBuffer
                        outputBuffer.rewind()
                        val output = FloatArray(3 * pixelCount)
                        outputBuffer.get(output)
                        for (y in 0 until SIZE) {
                            val sy = top + y
                            if (sy >= height) continue
                            for (x in 0 until SIZE) {
                                val sx = left + x
                                if (sx >= width) continue
                                val p = y * SIZE + x
                                if (maskData[p] <= 0f) continue
                                // This checkpoint exposes output RGB in byte scale (0..255).
                                // Multiplying by 255 again saturates almost every repaired pixel to white.
                                val r = output[p].roundToInt().coerceIn(0, 255)
                                val g = output[pixelCount + p].roundToInt().coerceIn(0, 255)
                                val b = output[2 * pixelCount + p].roundToInt().coerceIn(0, 255)
                                outPixels[sy * width + sx] = AndroidColor.argb(AndroidColor.alpha(sourcePixels[sy * width + sx]), r, g, b)
                            }
                        }
                    }
                } finally {
                    imageTensor.close()
                    maskTensor.close()
                }
            }
        }
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPixels, 0, width, 0, 0, width, height)
        }
    }

    private fun fillFlatComponents(
        pixels: IntArray,
        mask: IntArray,
        width: Int,
        height: Int
    ) {
        val activeCount = mask.count { it == AndroidColor.WHITE }
        if (activeCount == 0) return
        // The queue is sized to the number of masked pixels, not the full page.
        // This keeps very long pages from allocating another page-sized IntArray.
        val queue = IntArray(activeCount)
        val sentinel = 0x00FFFFFF
        for (start in mask.indices) {
            if (mask[start] != AndroidColor.WHITE) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            mask[start] = sentinel
            var minX = width
            var minY = height
            var maxX = 0
            var maxY = 0
            while (head < tail) {
                val idx = queue[head++]
                val x = idx % width
                val y = idx / width
                minX = min(minX, x); minY = min(minY, y)
                maxX = max(maxX, x); maxY = max(maxY, y)
                if (x > 0) tail = enqueueMask(idx - 1, mask, queue, tail, sentinel)
                if (x + 1 < width) tail = enqueueMask(idx + 1, mask, queue, tail, sentinel)
                if (y > 0) tail = enqueueMask(idx - width, mask, queue, tail, sentinel)
                if (y + 1 < height) tail = enqueueMask(idx + width, mask, queue, tail, sentinel)
            }
            val pad = 5
            val ring = ArrayList<Int>()
            for (y in max(0, minY - pad)..min(height - 1, maxY + pad)) {
                for (x in max(0, minX - pad)..min(width - 1, maxX + pad)) {
                    val idx = y * width + x
                    if (mask[idx] == 0) ring.add(pixels[idx])
                }
            }
            var flat = false
            var fill = 0
            if (ring.size >= 30) {
                fun channelMedian(channel: (Int) -> Int): Int {
                    val values = ring.map(channel).sorted()
                    return values[values.size / 2]
                }
                val r = channelMedian(AndroidColor::red)
                val g = channelMedian(AndroidColor::green)
                val b = channelMedian(AndroidColor::blue)
                val meanR = ring.sumOf { AndroidColor.red(it).toDouble() } / ring.size
                val meanG = ring.sumOf { AndroidColor.green(it).toDouble() } / ring.size
                val meanB = ring.sumOf { AndroidColor.blue(it).toDouble() } / ring.size
                val stdR = kotlin.math.sqrt(ring.sumOf { (AndroidColor.red(it) - meanR) * (AndroidColor.red(it) - meanR) } / ring.size)
                val stdG = kotlin.math.sqrt(ring.sumOf { (AndroidColor.green(it) - meanG) * (AndroidColor.green(it) - meanG) } / ring.size)
                val stdB = kotlin.math.sqrt(ring.sumOf { (AndroidColor.blue(it) - meanB) * (AndroidColor.blue(it) - meanB) } / ring.size)
                flat = max(stdR, max(stdG, stdB)) <= 12.0
                fill = AndroidColor.rgb(r, g, b)
            }
            for (i in 0 until tail) {
                val idx = queue[i]
                if (flat) {
                    pixels[idx] = fill
                    mask[idx] = 0
                } else {
                    mask[idx] = AndroidColor.WHITE
                }
            }
        }
    }

    private fun enqueueMask(
        idx: Int, mask: IntArray, queue: IntArray, tail: Int, sentinel: Int
    ): Int {
        if (mask[idx] == AndroidColor.WHITE) {
            mask[idx] = sentinel
            queue[tail] = idx
            return tail + 1
        }
        return tail
    }

    private fun tileStarts(length: Int): List<Int> {
        if (length <= SIZE) return listOf(0)
        val result = mutableListOf<Int>()
        var position = 0
        while (position + SIZE < length) {
            result.add(position)
            position += STRIDE
        }
        val last = length - SIZE
        if (result.lastOrNull() != last) result.add(last)
        return result
    }

    private suspend fun getSession(context: Context): OrtSession = withContext(Dispatchers.IO) {
        session?.let { return@withContext it }
        val model = File(context.filesDir, MODEL_NAME)
        if (!model.exists() || !isValidModel(model)) {
            model.delete()
            downloadModel(model)
        }
        val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        env.createSession(model.absolutePath, options).also { session = it }
    }

    private fun downloadModel(destination: File) {
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 90_000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        val temporary = File(destination.parentFile, "$MODEL_NAME.download")
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) error("فشل تنزيل نموذج LaMa: HTTP ${connection.responseCode}")
            connection.inputStream.use { input -> temporary.outputStream().buffered().use { output -> input.copyTo(output, 1024 * 1024) } }
            if (!isValidModel(temporary)) error("ملف نموذج LaMa غير مكتمل أو لم يطابق بصمة التحقق")
            if (!temporary.renameTo(destination)) {
                temporary.copyTo(destination, overwrite = true)
                temporary.delete()
            }
        } finally {
            connection.disconnect()
            temporary.delete()
        }
    }

    private fun isValidModel(file: File): Boolean {
        if (!file.exists() || file.length() < 90_000_000L) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == MODEL_SHA256
    }
}

suspend fun recognizeTextBoxes(context: Context, uri: Uri): List<Rect> = withContext(Dispatchers.IO) {
    val bitmap = context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) }
        ?: error("تعذر فتح الصفحة")
    try {
        val input = com.google.mlkit.vision.common.InputImage.fromBitmap(bitmap, 0)
        val latin = com.google.mlkit.vision.text.TextRecognition.getClient(com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS)
        val latinBoxes = try {
            val result = Tasks.await(latin.process(input))
            result.textBlocks.flatMap { block -> block.lines.mapNotNull { it.boundingBox } }
        } finally { latin.close() }
        val korean = com.google.mlkit.vision.text.TextRecognition.getClient(com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions.Builder().build())
        val koreanBoxes = try {
            val result = Tasks.await(korean.process(input))
            result.textBlocks.flatMap { block -> block.lines.mapNotNull { it.boundingBox } }
        } finally { korean.close() }
        (latinBoxes + koreanBoxes).distinctBy { "${it.left}:${it.top}:${it.right}:${it.bottom}" }
    } finally { bitmap.recycle() }
}
