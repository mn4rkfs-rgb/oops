package com.oops.manhwaai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextCleaningPipelineTest {
    private fun page(): Bitmap = Bitmap.createBitmap(320, 220, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.rgb(150, 150, 150))
    }

    private fun drawText(canvas: Canvas) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 27f
            style = Paint.Style.FILL
        }
        canvas.drawText("HELLO", 103f, 116f, paint)
    }

    @Test
    fun solidWhiteBubbleProducesNonEmptyMask() {
        val bitmap = page()
        val canvas = Canvas(bitmap)
        val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(RectF(75f, 55f, 245f, 165f), 28f, 28f, bubble)
        drawText(canvas)

        val (mask, report) = TextCleaningPipeline.buildMaskWithText(
            bitmap, listOf(TextCleaningPipeline.TextBox(Rect(98, 88, 211, 123), "HELLO"))
        )
        try {
            assertTrue("Solid bubble text should produce a mask", report.maskedPixels > 0)
            assertTrue("At least one bubble should be accepted", report.acceptedBubbles > 0)
        } finally {
            mask.recycle()
            bitmap.recycle()
        }
    }

    @Test
    fun outlinedTransparentBubbleProducesNonEmptyMask() {
        val bitmap = page()
        val canvas = Canvas(bitmap)
        val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        canvas.drawRoundRect(RectF(75f, 55f, 245f, 165f), 28f, 28f, outline)
        drawText(canvas)

        val (mask, report) = TextCleaningPipeline.buildMaskWithText(
            bitmap, listOf(TextCleaningPipeline.TextBox(Rect(98, 88, 211, 123), "HELLO"))
        )
        try {
            assertTrue("Outlined bubble text should produce a mask", report.maskedPixels > 0)
            assertTrue("Transparent bubble should be accepted", report.acceptedBubbles > 0)
        } finally {
            mask.recycle()
            bitmap.recycle()
        }
    }

    @Test
    fun koreanSoundEffectOutsideBubbleIsPreserved() {
        val bitmap = page()
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 30f
        }
        canvas.drawText("쾅", 105f, 115f, paint)

        val (mask, report) = TextCleaningPipeline.buildMaskWithText(
            bitmap, listOf(TextCleaningPipeline.TextBox(Rect(95, 80, 145, 125), "쾅"))
        )
        try {
            assertEquals("Korean SFX must remain untouched", 0, report.maskedPixels)
            assertEquals(1, report.preservedOutside)
        } finally {
            mask.recycle()
            bitmap.recycle()
        }
    }

    @Test
    fun englishSoundEffectOutsideBubbleIsPreserved() {
        val bitmap = page()
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 30f
        }
        canvas.drawText("BOOM", 90f, 115f, paint)
        val (mask, report) = TextCleaningPipeline.buildMaskWithText(
            bitmap, listOf(TextCleaningPipeline.TextBox(Rect(82, 80, 165, 125), "BOOM"))
        )
        try {
            assertEquals("Outside-bubble English lettering must be preserved", 0, report.maskedPixels)
            assertEquals(1, report.preservedOutside)
        } finally {
            mask.recycle()
            bitmap.recycle()
        }
    }

    @Test
    fun transparentBubbleMaskDoesNotEraseWholeTextRectangle() {
        val bitmap = page()
        val canvas = Canvas(bitmap)
        val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        canvas.drawRoundRect(RectF(75f, 55f, 245f, 165f), 28f, 28f, outline)
        drawText(canvas)
        val textBox = Rect(98, 88, 211, 123)
        val (mask, report) = TextCleaningPipeline.buildMaskWithText(
            bitmap, listOf(TextCleaningPipeline.TextBox(textBox, "HELLO"))
        )
        try {
            val rectangleArea = textBox.width() * textBox.height()
            assertTrue("Text glyphs should be masked", report.maskedPixels > 0)
            assertTrue("Transparent bubble artwork must not be wiped with the entire OCR rectangle",
                report.maskedPixels < rectangleArea / 2)
        } finally {
            mask.recycle()
            bitmap.recycle()
        }
    }

    @Test
    fun botWhiteBackgroundFallbackMasksDarkGlyphsWithoutPaintingWholeBox() {
        val bitmap = page()
        val canvas = Canvas(bitmap)
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        canvas.drawRoundRect(RectF(65f, 45f, 255f, 175f), 24f, 24f, white)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 27f }
        canvas.drawText("HELLO", 103f, 116f, textPaint)

        // Deliberately broad OCR box reaches outside the bubble, forcing the
        // conservative fallback path rather than relying on bubble classification.
        val box = Rect(98, 88, 211, 123)
        val (mask, report) = TextCleaningPipeline.buildMaskWithText(
            bitmap, listOf(TextCleaningPipeline.TextBox(box, "HELLO"))
        )
        try {
            assertTrue("Bot fallback should recover dark glyph pixels", report.maskedPixels > 0)
            assertTrue("Fallback must not paint the complete OCR rectangle", report.maskedPixels < box.width() * box.height())
        } finally {
            mask.recycle()
            bitmap.recycle()
        }
    }

    @Test
    fun blankPageWithNoOcrBoxesDoesNotCreateMask() {
        val bitmap = page()
        val (mask, report) = TextCleaningPipeline.buildMaskWithText(bitmap, emptyList())
        try {
            assertEquals(0, report.maskedPixels)
            assertEquals(0, report.acceptedBubbles)
        } finally {
            mask.recycle()
            bitmap.recycle()
        }
    }
}
