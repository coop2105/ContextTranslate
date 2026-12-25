package com.example.contexttranslate

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var apiKeyInput: EditText
    private lateinit var sourceLangSpinner: Spinner
    private lateinit var targetLangSpinner: Spinner
    private lateinit var glossaryInput: EditText
    private lateinit var fontStatusText: TextView

    private val languages = arrayOf(
        "Tiếng Việt",
        "Tiếng Anh",
        "Tiếng Nhật",
        "Tiếng Hàn",
        "Tiếng Trung"
    )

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
            val destFile = File(filesDir, ScreenTranslateService.CUSTOM_FONT_FILE)
            contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            }
            val fontName = getFileNameFromUri(uri) ?: "Font tùy chỉnh"
            prefs.edit()
                .putString(ScreenTranslateService.KEY_FONT_MODE, "custom")
                .putString(ScreenTranslateService.KEY_FONT_NAME, fontName)
                .apply()
            updateFontLabel()
            notifyServiceReloadFont()
            Toast.makeText(this, "Đã chọn font: $fontName", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Không đọc được font: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())

        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor("#F7F5F0")
        WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = true

        loadSavedInputs()
    }

    override fun onResume() {
        super.onResume()
        updateFontLabel()
    }

    private fun buildUi(): ScrollView {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F7F5F0"))
            setPadding(dp(20), dp(36), dp(20), dp(28))
        }

        // Tiêu đề
        root.addView(TextView(this).apply {
            text = "ContextTranslate"
            setTextColor(Color.parseColor("#1E5646"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "Chạm bong bóng nổi để dịch ngay, che kín chữ gốc"
            setTextColor(Color.parseColor("#5C584F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(18))
        })

        // Chọn ngôn ngữ dịch qua lại kiểu Google Dịch
        root.addView(makeLabel("Ngôn ngữ dịch"))
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        sourceLangSpinner = makeLangSpinner()
        targetLangSpinner = makeLangSpinner()

        val swapBtn = TextView(this).apply {
            text = "⇄"
            setTextColor(Color.parseColor("#1E5646"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener {
                val srcPos = sourceLangSpinner.selectedItemPosition
                val dstPos = targetLangSpinner.selectedItemPosition
                sourceLangSpinner.setSelection(dstPos)
                targetLangSpinner.setSelection(srcPos)
                saveInputs()
                notifyServiceReloadSettings()
            }
        }

        langRow.addView(
            sourceLangSpinner,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        langRow.addView(swapBtn)
        langRow.addView(
            targetLangSpinner,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(langRow)

        // API Key
        root.addView(makeLabel("Gemini API Key"))
        apiKeyInput = makeInput("Dán API Key (AIza... / AQ...)", singleLine = true).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(apiKeyInput)

        // Bảng thuật ngữ
        root.addView(makeLabel("Bảng thuật ngữ / Xưng hô (tùy chọn)"))
        glossaryInput = makeInput("Ví dụ:\nTristan = Tristan\nI -> tôi / em", singleLine = false).apply {
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(glossaryInput)

        // Chọn font trong menu ứng dụng
        root.addView(makeLabel("Font chữ bản dịch"))
        fontStatusText = TextView(this).apply {
            setTextColor(Color.parseColor("#5C584F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(fontStatusText)

        val fontRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        fontRow.addView(makeFontChip("Sans") { setBuiltInFont("sans", "Mặc định") })
        fontRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        fontRow.addView(makeFontChip("Serif") { setBuiltInFont("serif", "Serif") })
        fontRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        fontRow.addView(makeFontChip("Mono") { setBuiltInFont("mono", "Mono") })
        root.addView(fontRow)

        root.addView(makeButton("+ Thêm font dịch (.ttf / .otf)", "#EDE9DF", "#1C1B18") {
            fontPickerLauncher.launch(arrayOf("*/*"))
        })

        // Nút Bắt đầu
        root.addView(makeButton("Bắt đầu hiện bong bóng dịch", "#1E5646", "#F7F5F0") {
            saveInputs()
            if (apiKeyInput.text.toString().trim().isBlank()) {
                Toast.makeText(this, "Vui lòng nhập Gemini API Key", Toast.LENGTH_SHORT).show()
                return@makeButton
            }
            checkPermissionsAndStart()
        })

        // Nút Dừng
        root.addView(makeButton("Tắt dịch vụ dịch", "#FBE9E7", "#B3261E") {
            startService(Intent(this, ScreenTranslateService::class.java).apply {
                action = ScreenTranslateService.ACTION_STOP
            })
            Toast.makeText(this, "Đã tắt dịch vụ", Toast.LENGTH_SHORT).show()
        })

        return ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F7F5F0"))
            addView(root)
        }
    }

    private fun makeLangSpinner(): Spinner {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return Spinner(this).apply {
            adapter = object : ArrayAdapter<String>(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                languages
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val view = super.getView(position, convertView, parent) as TextView
                    view.setTextColor(Color.parseColor("#1C1B18"))
                    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    view.isSingleLine = true
                    return view
                }

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val view = super.getDropDownView(position, convertView, parent) as TextView
                    view.setTextColor(Color.parseColor("#1C1B18"))
                    view.setBackgroundColor(Color.TRANSPARENT)
                    return view
                }
            }
            setPopupBackgroundDrawable(GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#D5D0C5"))
            })
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#D5D0C5"))
            }
            setPadding(dp(8), dp(6), dp(8), dp(6))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    saveInputs()
                    notifyServiceReloadSettings()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
    }

    private fun makeFontChip(label: String, onClick: () -> Unit): TextView {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#1E5646"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E7EFEA"))
                cornerRadius = dp(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
    }

    private fun setBuiltInFont(mode: String, label: String) {
        prefs.edit()
            .putString(ScreenTranslateService.KEY_FONT_MODE, mode)
            .putString(ScreenTranslateService.KEY_FONT_NAME, label)
            .apply()
        updateFontLabel()
        notifyServiceReloadFont()
        Toast.makeText(this, "Đã chọn font: $label", Toast.LENGTH_SHORT).show()
    }

    private fun notifyServiceReloadFont() {
        try {
            startService(Intent(this, ScreenTranslateService::class.java).apply {
                action = ScreenTranslateService.ACTION_RELOAD_FONT
            })
        } catch (_: Exception) {}
    }

    private fun notifyServiceReloadSettings() {
        try {
            startService(Intent(this, ScreenTranslateService::class.java).apply {
                action = ScreenTranslateService.ACTION_RELOAD_SETTINGS
                putExtra(ScreenTranslateService.EXTRA_SOURCE_LANG, sourceLangSpinner.selectedItem.toString())
                putExtra(ScreenTranslateService.EXTRA_TARGET_LANG, targetLangSpinner.selectedItem.toString())
            })
        } catch (_: Exception) {}
    }

    private fun makeLabel(text: String): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#1C1B18"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
        }
    }

    private fun makeInput(hintText: String, singleLine: Boolean): EditText {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return EditText(this).apply {
            hint = hintText
            setTextColor(Color.parseColor("#1C1B18"))
            setHintTextColor(Color.parseColor("#8E8A80"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = singleLine
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#D5D0C5"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
    }

    private fun makeButton(text: String, bgHex: String, textHex: String, onClick: () -> Unit): TextView {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        return TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { onClick() }
        }
    }

    private fun loadSavedInputs() {
        apiKeyInput.setText(prefs.getString("saved_api_key", ""))
        glossaryInput.setText(prefs.getString("saved_glossary", ""))
        val savedSrc = prefs.getString("saved_source_lang", "Tiếng Anh")
        val savedDst = prefs.getString("saved_target_lang", "Tiếng Việt")
        val srcIdx = languages.indexOf(savedSrc).takeIf { it >= 0 } ?: 1
        val dstIdx = languages.indexOf(savedDst).takeIf { it >= 0 } ?: 0
        sourceLangSpinner.setSelection(srcIdx)
        targetLangSpinner.setSelection(dstIdx)
        updateFontLabel()
    }

    private fun saveInputs() {
        if (!::apiKeyInput.isInitialized || !::sourceLangSpinner.isInitialized || !::targetLangSpinner.isInitialized) return
        prefs.edit()
            .putString("saved_api_key", apiKeyInput.text.toString().trim())
            .putString("saved_glossary", glossaryInput.text.toString().trim())
            .putString("saved_source_lang", sourceLangSpinner.selectedItem.toString())
            .putString("saved_target_lang", targetLangSpinner.selectedItem.toString())
            .apply()
    }

    private fun updateFontLabel() {
        val fontName = prefs.getString(ScreenTranslateService.KEY_FONT_NAME, "Mặc định")
            .orEmpty()
            .ifBlank { "Mặc định" }
        fontStatusText.text = "Đang dùng: $fontName"
    }

    private fun checkPermissionsAndStart() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Hãy cấp quyền Hiển thị trên ứng dụng khác", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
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
            putExtra(ScreenTranslateService.EXTRA_API_KEY, apiKeyInput.text.toString().trim())
            putExtra(ScreenTranslateService.EXTRA_SOURCE_LANG, sourceLangSpinner.selectedItem.toString())
            putExtra(ScreenTranslateService.EXTRA_TARGET_LANG, targetLangSpinner.selectedItem.toString())
            putExtra(ScreenTranslateService.EXTRA_GLOSSARY, glossaryInput.text.toString().trim())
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
            if (cursor.moveToFirst() && nameIdx >= 0) {
                return cursor.getString(nameIdx)
            }
        }
        return uri.lastPathSegment
    }
}