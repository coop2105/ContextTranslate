package com.example.contexttranslate

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Một từ/cụm từ nhận diện được bởi ML Kit Text Recognition kèm câu ngữ cảnh và tọa độ trên màn hình.
 */
data class LensWordElement(
    val word: String,
    val sentence: String,
    val boundingBox: Rect
)

/**
 * Kết quả dịch 1 từ trong câu ngữ cảnh.
 */
data class LensTranslationResult(
    val wordMeaning: String,
    val sentenceTranslation: String
)

/**
 * Bộ phân biệt chạm 1 lần (bật chế độ Google Ống kính) và chạm đúp (dịch toàn bộ màn hình)
 * để gắn vào sự kiện click của bong bóng nổi trong ScreenTranslateService.
 */
class BubbleTapDetector(
    private val doubleTapTimeoutMs: Long = 280L,
    private val onSingleTap: () -> Unit,
    private val onDoubleTap: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var lastTapTime = 0L
    private var pendingSingleTap: Runnable? = null

    fun onTap() {
        val now = System.currentTimeMillis()
        if (now - lastTapTime <= doubleTapTimeoutMs) {
            pendingSingleTap?.let { handler.removeCallbacks(it) }
            pendingSingleTap = null
            lastTapTime = 0L
            onDoubleTap()
        } else {
            lastTapTime = now
            val runnable = Runnable {
                pendingSingleTap = null
                onSingleTap()
            }
            pendingSingleTap = runnable
            handler.postDelayed(runnable, doubleTapTimeoutMs)
        }
    }

    fun cancel() {
        pendingSingleTap?.let { handler.removeCallbacks(it) }
        pendingSingleTap = null
        lastTapTime = 0L
    }
}

/**
 * Lớp phủ kiểu Google Ống kính:
 * - Hiện khung mờ quanh các từ nhận diện được.
 * - Chạm từ nào -> gọi [onLookupWord] (tái sử dụng cache theo câu nếu đã dịch câu đó).
 * - Hiện popup ngay trên/dưới từ: Từ -> Nghĩa từ, câu gốc, câu dịch và nút "+ Anki".
 * - Nút "+ Anki" gọi [onSaveAnki] với đúng định dạng:
 *     Front: từ đơn + "<br>" + câu chưa dịch (in đậm từ đó)
 *     Back : nghĩa từ + "<br>" + câu dịch hoàn chỉnh
 * - Chạm vào vùng trống hoặc nút ✕ để đóng lớp phủ.
 */
