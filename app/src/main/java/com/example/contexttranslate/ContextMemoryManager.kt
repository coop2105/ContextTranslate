package com.example.contexttranslate

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

class ContextMemoryManager(
    private val maxEntries: Int = 15,
    context: Context? = null
) {
    private val history = ArrayDeque<Pair<String, String>>()
    private var prefs: SharedPreferences? = null

    var glossaryText: String = ""
        set(value) {
            field = value
            save()
        }

    init {
        context?.let { attach(it) }
    }

    @Synchronized
    fun attach(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        load()
    }

    @Synchronized
    fun addEntry(original: String, translated: String) {
        if (original.isBlank() || translated.isBlank()) return
        if (history.lastOrNull()?.first == original) return
        history.addLast(original to translated)
        while (history.size > maxEntries) history.removeFirst()
        save()
    }

    @Synchronized
    fun buildContextPrompt(): String {
        val sb = StringBuilder()
        if (glossaryText.isNotBlank()) {
            sb.append("Bảng thuật ngữ / xưng hô bắt buộc giữ nguyên:\n")
            sb.append(glossaryText.trim()).append("\n\n")
        }
        if (history.isNotEmpty()) {
            sb.append("Ngữ cảnh các câu ngay trước (để khớp xưng hô và mạch truyện):\n")
            history.forEach { (src, dst) ->
                sb.append("- ").append(src).append(" => ").append(dst).append("\n")
            }
            sb.append("\n")
        }
        return sb.toString()
    }

    @Synchronized
    fun clear() {
        history.clear()
        save()
    }

    private fun save() {
        val p = prefs ?: return
        val arr = JSONArray()
        for ((src, dst) in history) {
            val obj = JSONObject()
            obj.put("s", src)
            obj.put("t", dst)
            arr.put(obj)
        }
        p.edit()
            .putString(KEY_HISTORY, arr.toString())
            .putString(KEY_GLOSSARY, glossaryText)
            .apply()
    }

    private fun load() {
        val p = prefs ?: return
        glossaryText = p.getString(KEY_GLOSSARY, "").orEmpty()
        history.clear()
        val raw = p.getString(KEY_HISTORY, null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val src = obj.optString("s")
                val dst = obj.optString("t")
                if (src.isNotBlank() && dst.isNotBlank()) {
                    history.addLast(src to dst)
                }
            }
            while (history.size > maxEntries) history.removeFirst()
        } catch (_: Exception) {
            history.clear()
        }
    }

    companion object {
        private const val PREF_NAME = "context_translate_memory"
        private const val KEY_HISTORY = "history_json"
        private const val KEY_GLOSSARY = "glossary_text"
    }
}