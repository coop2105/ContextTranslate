package com.example.contexttranslate

import android.app.*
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

        const val PREF_SETTINGS = "context_translate_settings"
        const val KEY_FONT_MODE = "font_mode"
        const val KEY_FONT_NAME = "font_name"
        const val CUSTOM_FONT_FILE = "custom_translate_font.ttf"

        private const val CHANNEL_ID = "context_translate_channel"
        private const val OCR_MAX_WIDTH = 720
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val memory = ContextMemoryManager(15)
    private val translator = GeminiTranslator(memory)

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private var overlayView: TranslationOverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var bubbleView: ImageButton? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var cachedRecognizer: TextRecognizer? = null
    private var cachedRecognizerLang: String = ""

    private var apiKey: String = ""
    private var sourceLang: String = "Tiếng Anh"
    private var targetLang: String = "Tiếng Việt"
    private var isTranslating = false
    private var isOverlayVisible = false

    private data class RawBlock(
        val rect: Rect,
        val text: String,
        val bgColor: Int,
        val textColor: Int,
        val bgLum: Double,
        val isBold: Boolean
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences(PREF_SETTINGS, Context.MODE_PRIVATE)
        memory.attach(this)
        createNotificationChannel()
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
                intent.getStringExtra(EXTRA_SOURCE_LANG)?.let { sourceLang = it }
                intent.getStringExtra(EXTRA_TARGET_LANG)?.let { targetLang = it }
                return START_NOT_STICKY
            }
        }

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ContextTranslate sẵn sàng")
            .setContentText("Chạm bong bóng để dịch ngay ($sourceLang → $targetLang)")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                1001,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(1001, notif)
        }

        apiKey = intent?.getStringExtra(EXTRA_API_KEY).orEmpty()
        sourceLang = intent?.getStringExtra(EXTRA_SOURCE_LANG) ?: "Tiếng Anh"
        targetLang = intent?.getStringExtra(EXTRA_TARGET_LANG) ?: "Tiếng Việt"
        val incomingGlossary = intent?.getStringExtra(EXTRA_GLOSSARY)
        if (!incomingGlossary.isNullOrBlank()) {
            memory.glossaryText = incomingGlossary
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: return START_NOT_STICKY
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        } ?: return START_NOT_STICKY

        setupProjection(resultCode, data)
        setupOverlayAndBubble()
        applySavedFont()
        return START_NOT_STICKY
    }

    private fun getRecognizer(lang: String): TextRecognizer {
        if (cachedRecognizer != null && cachedRecognizerLang == lang) {
            return cachedRecognizer!!
        }
        try {
            cachedRecognizer?.close()
        } catch (_: Exception) {}

        val rec = when (lang) {
            "Tiếng Nhật" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "Tiếng Hàn" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            "Tiếng Trung" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        cachedRecognizer = rec
        cachedRecognizerLang = lang
        return rec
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
        }, Handler(Looper.getMainLooper()))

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
            setOnClickListener {
                hideOverlay()
            }
        }
        wm.addView(overlayView, params)

        val bubbleParams = WindowManager.LayoutParams(
            130, 130,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 320
        }

        bubbleView = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_edit)
            setColorFilter(Color.parseColor("#F7F5F0"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E5646"))
                cornerRadius = 24f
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
                            onBubbleTapped()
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
        try {
            wm.updateViewLayout(view, params)
        } catch (_: Exception) {}
        view.updateBlocks(blocks)
        isOverlayVisible = true
    }

    private fun hideOverlay() {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        view.clear()
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        try {
            wm.updateViewLayout(view, params)
        } catch (_: Exception) {}
        isOverlayVisible = false
    }

    private fun onBubbleTapped() {
        if (isTranslating) return
        if (isOverlayVisible) {
            hideOverlay()
            return
        }
        scope.launch {
            translateNow()
        }
    }

    private suspend fun translateNow() {
        isTranslating = true
        bubbleView?.alpha = 0.45f
        try {
            val reader = imageReader ?: return
            val bitmap = withContext(Dispatchers.IO) {
                val img = reader.acquireLatestImage() ?: return@withContext null
                val bmp = try {
                    imageToBitmap(img)
                } finally {
                    img.close()
                }
                bmp
            } ?: run {
                Toast.makeText(this, "Không chụp được màn hình, thử lại", Toast.LENGTH_SHORT).show()
                return
            }

            try {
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
                val result = try {
                    recognizer.process(InputImage.fromBitmap(ocrBitmap, 0)).await()
                } finally {
                    if (ocrBitmap !== bitmap) ocrBitmap.recycle()
                }

                val invScale = 1f / scale
                val isCjk = sourceLang == "Tiếng Nhật" || sourceLang == "Tiếng Hàn" || sourceLang == "Tiếng Trung"

                val rawBlocks = result.textBlocks.mapNotNull { block ->
                    val box = block.boundingBox ?: return@mapNotNull null
                    val text = block.text.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
                    if (text.isBlank()) return@mapNotNull null
                    if (!isCjk && text.length <= 2 && text.all { !it.isDigit() }) {
                        return@mapNotNull null
                    }
                    val scaledRect = Rect(
                        (box.left * invScale).toInt(),
                        (box.top * invScale).toInt(),
                        (box.right * invScale).toInt(),
                        (box.bottom * invScale).toInt()
                    )
                    if (scaledRect.width() < 24 || scaledRect.height() < 16) return@mapNotNull null

                    val (bgColor, textColor, bgLum, isBold) = sampleBlockStyle(bitmap, scaledRect)
                    RawBlock(scaledRect, text, bgColor, textColor, bgLum, isBold)
                }

                if (rawBlocks.isEmpty()) {
                    Toast.makeText(this, "Không tìm thấy chữ trên màn hình", Toast.LENGTH_SHORT).show()
                    return
                }

                val mergedBlocks = mergeNearbyBlocks(rawBlocks)
                val srcTexts = mergedBlocks.map { it.text }
                val langSpec = if (targetLang == "Tiếng Việt") sourceLang else "$sourceLang sang $targetLang"
                val translated = translator.translateBatch(apiKey, langSpec, srcTexts)

                val drawn = mergedBlocks.zip(translated).map { (b, t) ->
                    TranslatedBlock(b.rect, t, b.bgColor, b.textColor, b.isBold)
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

    private fun mergeNearbyBlocks(input: List<RawBlock>): List<RawBlock> {
        val sorted = input.sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
        val used = BooleanArray(sorted.size)
        val merged = mutableListOf<RawBlock>()

        for (i in sorted.indices) {
            if (used[i]) continue
            used[i] = true
            var curRect = Rect(sorted[i].rect)
            val texts = mutableListOf(sorted[i].text)
            val baseLum = sorted[i].bgLum
            val bgColor = sorted[i].bgColor
            val textColor = sorted[i].textColor
            var isBold = sorted[i].isBold

            var changed = true
            while (changed) {
                changed = false
                for (j in sorted.indices) {
                    if (used[j]) continue
                    val cand = sorted[j]
                    if (abs(cand.bgLum - baseLum) > 55) continue

                    val horizontalOverlap = min(curRect.right, cand.rect.right) - max(curRect.left, cand.rect.left)
                    val minWidth = min(curRect.width(), cand.rect.width()).coerceAtLeast(1)
                    val overlapRatio = horizontalOverlap.toFloat() / minWidth

                    val verticalGap = max(curRect.top, cand.rect.top) - min(curRect.bottom, cand.rect.bottom)
                    val maxAllowedGap = max(curRect.height(), cand.rect.height()).coerceAtMost(90) * 0.48f

                    if (overlapRatio > 0.35f && verticalGap <= maxAllowedGap) {
                        curRect = Rect(
                            min(curRect.left, cand.rect.left),
                            min(curRect.top, cand.rect.top),
                            max(curRect.right, cand.rect.right),
                            max(curRect.bottom, cand.rect.bottom)
                        )
                        texts.add(cand.text)
                        isBold = isBold || cand.isBold
                        used[j] = true
                        changed = true
                    }
                }
            }
            merged.add(
                RawBlock(
                    rect = curRect,
                    text = texts.joinToString(" "),
                    bgColor = bgColor,
                    textColor = textColor,
                    bgLum = baseLum,
                    isBold = isBold
                )
            )
        }
        return merged
    }

    private fun applySavedFont() {
        val mode = prefs.getString(KEY_FONT_MODE, "sans") ?: "sans"
        val tf = when (mode) {
            "serif" -> Typeface.SERIF
            "mono" -> Typeface.MONOSPACE
            "custom" -> {
                val file = File(filesDir, CUSTOM_FONT_FILE)
                if (file.exists()) {
                    try {
                        Typeface.createFromFile(file)
                    } catch (_: Exception) {
                        Typeface.SANS_SERIF
                    }
                } else {
                    Typeface.SANS_SERIF
                }
            }
            else -> Typeface.SANS_SERIF
        }
        overlayView?.setBaseTypeface(tf)
    }

    private data class BlockStyle(val bgColor: Int, val textColor: Int, val bgLum: Double, val isBold: Boolean)

    private fun sampleBlockStyle(bmp: Bitmap, rect: Rect): BlockStyle {
        val w = bmp.width
        val h = bmp.height
        val left = rect.left.coerceIn(0, w - 1)
        val right = rect.right.coerceIn(0, w - 1)
        val top = rect.top.coerceIn(0, h - 1)
        val bottom = rect.bottom.coerceIn(0, h - 1)

        val lums = mutableListOf<Double>()
        val colors = mutableListOf<Int>()

        fun addBg(x: Int, y: Int) {
            val cx = x.coerceIn(0, w - 1)
            val cy = y.coerceIn(0, h - 1)
            val c = bmp.getPixel(cx, cy)
            val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
            lums.add(lum)
            colors.add(c)
        }

        val pad = 4
        val stepX = ((right - left) / 6).coerceAtLeast(1)
        val stepY = ((bottom - top) / 4).coerceAtLeast(1)
        for (x in left..right step stepX) {
            addBg(x, top - pad)
            addBg(x, bottom + pad)
        }
        for (y in top..bottom step stepY) {
            addBg(left - pad, y)
            addBg(right + pad, y)
        }

        val sortedLums = lums.sorted()
        val medianLum = if (sortedLums.isNotEmpty()) sortedLums[sortedLums.size / 2] else 255.0

        val bgColor = when {
            medianLum > 165 -> Color.WHITE
            medianLum < 70 -> Color.parseColor("#111111")
            else -> {
                var r = 0L; var g = 0L; var b = 0L
                colors.forEach { c ->
                    r += Color.red(c); g += Color.green(c); b += Color.blue(c)
                }
                val n = colors.size.coerceAtLeast(1)
                Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
            }
        }

        val textColor = if (medianLum > 140) Color.parseColor("#111111") else Color.WHITE
        return BlockStyle(bgColor, textColor, medianLum, false)
    }

    private fun imageToBitmap(image: android.media.Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val bmp = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888
        )
        bmp.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ContextTranslate",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onDestroy() {
        scope.cancel()
        try {
            cachedRecognizer?.close()
        } catch (_: Exception) {}
        try {
            overlayView?.let { wm.removeView(it) }
        } catch (_: Exception) {}
        try {
            bubbleView?.let { wm.removeView(it) }
        } catch (_: Exception) {}
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        super.onDestroy()
    }
}