package com.example.contexttranslate

import android.content.Context
import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

data class TranslatedBlock(
    val rect: Rect,
    val translatedText: String,
    val bgColor: Int,
    val textColor: Int,
    val isBold: Boolean = false
)

class TranslationOverlayView(context: Context) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        alpha = 255
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        alpha = 255
    }
    private var blocks: List<TranslatedBlock> = emptyList()
    private var baseTypeface: Typeface = Typeface.SANS_SERIF

    init {
        alpha = 1f
        isClickable = true
    }

    fun setBaseTypeface(typeface: Typeface) {
        baseTypeface = typeface
        postInvalidate()
    }

    fun updateBlocks(newBlocks: List<TranslatedBlock>) {
        blocks = newBlocks
        postInvalidate()
    }

    fun clear() {
        blocks = emptyList()
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (block in blocks) {
            val r = RectF(block.rect)
            r.inset(-6f, -4f)

            bgPaint.color = block.bgColor or -0x1000000
            bgPaint.alpha = 255
            canvas.drawRoundRect(r, 8f, 8f, bgPaint)

            textPaint.color = block.textColor or -0x1000000
            textPaint.alpha = 255
            textPaint.typeface = Typeface.create(
                baseTypeface,
                if (block.isBold) Typeface.BOLD else Typeface.NORMAL
            )

            val availWidth = (r.width() - 8f).toInt().coerceAtLeast(36)
            val availHeight = (r.height() - 4f).toInt().coerceAtLeast(18)

            // Giới hạn cỡ chữ hợp lý theo diện tích khung, tránh chữ 1 từ bị phóng khổng lồ
            val areaScale = Math.sqrt((availWidth * availHeight).toDouble()).toFloat() * 0.28f
            var textSize = areaScale.coerceIn(13f, 40f)

            val align = if (block.translatedText.length <= 45 && !block.translatedText.contains("\n")) {
                Layout.Alignment.ALIGN_CENTER
            } else {
                Layout.Alignment.ALIGN_NORMAL
            }

            // Tìm từ dài nhất để đảm bảo không bị bẻ đôi giữa từ (ví dụ: MONKE / Y)
            val words = block.translatedText.split(Regex("\\s+")).filter { it.isNotEmpty() }

            var layout: StaticLayout
            do {
                textPaint.textSize = textSize
                val maxWordWidth = words.maxOfOrNull { textPaint.measureText(it) } ?: 0f
                layout = StaticLayout.Builder
                    .obtain(block.translatedText, 0, block.translatedText.length, textPaint, availWidth)
                    .setAlignment(align)
                    .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                    .setIncludePad(false)
                    .build()

                val fitsHeight = layout.height <= availHeight + 2
                val fitsWords = maxWordWidth <= availWidth
                if ((fitsHeight && fitsWords) || textSize <= 9.5f) break
                textSize -= 1.0f
            } while (true)

            canvas.save()
            // Cắt gọn trong khung để không bao giờ tràn đè lên đoạn kế cận
            canvas.clipRect(r)
            val dy = r.top + (r.height() - layout.height) / 2f
            canvas.translate(r.left + 4f, dy.coerceAtLeast(r.top))
            layout.draw(canvas)
            canvas.restore()
        }
    }
}