class LensOverlayHelper(
    private val context: Context,
    private val windowManager: WindowManager
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootOverlay: FrameLayout? = null
    private var popupView: LinearLayout? = null
    private var currentWords: List<LensWordElement> = emptyList()
    private var selectedWord: LensWordElement? = null
    private val sentenceCache = mutableMapOf<String, String>()

    private var onLookupWord: ((
        element: LensWordElement,
        cachedSentenceTranslation: String?,
        onResult: (LensTranslationResult) -> Unit,
        onError: (String) -> Unit
    ) -> Unit)? = null

    private var onSaveAnki: ((frontHtml: String, backHtml: String) -> Unit)? = null

    val isShowing: Boolean
        get() = rootOverlay != null

    fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * context.resources.displayMetrics.density

    /**
     * Hiển thị lớp phủ Google Ống kính trên màn hình hiện tại.
     */
    fun show(
        words: List<LensWordElement>,
        onLookupWord: (
            element: LensWordElement,
            cachedSentenceTranslation: String?,
            onResult: (LensTranslationResult) -> Unit,
            onError: (String) -> Unit
        ) -> Unit,
        onSaveAnki: (frontHtml: String, backHtml: String) -> Unit
    ) {
        dismiss()
        if (words.isEmpty()) {
            Toast.makeText(context, "Không nhận diện được chữ nào trên màn hình", Toast.LENGTH_SHORT).show()
            return
        }

        this.currentWords = words
        this.selectedWord = null
        this.onLookupWord = onLookupWord
        this.onSaveAnki = onSaveAnki
        this.sentenceCache.clear()

        val container = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#33000000"))
        }

        val highlightCanvas = WordHighlightView(context)
        container.addView(
            highlightCanvas,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // Thanh hướng dẫn + nút đóng ở trên cùng
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60F172A"))
                cornerRadius = dpf(24f)
            }
        }
        topBar.addView(
            TextView(context).apply {
                text = "Chạm vào từ để dịch"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(10) }
        )
        topBar.addView(TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FFE600"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { dismiss() }
        })

        val topBarParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dp(44) }
        container.addView(topBar, topBarParams)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        rootOverlay = container
        windowManager.addView(container, params)
    }

    fun dismiss() {
        removePopup()
        rootOverlay?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        rootOverlay = null
        selectedWord = null
        currentWords = emptyList()
    }

    private fun removePopup() {
        val parent = rootOverlay ?: return
        popupView?.let { parent.removeView(it) }
        popupView = null
    }

    private fun findWordAt(x: Float, y: Float): LensWordElement? {
        val pad = dp(6)
        // Ưu tiên khớp chính xác hộp bao trước
        return currentWords.firstOrNull { el ->
            val r = el.boundingBox
            x >= r.left - pad && x <= r.right + pad &&
                    y >= r.top - pad && y <= r.bottom + pad
        }
    }

    private fun showPopupForWord(element: LensWordElement) {
        val parent = rootOverlay ?: return
        removePopup()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dpf(16f)
                setStroke(dp(2), Color.parseColor("#0047AB"))
            }
            elevation = dpf(8f)
        }

        // Dòng tiêu đề: từ đơn + nút đóng
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val wordTitle = TextView(context).apply {
            text = element.word
            setTextColor(Color.parseColor("#0047AB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        headerRow.addView(
            wordTitle,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        headerRow.addView(TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(2), dp(4), dp(2))
            setOnClickListener { removePopup() }
        })
        card.addView(headerRow)

        val meaningTv = TextView(context).apply {
            text = "Đang dịch..."
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(6))
        }
        card.addView(meaningTv)

        val originalSentenceTv = TextView(context).apply {
            text = buildHighlightedSpannable(element.word, element.sentence)
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 0, 0, dp(4))
        }
        card.addView(originalSentenceTv)

        val translatedSentenceTv = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        card.addView(translatedSentenceTv)

        val saveAnkiBtn = TextView(context).apply {
            text = "+ Anki"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            isEnabled = false
            alpha = 0.5f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFE600"))
                cornerRadius = dpf(10f)
            }
        }
        card.addView(
            saveAnkiBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        val screenH = parent.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val placeBelow = element.boundingBox.centerY() < screenH / 2
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            if (placeBelow) Gravity.BOTTOM else Gravity.TOP
        ).apply {
            leftMargin = dp(16)
            rightMargin = dp(16)
            if (placeBelow) bottomMargin = dp(32) else topMargin = dp(92)
        }

        popupView = card
        parent.addView(card, params)

        val cached = sentenceCache[element.sentence]
        val lookup = onLookupWord ?: return
        lookup(
            element,
            cached,
            { result ->
                mainHandler.post {
                    if (popupView !== card) return@post
                    if (result.sentenceTranslation.isNotBlank()) {
                        sentenceCache[element.sentence] = result.sentenceTranslation
                    }
                    meaningTv.text = result.wordMeaning
                    if (result.sentenceTranslation.isNotBlank()) {
                        translatedSentenceTv.text = result.sentenceTranslation
                        translatedSentenceTv.visibility = View.VISIBLE
                    }
                    saveAnkiBtn.isEnabled = true
                    saveAnkiBtn.alpha = 1f
                    saveAnkiBtn.setOnClickListener {
                        val frontHtml = buildAnkiFrontHtml(element.word, element.sentence)
                        val backHtml = buildAnkiBackHtml(result.wordMeaning, result.sentenceTranslation)
                        onSaveAnki?.invoke(frontHtml, backHtml)
                        saveAnkiBtn.text = "Đã lưu Anki"
                        saveAnkiBtn.isEnabled = false
                        saveAnkiBtn.alpha = 0.7f
                    }
                }
            },
            { errorMsg ->
                mainHandler.post {
                    if (popupView !== card) return@post
                    meaningTv.text = "Lỗi: $errorMsg"
                    meaningTv.setTextColor(Color.parseColor("#B91C1C"))
                }
            }
        )
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    /**
     * Mặt trước thẻ Anki:
     *   Dòng 1: từ đơn vừa chạm
     *   Dòng 2: câu ngữ cảnh chưa dịch (in đậm từ đó)
     */
    private fun buildAnkiFrontHtml(word: String, sentence: String): String {
        val escWord = escapeHtml(word)
        val escSentence = escapeHtml(sentence)
        val pattern = Regex("(?<!\\p{L})${Regex.escape(escWord)}(?!\\p{L})", RegexOption.IGNORE_CASE)
        val highlighted = if (pattern.containsMatchIn(escSentence)) {
            pattern.replace(escSentence) { "<b>${it.value}</b>" }
        } else {
            escSentence.replace(escWord, "<b>$escWord</b>", ignoreCase = true)
        }
        return "$escWord<br>$highlighted"
    }

    /**
     * Mặt sau thẻ Anki:
     *   Dòng 1: nghĩa của từ trong đúng ngữ cảnh
     *   Dòng 2: câu dịch hoàn chỉnh
     */
    private fun buildAnkiBackHtml(wordMeaning: String, sentenceTranslation: String): String {
        val escMeaning = escapeHtml(wordMeaning)
        val escSentence = escapeHtml(sentenceTranslation)
        return if (escSentence.isNotBlank()) {
            "<b>$escMeaning</b><br>$escSentence"
        } else {
            "<b>$escMeaning</b>"
        }
    }

    private fun buildHighlightedSpannable(word: String, sentence: String): SpannableString {
        val spannable = SpannableString(sentence)
        val pattern = Regex("(?<!\\p{L})${Regex.escape(word)}(?!\\p{L})", RegexOption.IGNORE_CASE)
        var matched = false
        for (m in pattern.findAll(sentence)) {
            spannable.setSpan(
                StyleSpan(Typeface.BOLD),
                m.range.first,
                m.range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            matched = true
        }
        if (!matched) {
            val idx = sentence.indexOf(word, ignoreCase = true)
            if (idx >= 0) {
                spannable.setSpan(
                    StyleSpan(Typeface.BOLD),
                    idx,
                    idx + word.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return spannable
    }

    /**
     * View vẽ khung mờ quanh các từ nhận diện được và bắt thao tác chạm.
     */
    private inner class WordHighlightView(context: Context) : View(context) {
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38FFFFFF")
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#99FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = dpf(1f)
        }
        private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#66FFE600")
            style = Paint.Style.FILL
        }
        private val selectedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFE600")
            style = Paint.Style.STROKE
            strokeWidth = dpf(2f)
        }
        private val rectF = RectF()
        private val winLoc = IntArray(2)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            getLocationOnScreen(winLoc)
            val offsetX = winLoc[0].toFloat()
            val offsetY = winLoc[1].toFloat()
            val r = dpf(4f)
            currentWords.forEach { el ->
                val b = el.boundingBox
                rectF.set(
                    b.left - offsetX,
                    b.top - offsetY,
                    b.right - offsetX,
                    b.bottom - offsetY
                )
                if (el === selectedWord) {
                    canvas.drawRoundRect(rectF, r, r, selectedPaint)
                    canvas.drawRoundRect(rectF, r, r, selectedBorderPaint)
                } else {
                    canvas.drawRoundRect(rectF, r, r, boxPaint)
                    canvas.drawRoundRect(rectF, r, r, borderPaint)
                }
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                getLocationOnScreen(winLoc)
                val screenX = event.x + winLoc[0]
                val screenY = event.y + winLoc[1]
                val hit = findWordAt(screenX, screenY)
                if (hit != null) {
                    selectedWord = hit
                    invalidate()
                    showPopupForWord(hit)
                } else {
                    // Chạm vào vùng trống không có chữ -> thoát chế độ Ống kính
                    dismiss()
                }
                return true
            }
            return true
        }
    }
}
