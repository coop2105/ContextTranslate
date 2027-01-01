package com.example.contexttranslate

import android.app.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class ScreenTranslateService : Service() {
    companion object {
        const val ACTION_START = "START"
        const val ACTION_STOP = "STOP"
        const val ACTION_RELOAD_FONT = "RELOAD_FONT"
        const val ACTION_RELOAD_SETTINGS = "RELOAD_SETTINGS"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_API_KEY = "api_key"
        const val EXTRA_SOURCE_LANG = "source_lang"
        const val EXTRA_TARGET_LANG = "target_lang"
        const val EXTRA_GLOSSARY = "glossary"
        const val EXTRA_TRANSLATE_MODE = "translate_mode"
        const val EXTRA_AI_PROVIDER = "ai_provider"
        const val EXTRA_CUSTOM_BASE_URL = "custom_base_url"
        const val EXTRA_CUSTOM_MODEL = "custom_model"

        const val PREF_SETTINGS = "context_translate_settings"
        const val KEY_FONT_MODE = "font_mode"
        const val KEY_FONT_NAME = "font_name"
        const val KEY_TEXT_SCALE = "text_scale"
        const val KEY_API_KEY = "saved_api_key"
        const val KEY_SOURCE_LANG = "saved_source_lang"
        const val KEY_TARGET_LANG = "saved_target_lang"
        const val KEY_TRANSLATE_MODE = "translate_mode"
        const val KEY_AI_PROVIDER = "ai_provider"
        const val KEY_CUSTOM_BASE_URL = "custom_base_url"
        const val KEY_CUSTOM_MODEL = "custom_model"
        const val CUSTOM_FONT_DIR = "custom_fonts"
        const val LENS_ANKI_FILE = "lens_anki_cards.tsv"

        const val MODE_AI = "ai"
        const val MODE_STANDARD = "standard"

        private const val CHANNEL_ID = "context_translate_channel"
        private const val NOTIFICATION_ID = 1001
        private const val OCR_MAX_WIDTH = 720
        private val DARK_TEXT_COLOR = Color.parseColor("#111111")
        private val BUBBLE_BG_COLOR = Color.parseColor("#0047AB")
        private val BUBBLE_STROKE_COLOR = Color.parseColor("#FFE600")

        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val VIET_DIACRITICS = Regex(
            "[ăâđêôơưĂÂĐÊÔƠƯáàảãạấầẩẫậắằẳẵặéèẻẽẹếềểễệíìỉĩịóòỏõọốồổỗộớờởỡợúùủũụứừửữựýỳỷỹỵ]"
        )

        @Volatile
        var isRunning: Boolean = false
            private set

        var onRunningStateChanged: ((Boolean) -> Unit)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val memory = ContextMemoryManager(15)
    private val translator = GeminiTranslator(memory)

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private var overlayView: TranslationOverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var bubbleView: ImageButton? = null

    private val lensOverlay by lazy { LensOverlayHelper(this, wm) }
    private val bubbleTapDetector by lazy {
        BubbleTapDetector(
            doubleTapTimeoutMs = 280L,
            onSingleTap = { onBubbleSingleTap() },
            onDoubleTap = { onBubbleDoubleTap() }
        )
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var cachedRecognizer: TextRecognizer? = null
    private var cachedRecognizerLang: String = ""

    private var apiKey: String = ""
    private var sourceLang: String = "Tiếng Anh"
    private var targetLang: String = "Tiếng Việt"
    private var translateMode: String = MODE_AI
    private var aiProvider: AiProvider = AiProvider.AUTO
    private var customBaseUrl: String = ""
    private var customModel: String = ""

    private var isTranslating = false
    private var isOverlayVisible = false

    private data class RawBlock(
        val rect: Rect,
        val text: String,
        val bgColor: Int,
        val textColor: Int,
        val bgLum: Double,
        val isBold: Boolean,
        val estimatedLineHeight: Float,
        val isUniformBg: Boolean
    )

    private data class BlockStyle(
        val bgColor: Int,
        val textColor: Int,
        val bgLum: Double,
        val isBold: Boolean,
        val isUniformBg: Boolean
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences(PREF_SETTINGS, Context.MODE_PRIVATE)
        memory.attach(this)
        loadPrefsIntoFields()
        createNotificationChannel()

        translator.onModelChanged = { oldModel, newModel, reason ->
            mainHandler.post {
                val msg = if (oldModel == null) {
                    "Đang dùng model: $newModel"
                } else {
                    val suffix = if (!reason.isNullOrBlank()) " ($reason)" else ""
                    "Chuyển model: $oldModel → $newModel$suffix"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                updateNotificationText(newModel)
            }
        }

        translator.onStatusMessage = { msg ->
            mainHandler.post {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadPrefsIntoFields() {
        apiKey = prefs.getString(KEY_API_KEY, "").orEmpty()
        sourceLang = prefs.getString(KEY_SOURCE_LANG, "Tiếng Anh") ?: "Tiếng Anh"
        targetLang = prefs.getString(KEY_TARGET_LANG, "Tiếng Việt") ?: "Tiếng Việt"
        translateMode = prefs.getString(KEY_TRANSLATE_MODE, MODE_AI) ?: MODE_AI
        aiProvider = AiProvider.fromName(prefs.getString(KEY_AI_PROVIDER, AiProvider.AUTO.name))
        customBaseUrl = prefs.getString(KEY_CUSTOM_BASE_URL, "").orEmpty()
        customModel = prefs.getString(KEY_CUSTOM_MODEL, "").orEmpty()
    }

    private fun applyIncomingSettings(intent: Intent?) {
        intent ?: return
        intent.getStringExtra(EXTRA_API_KEY)?.let { apiKey = it }
        intent.getStringExtra(EXTRA_SOURCE_LANG)?.let { sourceLang = it }
        intent.getStringExtra(EXTRA_TARGET_LANG)?.let { targetLang = it }
        intent.getStringExtra(EXTRA_TRANSLATE_MODE)?.let { translateMode = it }
        intent.getStringExtra(EXTRA_AI_PROVIDER)?.let { aiProvider = AiProvider.fromName(it) }
        intent.getStringExtra(EXTRA_CUSTOM_BASE_URL)?.let { customBaseUrl = it }
        intent.getStringExtra(EXTRA_CUSTOM_MODEL)?.let { customModel = it }
        if (intent.getStringExtra(EXTRA_GLOSSARY) != null) {
            memory.reloadGlossaryFromPrefs()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_FONT -> {
                applySavedFont()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_SETTINGS -> {
                applyIncomingSettings(intent)
                memory.reloadGlossaryFromPrefs()
                updateNotificationText(currentModelLabel())
                return START_NOT_STICKY
            }
        }

        loadPrefsIntoFields()
        applyIncomingSettings(intent)
        memory.reloadGlossaryFromPrefs()

        val startModel = currentModelLabel()
        val notif = buildNotification(startModel)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: return START_NOT_STICKY
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        } ?: return START_NOT_STICKY

        cleanupProjectionAndViews()
        setupProjection(resultCode, data)
        setupOverlayAndBubble()
        applySavedFont()
        updateRunningState(true)

        Toast.makeText(this, "Bật dịch với: $startModel", Toast.LENGTH_SHORT).show()
        return START_NOT_STICKY
    }

    private fun currentModelLabel(): String =
        translator.getCurrentModel(translateMode, aiProvider, apiKey, customModel)

    private fun buildNotification(model: String): Notification {
        val stopIntent = Intent(this, ScreenTranslateService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ContextTranslate ($model)")
            .setContentText("Chạm 1 lần: Ống kính · Chạm đúp: Dịch toàn bộ ($sourceLang → $targetLang)")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .addAction(0, "Tắt bong bóng", stopPending)
            .setOngoing(true)
            .build()
    }

    private fun updateNotificationText(model: String) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(model))
        } catch (_: Exception) {}
    }

    private fun updateRunningState(running: Boolean) {
        isRunning = running
        mainHandler.post { onRunningStateChanged?.invoke(running) }
    }

    private fun getRecognizer(lang: String): TextRecognizer {
        if (cachedRecognizer != null && cachedRecognizerLang == lang) {
            return cachedRecognizer!!
        }
        try { cachedRecognizer?.close() } catch (_: Exception) {}

        return when (lang) {
            "Tiếng Nhật" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "Tiếng Hàn" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            "Tiếng Trung" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }.also {
            cachedRecognizer = it
            cachedRecognizerLang = lang
        }
    }

    private fun Char.isCjk(): Boolean =
        code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF

    private fun Char.isJapanese(): Boolean =
        isCjk() || code in 0x3040..0x30FF || code in 0x31F0..0x31FF

    private fun Char.isKorean(): Boolean =
        code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F

    private fun Char.isArabic(): Boolean = code in 0x0600..0x06FF

    private val URL_LIKE_REGEX = Regex(
        "(?i)(https?://|www\\.|\\b[a-z0-9-]+\\.(com|org|net|jp|vn|io|co|me|tv|cc|info|xyz|app|dev|site|shop|shueis)\\b|[a-z0-9]{3,}\\.[a-z0-9]{2,}\\.{2,}|[a-z0-9]+\\.[a-z0-9]+/)"
    )

    private val LEADING_NOISE_REGEX = Regex("^[|\\/]+\\s+(?=[A-Za-z])")
    private val STANDALONE_SLASH_REGEX = Regex("(^|\\s)[|\\/]+(\\s|$)")
    private val READER_HINT_REGEX = Regex("(?i)(read\\s+right\\s+to\\s+left|read\\s+this\\s+way|this\\s+way|kthis|this\\s*[<>]|đọc\\s+từ\\s+phải\\s+qua\\s+trái)")
    private val REPEAT_CHAR_REGEX = Regex("([a-zA-Z])\\1{2,}")
    private val VOWEL_REGEX = Regex("[aeiouyAEIOUY]")
    private val COMMON_SFX_SET = setOf(
        "sfx", "lan", "ggr", "grr", "grrr", "klak", "fwump", "slump", "sploosh",
        "whrrr", "whoooo", "shnrrr", "sanrrr", "wonk", "bam", "pow", "thud",
        "crash", "boom", "whoosh", "swish", "zap", "creak", "drip", "thump",
        "har", "hahar", "harhar", "harharhar", "harnarhar", "marnar", "glug",
        "smirk", "shunk", "chunk", "tada", "arrgh", "aaargh", "rrooar", "rrooarr"
    )
    private val LAUGH_SFX_REGEX = Regex("^(h[aeo]r?|ha|he|ho|ar+g*h?|yeo+w+|glug)+$")
    private val SOCIAL_UI_REGEX = Regex(
        "(?i)(tìm\\s*kiếm\\s*:|thêm\\s*bình\\s*luận|bình\\s*luận\\s*$|xem\\s+\\d+\\s+câu\\s+trả\\s+lời|^\\s*trả\\s+lời\\s*$|^\\s*[·•]?\\s*tác\\s+giả\\s*$|^\\s*\\d+\\s*(giờ|gio|phút|phut|ngày|ngay|tuần|tuan|tháng|thang|năm|nam)(\\s+(trước|truoc|trả\\s+lời|ira\\s*\\d*))?\\s*$)"
    )
    private val LIKE_COUNT_ONLY_REGEX = Regex(
        "(?i)^[\\s♡♥vVoO0-9.,]+([kKmMbB]|gp|d|D)?$"
    )
    private val TRAILING_LIKE_NOISE_REGEX = Regex(
        "(?i)\\s+(?:[♡♥]\\s*)?\\d{1,3}(?:[.,]\\d{1,3})+\\s*(?:[kKmM]|gp|d|D)?\\s*$"
    )
    private val TRAILING_HEART_COUNT_REGEX = Regex(
        "(?i)\\s+[♡♥]\\s*\\d[\\d.,kKmM\\s]*(?:[dD])?$"
    )
    private val VIET_UI_BADGE_REGEX = Regex(
        "(?i)\\b(tác\\s*giả|trả\\s*lời|xem\\s+\\d+\\s+câu\\s+trả\\s+lời)\\b"
    )

    private fun isLikelySocialUiNoise(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (SOCIAL_UI_REGEX.containsMatchIn(trimmed)) return true
        // Số lượt tim/thích kèm ký tự icon OCR nhầm (vd: "V 55,3K", "0 287", "1.525 GP", "013,2K")
        if (trimmed.length <= 12 && LIKE_COUNT_ONLY_REGEX.matches(trimmed) && trimmed.any { it.isDigit() }) {
            return true
        }
        return false
    }

    private fun cleanOcrNoise(text: String): String {
        return text
            .replace(LEADING_NOISE_REGEX, "")
            .replace(STANDALONE_SLASH_REGEX, " ")
            .replace(TRAILING_HEART_COUNT_REGEX, "")
            .replace(TRAILING_LIKE_NOISE_REGEX, "")
            .replace(VIET_UI_BADGE_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim(' ', '<', '>', '|', '·', '•', '♡', '♥')
    }

    private fun isLikelySfx(text: String, isCjk: Boolean): Boolean {
        if (isCjk) return false
        val trimmed = text.trim()
        if (trimmed.contains(' ')) {
            val tokens = trimmed.split(MULTI_SPACE_REGEX)
                .map { it.filter { ch -> ch.isLetter() }.lowercase() }
                .filter { it.isNotEmpty() }
            if (tokens.size >= 2 && tokens.all {
                    it in COMMON_SFX_SET || LAUGH_SFX_REGEX.matches(it)
                }
            ) {
                return true
            }
            return false
        }
        val lettersOnly = trimmed.filter { it.isLetter() }
        if (lettersOnly.isEmpty()) return true
        val lower = lettersOnly.lowercase()
        if (lower in COMMON_SFX_SET) return true
        // Lặp 3 ký tự giống nhau liên tiếp: WMMMMMSM, SHNRRR, WHOOOO...
        if (REPEAT_CHAR_REGEX.containsMatchIn(lower)) return true
        // Không có nguyên âm và ngắn (2-8 ký tự): GGR, KLK, SHH, HMPF...
        if (lower.length in 3..8 && !VOWEL_REGEX.containsMatchIn(lower)) return true
        // Tỷ lệ ký tự lặp quá cao (từ dài >= 5 nhưng ít chữ cái khác nhau)
        if (lower.length >= 5 && lower.toSet().size.toFloat() / lower.length <= 0.45f) return true
        return false
    }

    private fun isLikelyUrlOrBarText(text: String, rect: Rect, screenHeight: Int): Boolean {
        val trimmed = text.trim()
        if (READER_HINT_REGEX.containsMatchIn(trimmed)) return true
        if (isLikelySocialUiNoise(trimmed)) return true
        // Trong vùng thanh địa chỉ trình duyệt (13% trên cùng của màn hình)
        if (rect.top < (screenHeight * 0.13f).toInt()) {
            if (trimmed.contains("..") || trimmed.contains("…") || trimmed.contains("/")) return true
            if (trimmed.contains('.') && trimmed.count { it == ' ' } <= 2) return true
            if (URL_LIKE_REGEX.containsMatchIn(trimmed)) return true
        }
        // Bỏ qua URL/domain rõ ràng ở bất kỳ vị trí nào
        if (URL_LIKE_REGEX.containsMatchIn(trimmed)) return true
        if (trimmed.contains(".org", true) || trimmed.contains(".com", true) ||
            trimmed.contains(".net", true) || trimmed.contains("http", true) ||
            trimmed.contains("www.", true)
        ) {
            return true
        }
        return false
    }

    private fun shouldSkipBlock(text: String, srcLang: String, dstLang: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true

        val hasAnyLetter = trimmed.any {
            it.isLetter() || it.isCjk() || it.isJapanese() || it.isKorean() ||
                    it.isArabic()
        }
        if (!hasAnyLetter) return true

        val src = srcLang.lowercase()
        val dst = dstLang.lowercase()

        // Nếu đích là tiếng Việt và block thực sự là tiếng Việt (không phải bình luận tiếng Anh bị dính 1-2 ký tự có dấu / nhãn UI)
        if (dst.contains("việt") &&
            !trimmed.any { it.isCjk() || it.isKorean() || it.isArabic() }
        ) {
            val cleanedForCheck = trimmed.replace(VIET_UI_BADGE_REGEX, " ").trim()
            val vietMatches = VIET_DIACRITICS.findAll(cleanedForCheck).count()
            val words = cleanedForCheck.split(MULTI_SPACE_REGEX).filter { it.isNotEmpty() }
            val vietWords = words.count { VIET_DIACRITICS.containsMatchIn(it) }
            val totalLetters = cleanedForCheck.count { it.isLetter() }.coerceAtLeast(1)
            val isMostlyVietnamese = (vietWords >= 2 && vietWords.toFloat() / words.size.coerceAtLeast(1) >= 0.35f) ||
                    (vietMatches >= 3 && vietMatches.toFloat() / totalLetters >= 0.08f)
            if (isMostlyVietnamese) {
                return true
            }
        }

        return when {
            src.contains("trung") || src.contains("chinese") -> !trimmed.any { it.isCjk() }
            src.contains("nhật") || src.contains("japanese") -> !trimmed.any { it.isJapanese() }
            src.contains("hàn") || src.contains("korean") -> !trimmed.any { it.isKorean() }
            src.contains("ả rập") || src.contains("arabic") -> !trimmed.any { it.isArabic() }
            src.contains("anh") || src.contains("english") -> !trimmed.any { it in 'a'..'z' || it in 'A'..'Z' }
            else -> false
        }
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpManager.getMediaProjection(resultCode, data)

        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, mainHandler)

        imageReader = ImageReader.newInstance(
            metrics.widthPixels,
            metrics.heightPixels,
            PixelFormat.RGBA_8888,
            2
        )
        virtualDisplay = projection?.createVirtualDisplay(
            "ContextTranslateDisplay",
            metrics.widthPixels,
            metrics.heightPixels,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            null
        )
    }

    private fun setupOverlayAndBubble() {
        val density = resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = 1f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        overlayParams = params

        overlayView = TranslationOverlayView(this).apply {
            alpha = 1f
            setOnClickListener { hideOverlay() }
        }
        wm.addView(overlayView, params)

        val bubbleSize = (52f * density).toInt()
        val bubbleParams = WindowManager.LayoutParams(
            bubbleSize,
            bubbleSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (12f * density).toInt()
            y = (140f * density).toInt()
        }

        bubbleView = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_edit)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(BUBBLE_BG_COLOR)
                cornerRadius = bubbleSize * 0.34f
                setStroke((2.5f * density).toInt().coerceAtLeast(2), BUBBLE_STROKE_COLOR)
            }
            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = bubbleParams.x
                        startY = bubbleParams.y
                        touchX = event.rawX
                        touchY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        bubbleParams.x = startX - (event.rawX - touchX).toInt()
                        bubbleParams.y = startY + (event.rawY - touchY).toInt()
                        wm.updateViewLayout(this, bubbleParams)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (abs(event.rawX - touchX) < 12 && abs(event.rawY - touchY) < 12) {
                            bubbleTapDetector.onTap()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        wm.addView(bubbleView, bubbleParams)
    }

    private fun showOverlay(blocks: List<TranslatedBlock>) {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        try { wm.updateViewLayout(view, params) } catch (_: Exception) {}
        view.updateBlocks(blocks)
        isOverlayVisible = true
    }

    private fun hideOverlay() {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        view.clear()
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        try { wm.updateViewLayout(view, params) } catch (_: Exception) {}
        isOverlayVisible = false
    }

    /** Chạm 1 lần vào bong bóng: bật/tắt chế độ Google Ống kính (hoặc ẩn overlay đang mở). */
    private fun onBubbleSingleTap() {
        if (isTranslating) return
        if (lensOverlay.isShowing) {
            lensOverlay.dismiss()
            return
        }
        if (isOverlayVisible) {
            hideOverlay()
            return
        }
        scope.launch { startLensMode() }
    }

    /** Chạm đúp vào bong bóng: dịch toàn bộ màn hình. */
    private fun onBubbleDoubleTap() {
        if (isTranslating) return
        if (lensOverlay.isShowing) {
            lensOverlay.dismiss()
        }
        if (isOverlayVisible) {
            hideOverlay()
            return
        }
        scope.launch { translateNow() }
    }

    /**
     * Chế độ Google Ống kính:
     * Chụp màn hình -> OCR lấy tọa độ từng từ kèm câu ngữ cảnh -> hiển thị lớp phủ LensOverlayHelper.
     */
    private suspend fun startLensMode() {
        isTranslating = true
        bubbleView?.alpha = 0.45f
        try {
            memory.reloadGlossaryFromPrefs()
            val reader = imageReader ?: return
            val bitmap = withContext(Dispatchers.IO) {
                val img = reader.acquireLatestImage() ?: return@withContext null
                try {
                    imageToBitmap(img)
                } finally {
                    img.close()
                }
            } ?: run {
                Toast.makeText(this, "Không chụp được màn hình, thử lại", Toast.LENGTH_SHORT).show()
                return
            }

            val wordElements = try {
                withContext(Dispatchers.Default) {
                    val scale = if (bitmap.width > OCR_MAX_WIDTH) {
                        OCR_MAX_WIDTH.toFloat() / bitmap.width.toFloat()
                    } else {
                        1f
                    }
                    val ocrBitmap = if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            bitmap,
                            (bitmap.width * scale).toInt(),
                            (bitmap.height * scale).toInt(),
                            true
                        )
                    } else {
                        bitmap
                    }

                    val recognizer = getRecognizer(sourceLang)
                    val visionText = try {
                        recognizer.process(InputImage.fromBitmap(ocrBitmap, 0)).await()
                    } finally {
                        if (ocrBitmap !== bitmap) ocrBitmap.recycle()
                    }

                    val invScale = 1f / scale
                    val topIgnore = (bitmap.height * 0.055f).toInt()
                    val bottomIgnore = (bitmap.height * 0.94f).toInt()
                    val results = mutableListOf<LensWordElement>()

                    for (block in visionText.textBlocks) {
                        val sentence = block.text
                            .replace('\n', ' ')
                            .replace(MULTI_SPACE_REGEX, " ")
                            .trim()
                        if (sentence.isBlank() || sentence.none { it.isLetterOrDigit() }) continue
                        val blockBox = block.boundingBox?.let { b ->
                            Rect(
                                (b.left * invScale).toInt(),
                                (b.top * invScale).toInt(),
                                (b.right * invScale).toInt(),
                                (b.bottom * invScale).toInt()
                            )
                        }
                        if (blockBox != null && isLikelyUrlOrBarText(sentence, blockBox, bitmap.height)) continue

                        for (line in block.lines) {
                            for (el in line.elements) {
                                val box = el.boundingBox ?: continue
                                val word = el.text.trim()
                                if (word.isEmpty() || word.none { it.isLetterOrDigit() }) continue

                                val scaledRect = Rect(
                                    (box.left * invScale).toInt(),
                                    (box.top * invScale).toInt(),
                                    (box.right * invScale).toInt(),
                                    (box.bottom * invScale).toInt()
                                )
                                if (scaledRect.width() < 8 || scaledRect.height() < 8) continue
                                if (scaledRect.bottom <= topIgnore || scaledRect.top >= bottomIgnore) continue

                                results.add(
                                    LensWordElement(
                                        word = word,
                                        sentence = sentence,
                                        boundingBox = scaledRect
                                    )
                                )
                            }
                        }
                    }
                    results
                }
            } finally {
                bitmap.recycle()
            }

            if (wordElements.isEmpty()) {
                Toast.makeText(this, "Không tìm thấy chữ trên màn hình", Toast.LENGTH_SHORT).show()
                return
            }

            lensOverlay.show(
                words = wordElements,
                onLookupWord = { element, cachedSentenceTranslation, onResult, onError ->
                    scope.launch {
                        try {
                            val langSpec = if (targetLang == "Tiếng Việt") sourceLang else "$sourceLang sang $targetLang"
                            val linesToTranslate = if (cachedSentenceTranslation.isNullOrBlank()) {
                                listOf(element.word, element.sentence)
                            } else {
                                listOf(element.word)
                            }

                            val translated = translator.translateBatch(
                                apiKey = apiKey,
                                sourceLang = langSpec,
                                lines = linesToTranslate,
                                targetLang = targetLang,
                                translateMode = translateMode,
                                provider = aiProvider,
                                customBaseUrl = customBaseUrl,
                                customModel = customModel
                            )

                            val wordMeaning = translated.getOrNull(0).orEmpty().ifBlank { element.word }
                            val sentenceTranslation = if (cachedSentenceTranslation.isNullOrBlank()) {
                                translated.getOrNull(1).orEmpty()
                            } else {
                                cachedSentenceTranslation
                            }

                            onResult(
                                LensTranslationResult(
                                    wordMeaning = wordMeaning,
                                    sentenceTranslation = sentenceTranslation
                                )
                            )
                        } catch (e: Exception) {
                            onError(e.message ?: "Không dịch được")
                        }
                    }
                },
                onSaveAnki = { frontHtml, backHtml ->
                    saveLensAnkiCard(frontHtml, backHtml)
                }
            )
        } catch (e: Exception) {
            Toast.makeText(this, "Lỗi chế độ Ống kính: ${e.message}", Toast.LENGTH_SHORT).show()
        } finally {
            bubbleView?.alpha = 1f
            isTranslating = false
        }
    }

    /**
     * Lưu thẻ Anki từ chế độ Google Ống kính vào file TSV cục bộ và sao chép nhanh vào clipboard.
     * Front: từ đơn + "<br>" + câu chưa dịch (in đậm từ đó)
     * Back : <b>nghĩa từ</b> + "<br>" + câu dịch hoàn chỉnh
     */
    private fun saveLensAnkiCard(frontHtml: String, backHtml: String) {
        try {
            val file = File(filesDir, LENS_ANKI_FILE)
            if (!file.exists()) {
                file.writeText("#separator:tab\n#html:true\n", Charsets.UTF_8)
            }
            val row = "${frontHtml.replace("\t", " ")}\t${backHtml.replace("\t", " ")}\n"
            file.appendText(row, Charsets.UTF_8)

            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Anki Card", "$frontHtml\t$backHtml"))

            Toast.makeText(this, "Đã lưu thẻ Anki & sao chép", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Không lưu được thẻ: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun translateNow() {
        isTranslating = true
        bubbleView?.alpha = 0.45f
        try {
            memory.reloadGlossaryFromPrefs()
            val reader = imageReader ?: return
            val bitmap = withContext(Dispatchers.IO) {
                val img = reader.acquireLatestImage() ?: return@withContext null
                try {
                    imageToBitmap(img)
                } finally {
                    img.close()
                }
            } ?: run {
                Toast.makeText(this, "Không chụp được màn hình, thử lại", Toast.LENGTH_SHORT).show()
                return
            }

            try {
                val t0 = System.currentTimeMillis()
                val mergedBlocks = withContext(Dispatchers.Default) {
                    val scale = if (bitmap.width > OCR_MAX_WIDTH) {
                        OCR_MAX_WIDTH.toFloat() / bitmap.width.toFloat()
                    } else {
                        1f
                    }
                    val ocrBitmap = if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            bitmap,
                            (bitmap.width * scale).toInt(),
                            (bitmap.height * scale).toInt(),
                            true
                        )
                    } else {
                        bitmap
                    }

                    val recognizer = getRecognizer(sourceLang)
                    val primaryBlocks: List<com.google.mlkit.vision.text.Text.TextBlock>
                    val darkBlocks: List<com.google.mlkit.vision.text.Text.TextBlock>

                    try {
                        primaryBlocks = recognizer.process(InputImage.fromBitmap(ocrBitmap, 0)).await().textBlocks

                        darkBlocks = if (primaryBlocks.size < 3) {
                            val invertedBitmap = enhanceForDarkStylizedText(ocrBitmap)
                            try {
                                recognizer.process(InputImage.fromBitmap(invertedBitmap, 0)).await().textBlocks
                            } finally {
                                invertedBitmap.recycle()
                            }
                        } else {
                            emptyList()
                        }
                    } finally {
                        if (ocrBitmap !== bitmap) ocrBitmap.recycle()
                    }

                    val invScale = 1f / scale
                    val isCjk = sourceLang == "Tiếng Nhật" || sourceLang == "Tiếng Hàn" || sourceLang == "Tiếng Trung"
                    val topIgnore = (bitmap.height * 0.11f).toInt()
                    val bottomIgnore = (bitmap.height * 0.945f).toInt()

                    fun toRawBlock(block: com.google.mlkit.vision.text.Text.TextBlock): RawBlock? {
                        val box = block.boundingBox ?: return null
                        val text = cleanOcrNoise(block.text.replace('\n', ' '))
                        if (text.isBlank() || text.none { it.isLetterOrDigit() }) return null
                        if (shouldSkipBlock(text, sourceLang, targetLang)) return null
                        if (isLikelySfx(text, isCjk)) return null
                        val scaledRect = Rect(
                            (box.left * invScale).toInt(),
                            (box.top * invScale).toInt(),
                            (box.right * invScale).toInt(),
                            (box.bottom * invScale).toInt()
                        )
                        if (scaledRect.width() < 8 || scaledRect.height() < 16) return null
                        if (scaledRect.bottom <= topIgnore || scaledRect.top >= bottomIgnore) return null
                        if (isLikelyUrlOrBarText(text, scaledRect, bitmap.height)) return null

                        val lineHeights = block.lines
                            .mapNotNull { it.boundingBox?.height()?.toFloat() }
                            .map { it * invScale }
                            .sorted()
                        val estLineH = if (lineHeights.isNotEmpty()) {
                            lineHeights[lineHeights.size / 2]
                        } else {
                            scaledRect.height().toFloat()
                        }

                        val style = sampleBlockStyle(bitmap, scaledRect)
                        return RawBlock(
                            rect = scaledRect,
                            text = text,
                            bgColor = style.bgColor,
                            textColor = style.textColor,
                            bgLum = style.bgLum,
                            isBold = style.isBold,
                            estimatedLineHeight = estLineH,
                            isUniformBg = style.isUniformBg
                        )
                    }

                    val rawBlocks = mutableListOf<RawBlock>()
                    primaryBlocks.forEach { block -> toRawBlock(block)?.let { rawBlocks.add(it) } }

                    darkBlocks.forEach { block ->
                        val cand = toRawBlock(block) ?: return@forEach
                        if (cand.bgLum >= 125.0) return@forEach

                        val isDuplicate = rawBlocks.any { existing ->
                            val centerInside = existing.rect.contains(cand.rect.centerX(), cand.rect.centerY()) ||
                                    cand.rect.contains(existing.rect.centerX(), existing.rect.centerY())
                            val overlapX = (min(existing.rect.right, cand.rect.right) - max(existing.rect.left, cand.rect.left)).coerceAtLeast(0)
                            val overlapY = (min(existing.rect.bottom, cand.rect.bottom) - max(existing.rect.top, cand.rect.top)).coerceAtLeast(0)
                            val interArea = overlapX * overlapY
                            val minArea = min(
                                existing.rect.width() * existing.rect.height(),
                                cand.rect.width() * cand.rect.height()
                            ).coerceAtLeast(1)
                            centerInside || (interArea.toFloat() / minArea > 0.18f)
                        }
                        if (!isDuplicate) rawBlocks.add(cand)
                    }

                    if (rawBlocks.isEmpty()) {
                        emptyList()
                    } else {
                        mergeNearbyBlocks(bitmap, rawBlocks).filter { blk ->
                            val clean = blk.text.trim()
                            isCjk || clean.length >= 2 || clean.equals("I", ignoreCase = true) || clean.any { it.isDigit() }
                        }
                    }
                }

                if (mergedBlocks.isEmpty()) {
                    Toast.makeText(this, "Không tìm thấy chữ trên màn hình", Toast.LENGTH_SHORT).show()
                    return
                }

                val t1 = System.currentTimeMillis()
                val srcTexts = mergedBlocks.map { it.text }
                val langSpec = if (targetLang == "Tiếng Việt") sourceLang else "$sourceLang sang $targetLang"
                val translated = translator.translateBatch(
                    apiKey = apiKey,
                    sourceLang = langSpec,
                    lines = srcTexts,
                    targetLang = targetLang,
                    translateMode = translateMode,
                    provider = aiProvider,
                    customBaseUrl = customBaseUrl,
                    customModel = customModel
                )
                val t2 = System.currentTimeMillis()
                android.util.Log.d(
                    "CT_PERF",
                    "OCR+merge=${t1 - t0}ms | translate=${t2 - t1}ms | total=${t2 - t0}ms | blocks=${mergedBlocks.size}"
                )

                val drawn = mergedBlocks.zip(translated).map { (b, t) ->
                    val isNarrowBlock = b.rect.width() <= bitmap.width * 0.62f
                    val isSpeechBubble = isNarrowBlock && b.isUniformBg &&
                            (b.bgLum > 180.0 || b.bgLum < 60.0) &&
                            b.text.length <= 120
                    TranslatedBlock(
                        rect = b.rect,
                        translatedText = t,
                        bgColor = b.bgColor,
                        textColor = b.textColor,
                        isBold = b.isBold,
                        estimatedLineHeight = b.estimatedLineHeight,
                        isSpeechBubble = isSpeechBubble,
                        isCentered = isSpeechBubble
                    )
                }
                showOverlay(drawn)
            } finally {
                bitmap.recycle()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Lỗi dịch: ${e.message}", Toast.LENGTH_SHORT).show()
        } finally {
            bubbleView?.alpha = 1f
            isTranslating = false
        }
    }

    private fun enhanceForDarkStylizedText(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            pixels[i] = if (g > 150 && b > 150) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun mergeNearbyBlocks(bmp: Bitmap, input: List<RawBlock>): List<RawBlock> {
        val sorted = input.sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
        val used = BooleanArray(sorted.size)
        val merged = mutableListOf<RawBlock>()

        for (i in sorted.indices) {
            if (used[i]) continue
            used[i] = true
            var curRect = Rect(sorted[i].rect)
            val texts = mutableListOf(sorted[i].text)
            val lineHeights = mutableListOf(sorted[i].estimatedLineHeight)
            val baseLum = sorted[i].bgLum
            var isBold = sorted[i].isBold
            var didMerge = false

            var changed = true
            while (changed) {
                changed = false
                val curMedLH = lineHeights.sorted().let { it[it.size / 2] }.coerceAtLeast(1f)
                for (j in sorted.indices) {
                    if (used[j]) continue
                    val cand = sorted[j]
                    if (abs(cand.bgLum - baseLum) > 40) continue

                    // Không gộp số lượt thích / nhãn UI vào nội dung câu
                    if (isLikelySocialUiNoise(cand.text)) continue

                    // Không gộp nếu cỡ chữ chênh lệch quá lớn (nới riêng cho từ ngắn <= 4 ký tự như I, MY/MV)
                    val candLH = cand.estimatedLineHeight.coerceAtLeast(1f)
                    val lhRatio = max(curMedLH, candLH) / min(curMedLH, candLH)
                    val isShortWord = cand.text.trim().length <= 4 && cand.text.any { it.isLetter() }
                    val maxLhRatio = if (isShortWord) 1.6f else 1.30f
                    if (lhRatio > maxLhRatio) continue

                    val horizontalOverlap = min(curRect.right, cand.rect.right) - max(curRect.left, cand.rect.left)
                    val minWidth = min(curRect.width(), cand.rect.width()).coerceAtLeast(1)
                    val overlapRatio = horizontalOverlap.toFloat() / minWidth

                    val verticalGap = max(curRect.top, cand.rect.top) - min(curRect.bottom, cand.rect.bottom)
                    val refHeight = min(curMedLH, candLH).coerceAtMost(96f)
                    val maxAllowedGap = refHeight * 1.0f

                    val isShortTailLine = cand.text.length <= 6 &&
                            cand.text.any { it.isLetter() } &&
                            !LIKE_COUNT_ONLY_REGEX.matches(cand.text.trim()) &&
                            abs(cand.rect.left - curRect.left) <= refHeight * 2.5f &&
                            verticalGap <= refHeight * 0.9f

                    if ((overlapRatio > 0.25f && verticalGap <= maxAllowedGap) || isShortTailLine) {
                        curRect = Rect(
                            min(curRect.left, cand.rect.left),
                            min(curRect.top, cand.rect.top),
                            max(curRect.right, cand.rect.right),
                            max(curRect.bottom, cand.rect.bottom)
                        )
                        texts.add(cand.text)
                        lineHeights.add(cand.estimatedLineHeight)
                        isBold = isBold || cand.isBold
                        used[j] = true
                        didMerge = true
                        changed = true
                    }
                }
            }

            val medianLH = lineHeights.sorted().let { it[it.size / 2] }
            if (didMerge) {
                val finalStyle = sampleBlockStyle(bmp, curRect)
                merged.add(
                    RawBlock(
                        rect = curRect,
                        text = texts.joinToString(" "),
                        bgColor = finalStyle.bgColor,
                        textColor = finalStyle.textColor,
                        bgLum = finalStyle.bgLum,
                        isBold = isBold,
                        estimatedLineHeight = medianLH,
                        isUniformBg = finalStyle.isUniformBg
                    )
                )
            } else {
                merged.add(sorted[i])
            }
        }
        return resolveOverlappingRects(dedupeOverlappingMerged(bmp, merged))
    }

    private fun dedupeOverlappingMerged(bmp: Bitmap, input: List<RawBlock>): List<RawBlock> {
        if (input.size < 2) return input
        val items = input.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            outer@ for (i in items.indices) {
                for (j in i + 1 until items.size) {
                    val a = items[i]
                    val b = items[j]
                    val overlapX = (min(a.rect.right, b.rect.right) - max(a.rect.left, b.rect.left)).coerceAtLeast(0)
                    val overlapY = (min(a.rect.bottom, b.rect.bottom) - max(a.rect.top, b.rect.top)).coerceAtLeast(0)
                    val interArea = overlapX * overlapY
                    val minArea = min(
                        a.rect.width() * a.rect.height(),
                        b.rect.width() * b.rect.height()
                    ).coerceAtLeast(1)
                    val overlapRatio = interArea.toFloat() / minArea
                    val centerInside = a.rect.contains(b.rect.centerX(), b.rect.centerY()) ||
                            b.rect.contains(a.rect.centerX(), a.rect.centerY())

                    if ((overlapRatio > 0.15f || centerInside) && abs(a.bgLum - b.bgLum) <= 65.0) {
                        val aNorm = a.text.lowercase().filter { it.isLetterOrDigit() }
                        val bNorm = b.text.lowercase().filter { it.isLetterOrDigit() }
                        val isDupText = aNorm == bNorm || aNorm.contains(bNorm) || bNorm.contains(aNorm)

                        val keep = if (isDupText) {
                            if (a.text.length >= b.text.length) a else b
                        } else {
                            val union = Rect(
                                min(a.rect.left, b.rect.left),
                                min(a.rect.top, b.rect.top),
                                max(a.rect.right, b.rect.right),
                                max(a.rect.bottom, b.rect.bottom)
                            )
                            val orderedText = if (a.rect.top <= b.rect.top) {
                                "${a.text} ${b.text}"
                            } else {
                                "${b.text} ${a.text}"
                            }
                            val style = sampleBlockStyle(bmp, union)
                            RawBlock(
                                rect = union,
                                text = cleanOcrNoise(orderedText),
                                bgColor = style.bgColor,
                                textColor = style.textColor,
                                bgLum = style.bgLum,
                                isBold = a.isBold || b.isBold,
                                estimatedLineHeight = max(a.estimatedLineHeight, b.estimatedLineHeight),
                                isUniformBg = style.isUniformBg
                            )
                        }
                        items[i] = keep
                        items.removeAt(j)
                        changed = true
                        break@outer
                    }
                }
            }
        }
        return items
    }

    private fun resolveOverlappingRects(blocks: List<RawBlock>): List<RawBlock> {
        if (blocks.size < 2) return blocks
        val rects = blocks.map { Rect(it.rect) }
        val minGap = 8

        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                val a = rects[i]
                val b = rects[j]
                val overlapX = min(a.right, b.right) - max(a.left, b.left)
                val overlapY = min(a.bottom, b.bottom) - max(a.top, b.top)
                if (overlapX > 0 && overlapY > 0) {
                    if (overlapX < overlapY) {
                        val half = (overlapX + minGap) / 2
                        if (a.centerX() <= b.centerX()) {
                            a.right -= half
                            b.left += half
                        } else {
                            b.right -= half
                            a.left += half
                        }
                    } else {
                        val half = (overlapY + minGap) / 2
                        if (a.centerY() <= b.centerY()) {
                            a.bottom -= half
                            b.top += half
                        } else {
                            b.bottom -= half
                            a.top += half
                        }
                    }
                    if (a.right < a.left + 12) a.right = a.left + 12
                    if (b.right < b.left + 12) b.right = b.left + 12
                    if (a.bottom < a.top + 12) a.bottom = a.top + 12
                    if (b.bottom < b.top + 12) b.bottom = b.top + 12
                }
            }
        }
        return blocks.mapIndexed { idx, blk -> blk.copy(rect = rects[idx]) }
    }

    private fun applySavedFont() {
        val mode = prefs.getString(KEY_FONT_MODE, "sans") ?: "sans"
        val fontName = prefs.getString(KEY_FONT_NAME, "").orEmpty()
        val tf = when (mode) {
            "serif" -> Typeface.SERIF
            "mono" -> Typeface.MONOSPACE
            "custom" -> {
                val file = File(File(filesDir, CUSTOM_FONT_DIR), fontName)
                if (fontName.isNotBlank() && file.exists()) {
                    try { Typeface.createFromFile(file) } catch (_: Exception) { Typeface.SANS_SERIF }
                } else {
                    Typeface.SANS_SERIF
                }
            }
            else -> Typeface.SANS_SERIF
        }
        overlayView?.setBaseTypeface(tf)
        val scalePercent = prefs.getInt(KEY_TEXT_SCALE, 100).coerceIn(60, 150)
        overlayView?.setTextScale(scalePercent / 100f)
    }

    private fun sampleBlockStyle(bmp: Bitmap, rect: Rect): BlockStyle {
        val w = bmp.width
        val h = bmp.height
        val left = rect.left.coerceIn(0, w - 1)
        val right = rect.right.coerceIn(0, w - 1)
        val top = rect.top.coerceIn(0, h - 1)
        val bottom = rect.bottom.coerceIn(0, h - 1)

        val rs = ArrayList<Int>(64)
        val gs = ArrayList<Int>(64)
        val bs = ArrayList<Int>(64)

        fun addBg(x: Int, y: Int) {
            if (x !in 0 until w || y !in 0 until h) return
            val c = bmp.getPixel(x, y)
            rs.add(Color.red(c))
            gs.add(Color.green(c))
            bs.add(Color.blue(c))
        }

        val stepX = ((right - left) / 6).coerceAtLeast(1)
        val stepY = ((bottom - top) / 4).coerceAtLeast(1)
        val pad = 6
        for (x in left..right step stepX) {
            addBg(x, top - pad)
            addBg(x, bottom + pad)
        }
        for (y in top..bottom step stepY) {
            addBg(left - pad, y)
            addBg(right + pad, y)
        }

        if (rs.isEmpty()) return BlockStyle(Color.WHITE, DARK_TEXT_COLOR, 255.0, false, true)

        val medR = rs.sorted()[rs.size / 2]
        val medG = gs.sorted()[gs.size / 2]
        val medB = bs.sorted()[bs.size / 2]

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var count = 0
        var totalDist = 0L

        for (i in rs.indices) {
            val dist = abs(rs[i] - medR) + abs(gs[i] - medG) + abs(bs[i] - medB)
            if (dist <= 45) {
                sumR += rs[i]
                sumG += gs[i]
                sumB += bs[i]
                totalDist += dist
                count++
            }
        }

        val avgR: Int
        val avgG: Int
        val avgB: Int
        val uniform: Boolean
        if (count > 0) {
            avgR = (sumR / count).toInt()
            avgG = (sumG / count).toInt()
            avgB = (sumB / count).toInt()
            val meanDist = totalDist.toFloat() / count
            uniform = (count.toFloat() / rs.size) >= 0.58f && meanDist <= 22f
        } else {
            avgR = medR
            avgG = medG
            avgB = medB
            uniform = false
        }

        val spread = max(avgR, max(avgG, avgB)) - min(avgR, min(avgG, avgB))
        val bgColor = when {
            avgR >= 246 && avgG >= 246 && avgB >= 246 && spread <= 8 -> Color.WHITE
            avgR <= 14 && avgG <= 14 && avgB <= 14 -> Color.BLACK
            else -> Color.rgb(avgR, avgG, avgB)
        }

        val lum = 0.299 * Color.red(bgColor) + 0.587 * Color.green(bgColor) + 0.114 * Color.blue(bgColor)
        val textColor = if (lum > 140) DARK_TEXT_COLOR else Color.WHITE
        return BlockStyle(bgColor, textColor, lum, false, uniform)
    }

    private fun imageToBitmap(image: android.media.Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val bmp = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buffer)
        if (paddedWidth == image.width) return bmp
        val cropped = Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
        bmp.recycle()
        return cropped
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ContextTranslate",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun cleanupProjectionAndViews() {
        bubbleTapDetector.cancel()
        lensOverlay.dismiss()
        try { overlayView?.let { wm.removeView(it) } } catch (_: Exception) {}
        overlayView = null
        try { bubbleView?.let { wm.removeView(it) } } catch (_: Exception) {}
        bubbleView = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        projection?.stop()
        projection = null
        isOverlayVisible = false
    }

    override fun onDestroy() {
        updateRunningState(false)
        bubbleTapDetector.cancel()
        lensOverlay.dismiss()
        scope.cancel()
        translator.close()
        try { cachedRecognizer?.close() } catch (_: Exception) {}
        cleanupProjectionAndViews()
        super.onDestroy()
    }
}
