package com.oops.manhwaai

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Conservative, on-device text mask builder.
 *
 * It deliberately favours leaving uncertain marks untouched over damaging artwork.
 * Bubble interiors are accepted only when the surrounding ring provides evidence
 * of a bounded, calm speech area. Text outside such areas (SFX) is preserved.
 */
object TextCleaningPipeline {
    data class Report(val acceptedBubbles: Int, val preservedOutside: Int, val uncertain: Int, val maskedPixels: Int)

    fun buildMask(source: Bitmap, boxes: List<Rect>): Pair<Bitmap, Report> {
        val w = source.width
        val h = source.height
        require(w > 0 && h > 0 && w.toLong() * h <= 40_000_000L) { "الصورة كبيرة جدًا للمعالجة الآمنة" }
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val mask = IntArray(w * h)
        var bubbles = 0
        var outside = 0
        var uncertain = 0

        val unique = boxes.mapNotNull { b ->
            val l = b.left.coerceIn(0, w - 1)
            val t = b.top.coerceIn(0, h - 1)
            val r = b.right.coerceIn(l + 1, w)
            val bot = b.bottom.coerceIn(t + 1, h)
            if (r - l < 3 || bot - t < 3) null else Rect(l, t, r, bot)
        }.distinctBy { "${it.left}:${it.top}:${it.right}:${it.bottom}" }

        for (box in unique) {
            val pad = max(8, min(box.width(), box.height()) / 2)
            val x0 = max(0, box.left - pad)
            val y0 = max(0, box.top - pad)
            val x1 = min(w, box.right + pad)
            val y1 = min(h, box.bottom + pad)
            val bubble = bubbleEvidence(pixels, w, box, x0, y0, x1, y1)
            if (!bubble) {
                // This is likely a sound effect or free-floating lettering. Keep it.
                outside++
                continue
            }

            val bw = box.width()
            val bh = box.height()
            val localPad = max(4, min(bw, bh) / 5)
            val rx0 = max(x0, box.left - localPad)
            val ry0 = max(y0, box.top - localPad)
            val rx1 = min(x1, box.right + localPad)
            val ry1 = min(y1, box.bottom + localPad)
            val ring = sampleRing(pixels, w, box, x0, y0, x1, y1)
            if (ring.isEmpty()) { uncertain++; continue }
            val bg = medianColor(ring)
            val deviations = ring.map { colorDistance(it, bg) }.sorted()
            val noise = deviations[(deviations.size * 0.85).toInt().coerceIn(0, deviations.lastIndex)]
            val threshold = (noise * 1.8f + 12f).coerceIn(20f, 72f)

            val candidate = ArrayList<Int>()
            var strong = 0
            for (y in ry0 until ry1) for (x in rx0 until rx1) {
                val p = pixels[y * w + x]
                val d = colorDistance(p, bg)
                if (d > threshold) {
                    candidate.add(y * w + x)
                    if (d > threshold * 1.65f) strong++
                }
            }
            val boxArea = max(1, bw * bh)
            val coverage = candidate.size.toFloat() / boxArea
            // Avoid broad filled patches and low-contrast noisy areas.
            if (candidate.isEmpty() || coverage !in 0.015f..0.72f || strong < max(2, candidate.size / 18)) {
                uncertain++
                continue
            }

            // Restrict the mask to the OCR box plus a small anti-alias margin.
            val grow = max(2, min(bw, bh) / 18)
            val gl = max(0, box.left - grow)
            val gt = max(0, box.top - grow)
            val gr = min(w, box.right + grow)
            val gb = min(h, box.bottom + grow)
            for (index in candidate) {
                val x = index % w
                val y = index / w
                if (x in gl until gr && y in gt until gb) mask[index] = Color.WHITE
            }
            bubbles++
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(mask, 0, w, 0, 0, w, h)
        return result to Report(bubbles, outside, uncertain, mask.count { it != 0 })
    }

    private fun bubbleEvidence(p: IntArray, w: Int, b: Rect, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        val samples = ArrayList<Int>()
        val inset = max(3, min(b.width(), b.height()) / 3)
        val left = max(x0, b.left - inset)
        val right = min(x1, b.right + inset)
        val top = max(y0, b.top - inset)
        val bottom = min(y1, b.bottom + inset)
        // Sample four strips around the text block, excluding the OCR box itself.
        for (y in top until bottom) for (x in left until right) {
            if (x >= b.left - 2 && x <= b.right + 2 && y >= b.top - 2 && y <= b.bottom + 2) continue
            if (x == left || x == right - 1 || y == top || y == bottom - 1 ||
                x < b.left && y in b.top..b.bottom || x >= b.right && y in b.top..b.bottom ||
                y < b.top && x in b.left..b.right || y >= b.bottom && x in b.left..b.right) {
                samples.add(p[y * w + x])
            }
        }
        if (samples.size < 30) return false
        val med = medianColor(samples)
        val dist = samples.map { colorDistance(it, med) }.sorted()
        val p75 = dist[(dist.size * .75f).toInt().coerceIn(0, dist.lastIndex)]
        val p90 = dist[(dist.size * .90f).toInt().coerceIn(0, dist.lastIndex)]
        // Strongly varying artwork around a text block is not a speech bubble.
        // Low-variance fill OR a clear high-contrast perimeter is accepted.
        val dark = samples.count { luminance(it) < 105 }.toFloat() / samples.size
        val light = samples.count { luminance(it) > 220 }.toFloat() / samples.size
        // A plain white page is not a bubble: require both sides of a real boundary.
        val boundaryEvidence = dark > .015f && light > .015f
        return p75 < 34f && p90 in 18f..62f && boundaryEvidence
    }

    private fun sampleRing(p: IntArray, w: Int, b: Rect, x0: Int, y0: Int, x1: Int, y1: Int): List<Int> {
        val out = ArrayList<Int>()
        val gap = max(3, min(b.width(), b.height()) / 6)
        for (y in y0 until y1) for (x in x0 until x1) {
            val inBox = x >= b.left - gap && x < b.right + gap && y >= b.top - gap && y < b.bottom + gap
            val near = x < b.left - gap / 2 || x >= b.right + gap / 2 || y < b.top - gap / 2 || y >= b.bottom + gap / 2
            if (inBox && near) out.add(p[y * w + x])
        }
        return out
    }

    private fun medianColor(colors: List<Int>): Int {
        fun med(channel: (Int) -> Int): Int {
            val a = colors.map(channel).sorted()
            return a[a.size / 2]
        }
        return Color.rgb(med(Color::red), med(Color::green), med(Color::blue))
    }

    private fun colorDistance(a: Int, b: Int): Float {
        val dr = Color.red(a) - Color.red(b)
        val dg = Color.green(a) - Color.green(b)
        val db = Color.blue(a) - Color.blue(b)
        return sqrt((dr * dr + dg * dg + db * db).toFloat())
    }

    private fun luminance(c: Int): Int =
        (0.2126 * Color.red(c) + 0.7152 * Color.green(c) + 0.0722 * Color.blue(c)).toInt()
}
