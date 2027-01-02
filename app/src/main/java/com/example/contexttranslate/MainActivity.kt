package com.example.contexttranslate

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private companion object {
        val COLOR_WHITE = Color.WHITE
        val COLOR_COBALT = Color.parseColor("#0047AB")
        val COLOR_COBALT_SOFT = Color.parseColor("#EEF4FF")
        val COLOR_YELLOW = Color.parseColor("#FFE600")
        val COLOR_INK = Color.parseColor("#0F172A")
        val COLOR_MUTED = Color.parseColor("#475569")
        val COLOR_DIVIDER = Color.parseColor("#CBD5E1")
        val COLOR_SUB_DIVIDER = Color.parseColor("#E2E8F0")
        val COLOR_DANGER = Color.parseColor("#B91C1C")
        val COLOR_HINT = Color.parseColor("#94A3B8")
        val COLOR_SURFACE = Color.parseColor("#F8FAFC")
        val FONT_NAME_REGEX = Regex("[^a-zA-Z0-9._\\- ]")
        val WORD_REGEX = Regex("[\\p{L}][\\p{L}'\\-]*")
        val VIETNAMESE_CHAR_REGEX = Regex("[ăâđêôơưĂÂĐÊÔƠƯàáảãạằắẳẵặầấẩẫậèéẻẽẹềếểễệìíỉĩịòóỏõọồốổỗộờớởỡợùúủũụừứửữựỳýỷỹỵ]")
        val JP_CHAR_REGEX = Regex("[\\u3040-\\u30FF]")
        val KR_CHAR_REGEX = Regex("[\\uAC00-\\uD7AF\\u1100-\\u11FF]")
        val CJK_CHAR_REGEX = Regex("[\\u4E00-\\u9FFF]")
        const val ANKI_SOURCE_FULL = "Dịch tất cả"
        const val ANKI_SOURCE_LENS = "Ống kính"
    }

    private data class AnkiVocabCard(
        val word: String,
        val sentence: String,
        val back: String,
        val lang: String,
        val source: String = ANKI_SOURCE_FULL,
        val rawFrontHtml: String? = null,
        val rawBackHtml: String? = null
    )

    private lateinit var memory: ContextMemoryManager

    private lateinit var sourceLangSpinner: Spinner
    private lateinit var targetLangSpinner: Spinner

    private lateinit var tabStandard: TextView
    private lateinit var tabAi: TextView
    private lateinit var barStandard: View
    private lateinit var barAi: View
    private lateinit var modeHintText: TextView

    private lateinit var aiConfigSection: LinearLayout
    private lateinit var providerSpinner: Spinner
    private lateinit var apiKeyInput: EditText
    private lateinit var toggleKeyBtn: TextView
    private lateinit var customAiContainer: LinearLayout
    private lateinit var customBaseUrlInput: EditText
    private lateinit var customModelInput: EditText

    private lateinit var glossarySection: LinearLayout
    private lateinit var glossaryDivider: View
    private lateinit var glossaryBadge: TextView
    private lateinit var glossarySpinner: Spinner
    private lateinit var glossaryInput: EditText
    private lateinit var resetDefaultBtn: TextView

    private lateinit var fontSpinner: Spinner
    private lateinit var previewTranslatedText: TextView
    private lateinit var textScaleSeekBar: SeekBar
    private lateinit var textScaleValueText: TextView

    private lateinit var ankiCountBadge: TextView
    private lateinit var mainActionBtn: TextView

    private val languages = arrayOf(
        "Tiếng Việt",
        "Tiếng Anh",
        "Tiếng Nhật",
        "Tiếng Hàn",
        "Tiếng Trung",
        "Tiếng Tây Ban Nha",
        "Tiếng Đức",
        "Tiếng Pháp",
        "Tiếng Bồ Đào Nha",
        "Tiếng Ý",
        "Tiếng Indonesia"
    )

    private data class FontOption(
        val label: String,
        val mode: String,
        val fileName: String? = null
    )

    private val fontOptions = mutableListOf<FontOption>()
    private var glossaryList = listOf<GlossarySet>()
    private var translateMode: String = ScreenTranslateService.MODE_AI
    private var isKeyVisible = false
    private var pendingAnkiTsv: String = ""

    private var pendingApkFile: File? = null
    private var currentDownloadId: Long = -1L

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
            if (id == currentDownloadId && id != -1L) {
                val apkFile = pendingApkFile
                if (apkFile != null && apkFile.exists()) {
                    installApk(apkFile)
                } else {
                    Toast.makeText(this@MainActivity, "Tải APK thất bại", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private var isLoadingUi = false
    private var isUpdatingFontSpinner = false
    private var isUpdatingGlossarySpinner = false
    private var isUpdatingGlossaryText = false

    private val prefs by lazy {
        getSharedPreferences(ScreenTranslateService.PREF_SETTINGS, Context.MODE_PRIVATE)
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startTranslateService(result.resultCode, result.data!!)
        } else {
            Toast.makeText(this, "Bạn chưa cấp quyền chụp màn hình", Toast.LENGTH_SHORT).show()
            updateMainButton()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        proceedToStart()
    }

    private val fontPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        try {
            val rawName = getFileNameFromUri(uri) ?: "custom_font_${System.currentTimeMillis()}.ttf"
            val safeName = sanitizeFontFileName(rawName)
            val fontDir = File(filesDir, ScreenTranslateService.CUSTOM_FONT_DIR).apply { mkdirs() }
            val destFile = File(fontDir, safeName)

            contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            }

            prefs.edit()
                .putString(ScreenTranslateService.KEY_FONT_MODE, "custom")
                .putString(ScreenTranslateService.KEY_FONT_NAME, safeName)
                .apply()

            refreshFontSpinner(selectMode = "custom", selectName = safeName)
            updateFontPreview("custom", safeName)
            notifyServiceReloadFont()
            Toast.makeText(this, "Đã thêm và chọn font: $safeName", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Không đọc được font: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private val createAnkiFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/tab-separated-values")
    ) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(pendingAnkiTsv.toByteArray(Charsets.UTF_8))
            }
            Toast.makeText(this, "Đã lưu file Anki (.tsv) thành công", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Không lưu được file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        memory = ContextMemoryManager(15, this)
        val rootView = buildUi()
        setContentView(rootView)

        @Suppress("DEPRECATION")
        window.statusBarColor = COLOR_WHITE
        @Suppress("DEPRECATION")
        window.navigationBarColor = COLOR_WHITE
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        loadSavedInputs()

        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(downloadReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(downloadReceiver, filter)
        }

        checkForUpdates(showUpToDateMessage = false)
    }

    override fun onResume() {
        super.onResume()
        ScreenTranslateService.onRunningStateChanged = {
            updateMainButton()
            refreshAnkiBadge()
        }
        memory.reloadGlossaryFromPrefs()
        val savedMode = prefs.getString(ScreenTranslateService.KEY_FONT_MODE, "sans") ?: "sans"
        val savedName = prefs.getString(ScreenTranslateService.KEY_FONT_NAME, "Sans") ?: "Sans"
        refreshFontSpinner(selectMode = savedMode, selectName = savedName)
        updateFontPreview(savedMode, savedName)
        refreshAnkiBadge()
        updateMainButton()
    }

    override fun onPause() {
        super.onPause()
        ScreenTranslateService.onRunningStateChanged = null
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(downloadReceiver)
        } catch (_: Exception) {
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun buildUi(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_WHITE)
        }

        val listRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_WHITE)
            setPadding(dp(20), dp(14), dp(20), dp(24))
        }

        // ===== HEADER =====
        listRoot.addView(TextView(this).apply {
            text = "ContextTranslate"
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
        })
        listRoot.addView(View(this).apply {
            setBackgroundColor(COLOR_YELLOW)
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(4)).apply {
                topMargin = dp(4)
                bottomMargin = dp(16)
            }
        })
        listRoot.addView(makeDivider())

        // ===== 1. NGÔN NGỮ DỊCH =====
        val langSection = makeSection()
        langSection.addView(makeSectionHeader("NGÔN NGỮ DỊCH"))
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        sourceLangSpinner = makeLangSpinner()
        targetLangSpinner = makeLangSpinner()
        val swapBtn = TextView(this).apply {
            text = "⇄"
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                val srcPos = sourceLangSpinner.selectedItemPosition
                val dstPos = targetLangSpinner.selectedItemPosition
                sourceLangSpinner.setSelection(dstPos)
                targetLangSpinner.setSelection(srcPos)
                saveInputs()
                notifyServiceReloadSettings()
            }
        }
        langRow.addView(sourceLangSpinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        langRow.addView(swapBtn)
        langRow.addView(targetLangSpinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        langSection.addView(langRow)
        listRoot.addView(langSection)
        listRoot.addView(makeDivider())

        // ===== 2. KIỂU DỊCH (DỊCH THƯỜNG / DỊCH AI) =====
        val modeSection = makeSection()
        modeSection.addView(makeSectionHeader("KIỂU DỊCH"))
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val stdCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tabStandard = TextView(this).apply {
            text = "Dịch thường"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setPadding(0, dp(10), 0, dp(10))
        }
        barStandard = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        stdCol.addView(tabStandard)
        stdCol.addView(barStandard)
        stdCol.setOnClickListener { setTranslateMode(ScreenTranslateService.MODE_STANDARD) }

        val aiCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tabAi = TextView(this).apply {
            text = "Dịch AI"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setPadding(0, dp(10), 0, dp(10))
        }
        barAi = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        aiCol.addView(tabAi)
        aiCol.addView(barAi)
        aiCol.setOnClickListener { setTranslateMode(ScreenTranslateService.MODE_AI) }

        tabRow.addView(stdCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabRow.addView(View(this).apply {
            setBackgroundColor(COLOR_SUB_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT)
        })
        tabRow.addView(aiCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modeSection.addView(tabRow)

        modeHintText = TextView(this).apply {
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(8), 0, 0)
        }
        modeSection.addView(modeHintText)
        listRoot.addView(modeSection)
        listRoot.addView(makeDivider())

        // ===== 3. AI API KEY (hỗ trợ mọi AI) =====
        aiConfigSection = makeSection()
        aiConfigSection.addView(makeSectionHeader("AI API KEY"))

        providerSpinner = makeFlatSpinner().apply {
            adapter = makeSpinnerAdapter(AiProvider.entries.map { it.displayName })
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (isLoadingUi) return
                    val provider = AiProvider.entries[pos]
                    customAiContainer.visibility = if (provider == AiProvider.CUSTOM) View.VISIBLE else View.GONE
                    saveInputs()
                    notifyServiceReloadSettings()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        aiConfigSection.addView(providerSpinner)
        aiConfigSection.addView(makeThinSubDivider())

        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        apiKeyInput = makeFlatInput("Dán AI API key (AIza / AQ. / sk- / gsk_...)", singleLine = true).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        toggleKeyBtn = TextView(this).apply {
            text = "Hiện"
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(8), dp(4), dp(8))
            setOnClickListener {
                isKeyVisible = !isKeyVisible
                val sel = apiKeyInput.selectionEnd
                apiKeyInput.inputType = if (isKeyVisible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                apiKeyInput.setSelection(sel.coerceAtLeast(0))
                text = if (isKeyVisible) "Ẩn" else "Hiện"
            }
        }
        keyRow.addView(apiKeyInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        keyRow.addView(toggleKeyBtn)
        aiConfigSection.addView(keyRow)
        aiConfigSection.addView(makeThinSubDivider())

        customAiContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        customBaseUrlInput = makeFlatInput("Base URL (vd: https://api.example.com/v1)", singleLine = true)
        customModelInput = makeFlatInput("Model ID (ngăn cách dấu phẩy nếu nhiều)", singleLine = true)
        customAiContainer.addView(customBaseUrlInput)
        customAiContainer.addView(makeThinSubDivider())
        customAiContainer.addView(customModelInput)
        customAiContainer.addView(makeThinSubDivider())
        aiConfigSection.addView(customAiContainer)

        aiConfigSection.addView(TextView(this).apply {
            text = "Tự nhận diện theo tiền tố: AIza/AQ. (Gemini), sk-ant- (Claude), sk-or- (OpenRouter), gsk_ (Groq), xai- (Grok), sk- (OpenAI). Với DeepSeek hãy chọn tay."
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(6), 0, 0)
        })
        listRoot.addView(aiConfigSection)
        listRoot.addView(makeDivider())

        // ===== 4. NHIỀU BỘ THUẬT NGỮ / XƯNG HÔ =====
        glossarySection = makeSection()
        glossaryBadge = TextView(this).apply {
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(COLOR_YELLOW)
                cornerRadius = dpf(4f)
            }
        }
        glossarySection.addView(makeSectionHeader("THUẬT NGỮ / XƯNG HÔ", trailing = glossaryBadge))

        glossarySpinner = makeFlatSpinner().apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (isUpdatingGlossarySpinner || pos !in glossaryList.indices) return
                    val picked = glossaryList[pos]
                    memory.setActiveGlossarySet(picked.id)
                    showGlossarySetInEditor(picked)
                    notifyServiceReloadSettings()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        glossarySection.addView(glossarySpinner)
        glossarySection.addView(makeThinSubDivider())

        val glossaryActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        glossaryActions.addView(makeActionLink("+ Tạo bộ mới", COLOR_COBALT) { showCreateGlossaryDialog() })
        glossaryActions.addView(makeDotSeparator())
        glossaryActions.addView(makeActionLink("Đổi tên", COLOR_COBALT) { showRenameGlossaryDialog() })
        glossaryActions.addView(makeDotSeparator())
        glossaryActions.addView(makeActionLink("Xóa", COLOR_DANGER) { confirmDeleteGlossary() })
        glossaryActions.addView(makeDotSeparator())
        resetDefaultBtn = makeActionLink("Khôi phục gốc", COLOR_MUTED) {
            memory.resetDefaultGlossary()
            refreshGlossarySpinner()
            notifyServiceReloadSettings()
            Toast.makeText(this, "Đã khôi phục bộ đề xuất mặc định", Toast.LENGTH_SHORT).show()
        }
        glossaryActions.addView(resetDefaultBtn)
        glossarySection.addView(glossaryActions)

        val editorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        editorRow.addView(View(this).apply {
            setBackgroundColor(COLOR_YELLOW)
            layoutParams = LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT)
        })
        glossaryInput = makeFlatInput(
            "Ví dụ:\nTristan = Tristan\nI -> tôi / em",
            singleLine = false
        ).apply {
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(10), dp(6), dp(4), dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (isUpdatingGlossaryText || isLoadingUi) return
                    val active = memory.getActiveGlossarySet()
                    memory.updateGlossaryContent(active.id, s?.toString().orEmpty())
                }
            })
        }
        editorRow.addView(glossaryInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        glossarySection.addView(editorRow)
        listRoot.addView(glossarySection)
        glossaryDivider = makeDivider()
        listRoot.addView(glossaryDivider)

        // ===== 5. FONT CHỮ & CỠ CHỮ + KHUNG XEM TRƯỚC Ô THOẠI =====
        val fontSection = makeSection()
        val addFontLink = makeActionLink("+ Thêm font", COLOR_COBALT) {
            fontPickerLauncher.launch(arrayOf("*/*"))
        }
        fontSection.addView(makeSectionHeader("FONT CHỮ BẢN DỊCH", trailing = addFontLink))

        fontSpinner = makeFlatSpinner().apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (isUpdatingFontSpinner || pos !in fontOptions.indices) return
                    val option = fontOptions[pos]
                    prefs.edit()
                        .putString(ScreenTranslateService.KEY_FONT_MODE, option.mode)
                        .putString(ScreenTranslateService.KEY_FONT_NAME, option.fileName ?: option.label)
                        .apply()
                    updateFontPreview(option.mode, option.fileName ?: option.label)
                    notifyServiceReloadFont()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        fontSection.addView(fontSpinner)
        fontSection.addView(makeThinSubDivider())

        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        val leftPreviewCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        leftPreviewCol.addView(TextView(this).apply {
            text = "Ô thoại mẫu"
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(4))
        })
        leftPreviewCol.addView(TextView(this).apply {
            text = "THERE'S NO SAVING HIM, YOU SKELETON BASTARD!"
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = dp(78)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(COLOR_WHITE)
                cornerRadius = dpf(28f)
                setStroke(dp(1), COLOR_INK)
            }
        })

        val rightPreviewCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rightLabelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        rightLabelRow.addView(TextView(this).apply {
            text = "Sau khi dịch"
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        rightLabelRow.addView(View(this).apply {
            setBackgroundColor(COLOR_YELLOW)
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { leftMargin = dp(6) }
        })
        rightPreviewCol.addView(rightLabelRow)
        previewTranslatedText = TextView(this).apply {
            text = "Hết cứu nổi nó rồi, đồ bộ xương khốn!"
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            minHeight = dp(78)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(COLOR_COBALT_SOFT)
                cornerRadius = dpf(28f)
                setStroke(dp(2), COLOR_COBALT)
            }
        }
        rightPreviewCol.addView(previewTranslatedText)

        previewRow.addView(leftPreviewCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(6)
        })
        previewRow.addView(rightPreviewCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(6)
        })
        fontSection.addView(previewRow)

        val scaleLabelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        scaleLabelRow.addView(
            TextView(this).apply {
                text = "Cỡ chữ bản dịch"
                setTextColor(COLOR_INK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        textScaleValueText = TextView(this).apply {
            text = "100%"
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(10), 0)
        }
        scaleLabelRow.addView(textScaleValueText)
        scaleLabelRow.addView(makeActionLink("Đặt lại", COLOR_MUTED) {
            textScaleSeekBar.progress = 40
        })
        fontSection.addView(scaleLabelRow)

        textScaleSeekBar = SeekBar(this).apply {
            max = 90
            progress = 40
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val percent = (progress + 60).coerceIn(60, 150)
                    textScaleValueText.text = "$percent%"
                    previewTranslatedText.setTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        12.5f * (percent / 100f)
                    )
                    if (!isLoadingUi) {
                        prefs.edit().putInt(ScreenTranslateService.KEY_TEXT_SCALE, percent).apply()
                        notifyServiceReloadFont()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        fontSection.addView(textScaleSeekBar)
        listRoot.addView(fontSection)
        listRoot.addView(makeDivider())

        // ===== 6. XUẤT ANKI FLASHCARD =====
        val ankiSection = makeSection()
        ankiCountBadge = TextView(this).apply {
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(COLOR_YELLOW)
                cornerRadius = dpf(4f)
            }
        }
        ankiSection.addView(makeSectionHeader("XUẤT ANKI FLASHCARD (.TSV)", trailing = ankiCountBadge))

        val ankiActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener { showAnkiExportDialog() }
        }
        ankiActionRow.addView(
            TextView(this).apply {
                text = "Thẻ đã bấm lưu từ chế độ Ống kính · lọc theo ngôn ngữ"
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        ankiActionRow.addView(TextView(this).apply {
            text = "Xuất ›"
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, dp(2), 0)
        })
        ankiSection.addView(ankiActionRow)
        listRoot.addView(ankiSection)
        listRoot.addView(makeDivider())

        // ===== 7. DONATE / ỦNG HỘ TÁC GIẢ (QR CODE) =====
        val donateSection = makeSection()
        donateSection.addView(makeSectionHeader("ỦNG HỘ TÁC GIẢ"))

        donateSection.addView(TextView(this).apply {
            text = "Những tính năng này hoàn toàn miễn phí, nếu bạn thấy ứng dụng hữu ích có thể donate cho mình 1 cốc cà phê :>"
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(dpf(2f), 1.0f)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(12), dp(6), dp(12))
        })

        val qrResId = resources.getIdentifier("qr_donate", "drawable", packageName)
        if (qrResId != 0) {
            val qrContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val qrImage = ImageView(this).apply {
                setImageResource(qrResId)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.WRAP_CONTENT)
                background = GradientDrawable().apply {
                    setColor(COLOR_WHITE)
                    cornerRadius = dpf(8f)
                    setStroke(dp(1), COLOR_DIVIDER)
                }
                setPadding(dp(6), dp(6), dp(6), dp(6))
                setOnClickListener { showQrZoomDialog(qrResId) }
            }
            qrContainer.addView(qrImage)
            qrContainer.addView(TextView(this).apply {
                text = "Chạm vào mã QR để phóng to"
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, dp(6), 0, 0)
            })
            donateSection.addView(qrContainer)
        } else {
            donateSection.addView(TextView(this).apply {
                text = "(Hãy thêm ảnh qr_donate.jpg vào thư mục res/drawable để hiển thị mã QR)"
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            })
        }
        listRoot.addView(donateSection)
        listRoot.addView(makeDivider())

        // ===== 8. CHÍNH SÁCH QUYỀN RIÊNG TƯ =====
        val privacySection = makeSection()
        privacySection.addView(makeSectionHeader("CHÍNH SÁCH QUYỀN RIÊNG TƯ"))

        val privacyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener { showPrivacyPolicyDialog() }
        }
        privacyRow.addView(
            TextView(this).apply {
                text = "Cách ứng dụng xử lý ảnh chụp màn hình, API key và dữ liệu cục bộ"
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        privacyRow.addView(TextView(this).apply {
            text = "Xem ›"
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, dp(2), 0)
        })
        privacySection.addView(privacyRow)
        listRoot.addView(privacySection)
        listRoot.addView(makeDivider())

        // ===== 9. CẬP NHẬT ỨNG DỤNG =====
        val updateSection = makeSection()
        updateSection.addView(makeSectionHeader("CẬP NHẬT ỨNG DỤNG"))

        val currentVer = getCurrentAppVersion()
        val updateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener { checkForUpdates(showUpToDateMessage = true) }
        }
        updateRow.addView(
            TextView(this).apply {
                text = "Phiên bản hiện tại: v$currentVer"
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        updateRow.addView(TextView(this).apply {
            text = "Kiểm tra ›"
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, dp(2), 0)
        })
        updateSection.addView(updateRow)
        listRoot.addView(updateSection)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(COLOR_WHITE)
            addView(listRoot)
        }
        outer.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ===== THANH ĐÁY CHỈ CÓ 1 NÚT CHÍNH DUY NHẤT =====
        outer.addView(makeDivider())
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_WHITE)
            setPadding(dp(20), dp(12), dp(20), dp(16))
        }
        mainActionBtn = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener { onMainActionClicked() }
        }
        bottomBar.addView(
            mainActionBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        outer.addView(bottomBar)

        return outer
    }

    // ===== HELPER LÀM SÁNG & BO GÓC MỌI HỘP THOẠI =====
    private fun showLightDialog(
        title: String,
        contentView: View? = null,
        message: String? = null,
        positiveText: String = "Đóng",
        onPositive: (() -> Unit)? = null,
        negativeText: String? = null,
        onNegative: (() -> Unit)? = null,
        neutralText: String? = null,
        onNeutral: (() -> Unit)? = null,
        autoDismissPositive: Boolean = true,
        autoDismissNegative: Boolean = true,
        autoDismissNeutral: Boolean = true
    ): AlertDialog {
        val titleTv = TextView(this).apply {
            text = title
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(22), dp(20), dp(22), dp(6))
        }

        val builder = AlertDialog.Builder(this)
            .setCustomTitle(titleTv)
            .setPositiveButton(positiveText, null)

        if (contentView != null) {
            builder.setView(contentView)
        } else if (message != null) {
            val msgTv = TextView(this).apply {
                text = message
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(dpf(2f), 1.0f)
                setPadding(dp(22), dp(8), dp(22), dp(8))
            }
            builder.setView(msgTv)
        }

        if (negativeText != null) builder.setNegativeButton(negativeText, null)
        if (neutralText != null) builder.setNeutralButton(neutralText, null)

        val dialog = builder.create()
        dialog.show()

        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            setColor(COLOR_WHITE)
            cornerRadius = dpf(24f)
            setStroke(dp(1), COLOR_SUB_DIVIDER)
        })

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setTextColor(COLOR_COBALT)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener {
                onPositive?.invoke()
                if (autoDismissPositive) dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
            setTextColor(COLOR_MUTED)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener {
                onNegative?.invoke()
                if (autoDismissNegative) dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            setTextColor(COLOR_DANGER)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener {
                onNeutral?.invoke()
                if (autoDismissNeutral) dialog.dismiss()
            }
        }

        return dialog
    }

    private fun showQrZoomDialog(qrResId: Int) {
        val img = ImageView(this).apply {
            setImageResource(qrResId)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(16), dp(12), dp(16), dp(8))
            setBackgroundColor(COLOR_WHITE)
        }
        showLightDialog(
            title = "Cảm ơn bạn đã ủng hộ :>",
            contentView = img,
            positiveText = "Đóng"
        )
    }

    private fun showPrivacyPolicyDialog() {
        val policyText = """
            Cập nhật lần cuối: 2026

            1. Thu thập và máy chủ
            ContextTranslate KHÔNG có máy chủ riêng, KHÔNG yêu cầu đăng nhập và KHÔNG thu thập, bán hoặc chia sẻ dữ liệu cá nhân của bạn cho tác giả.

            2. Quyền chụp màn hình (MediaProjection)
            Ứng dụng chỉ chụp màn hình khi bạn chủ động chạm vào bong bóng dịch. Ảnh chụp được xử lý tạm thời ngay trên bộ nhớ RAM để nhận diện chữ (OCR) bằng Google ML Kit, sau đó bị hủy ngay và KHÔNG lưu vào bộ nhớ máy.

            3. Quyền hiển thị trên ứng dụng khác (Overlay)
            Chỉ dùng để hiển thị nút bong bóng nổi và lớp chữ bản dịch đè lên nội dung bạn đang xem.

            4. Xử lý bản dịch & AI API key
            • Chế độ Dịch thường: Sử dụng Google ML Kit chạy trực tiếp trên thiết bị (offline sau khi tải gói ngôn ngữ).
            • Chế độ Dịch AI: Ứng dụng chỉ gửi đoạn văn bản (text) đã quét cùng bộ thuật ngữ đến đúng nhà cung cấp AI mà bạn chọn (Gemini, OpenAI, Claude, OpenRouter, Groq, DeepSeek, xAI hoặc máy chủ tùy chỉnh) bằng API key cá nhân của bạn. Dữ liệu này tuân theo chính sách bảo mật của nhà cung cấp AI đó.

            5. Dữ liệu lưu trên thiết bị
            API key, ngôn ngữ, cỡ chữ, font chữ tùy chỉnh, bộ thuật ngữ/xưng hô và lịch sử từ vựng Anki chỉ được lưu cục bộ trong bộ nhớ riêng của ứng dụng trên điện thoại của bạn. Bạn có thể xóa toàn bộ bất cứ lúc nào bằng cách gỡ cài đặt hoặc xóa dữ liệu ứng dụng.

            6. Trách nhiệm nội dung
            ContextTranslate chỉ là công cụ hỗ trợ dịch thuật cá nhân. Người dùng tự chịu trách nhiệm tuân thủ bản quyền đối với nội dung mình dịch và không sử dụng để sao chép, phát tán trái phép tác phẩm có bản quyền.
        """.trimIndent()

        val scroll = ScrollView(this).apply {
            setPadding(dp(22), dp(8), dp(22), dp(8))
            isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(380)
            )
            addView(TextView(this@MainActivity).apply {
                text = policyText
                setTextColor(COLOR_INK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(dpf(3.5f), 1.0f)
            })
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_WHITE)
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(380)))
        }

        showLightDialog(
            title = "Chính sách quyền riêng tư",
            contentView = container,
            positiveText = "Đóng"
        )
    }

    private fun onMainActionClicked() {
        saveInputs()
        if (ScreenTranslateService.isRunning) {
            startService(Intent(this, ScreenTranslateService::class.java).apply {
                action = ScreenTranslateService.ACTION_STOP
            })
            Toast.makeText(this, "Đã tắt bong bóng dịch", Toast.LENGTH_SHORT).show()
            updateMainButton()
            return
        }

        if (translateMode == ScreenTranslateService.MODE_AI) {
            if (apiKeyInput.text.toString().trim().isBlank()) {
                Toast.makeText(this, "Vui lòng nhập AI API key hoặc chuyển sang Dịch thường", Toast.LENGTH_SHORT).show()
                return
            }
            val selectedProvider = AiProvider.entries[providerSpinner.selectedItemPosition]
            if (selectedProvider == AiProvider.CUSTOM && customBaseUrlInput.text.toString().trim().isBlank()) {
                Toast.makeText(this, "Vui lòng nhập Base URL cho AI tùy chỉnh", Toast.LENGTH_SHORT).show()
                return
            }
        }
        checkPermissionsAndStart()
    }

    private fun updateMainButton() {
        if (!::mainActionBtn.isInitialized) return
        if (ScreenTranslateService.isRunning) {
            mainActionBtn.text = "Tắt bong bóng dịch"
            mainActionBtn.setTextColor(COLOR_INK)
            mainActionBtn.background = GradientDrawable().apply {
                setColor(COLOR_YELLOW)
                cornerRadius = dpf(12f)
                setStroke(dp(2), COLOR_COBALT)
            }
        } else {
            mainActionBtn.text = "Bật bong bóng dịch"
            mainActionBtn.setTextColor(COLOR_WHITE)
            mainActionBtn.background = GradientDrawable().apply {
                setColor(COLOR_COBALT)
                cornerRadius = dpf(12f)
            }
        }
    }

    private fun setTranslateMode(mode: String) {
        translateMode = mode
        val isStd = mode == ScreenTranslateService.MODE_STANDARD
        tabStandard.setTextColor(if (isStd) COLOR_COBALT else COLOR_MUTED)
        tabStandard.typeface = if (isStd) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        barStandard.setBackgroundColor(if (isStd) COLOR_YELLOW else Color.TRANSPARENT)

        tabAi.setTextColor(if (!isStd) COLOR_COBALT else COLOR_MUTED)
        tabAi.typeface = if (!isStd) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        barAi.setBackgroundColor(if (!isStd) COLOR_YELLOW else Color.TRANSPARENT)

        modeHintText.text = if (isStd) {
            "Dùng ML Kit trên máy · Miễn phí, không cần AI API key (cần tải gói lần đầu)."
        } else {
            "Dùng AI API key · Hiểu ngữ cảnh, tự khớp xưng hô & thuật ngữ truyện."
        }
        aiConfigSection.visibility = if (isStd) View.GONE else View.VISIBLE
        if (::glossarySection.isInitialized && ::glossaryDivider.isInitialized) {
            val glossaryVis = if (isStd) View.GONE else View.VISIBLE
            glossarySection.visibility = glossaryVis
            glossaryDivider.visibility = glossaryVis
        }

        if (!isLoadingUi) {
            saveInputs()
            notifyServiceReloadSettings()
        }
    }

    private fun refreshGlossarySpinner() {
        isUpdatingGlossarySpinner = true
        glossaryList = memory.getGlossarySets()
        val active = memory.getActiveGlossarySet()
        glossaryBadge.text = "${glossaryList.size}/${ContextMemoryManager.MAX_GLOSSARY_SETS} bộ"

        glossarySpinner.adapter = makeSpinnerAdapter(glossaryList.map { it.name })
        val idx = glossaryList.indexOfFirst { it.id == active.id }.takeIf { it >= 0 } ?: 0
        glossarySpinner.setSelection(idx, false)
        showGlossarySetInEditor(glossaryList[idx])
        glossarySpinner.post { isUpdatingGlossarySpinner = false }
    }

    private fun showGlossarySetInEditor(set: GlossarySet) {
        isUpdatingGlossaryText = true
        glossaryInput.setText(set.content)
        resetDefaultBtn.visibility = if (set.isDefault) View.VISIBLE else View.GONE
        isUpdatingGlossaryText = false
    }

    private fun showCreateGlossaryDialog() {
        if (glossaryList.size >= ContextMemoryManager.MAX_GLOSSARY_SETS) {
            Toast.makeText(
                this,
                "Đã đạt giới hạn tối đa ${ContextMemoryManager.MAX_GLOSSARY_SETS} bộ thuật ngữ",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(8))
        }
        val input = EditText(this).apply {
            hint = "Tên bộ (vd: One Piece, Tu tiên...)"
            isSingleLine = true
            setTextColor(COLOR_INK)
            setHintTextColor(COLOR_HINT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(COLOR_SURFACE)
                cornerRadius = dpf(12f)
                setStroke(dp(1), COLOR_SUB_DIVIDER)
            }
        }
        box.addView(input)

        showLightDialog(
            title = "Tạo bộ thuật ngữ mới",
            contentView = box,
            negativeText = "Hủy",
            positiveText = "Tạo",
            onPositive = {
                memory.createGlossarySet(input.text.toString(), "")
                    .onSuccess {
                        refreshGlossarySpinner()
                        notifyServiceReloadSettings()
                        Toast.makeText(this, "Đã tạo bộ: ${it.name}", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure {
                        Toast.makeText(this, it.message, Toast.LENGTH_SHORT).show()
                    }
            }
        )
    }

    private fun showRenameGlossaryDialog() {
        val active = memory.getActiveGlossarySet()
        if (active.isDefault) {
            Toast.makeText(this, "Không thể đổi tên bộ đề xuất mặc định", Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(8))
        }
        val input = EditText(this).apply {
            setText(active.name)
            isSingleLine = true
            setTextColor(COLOR_INK)
            setHintTextColor(COLOR_HINT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(COLOR_SURFACE)
                cornerRadius = dpf(12f)
                setStroke(dp(1), COLOR_SUB_DIVIDER)
            }
        }
        box.addView(input)

        showLightDialog(
            title = "Đổi tên bộ thuật ngữ",
            contentView = box,
            negativeText = "Hủy",
            positiveText = "Lưu",
            onPositive = {
                memory.renameGlossarySet(active.id, input.text.toString())
                    .onSuccess {
                        refreshGlossarySpinner()
                        Toast.makeText(this, "Đã đổi tên", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure {
                        Toast.makeText(this, it.message, Toast.LENGTH_SHORT).show()
                    }
            }
        )
    }

    private fun confirmDeleteGlossary() {
        val active = memory.getActiveGlossarySet()
        if (active.isDefault) {
            Toast.makeText(this, "Không thể xóa bộ đề xuất mặc định", Toast.LENGTH_SHORT).show()
            return
        }
        showLightDialog(
            title = "Xóa bộ thuật ngữ?",
            message = "Xóa \"${active.name}\"? Nội dung trong bộ này sẽ mất.",
            negativeText = "Hủy",
            positiveText = "Xóa",
            onPositive = {
                memory.deleteGlossarySet(active.id)
                refreshGlossarySpinner()
                notifyServiceReloadSettings()
                Toast.makeText(this, "Đã xóa bộ", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun getLensAnkiFile(): File = File(filesDir, ScreenTranslateService.LENS_ANKI_FILE)

    private fun readLensAnkiCards(): MutableList<AnkiVocabCard> {
        val file = getLensAnkiFile()
        if (!file.exists()) return mutableListOf()
        val cards = mutableListOf<AnkiVocabCard>()
        val seen = mutableSetOf<String>()
        try {
            file.forEachLine(Charsets.UTF_8) { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEachLine
                val parts = line.split("\t")
                if (parts.size < 2) return@forEachLine
                val frontHtml = parts[0].trim()
                val backHtml = parts[1].trim()
                if (frontHtml.isEmpty()) return@forEachLine

                val frontLines = frontHtml.split(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), limit = 2)
                val word = unescapeHtml(stripHtmlTags(frontLines.getOrNull(0).orEmpty())).trim()
                val sentence = unescapeHtml(stripHtmlTags(frontLines.getOrNull(1).orEmpty())).trim()
                    .ifEmpty { word }

                val backLines = backHtml.split(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), limit = 2)
                val backPlain = backLines.joinToString("\n") { unescapeHtml(stripHtmlTags(it)).trim() }.trim()

                val dedupeKey = "$frontHtml|$backHtml"
                if (seen.add(dedupeKey)) {
                    cards.add(
                        AnkiVocabCard(
                            word = word,
                            sentence = sentence,
                            back = backPlain,
                            lang = detectCardLanguage(sentence),
                            source = ANKI_SOURCE_LENS,
                            rawFrontHtml = frontHtml,
                            rawBackHtml = backHtml
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return cards
    }

    private fun getLensAnkiCardCount(): Int = readLensAnkiCards().size

    private fun clearLensAnkiCards() {
        try {
            val file = getLensAnkiFile()
            if (file.exists()) file.delete()
        } catch (_: Exception) {}
    }

    private fun stripHtmlTags(html: String): String =
        html.replace(Regex("<[^>]+>"), "")

    private fun unescapeHtml(text: String): String =
        text.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")

    private fun refreshAnkiBadge() {
        if (!::ankiCountBadge.isInitialized) return
        val total = getLensAnkiCardCount()
        ankiCountBadge.text = "$total mục"
    }

    private fun buildAnkiTsvIfNotEmpty(includeHistory: Boolean, includeGlossary: Boolean): String? {
        val tsv = memory.exportAnkiTsv(includeHistory, includeGlossary)
        val hasRows = tsv.lineSequence().any { it.isNotBlank() && !it.startsWith("#") }
        if (!hasRows) {
            Toast.makeText(this, "Chưa có dữ liệu nào để xuất", Toast.LENGTH_SHORT).show()
            return null
        }
        return tsv
    }

    private fun detectCardLanguage(text: String): String {
        return when {
            JP_CHAR_REGEX.containsMatchIn(text) -> "Tiếng Nhật"
            KR_CHAR_REGEX.containsMatchIn(text) -> "Tiếng Hàn"
            CJK_CHAR_REGEX.containsMatchIn(text) -> "Tiếng Trung"
            VIETNAMESE_CHAR_REGEX.containsMatchIn(text) -> "Tiếng Việt"
            else -> {
                val selectedSrc = if (::sourceLangSpinner.isInitialized) {
                    sourceLangSpinner.selectedItem?.toString().orEmpty()
                } else ""
                if (selectedSrc in listOf("Tiếng Anh", "Tiếng Tây Ban Nha", "Tiếng Đức", "Tiếng Pháp", "Tiếng Bồ Đào Nha", "Tiếng Ý", "Tiếng Indonesia")) {
                    selectedSrc
                } else {
                    "Tiếng Anh"
                }
            }
        }
    }

    private fun extractWordsFromPhrase(sentence: String, lang: String): List<String> {
        val clean = sentence.trim()
        if (clean.isEmpty()) return emptyList()

        // Ngôn ngữ không tách bằng dấu cách: giữ nguyên cụm ngắn (tách theo dấu câu nếu có)
        if (lang == "Tiếng Nhật" || lang == "Tiếng Trung") {
            return clean.split(Regex("[。、！？!?\\n]+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }

        // Ngôn ngữ tách bằng dấu cách: tách thành từng từ đơn lẻ riêng biệt
        val seen = mutableSetOf<String>()
        val result = mutableListOf<String>()
        for (match in WORD_REGEX.findAll(clean)) {
            val w = match.value.trim('\'', '-')
            if (w.length < 2) continue
            val key = w.lowercase()
            if (seen.add(key)) {
                result.add(w)
            }
        }
        return if (result.isEmpty()) listOf(clean) else result
    }

    private fun parseTsvIntoVocabCards(rawTsv: String): MutableList<AnkiVocabCard> {
        val cards = mutableListOf<AnkiVocabCard>()
        val seenPair = mutableSetOf<String>()

        rawTsv.lineSequence().forEach { line ->
            if (line.isBlank() || line.startsWith("#")) return@forEach
            val parts = line.split("\t")
            val sentence = parts.getOrNull(0).orEmpty().trim()
            val back = parts.getOrNull(1).orEmpty().trim()
            if (sentence.isEmpty()) return@forEach

            val lang = detectCardLanguage(sentence)
            val words = extractWordsFromPhrase(sentence, lang)
            for (word in words) {
                val dedupeKey = "$lang|${word.lowercase()}|${sentence.lowercase()}"
                if (seenPair.add(dedupeKey)) {
                    cards.add(AnkiVocabCard(word = word, sentence = sentence, back = back, lang = lang))
                }
            }
        }
        return cards
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun buildAnkiFrontHtml(word: String, sentence: String): String {
        val escWord = escapeHtml(word)
        val escSentence = escapeHtml(sentence)
        val pattern = Regex("(?<!\\p{L})${Regex.escape(escWord)}(?!\\p{L})", RegexOption.IGNORE_CASE)
        val highlighted = if (pattern.containsMatchIn(escSentence)) {
            pattern.replace(escSentence) { "<b>${it.value}</b>" }
        } else {
            escSentence.replace(escWord, "<b>$escWord</b>", ignoreCase = true)
        }
        // Dòng 1: từ đơn lẻ; Dòng 2: cả cụm/câu có in đậm từ đó
        return "$escWord<br>$highlighted"
    }

    private fun buildHighlightedSpannable(word: String, sentence: String): SpannableString {
        val spannable = SpannableString(sentence)
        val pattern = Regex("(?<!\\p{L})${Regex.escape(word)}(?!\\p{L})", RegexOption.IGNORE_CASE)
        var matched = false
        for (m in pattern.findAll(sentence)) {
            spannable.setSpan(StyleSpan(Typeface.BOLD), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            matched = true
        }
        if (!matched) {
            val idx = sentence.indexOf(word, ignoreCase = true)
            if (idx >= 0) {
                spannable.setSpan(StyleSpan(Typeface.BOLD), idx, idx + word.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return spannable
    }

    private fun sanitizeDeckSuffix(lang: String): String =
        lang.replace(Regex("\\s+"), "_").replace(Regex("[^\\p{L}\\p{N}_]"), "")

    private fun showAnkiExportDialog() {
        val lensCount = getLensAnkiCardCount()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(4))
        }
        val cbLens = CheckBox(this).apply {
            text = "Ống kính — thẻ đã bấm + Anki ($lensCount mục)"
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isChecked = lensCount > 0
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        box.addView(cbLens)
        box.addView(TextView(this).apply {
            text = "Chỉ hiển thị và xuất thẻ từ chế độ Ống kính (bên trong tách theo từng ngôn ngữ)."
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(4), dp(10), dp(4), dp(4))
        })

        showLightDialog(
            title = "Xuất Anki Flashcard",
            contentView = box,
            neutralText = "Xóa lịch sử",
            onNeutral = {
                clearLensAnkiCards()
                refreshAnkiBadge()
                Toast.makeText(this, "Đã xóa lịch sử thẻ Anki Ống kính", Toast.LENGTH_SHORT).show()
            },
            negativeText = "Đóng",
            positiveText = "Duyệt & Xuất",
            autoDismissPositive = false,
            onPositive = {
                if (!cbLens.isChecked) {
                    Toast.makeText(this, "Vui lòng chọn mục Ống kính để xuất", Toast.LENGTH_SHORT).show()
                    return@showLightDialog
                }
                val lensCards = readLensAnkiCards()
                if (lensCards.isEmpty()) {
                    Toast.makeText(this, "Chưa có thẻ Ống kính nào để xuất", Toast.LENGTH_SHORT).show()
                } else {
                    showAnkiPreviewDialog(lensCards)
                }
            }
        )
    }

    private fun showAnkiPreviewDialog(initialCards: MutableList<AnkiVocabCard>) {
        val allCards = initialCards
        if (allCards.isEmpty()) {
            Toast.makeText(this, "Không có thẻ nào để duyệt", Toast.LENGTH_SHORT).show()
            return
        }

        var selectedLang = allCards.firstOrNull()?.lang.orEmpty()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(4))
            setBackgroundColor(COLOR_WHITE)
        }

        // Thanh chọn ngôn ngữ
        val langScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val langTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        langScroll.addView(langTabsRow)
        root.addView(langScroll)

        val countTv = TextView(this).apply {
            setTextColor(COLOR_COBALT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2), 0, dp(2), dp(8))
        }
        root.addView(countTv)

        val searchEt = EditText(this).apply {
            hint = "Tìm từ cần giữ hoặc xóa..."
            setTextColor(COLOR_INK)
            setHintTextColor(COLOR_HINT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isSingleLine = true
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(COLOR_SURFACE)
                cornerRadius = dpf(12f)
                setStroke(dp(1), COLOR_SUB_DIVIDER)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(searchEt)

        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(300)
            )
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(listContainer)
        root.addView(scrollView)

        fun getCurrentExportCards(): List<AnkiVocabCard> =
            allCards.filter { selectedLang.isEmpty() || it.lang == selectedLang }

        fun buildFinalTsvForSelection(): String {
            val cards = getCurrentExportCards()
            val langPart = if (selectedLang.isNotEmpty()) "::$selectedLang" else ""
            val out = mutableListOf<String>()
            out.add("#separator:tab")
            out.add("#html:true")
            out.add("#deck:ContextTranslate::OngKinh$langPart")
            cards.forEach { card ->
                val frontHtml = card.rawFrontHtml ?: buildAnkiFrontHtml(card.word, card.sentence)
                val backHtml = card.rawBackHtml ?: escapeHtml(card.back).replace("\n", "<br>")
                out.add("$frontHtml\t$backHtml")
            }
            return out.joinToString("\n")
        }

        fun ensureSelectedLangValid() {
            val langs = allCards.map { it.lang }.distinct()
            if (langs.isEmpty()) {
                selectedLang = ""
            } else if (selectedLang !in langs) {
                selectedLang = langs.first()
            }
        }

        fun renderLangTabs(onSwitch: () -> Unit) {
            langTabsRow.removeAllViews()
            val langs = allCards.map { it.lang }.distinct()
            langScroll.visibility = if (langs.isEmpty()) View.GONE else View.VISIBLE
            langs.forEach { lang ->
                val count = allCards.count { it.lang == lang }
                val active = lang == selectedLang
                val chip = TextView(this).apply {
                    text = "$lang ($count)"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (active) COLOR_WHITE else COLOR_COBALT)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = GradientDrawable().apply {
                        setColor(if (active) COLOR_COBALT else COLOR_COBALT_SOFT)
                        cornerRadius = dpf(16f)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(8) }
                    setOnClickListener {
                        if (selectedLang != lang) {
                            selectedLang = lang
                            onSwitch()
                        }
                    }
                }
                langTabsRow.addView(chip)
            }
        }

        fun renderList(query: String) {
            ensureSelectedLangValid()
            renderLangTabs { renderList(searchEt.text.toString()) }
            listContainer.removeAllViews()

            val q = query.trim().lowercase()
            val scopedCards = allCards.withIndex().filter {
                selectedLang.isEmpty() || it.value.lang == selectedLang
            }
            val filtered = scopedCards.filter { (_, item) ->
                q.isEmpty() ||
                        item.word.lowercase().contains(q) ||
                        item.sentence.lowercase().contains(q) ||
                        item.back.lowercase().contains(q)
            }

            val langLabel = if (selectedLang.isNotEmpty()) " · $selectedLang" else ""
            countTv.text = "Ống kính$langLabel: ${scopedCards.size} thẻ (chạm ✕ để bỏ)"

            if (filtered.isEmpty()) {
                listContainer.addView(TextView(this).apply {
                    text = if (scopedCards.isEmpty()) {
                        "Chưa có thẻ Ống kính nào."
                    } else {
                        "Không tìm thấy từ khớp với \"$query\"."
                    }
                    setTextColor(COLOR_MUTED)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(24), dp(12), dp(24))
                })
                return
            }

            filtered.forEach { (globalIdx, item) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(6), dp(10))
                    background = GradientDrawable().apply {
                        setColor(COLOR_SURFACE)
                        cornerRadius = dpf(12f)
                        setStroke(dp(1), COLOR_SUB_DIVIDER)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }

                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }

                textCol.addView(TextView(this).apply {
                    text = item.word
                    setTextColor(COLOR_COBALT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.DEFAULT_BOLD
                })

                textCol.addView(TextView(this).apply {
                    text = buildHighlightedSpannable(item.word, item.sentence)
                    setTextColor(COLOR_INK)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(0, dp(3), 0, 0)
                })

                if (item.back.isNotEmpty()) {
                    textCol.addView(TextView(this).apply {
                        text = item.back
                        setTextColor(COLOR_MUTED)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(0, dp(4), 0, 0)
                    })
                }

                val removeBtn = TextView(this).apply {
                    text = "✕"
                    setTextColor(COLOR_DANGER)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    setOnClickListener {
                        if (globalIdx in allCards.indices) {
                            allCards.removeAt(globalIdx)
                            renderList(searchEt.text.toString())
                        }
                    }
                }

                row.addView(textCol)
                row.addView(removeBtn)
                listContainer.addView(row)
            }
        }

        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        renderList("")

        showLightDialog(
            title = "Duyệt thẻ Anki",
            contentView = root,
            neutralText = "Hủy",
            negativeText = "Chia sẻ",
            autoDismissNegative = false,
            onNegative = {
                val count = getCurrentExportCards().size
                if (count == 0) {
                    Toast.makeText(this, "Không còn thẻ nào để chia sẻ", Toast.LENGTH_SHORT).show()
                } else {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "ContextTranslate Anki - Ống kính ($selectedLang)")
                        putExtra(Intent.EXTRA_TEXT, buildFinalTsvForSelection())
                    }
                    startActivity(Intent.createChooser(share, "Chia sẻ thẻ Anki (Ống kính)"))
                }
            },
            positiveText = "Lưu .tsv",
            autoDismissPositive = false,
            onPositive = {
                val count = getCurrentExportCards().size
                if (count == 0) {
                    Toast.makeText(this, "Không còn thẻ nào để lưu", Toast.LENGTH_SHORT).show()
                } else {
                    pendingAnkiTsv = buildFinalTsvForSelection()
                    val langSuffix = if (selectedLang.isNotEmpty()) "_${sanitizeDeckSuffix(selectedLang)}" else ""
                    createAnkiFileLauncher.launch("ContextTranslate_OngKinh${langSuffix}_${System.currentTimeMillis() / 1000}.tsv")
                }
            }
        )
    }

    private fun updateFontPreview(mode: String, fontName: String) {
        if (!::previewTranslatedText.isInitialized) return
        val tf = when (mode) {
            "serif" -> Typeface.SERIF
            "mono" -> Typeface.MONOSPACE
            "custom" -> {
                val file = File(File(filesDir, ScreenTranslateService.CUSTOM_FONT_DIR), fontName)
                if (fontName.isNotBlank() && file.exists()) {
                    try { Typeface.createFromFile(file) } catch (_: Exception) { Typeface.SANS_SERIF }
                } else {
                    Typeface.SANS_SERIF
                }
            }
            else -> Typeface.SANS_SERIF
        }
        previewTranslatedText.typeface = tf
    }

    private fun makeSection() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(14), 0, dp(14))
    }

    private fun makeDivider() = View(this).apply {
        setBackgroundColor(COLOR_DIVIDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun makeThinSubDivider() = View(this).apply {
        setBackgroundColor(COLOR_SUB_DIVIDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun makeSectionHeader(text: String, trailing: View? = null): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_COBALT_SOFT)
            setPadding(0, 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        container.addView(View(this).apply {
            setBackgroundColor(COLOR_YELLOW)
            layoutParams = LinearLayout.LayoutParams(dp(5), dp(32))
        })
        container.addView(
            TextView(this).apply {
                this.text = text
                setTextColor(COLOR_COBALT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.03f
                setPadding(dp(10), dp(6), dp(8), dp(6))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        trailing?.let { container.addView(it) }
        return container
    }

    private fun makeActionLink(text: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(2), dp(4), dp(2), dp(4))
        setOnClickListener { onClick() }
    }

    private fun makeDotSeparator() = TextView(this).apply {
        text = "·"
        setTextColor(COLOR_MUTED)
        setPadding(dp(6), 0, dp(6), 0)
    }

    private fun makeFlatSpinner(): Spinner = Spinner(this).apply {
        background = null
        setPopupBackgroundDrawable(GradientDrawable().apply {
            setColor(COLOR_WHITE)
            cornerRadius = dpf(8f)
            setStroke(dp(1), COLOR_DIVIDER)
        })
        setPadding(0, dp(6), dp(4), dp(6))
    }

    private fun makeSpinnerAdapter(items: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(
            this@MainActivity,
            android.R.layout.simple_spinner_dropdown_item,
            items
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.setTextColor(COLOR_INK)
                view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                view.typeface = Typeface.DEFAULT_BOLD
                view.isSingleLine = true
                view.text = "${items[position]} ▾"
                view.setPadding(0, dp(4), dp(4), dp(4))
                return view
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getDropDownView(position, convertView, parent) as TextView
                view.setTextColor(COLOR_INK)
                view.setBackgroundColor(COLOR_WHITE)
                view.setPadding(dp(14), dp(10), dp(14), dp(10))
                return view
            }
        }

    private fun makeLangSpinner(): Spinner = makeFlatSpinner().apply {
        adapter = makeSpinnerAdapter(languages.toList())
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (isLoadingUi) return
                saveInputs()
                notifyServiceReloadSettings()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun makeFlatInput(hintText: String, singleLine: Boolean): EditText = EditText(this).apply {
        hint = hintText
        background = null
        setTextColor(COLOR_INK)
        setHintTextColor(COLOR_HINT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isSingleLine = singleLine
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun refreshFontSpinner(selectMode: String, selectName: String) {
        if (!::fontSpinner.isInitialized) return
        isUpdatingFontSpinner = true

        fontOptions.clear()
        fontOptions.add(FontOption(label = "Sans (Mặc định)", mode = "sans"))
        fontOptions.add(FontOption(label = "Serif", mode = "serif"))
        fontOptions.add(FontOption(label = "Mono", mode = "mono"))

        val fontDir = File(filesDir, ScreenTranslateService.CUSTOM_FONT_DIR)
        if (fontDir.exists() && fontDir.isDirectory) {
            fontDir.listFiles()
                ?.filter { it.isFile && (it.name.endsWith(".ttf", true) || it.name.endsWith(".otf", true)) }
                ?.sortedBy { it.name.lowercase() }
                ?.forEach { file ->
                    fontOptions.add(FontOption(label = file.name, mode = "custom", fileName = file.name))
                }
        }

        fontSpinner.adapter = makeSpinnerAdapter(fontOptions.map { it.label })
        val targetIndex = when (selectMode) {
            "custom" -> fontOptions.indexOfFirst { it.mode == "custom" && it.fileName == selectName }
            else -> fontOptions.indexOfFirst { it.mode == selectMode }
        }.takeIf { it >= 0 } ?: 0

        fontSpinner.setSelection(targetIndex, false)
        fontSpinner.post { isUpdatingFontSpinner = false }
    }

    private fun sanitizeFontFileName(rawName: String): String {
        val cleaned = rawName.trim().replace(FONT_NAME_REGEX, "_")
        return if (cleaned.endsWith(".ttf", true) || cleaned.endsWith(".otf", true)) cleaned else "$cleaned.ttf"
    }

    private fun Intent.putSettingsExtras() {
        putExtra(ScreenTranslateService.EXTRA_API_KEY, apiKeyInput.text.toString().trim())
        putExtra(ScreenTranslateService.EXTRA_SOURCE_LANG, sourceLangSpinner.selectedItem.toString())
        putExtra(ScreenTranslateService.EXTRA_TARGET_LANG, targetLangSpinner.selectedItem.toString())
        putExtra(ScreenTranslateService.EXTRA_TRANSLATE_MODE, translateMode)
        putExtra(ScreenTranslateService.EXTRA_AI_PROVIDER, AiProvider.entries[providerSpinner.selectedItemPosition].name)
        putExtra(ScreenTranslateService.EXTRA_CUSTOM_BASE_URL, customBaseUrlInput.text.toString().trim())
        putExtra(ScreenTranslateService.EXTRA_CUSTOM_MODEL, customModelInput.text.toString().trim())
        putExtra(ScreenTranslateService.EXTRA_GLOSSARY, memory.glossaryText)
    }

    private fun notifyServiceReloadFont() {
        if (!ScreenTranslateService.isRunning) return
        try {
            startService(Intent(this, ScreenTranslateService::class.java).apply {
                action = ScreenTranslateService.ACTION_RELOAD_FONT
            })
        } catch (_: Exception) {}
    }

    private fun notifyServiceReloadSettings() {
        if (!ScreenTranslateService.isRunning) return
        try {
            startService(Intent(this, ScreenTranslateService::class.java).apply {
                action = ScreenTranslateService.ACTION_RELOAD_SETTINGS
                putSettingsExtras()
            })
        } catch (_: Exception) {}
    }

    private fun loadSavedInputs() {
        isLoadingUi = true
        apiKeyInput.setText(prefs.getString(ScreenTranslateService.KEY_API_KEY, ""))
        customBaseUrlInput.setText(prefs.getString(ScreenTranslateService.KEY_CUSTOM_BASE_URL, ""))
        customModelInput.setText(prefs.getString(ScreenTranslateService.KEY_CUSTOM_MODEL, ""))

        val savedProvider = AiProvider.fromName(prefs.getString(ScreenTranslateService.KEY_AI_PROVIDER, AiProvider.AUTO.name))
        providerSpinner.setSelection(AiProvider.entries.indexOf(savedProvider).coerceAtLeast(0), false)
        customAiContainer.visibility = if (savedProvider == AiProvider.CUSTOM) View.VISIBLE else View.GONE

        val savedSrc = prefs.getString(ScreenTranslateService.KEY_SOURCE_LANG, "Tiếng Anh")
        val savedDst = prefs.getString(ScreenTranslateService.KEY_TARGET_LANG, "Tiếng Việt")
        sourceLangSpinner.setSelection(languages.indexOf(savedSrc).takeIf { it >= 0 } ?: 1, false)
        targetLangSpinner.setSelection(languages.indexOf(savedDst).takeIf { it >= 0 } ?: 0, false)

        val savedMode = prefs.getString(ScreenTranslateService.KEY_TRANSLATE_MODE, ScreenTranslateService.MODE_AI)
            ?: ScreenTranslateService.MODE_AI
        setTranslateMode(savedMode)

        refreshGlossarySpinner()

        val savedFontMode = prefs.getString(ScreenTranslateService.KEY_FONT_MODE, "sans") ?: "sans"
        val savedFontName = prefs.getString(ScreenTranslateService.KEY_FONT_NAME, "Sans") ?: "Sans"
        refreshFontSpinner(savedFontMode, savedFontName)
        updateFontPreview(savedFontMode, savedFontName)

        refreshAnkiBadge()
        updateMainButton()
        val savedScale = prefs.getInt(ScreenTranslateService.KEY_TEXT_SCALE, 100).coerceIn(60, 150)
        textScaleSeekBar.progress = savedScale - 60
        textScaleValueText.text = "$savedScale%"
        previewTranslatedText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * (savedScale / 100f))
        isLoadingUi = false
    }

    private fun saveInputs() {
        if (!::apiKeyInput.isInitialized || !::sourceLangSpinner.isInitialized || !::targetLangSpinner.isInitialized) return
        prefs.edit()
            .putString(ScreenTranslateService.KEY_API_KEY, apiKeyInput.text.toString().trim())
            .putString(ScreenTranslateService.KEY_SOURCE_LANG, sourceLangSpinner.selectedItem.toString())
            .putString(ScreenTranslateService.KEY_TARGET_LANG, targetLangSpinner.selectedItem.toString())
            .putString(ScreenTranslateService.KEY_TRANSLATE_MODE, translateMode)
            .putString(ScreenTranslateService.KEY_AI_PROVIDER, AiProvider.entries[providerSpinner.selectedItemPosition].name)
            .putString(ScreenTranslateService.KEY_CUSTOM_BASE_URL, customBaseUrlInput.text.toString().trim())
            .putString(ScreenTranslateService.KEY_CUSTOM_MODEL, customModelInput.text.toString().trim())
            .apply()
    }

    private fun checkPermissionsAndStart() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Hãy cấp quyền Hiển thị trên ứng dụng khác", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        proceedToStart()
    }

    private fun proceedToStart() {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mpManager.createScreenCaptureIntent())
    }

    private fun startTranslateService(resultCode: Int, data: Intent) {
        val serviceIntent = Intent(this, ScreenTranslateService::class.java).apply {
            action = ScreenTranslateService.ACTION_START
            putExtra(ScreenTranslateService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenTranslateService.EXTRA_DATA, data)
            putSettingsExtras()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
        moveTaskToBack(true)
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIdx >= 0) return cursor.getString(nameIdx)
        }
        return uri.lastPathSegment
    }

    private fun getCurrentAppVersion(): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            info.versionName?.trimStart('v', 'V').orEmpty().ifBlank { "1.0.0" }
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    private fun checkForUpdates(showUpToDateMessage: Boolean) {
        val currentVer = getCurrentAppVersion()
        if (showUpToDateMessage) {
            Toast.makeText(this, "Đang kiểm tra bản cập nhật...", Toast.LENGTH_SHORT).show()
        }

        lifecycleScope.launch {
            val result = UpdateChecker.checkLatestRelease(currentVer)
            result.onSuccess { info ->
                if (info != null) {
                    val msg = buildString {
                        append("Đã có phiên bản mới: ${info.tagName} (hiện tại: v$currentVer).")
                        if (info.notes.isNotBlank()) {
                            append("\n\nThay đổi:\n")
                            append(info.notes)
                        }
                        append("\n\nTải và cài đặt bản cập nhật ngay?")
                    }
                    showLightDialog(
                        title = "Cập nhật ContextTranslate",
                        message = msg,
                        negativeText = "Để sau",
                        positiveText = "Tải ngay",
                        onPositive = {
                            downloadAndInstallApk(info.downloadUrl, info.tagName)
                        }
                    )
                } else if (showUpToDateMessage) {
                    Toast.makeText(
                        this@MainActivity,
                        "Bạn đang dùng phiên bản mới nhất (v$currentVer)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                if (showUpToDateMessage) {
                    Toast.makeText(
                        this@MainActivity,
                        "Không kiểm tra được cập nhật: ${err.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun downloadAndInstallApk(apkUrl: String, tagName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "Hãy bật quyền cho phép cài ứng dụng cập nhật", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }

        val fileName = "ContextTranslate_${tagName}.apk"
        val destFile = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName)
        if (destFile.exists()) destFile.delete()
        pendingApkFile = destFile

        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("Đang tải ContextTranslate $tagName")
            .setDescription("Bản cập nhật đang được tải xuống...")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(destFile))
            .setMimeType("application/vnd.android.package-archive")

        currentDownloadId = dm.enqueue(request)
        Toast.makeText(this, "Đang tải bản cập nhật $tagName...", Toast.LENGTH_SHORT).show()
    }

    private fun installApk(apkFile: File) {
        val uri = FileProvider.getUriForFile(
            this,
            "$packageName.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }
}
