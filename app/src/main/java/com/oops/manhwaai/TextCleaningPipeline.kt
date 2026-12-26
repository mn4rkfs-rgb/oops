package com.oops.manhwaai

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Bubble-aware text mask inspired by the proven bot_fixed pipeline:
 * - classify closed speech regions by colour flood-fill or outline barriers;
 * - preserve text outside bubbles (SFX) by default;
 * - segment glyph pixels rather than painting the whole OCR rectangle;
 * - skip ambiguous regions instead of damaging the drawing.
 *
 * This is a conservative mobile implementation. It intentionally does not claim
 * to recreate the Python/OpenCV pipeline byte-for-byte.
 */
object TextCleaningPipeline {
    data class TextBox(val rect: Rect, val text: String)

    data class Report(
        val acceptedBubbles: Int,
        val preservedOutside: Int,
        val uncertain: Int,
        val maskedPixels: Int
    )

    private data class Region(val x: Int, val y: Int, val width: Int, val height: Int, val imageWidth: Int, val inside: BooleanArray, val outline: Boolean = false)

    fun buildMask(source: Bitmap, boxes: List<Rect>): Pair<Bitmap, Report> =
        buildMaskWithText(source, boxes.map { TextBox(it, "") })

    fun buildMaskWithText(source: Bitmap, textBoxes: List<TextBox>): Pair<Bitmap, Report> {
        val w = source.width
        val h = source.height
        require(w > 0 && h > 0 && w.toLong() * h <= 20_000_000L) {
            "الصورة أكبر من حد المعالجة الآمن (20 ميغابكسل)"
        }
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val mask = IntArray(w * h)
        var accepted = 0
        var outside = 0
        var uncertain = 0

        val unique = textBoxes.mapNotNull { item ->
            val raw = item.rect
            val l = raw.left.coerceIn(0, w - 1)
            val t = raw.top.coerceIn(0, h - 1)
            val r = raw.right.coerceIn(l + 1, w)
            val b = raw.bottom.coerceIn(t + 1, h)
            if (r - l < 4 || b - t < 4) null else TextBox(Rect(l, t, r, b), item.text)
        }.distinctBy { "${it.rect.left}:${it.rect.top}:${it.rect.right}:${it.rect.bottom}" }

        for (item in unique) {
            val box = item.rect
            val region = findBubbleRegion(pixels, w, h, box)
            if (region == null) {
                // Port of bot_fixed.py's conservative white-text fallback:
                // only accept dark glyph pixels when the OCR crop has a substantial,
                // nearly-white low-saturation background and a white halo around strokes.
                // Never paint the complete OCR rectangle.
                val fallback = whiteBackgroundGlyphMask(pixels, w, h, box)
                if (fallback.isNotEmpty()) {
                    fallback.forEach { mask[it] = Color.WHITE }
                    accepted++
                } else {
                    // Outside a verified bubble and without the bot's white-background
                    // evidence, preserve SFX, narration, signs and artwork lettering.
                    outside++
                }
                continue
            }
            // Solid bubbles can safely use the OCR line rectangle. Transparent bubbles
            // must use glyph segmentation so artwork visible behind the text is retained.
            val part = if (region.outline || hasArtwork(pixels, w, h, box)) {
                segmentGlyphs(pixels, w, h, box, region, allowFlatFallback = false) ?: intArrayOf()
            } else {
                bubbleTextBoxMask(box, region)
            }
            if (part.isEmpty()) {
                uncertain++
                continue
            }
            val area = box.width() * box.height()
            val safePart = if (part.size * 2 >= area) {
                val samples = ArrayList<Int>()
                for (x in box.left until box.right) {
                    samples.add(pixels[box.top * w + x])
                    samples.add(pixels[(box.bottom - 1) * w + x])
                }
                val bg = medianColor(samples)
                val bgLum = (Color.red(bg) + Color.green(bg) + Color.blue(bg)) / 3
                part.filter { index ->
                    val x = index % w
                    val y = index / w
                    val c = pixels[index]
                    x in box.left until box.right && y in box.top until box.bottom &&
                        (Color.red(c) + Color.green(c) + Color.blue(c)) / 3 < bgLum - 45
                }.toIntArray()
            } else part
            if (safePart.isEmpty() || safePart.size * 2 >= area) { uncertain++; continue }
            for (index in safePart) mask[index] = Color.WHITE
            accepted++
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(mask, 0, w, 0, 0, w, h)
        return result to Report(accepted, outside, uncertain, mask.count { it != 0 })
    }

    /**
     * On-device port of bot_fixed.py's white_text_fallback branch.
     * The original Python cleaner accepts this only when the OCR box is mostly
     * bright/neutral, contains dark strokes, and those strokes have a bright halo.
     */
    private fun whiteBackgroundGlyphMask(p: IntArray, w: Int, h: Int, box: Rect): IntArray {
        val area = box.width().toLong() * box.height()
        if (area < 16L || area > 250_000L) return intArrayOf()
        val total = area.toInt()
        val dark = BooleanArray(total)
        val bright = BooleanArray(total)
        var darkCount = 0
        var brightCount = 0
        for (y in box.top until box.bottom) {
            for (x in box.left until box.right) {
                val c = p[y * w + x]
                val i = (y - box.top) * box.width() + (x - box.left)
                val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
                val gray = (0.299f * r + 0.587f * g + 0.114f * b).toInt()
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val saturation = if (maxC == 0) 0 else (maxC - minC) * 255 / maxC
                if (gray >= 205 && saturation <= 55) { bright[i] = true; brightCount++ }
                if (gray <= 130) { dark[i] = true; darkCount++ }
            }
        }
        if (brightCount.toFloat() / total < 0.45f || darkCount.toFloat() / total < 0.01f) return intArrayOf()

        // Match the Python 9x9 dilation halo check: a dark pixel cluster must be
        // surrounded by enough bright pixels, not merely sitting on a textured patch.
        var haloBright = 0
        var haloTotal = 0
        for (y in 0 until box.height()) for (x in 0 until box.width()) {
            val i = y * box.width() + x
            if (!dark[i]) continue
            for (dy in -4..4) for (dx in -4..4) {
                val xx = x + dx; val yy = y + dy
                if (xx !in 0 until box.width() || yy !in 0 until box.height()) continue
                val j = yy * box.width() + xx
                if (dark[j]) continue
                haloTotal++
                if (bright[j]) haloBright++
            }
        }
        if (haloTotal == 0 || haloBright.toFloat() / haloTotal < 0.40f) return intArrayOf()

        // Port of the Python polygon-limited 3x3 stroke dilation, clipped to OCR bounds.
        val result = ArrayList<Int>(darkCount * 2)
        val grown = BooleanArray(total)
        for (y in 0 until box.height()) for (x in 0 until box.width()) {
            val i = y * box.width() + x
            if (!dark[i]) continue
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until box.width() && yy in 0 until box.height()) grown[yy * box.width() + xx] = true
            }
        }
        for (i in grown.indices) if (grown[i]) {
            val x = box.left + i % box.width()
            val y = box.top + i / box.width()
            result.add(y * w + x)
        }
        return result.toIntArray()
    }

    private fun hasArtwork(p: IntArray, w: Int, h: Int, box: Rect): Boolean {
        val samples = ArrayList<Int>()
        val pad = max(4, box.height() / 3)
        for (y in max(0, box.top - pad) until min(h, box.bottom + pad)) {
            for (x in max(0, box.left - pad) until min(w, box.right + pad)) {
                if (x !in box.left until box.right || y !in box.top until box.bottom) samples.add(p[y * w + x])
            }
        }
        if (samples.isEmpty()) return true
        val bg = medianColor(samples)
        return samples.count { colorDistance(it, bg) > 24f } > samples.size / 20
    }

    private fun findBubbleRegion(p: IntArray, w: Int, h: Int, box: Rect): Region? {
        val pad = (1.2f * max(box.width(), box.height()) + 40f).toInt().coerceIn(80, 300)
        val x0 = max(0, box.left - pad)
        val y0 = max(0, box.top - pad)
        val x1 = min(w, box.right + pad)
        val y1 = min(h, box.bottom + pad)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw < 8 || rh < 8 || rw.toLong() * rh > 1_500_000L) return null

        val bx0 = box.left - x0
        val by0 = box.top - y0
        val bx1 = box.right - x0
        val by1 = box.bottom - y0
        val short = min(box.width(), box.height()).coerceAtLeast(1)
        val d = max(3, (short * .12f).toInt())
        val xs = intArrayOf(bx0 - d, bx0 + (bx1 - bx0) / 4, (bx0 + bx1) / 2, bx0 + 3 * (bx1 - bx0) / 4, bx1 + d)
        val ys = intArrayOf(by0 - d, (by0 + by1) / 2, by1 + d)
        val seeds = ArrayList<Int>()
        for (ix in xs.indices) for (iy in ys.indices) {
            if (iy == 1 && ix != 0 && ix != xs.lastIndex) continue
            val sx = xs[ix]
            val sy = ys[iy]
            if (sx in 1 until rw - 1 && sy in 1 until rh - 1) seeds.add(sy * rw + sx)
        }
        if (seeds.size < 4) return null

        // A colour-connected component is the strongest evidence for a solid bubble.
        val colourRegion = floodColourRegion(p, w, x0, y0, rw, rh, seeds, box)
        if (colourRegion != null) return colourRegion

        // Transparent bubbles: use closed edge barriers, not interior colour.
        return floodOutlineRegion(p, w, x0, y0, rw, rh, seeds, box)
    }

    private fun floodColourRegion(
        p: IntArray, imageWidth: Int, x0: Int, y0: Int, rw: Int, rh: Int,
        seeds: List<Int>, box: Rect
    ): Region? {
        val n = rw * rh
        val seen = BooleanArray(n)
        val queue = IntArray(n)
        val merged = BooleanArray(n)
        val bx0 = box.left - x0
        val by0 = box.top - y0
        val bx1 = box.right - x0
        val by1 = box.bottom - y0
        val base = medianColor(seeds.map { idx -> p[(y0 + idx / rw) * imageWidth + x0 + idx % rw] })
        for (seed in seeds) {
            if (seen[seed]) continue
            val seedColor = p[(y0 + seed / rw) * imageWidth + x0 + seed % rw]
            if (colorDistance(seedColor, base) > 34f) continue
            var head = 0
            var tail = 0
            queue[tail++] = seed
            seen[seed] = true
            while (head < tail) {
                val idx = queue[head++]
                merged[idx] = true
                val x = idx % rw
                val y = idx / rw
                val current = p[(y0 + y) * imageWidth + x0 + x]
                if (x > 0) tail = addColour(idx - 1, current, p, imageWidth, x0, y0, rw, seen, queue, tail, 24f)
                if (x + 1 < rw) tail = addColour(idx + 1, current, p, imageWidth, x0, y0, rw, seen, queue, tail, 24f)
                if (y > 0) tail = addColour(idx - rw, current, p, imageWidth, x0, y0, rw, seen, queue, tail, 24f)
                if (y + 1 < rh) tail = addColour(idx + rw, current, p, imageWidth, x0, y0, rw, seen, queue, tail, 24f)
            }
        }
        if (merged.none { it }) return null
        return validateRegion(merged, rw, rh, x0, y0, box, false, p, imageWidth, p.size / imageWidth)
    }

    private fun addColour(
        idx: Int, from: Int, p: IntArray, imageWidth: Int, x0: Int, y0: Int, rw: Int,
        seen: BooleanArray, queue: IntArray, tail: Int, tolerance: Float
    ): Int {
        if (seen[idx]) return tail
        val candidate = p[(y0 + idx / rw) * imageWidth + x0 + idx % rw]
        if (colorDistance(from, candidate) <= tolerance) {
            seen[idx] = true
            queue[tail] = idx
            return tail + 1
        }
        return tail
    }

    private fun floodOutlineRegion(
        p: IntArray, imageWidth: Int, x0: Int, y0: Int, rw: Int, rh: Int,
        seeds: List<Int>, box: Rect
    ): Region? {
        val n = rw * rh
        val barrier = BooleanArray(n)
        // Sobel-like gradient barrier. Close tiny gaps with a 3x3 neighbourhood.
        val gray = IntArray(n)
        for (y in 0 until rh) for (x in 0 until rw) {
            val c = p[(y0 + y) * imageWidth + x0 + x]
            gray[y * rw + x] = luminance(c)
        }
        val raw = BooleanArray(n)
        for (y in 1 until rh - 1) for (x in 1 until rw - 1) {
            val i = y * rw + x
            val gx = -gray[i-rw-1] - 2*gray[i-1] - gray[i+rw-1] + gray[i-rw+1] + 2*gray[i+1] + gray[i+rw+1]
            val gy = -gray[i-rw-1] - 2*gray[i-rw] - gray[i-rw+1] + gray[i+rw-1] + 2*gray[i+rw] + gray[i+rw+1]
            if (sqrt((gx * gx + gy * gy).toFloat()) > 180f) raw[i] = true
        }
        for (y in 1 until rh - 1) for (x in 1 until rw - 1) {
            val i = y * rw + x
            if (raw[i] || raw[i-1] || raw[i+1] || raw[i-rw] || raw[i+rw]) barrier[i] = true
        }
        // Do not let the text itself become the enclosing outline.
        val bx0 = box.left - x0 - 3
        val by0 = box.top - y0 - 3
        val bx1 = box.right - x0 + 3
        val by1 = box.bottom - y0 + 3
        for (y in max(0, by0) until min(rh, by1)) for (x in max(0, bx0) until min(rw, bx1)) {
            barrier[y * rw + x] = false
        }

        val seen = BooleanArray(n)
        val queue = IntArray(n)
        val merged = BooleanArray(n)
        for (seed in seeds) {
            if (seen[seed] || barrier[seed]) continue
            var head = 0
            var tail = 0
            queue[tail++] = seed
            seen[seed] = true
            while (head < tail) {
                val idx = queue[head++]
                merged[idx] = true
                val x = idx % rw
                val y = idx / rw
                if (x > 0) tail = addOpen(idx - 1, barrier, seen, queue, tail)
                if (x + 1 < rw) tail = addOpen(idx + 1, barrier, seen, queue, tail)
                if (y > 0) tail = addOpen(idx - rw, barrier, seen, queue, tail)
                if (y + 1 < rh) tail = addOpen(idx + rw, barrier, seen, queue, tail)
            }
            // If the supposed bubble interior reaches the analysis-window edge, it is open.
            if (touchesWindowEdge(merged, rw, rh, x0, y0, imageWidth, p.size / imageWidth)) return null
        }
        return validateRegion(merged, rw, rh, x0, y0, box, true, p, imageWidth, p.size / imageWidth)
    }

    private fun addOpen(idx: Int, barrier: BooleanArray, seen: BooleanArray, queue: IntArray, tail: Int): Int {
        if (!seen[idx] && !barrier[idx]) {
            seen[idx] = true
            queue[tail] = idx
            return tail + 1
        }
        return tail
    }

    private fun touchesWindowEdge(mask: BooleanArray, w: Int, h: Int, x0: Int, y0: Int, imageW: Int, imageH: Int): Boolean {
        // Only treat a window edge as a leak if it is not the actual image edge.
        if (y0 > 0) for (x in 0 until w) if (mask[x]) return true
        if (y0 + h < imageH) for (x in 0 until w) if (mask[(h - 1) * w + x]) return true
        if (x0 > 0) for (y in 0 until h) if (mask[y * w]) return true
        if (x0 + w < imageW) for (y in 0 until h) if (mask[y * w + w - 1]) return true
        return false
    }

    private fun validateRegion(
        raw: BooleanArray, rw: Int, rh: Int, x0: Int, y0: Int, box: Rect, edgeMode: Boolean,
        pixels: IntArray, imageW: Int, imageH: Int
    ): Region? {
        val bx0 = box.left - x0
        val by0 = box.top - y0
        val bx1 = box.right - x0
        val by1 = box.bottom - y0
        val boxArea = box.width().toLong() * box.height()
        var area = 0
        var minX = rw
        var minY = rh
        var maxX = -1
        var maxY = -1
        var covered = 0
        for (y in 0 until rh) for (x in 0 until rw) {
            if (!raw[y * rw + x]) continue
            area++
            minX = min(minX, x); minY = min(minY, y)
            maxX = max(maxX, x); maxY = max(maxY, y)
            if (x in bx0 until bx1 && y in by0 until by1) covered++
        }
        // A component touching an internal analysis-window edge is open background, not a closed bubble.
        val leaks = (y0 > 0 && (0 until rw).any { raw[it] }) ||
            (y0 + rh < imageH && (0 until rw).any { raw[(rh - 1) * rw + it] }) ||
            (x0 > 0 && (0 until rh).any { raw[it * rw] }) ||
            (x0 + rw < imageW && (0 until rh).any { raw[it * rw + rw - 1] })
        if (leaks) return null
        if (area.toDouble() < boxArea.toDouble() * 1.1 || (edgeMode && area.toDouble() > boxArea.toDouble() * 40.0)) return null
        if (covered.toFloat() / boxArea.toFloat() < if (edgeMode) .76f else .80f) return null
        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        if (bw < box.width() || bh < box.height()) return null
        val compactness = area.toFloat() / max(1, bw * bh)
        if (compactness < .42f) return null
        if (!edgeMode) {
            // Require a visible perimeter separating the filled speech region from its surroundings.
            val innerSamples = ArrayList<Int>()
            val stride = max(1, area / 3000)
            var seen = 0
            for (i in raw.indices) if (raw[i]) {
                if (seen++ % stride == 0) innerSamples.add(pixels[(y0 + i / rw) * imageW + x0 + i % rw])
            }
            if (innerSamples.isEmpty()) return null
            val inner = medianColor(innerSamples)
            var perimeter = 0
            var contrasted = 0
            val skipL = box.left - x0 - 4
            val skipT = box.top - y0 - 4
            val skipR = box.right - x0 + 4
            val skipB = box.bottom - y0 + 4
            for (y in max(1, minY - 1)..min(rh - 2, maxY + 1)) {
                for (x in max(1, minX - 1)..min(rw - 2, maxX + 1)) {
                    val i = y * rw + x
                    if (!raw[i] || (x in skipL until skipR && y in skipT until skipB)) continue
                    val neighbors = intArrayOf(i - 1, i + 1, i - rw, i + rw)
                    for (neighbor in neighbors) if (!raw[neighbor]) {
                        val gx = x0 + neighbor % rw
                        val gy = y0 + neighbor / rw
                        val c = pixels[gy * imageW + gx]
                        perimeter++
                        if (colorDistance(c, inner) > 12f) contrasted++
                    }
                }
            }
            if (perimeter < 20 || contrasted.toFloat() / perimeter < .35f) return null
        }
        // A very elongated region is more likely to be a page/background leak.
        val aspect = bw.toFloat() / max(1, bh)
        if (aspect > 8f || aspect < .12f) return null
        // Flood-fill naturally leaves glyph strokes as holes. Restore the OCR
        // rectangle inside the already validated bubble so glyph segmentation can
        // inspect those pixels; the final mask still selects glyphs only.
        val inside = raw.copyOf()
        for (y in by0.coerceAtLeast(0) until by1.coerceAtMost(rh)) {
            for (x in bx0.coerceAtLeast(0) until bx1.coerceAtMost(rw)) {
                inside[y * rw + x] = true
            }
        }
        return Region(x0, y0, rw, rh, imageW, inside, outline = edgeMode)
    }

    private fun bubbleTextBoxMask(box: Rect, region: Region): IntArray {
        val left = max(region.x, box.left)
        val top = max(region.y, box.top)
        val right = min(region.x + region.width, box.right)
        val bottom = min(region.y + region.height, box.bottom)
        if (right <= left || bottom <= top) return intArrayOf()
        val result = ArrayList<Int>((right - left) * (bottom - top))
        for (y in top until bottom) {
            for (x in left until right) {
                val local = (y - region.y) * region.width + (x - region.x)
                if (region.inside[local]) result.add(y * region.imageWidth + x)
            }
        }
        return result.toIntArray()
    }

    private fun isKoreanSoundEffect(text: String): Boolean {
        val value = text.trim()
        return value.isNotEmpty() && value.any { it in '\uAC00'..'\uD7A3' }
    }

    private fun segmentOutsideText(p: IntArray, imageW: Int, imageH: Int, box: Rect): IntArray? {
        val pad = max(10, min(box.width(), box.height()) / 2)
        val x0 = max(0, box.left - pad)
        val y0 = max(0, box.top - pad)
        val x1 = min(imageW, box.right + pad)
        val y1 = min(imageH, box.bottom + pad)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw < 3 || rh < 3) return null
        // Outside-bubble text is segmented by glyph pixels only; no polygon wipe fallback.
        val region = Region(x0, y0, rw, rh, imageW, BooleanArray(rw * rh) { true })
        return segmentGlyphs(p, imageW, imageH, box, region, allowFlatFallback = false)
    }

    private fun segmentGlyphs(
        p: IntArray, imageW: Int, imageH: Int, box: Rect, region: Region,
        allowFlatFallback: Boolean = true
    ): IntArray? {
        val grow = max(2, min(box.width(), box.height()) / 18)
        val x0 = max(region.x, box.left - grow)
        val y0 = max(region.y, box.top - grow)
        val x1 = min(region.x + region.width, box.right + grow)
        val y1 = min(region.y + region.height, box.bottom + grow)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw < 3 || rh < 3) return null
        val boxArea = box.width() * box.height()

        // Estimate local background from a ring just outside the OCR rectangle.
        val ring = ArrayList<Int>()
        val pad = max(3, min(box.width(), box.height()) / 5)
        for (y in max(0, box.top - pad) until min(imageH, box.bottom + pad)) {
            for (x in max(0, box.left - pad) until min(imageW, box.right + pad)) {
                if (x < box.left - 2 || x >= box.right + 2 || y < box.top - 2 || y >= box.bottom + 2) {
                    if (x >= region.x && x < region.x + region.width && y >= region.y && y < region.y + region.height && region.inside[(y - region.y) * region.width + (x - region.x)]) {
                        ring.add(p[y * imageW + x])
                    }
                }
            }
        }
        if (ring.size < 20) return null
        val background = medianColor(ring)
        val distances = ring.map { colorDistance(it, background) }.sorted()
        val noise = distances[(distances.size * .85f).toInt().coerceIn(0, distances.lastIndex)]
        val threshold = (noise * 1.25f + 9f).coerceIn(14f, 42f)

        val roiW = rw
        val roiH = rh
        val weak = BooleanArray(roiW * roiH)
        val strong = BooleanArray(roiW * roiH)
        var candidateCount = 0
        for (y in 0 until roiH) for (x in 0 until roiW) {
            val gx = x0 + x
            val gy = y0 + y
            val insideIndex = (gy - region.y) * region.width + (gx - region.x)
            if (!region.inside[insideIndex]) continue
            if (gx < box.left - grow || gx >= box.right + grow || gy < box.top - grow || gy >= box.bottom + grow) continue
            // A small local median follows artwork visible through transparent bubbles.
            // It avoids treating an entire textured patch as lettering.
            val localBackground = localMedianColor(p, imageW, imageH, gx, gy)
            val d = colorDistance(p[gy * imageW + gx], localBackground)
            val i = y * roiW + x
            if (d > threshold * .5f) weak[i] = true
            if (d > threshold) strong[i] = true
        }

        val seen = BooleanArray(weak.size)
        val queue = IntArray(weak.size)
        val accepted = ArrayList<Int>()
        for (start in weak.indices) {
            if (!weak[start] || seen[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            seen[start] = true
            var hasStrong = false
            val component = ArrayList<Int>()
            while (head < tail) {
                val idx = queue[head++]
                component.add(idx)
                if (strong[idx]) hasStrong = true
                val x = idx % roiW
                val y = idx / roiW
                if (x > 0) tail = addWeak(idx - 1, weak, seen, queue, tail)
                if (x + 1 < roiW) tail = addWeak(idx + 1, weak, seen, queue, tail)
                if (y > 0) tail = addWeak(idx - roiW, weak, seen, queue, tail)
                if (y + 1 < roiH) tail = addWeak(idx + roiW, weak, seen, queue, tail)
            }
            if (hasStrong && component.size >= 2) {
                component.forEach { accepted.add(it) }
            }
        }
        if (accepted.isEmpty()) {
            // The bot's safe flat-background fallback: only erase the OCR polygon
            // when its surrounding bubble interior is almost perfectly uniform.
            if (!allowFlatFallback || noise > 6f) return null
            val flat = ArrayList<Int>()
            for (gy in max(region.y, box.top - 2) until min(region.y + region.height, box.bottom + 2)) {
                for (gx in max(region.x, box.left - 2) until min(region.x + region.width, box.right + 2)) {
                    if (region.inside[(gy - region.y) * region.width + gx - region.x]) flat.add(gy * imageW + gx)
                }
            }
            return if (flat.isEmpty()) null else flat.toIntArray()
        }
        if (accepted.size.toFloat() > boxArea.toFloat() * .72f) return null

        // Grow anti-aliased glyph strokes by one pixel, constrained to the bubble interior.
        val grown = BooleanArray(weak.size)
        for (idx in accepted) {
            val x = idx % roiW
            val y = idx / roiW
            for (dy in -1..1) for (dx in -1..1) {
                if (dx != 0 && dy != 0) continue
                val xx = x + dx
                val yy = y + dy
                if (xx !in 0 until roiW || yy !in 0 until roiH) continue
                val gx = x0 + xx
                val gy = y0 + yy
                if (gx in box.left until box.right && gy in box.top until box.bottom && region.inside[(gy - region.y) * region.width + gx - region.x]) grown[yy * roiW + xx] = true
            }
        }
        // Dense masks are unsafe on transparent artwork. Retry with only the
        // four-neighbour glyph core rather than returning a near-rectangle.
        val safe = if (grown.count { it }.toFloat() >= boxArea * .45f) {
            BooleanArray(grown.size) { i ->
                val x = i % roiW
                val y = i / roiW
                grown[i] && x > 0 && x + 1 < roiW && y > 0 && y + 1 < roiH &&
                    grown[i - 1] && grown[i + 1] && grown[i - roiW] && grown[i + roiW]
            }
        } else grown
        val result = ArrayList<Int>()
        for (i in safe.indices) if (safe[i]) result.add((y0 + i / roiW) * imageW + x0 + i % roiW)
        return if (result.size.toFloat() >= boxArea * .45f) null else result.toIntArray()
    }

    private fun addWeak(idx: Int, weak: BooleanArray, seen: BooleanArray, queue: IntArray, tail: Int): Int {
        if (weak[idx] && !seen[idx]) {
            seen[idx] = true
            queue[tail] = idx
            return tail + 1
        }
        return tail
    }

    private fun localMedianColor(p: IntArray, w: Int, h: Int, cx: Int, cy: Int): Int {
        val red = IntArray(25)
        val green = IntArray(25)
        val blue = IntArray(25)
        var n = 0
        for (dy in -2..2) for (dx in -2..2) {
            val x = (cx + dx).coerceIn(0, w - 1)
            val y = (cy + dy).coerceIn(0, h - 1)
            val c = p[y * w + x]
            red[n] = Color.red(c)
            green[n] = Color.green(c)
            blue[n] = Color.blue(c)
            n++
        }
        red.sort(); green.sort(); blue.sort()
        return Color.rgb(red[12], green[12], blue[12])
    }

    private fun medianColor(colors: List<Int>): Int {
        fun median(channel: (Int) -> Int): Int {
            val values = colors.map(channel).sorted()
            return values[values.size / 2]
        }
        return Color.rgb(median(Color::red), median(Color::green), median(Color::blue))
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
