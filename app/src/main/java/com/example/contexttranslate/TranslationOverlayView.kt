package com.example.contexttranslate

import android.content.Context
import android.graphics.*
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class TranslatedBlock(
    val rect: Rect,
    val translatedText: String,
    val bgColor: Int,
    val textColor: Int,
    val isBold: Boolean = false,
    val estimatedLineHeight: Float = 0f,
    val isSpeechBubble: Boolean = true,
    val isCentered: Boolean = true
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
    private var textScale: Float = 1.0f

    // Cache layout đã tính toán để tránh chạy lại tìm kiếm nhị phân mỗi lần onDraw
    private var cachedDraws: List<DrawItem> = emptyList()
    private var layoutDirty: Boolean = true
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0

    private data class PreparedLayout(
        val block: TranslatedBlock,
        val rect: RectF,
        val availWidth: Int,
        val availHeight: Int,
        val align: Layout.Alignment,
        val typeface: Typeface,
        val fitSize: Float,
        val layout: StaticLayout
    )

    private data class DrawItem(
        val rect: RectF,
        val bgColor: Int,
        val textColor: Int,
        val typeface: Typeface,
        val textSize: Float,
        val cornerRadius: Float,
        val dx: Float,
        val dy: Float,
        val layout: StaticLayout
    )

    init {
        alpha = 1f
        isClickable = true
    }

    fun setTextScale(scale: Float) {
        val clamped = scale.coerceIn(0.6f, 1.5f)
        if (clamped != textScale) {
            textScale = clamped
            layoutDirty = true
            invalidate()
        }
    }

    fun setBaseTypeface(typeface: Typeface) {
        if (typeface != baseTypeface) {
            baseTypeface = typeface
            layoutDirty = true
            invalidate()
        }
    }

    fun updateBlocks(newBlocks: List<TranslatedBlock>) {
        blocks = newBlocks
        layoutDirty = true
        invalidate()
    }

    fun clear() {
        blocks = emptyList()
        cachedDraws = emptyList()
        layoutDirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != lastWidth || h != lastHeight) {
            lastWidth = w
            lastHeight = h
            layoutDirty = true
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (blocks.isEmpty()) return

        if (layoutDirty || width != lastWidth || height != lastHeight) {
            lastWidth = width
            lastHeight = height
            cachedDraws = prepareDrawItems(width.toFloat(), height.toFloat())
            layoutDirty = false
        }

        for (item in cachedDraws) {
            bgPaint.color = item.bgColor
            bgPaint.alpha = 255
            canvas.drawRoundRect(item.rect, item.cornerRadius, item.cornerRadius, bgPaint)

            val paint = item.layout.paint
            paint.color = item.textColor
            paint.alpha = 255
            paint.typeface = item.typeface
            paint.textSize = item.textSize

            canvas.save()
            // Nới nhẹ clipRect 2dp để không cắt dấu tiếng Việt hay nét chữ sát mép
            val clipPad = 2f * resources.displayMetrics.density
            val clipRect = RectF(item.rect).apply { inset(-clipPad, -clipPad) }
            canvas.clipRect(clipRect)
            canvas.translate(item.dx, item.dy)
            item.layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun prepareDrawItems(viewW: Float, viewH: Float): List<DrawItem> {
        val density = resources.displayMetrics.density
        val padX = 3.5f * density
        val padY = 3.5f * density
        val innerPadX = 4.0f * density
        val innerPadY = 3.0f * density
        val minTextSize = 4.2f * density
        val maxTextSize = 38f * density

        val refLineHeights = blocks
            .filter { it.isSpeechBubble && it.estimatedLineHeight > 0f }
            .map { it.estimatedLineHeight }
            .sorted()
        val medianOrigHeight = if (refLineHeights.isNotEmpty()) {
            refLineHeights[refLineHeights.size / 2]
        } else {
            0f
        }

        val narrowThreshold = 88f * density
        val initial = blocks.mapIndexed { idx, block ->
            val isNarrow = block.rect.width() < narrowThreshold
            val effPadX = if (isNarrow) 4.5f * density else padX
            val effInnerPadX = if (isNarrow) 2.5f * density else innerPadX

            // Giới hạn phần nới lề để không lấn sang bóng thoại kế bên
            var maxLeftPad = effPadX
            var maxRightPad = effPadX
            var maxTopPad = padY
            var maxBottomPad = padY
            for (j in blocks.indices) {
                if (j == idx) continue
                val other = blocks[j].rect
                val yOverlap = other.bottom > block.rect.top && other.top < block.rect.bottom
                if (yOverlap) {
                    if (other.right <= block.rect.left) {
                        maxLeftPad = min(maxLeftPad, ((block.rect.left - other.right) * 0.45f).coerceAtLeast(0f))
                    } else if (other.left >= block.rect.right) {
                        maxRightPad = min(maxRightPad, ((other.left - block.rect.right) * 0.45f).coerceAtLeast(0f))
                    }
                }
                val xOverlap = other.right > block.rect.left && other.left < block.rect.right
                if (xOverlap) {
                    if (other.bottom <= block.rect.top) {
                        maxTopPad = min(maxTopPad, ((block.rect.top - other.bottom) * 0.45f).coerceAtLeast(0f))
                    } else if (other.top >= block.rect.bottom) {
                        maxBottomPad = min(maxBottomPad, ((other.top - block.rect.bottom) * 0.45f).coerceAtLeast(0f))
                    }
                }
            }

            val r = RectF(
                (block.rect.left - maxLeftPad).coerceAtLeast(0f),
                (block.rect.top - maxTopPad).coerceAtLeast(0f),
                (block.rect.right + maxRightPad).coerceAtMost(viewW),
                (block.rect.bottom + maxBottomPad).coerceAtMost(viewH)
            )

            val availW = (r.width() - effInnerPadX * 2f).toInt().coerceAtLeast(24)
            val availH = (r.height() - innerPadY * 2f).toInt().coerceAtLeast(16)
            val align = if (block.isCentered) {
                Layout.Alignment.ALIGN_CENTER
            } else {
                Layout.Alignment.ALIGN_NORMAL
            }
            val tf = Typeface.create(
                baseTypeface,
                if (block.isBold) Typeface.BOLD else Typeface.NORMAL
            )
            val areaEstimate = sqrt((availW * availH).toDouble()).toFloat() * 0.35f
            val targetHi = when {
                block.estimatedLineHeight > 0f -> max(block.estimatedLineHeight * 1.18f, areaEstimate)
                medianOrigHeight > 0f && block.isSpeechBubble -> max(medianOrigHeight * 1.14f, areaEstimate)
                else -> areaEstimate
            }.coerceIn(minTextSize, maxTextSize)

            val (size, layout) = fitTextLayout(
                text = block.translatedText,
                typeface = tf,
                availWidth = availW,
                availHeight = availH,
                align = align,
                minSize = minTextSize,
                maxSize = targetHi
            )
            PreparedLayout(block, r, availW, availH, align, tf, size, layout)
        }

        val bubbleSizes = initial
            .filter { it.block.isSpeechBubble }
            .map { it.fitSize }
            .sorted()
        val medianBubbleSize = if (bubbleSizes.size >= 2) {
            bubbleSizes[bubbleSizes.size / 2]
        } else {
            0f
        }

        return initial.map { item ->
            val block = item.block
            val drawRect = RectF(item.rect)

            val desiredSize = (if (block.isSpeechBubble && medianBubbleSize > 0f && item.fitSize > medianBubbleSize * 1.28f) {
                medianBubbleSize * 1.25f
            } else {
                item.fitSize
            }) * textScale

            // Không cho textScale làm chữ phình vượt quá cỡ tối đa thực sự vừa khung (item.fitSize)
            val finalSize = min(desiredSize, item.fitSize).coerceAtLeast(minTextSize * 0.85f)

            var finalLayout = if (finalSize < item.fitSize - 0.5f || textScale != 1.0f) {
                buildLayout(
                    block.translatedText,
                    item.typeface,
                    finalSize,
                    item.availWidth,
                    item.align
                )
            } else {
                item.layout
            }

            var actualSize = finalSize
            // Nếu chữ vẫn vượt chiều cao khung khả dụng, co lại thêm để không tràn ra ngoài bóng thoại
            if (finalLayout.height > item.availHeight) {
                val (refitSize, refitLayout) = fitTextLayout(
                    text = block.translatedText,
                    typeface = item.typeface,
                    availWidth = item.availWidth,
                    availHeight = item.availHeight,
                    align = item.align,
                    minSize = minTextSize * 0.75f,
                    maxSize = finalSize
                )
                actualSize = refitSize
                finalLayout = refitLayout
            }

            // Tạo bản TextPaint riêng cho từng DrawItem để tránh dùng chung bị ghi đè textSize
            val itemPaint = TextPaint(textPaint).apply {
                typeface = item.typeface
                textSize = actualSize
                color = block.textColor or -0x1000000
                alpha = 255
            }
            finalLayout = buildLayout(
                block.translatedText,
                item.typeface,
                actualSize,
                item.availWidth,
                item.align,
                itemPaint
            )

            val minDim = min(drawRect.width(), drawRect.height())
            val corner = if (block.isSpeechBubble) {
                (minDim * 0.22f).coerceIn(6f * density, 22f * density)
            } else {
                (minDim * 0.12f).coerceIn(4f * density, 12f * density)
            }

            val dx = drawRect.left + (drawRect.width() - finalLayout.width) / 2f
            val dy = drawRect.top + (drawRect.height() - finalLayout.height) / 2f

            DrawItem(
                rect = drawRect,
                bgColor = block.bgColor or -0x1000000,
                textColor = block.textColor or -0x1000000,
                typeface = item.typeface,
                textSize = actualSize,
                cornerRadius = corner,
                dx = dx,
                dy = dy,
                layout = finalLayout
            )
        }
    }

    private fun fitTextLayout(
        text: String,
        typeface: Typeface,
        availWidth: Int,
        availHeight: Int,
        align: Layout.Alignment,
        minSize: Float,
        maxSize: Float
    ): Pair<Float, StaticLayout> {
        val words = text.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        var lo = minSize
        var hi = max(minSize, maxSize)
        var bestSize = minSize
        var bestLayout = buildLayout(text, typeface, minSize, availWidth, align)

        for (step in 0 until 12) {
            val mid = (lo + hi) * 0.5f
            val layout = buildLayout(text, typeface, mid, availWidth, align)
            textPaint.textSize = mid
            textPaint.typeface = typeface
            val maxWordWidth = words.maxOfOrNull { textPaint.measureText(it) } ?: 0f
            val maxLineWidth = (0 until layout.lineCount)
                .maxOfOrNull { layout.getLineWidth(it) } ?: 0f

            val fits = layout.height <= availHeight &&
                    maxWordWidth <= availWidth &&
                    maxLineWidth <= availWidth + 1f
            if (fits) {
                bestSize = mid
                bestLayout = layout
                lo = mid
            } else {
                hi = mid
            }
            if (hi - lo < 0.4f) break
        }
        return bestSize to bestLayout
    }

    private fun buildLayout(
        text: String,
        typeface: Typeface,
        textSize: Float,
        availWidth: Int,
        align: Layout.Alignment,
        paint: TextPaint = textPaint
    ): StaticLayout {
        paint.typeface = typeface
        paint.textSize = textSize
        val builder = StaticLayout.Builder
            .obtain(text, 0, text.length, paint, availWidth)
            .setAlignment(align)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setLineSpacing(0f, 1.08f)
            .setIncludePad(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
        }
        return builder.build()
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
