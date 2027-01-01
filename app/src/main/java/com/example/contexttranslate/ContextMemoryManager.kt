package com.example.contexttranslate

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class GlossarySet(
    val id: String,
    val name: String,
    val content: String,
    val isDefault: Boolean = false
)

data class AnkiCard(
    val front: String,
    val back: String,
    val sourceLang: String,
    val targetLang: String,
    val timestamp: Long
)

class ContextMemoryManager(
    private val maxEntries: Int = 6,
    context: Context? = null
) {
    private val history = ArrayDeque<Pair<String, String>>()
    private val glossarySets = mutableListOf<GlossarySet>()
    private val ankiCards = mutableListOf<AnkiCard>()
    private val ankiCardKeys = HashSet<String>()
    private var activeGlossaryId: String = DEFAULT_GLOSSARY_ID
    private var prefs: SharedPreferences? = null

    var glossaryText: String
        get() = getActiveGlossarySet().content
        set(value) {
            updateGlossaryContent(activeGlossaryId, value)
        }

    init {
        ensureDefaultGlossaryExists()
        context?.let { attach(it) }
    }

    @Synchronized
    fun attach(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        load()
    }

    @Synchronized
    fun reloadGlossaryFromPrefs() {
        val p = prefs ?: return
        loadGlossaries(p)
    }

    @Synchronized
    fun getGlossarySets(): List<GlossarySet> {
        ensureDefaultGlossaryExists()
        return glossarySets.toList()
    }

    @Synchronized
    fun getActiveGlossarySet(): GlossarySet {
        ensureDefaultGlossaryExists()
        return glossarySets.firstOrNull { it.id == activeGlossaryId } ?: glossarySets.first()
    }

    @Synchronized
    fun setActiveGlossarySet(id: String) {
        ensureDefaultGlossaryExists()
        if (glossarySets.any { it.id == id }) {
            activeGlossaryId = id
            saveGlossaries()
        }
    }

    @Synchronized
    fun createGlossarySet(name: String, content: String = ""): Result<GlossarySet> {
        ensureDefaultGlossaryExists()
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            return Result.failure(Exception("Vui lòng nhập tên bộ thuật ngữ"))
        }
        if (glossarySets.size >= MAX_GLOSSARY_SETS) {
            return Result.failure(Exception("Đã đạt giới hạn tối đa $MAX_GLOSSARY_SETS bộ thuật ngữ"))
        }
        val newSet = GlossarySet(
            id = "set_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            content = content.trim(),
            isDefault = false
        )
        glossarySets.add(newSet)
        activeGlossaryId = newSet.id
        saveGlossaries()
        return Result.success(newSet)
    }

    @Synchronized
    fun renameGlossarySet(id: String, newName: String): Result<Unit> {
        val cleanName = newName.trim()
        if (cleanName.isEmpty()) {
            return Result.failure(Exception("Tên bộ không được để trống"))
        }
        val idx = glossarySets.indexOfFirst { it.id == id }
        if (idx < 0) return Result.failure(Exception("Không tìm thấy bộ thuật ngữ"))
        if (glossarySets[idx].isDefault) {
            return Result.failure(Exception("Không thể đổi tên bộ đề xuất mặc định"))
        }
        glossarySets[idx] = glossarySets[idx].copy(name = cleanName)
        saveGlossaries()
        return Result.success(Unit)
    }

    @Synchronized
    fun updateGlossaryContent(id: String, content: String) {
        ensureDefaultGlossaryExists()
        val idx = glossarySets.indexOfFirst { it.id == id }
        if (idx >= 0) {
            glossarySets[idx] = glossarySets[idx].copy(content = content)
            saveGlossaries()
        }
    }

    @Synchronized
    fun deleteGlossarySet(id: String): Result<Unit> {
        val idx = glossarySets.indexOfFirst { it.id == id }
        if (idx < 0) return Result.failure(Exception("Không tìm thấy bộ thuật ngữ"))
        if (glossarySets[idx].isDefault) {
            return Result.failure(Exception("Không thể xóa bộ đề xuất mặc định"))
        }
        glossarySets.removeAt(idx)
        if (activeGlossaryId == id) {
            activeGlossaryId = DEFAULT_GLOSSARY_ID
        }
        ensureDefaultGlossaryExists()
        saveGlossaries()
        return Result.success(Unit)
    }

    @Synchronized
    fun resetDefaultGlossary() {
        val idx = glossarySets.indexOfFirst { it.isDefault }
        if (idx >= 0) {
            glossarySets[idx] = defaultPreset()
        } else {
            glossarySets.add(0, defaultPreset())
        }
        saveGlossaries()
    }

    @Synchronized
    fun addEntry(
        original: String,
        translated: String,
        sourceLang: String = "",
        targetLang: String = ""
    ) {
        val src = original.replace('\n', ' ').trim()
        val dst = translated.replace('\n', ' ').trim()
        if (src.isBlank() || dst.isBlank()) return

        if (history.lastOrNull()?.first != src) {
            history.addLast(src to dst)
            while (history.size > maxEntries) history.removeFirst()
        }

        // Lưu thêm vào kho từ vựng Anki (bỏ qua ký tự quá ngắn hoặc giống hệt bản gốc)
        if (src.length >= 2 && !src.equals(dst, ignoreCase = true)) {
            val key = makeCardKey(src, dst)
            if (ankiCardKeys.add(key)) {
                ankiCards.add(
                    AnkiCard(
                        front = src,
                        back = dst,
                        sourceLang = sourceLang,
                        targetLang = targetLang,
                        timestamp = System.currentTimeMillis()
                    )
                )
                while (ankiCards.size > MAX_ANKI_CARDS) {
                    val removed = ankiCards.removeAt(0)
                    ankiCardKeys.remove(makeCardKey(removed.front, removed.back))
                }
            }
        }
        saveHistoryAndAnki()
    }

    @Synchronized
    fun getAnkiCardCount(): Int = ankiCards.size

    @Synchronized
    fun getAnkiCards(): List<AnkiCard> = ankiCards.toList()

    @Synchronized
    fun clearAnkiCards() {
        ankiCards.clear()
        ankiCardKeys.clear()
        saveHistoryAndAnki()
    }

    @Synchronized
    fun exportAnkiTsv(
        includeHistory: Boolean,
        includeGlossary: Boolean
    ): String = buildString {
        append("#separator:tab\n")
        append("#html:false\n")
        append("#tags:ContextTranslate\n")

        val seen = HashSet<String>()

        fun sanitize(text: String): String =
            text.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim()

        fun addRow(front: String, back: String, tag: String) {
            val f = sanitize(front)
            val b = sanitize(back)
            if (f.isEmpty() || b.isEmpty()) return
            if (!seen.add(makeCardKey(f, b))) return
            append(f).append('\t').append(b).append('\t').append(tag).append('\n')
        }

        if (includeGlossary) {
            val active = getActiveGlossarySet()
            val tagSlug = active.name.replace(WHITESPACE_REGEX, "_")
            active.content.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
                val pair = splitGlossaryLine(trimmed) ?: return@forEach
                addRow(pair.first, pair.second, "ContextTranslate ThuatNgu $tagSlug")
            }
        }

        if (includeHistory) {
            for (card in ankiCards) {
                val langTag = if (card.sourceLang.isNotBlank() && card.targetLang.isNotBlank()) {
                    val s = card.sourceLang.replace(WHITESPACE_REGEX, "_")
                    val t = card.targetLang.replace(WHITESPACE_REGEX, "_")
                    "ContextTranslate ${s}_to_${t}"
                } else {
                    "ContextTranslate"
                }
                addRow(card.front, card.back, langTag)
            }
        }
    }

    private fun makeCardKey(front: String, back: String): String =
        "${front.lowercase()}||${back.lowercase()}"

    private fun splitGlossaryLine(line: String): Pair<String, String>? {
        for (d in GLOSSARY_DELIMITERS) {
            val idx = line.indexOf(d)
            if (idx > 0 && idx + d.length < line.length) {
                val left = line.substring(0, idx).trim()
                val right = line.substring(idx + d.length).trim()
                if (left.isNotEmpty() && right.isNotEmpty()) return left to right
            }
        }
        return null
    }

    @Synchronized
    fun buildContextPrompt(): String = buildString {
        val g = getActiveGlossarySet().content.trim()
        if (g.isNotEmpty()) {
            append("Glossary:\n")
            append(g.take(400)).append("\n\n")
        }
        if (history.isNotEmpty()) {
            append("Context:\n")
            history.takeLast(5).forEach { (src, dst) ->
                append("- ").append(src.take(60)).append("=>").append(dst.take(60)).append("\n")
            }
            append("\n")
        }
    }

    @Synchronized
    fun clear() {
        history.clear()
        saveHistoryAndAnki()
    }

    private fun ensureDefaultGlossaryExists() {
        if (glossarySets.none { it.isDefault }) {
            glossarySets.add(0, defaultPreset())
        }
        if (glossarySets.none { it.id == activeGlossaryId }) {
            activeGlossaryId = glossarySets.first().id
        }
    }

    private fun defaultPreset() = GlossarySet(
        id = DEFAULT_GLOSSARY_ID,
        name = DEFAULT_GLOSSARY_NAME,
        content = DEFAULT_GLOSSARY_CONTENT,
        isDefault = true
    )

    private fun saveGlossaries() {
        val p = prefs ?: return
        val arr = JSONArray()
        for (set in glossarySets) {
            arr.put(
                JSONObject().apply {
                    put("id", set.id)
                    put("name", set.name)
                    put("content", set.content)
                    put("isDefault", set.isDefault)
                }
            )
        }
        p.edit()
            .putString(KEY_GLOSSARY_SETS, arr.toString())
            .putString(KEY_ACTIVE_GLOSSARY_ID, activeGlossaryId)
            .putString(KEY_GLOSSARY, getActiveGlossarySet().content)
            .apply()
    }

    private fun saveHistoryAndAnki() {
        val p = prefs ?: return
        val histArr = JSONArray()
        for ((src, dst) in history) {
            histArr.put(JSONObject().apply {
                put("s", src)
                put("t", dst)
            })
        }
        val ankiArr = JSONArray()
        for (c in ankiCards) {
            ankiArr.put(JSONObject().apply {
                put("f", c.front)
                put("b", c.back)
                put("sl", c.sourceLang)
                put("tl", c.targetLang)
                put("ts", c.timestamp)
            })
        }
        p.edit()
            .putString(KEY_HISTORY, histArr.toString())
            .putString(KEY_ANKI_CARDS, ankiArr.toString())
            .apply()
    }

    private fun load() {
        val p = prefs ?: return
        loadGlossaries(p)

        history.clear()
        p.getString(KEY_HISTORY, null)?.let { raw ->
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val src = obj.optString("s")
                    val dst = obj.optString("t")
                    if (src.isNotBlank() && dst.isNotBlank()) history.addLast(src to dst)
                }
                while (history.size > maxEntries) history.removeFirst()
            } catch (_: Exception) {
                history.clear()
            }
        }

        ankiCards.clear()
        ankiCardKeys.clear()
        p.getString(KEY_ANKI_CARDS, null)?.let { raw ->
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val f = obj.optString("f")
                    val b = obj.optString("b")
                    if (f.isNotBlank() && b.isNotBlank()) {
                        val key = makeCardKey(f, b)
                        if (ankiCardKeys.add(key)) {
                            ankiCards.add(
                                AnkiCard(
                                    front = f,
                                    back = b,
                                    sourceLang = obj.optString("sl"),
                                    targetLang = obj.optString("tl"),
                                    timestamp = obj.optLong("ts", 0L)
                                )
                            )
                        }
                    }
                }
                while (ankiCards.size > MAX_ANKI_CARDS) {
                    val removed = ankiCards.removeAt(0)
                    ankiCardKeys.remove(makeCardKey(removed.front, removed.back))
                }
            } catch (_: Exception) {
                ankiCards.clear()
                ankiCardKeys.clear()
            }
        }
    }

    private fun loadGlossaries(p: SharedPreferences) {
        glossarySets.clear()
        val setsJson = p.getString(KEY_GLOSSARY_SETS, null)
        if (!setsJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(setsJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    glossarySets.add(
                        GlossarySet(
                            id = obj.optString("id", UUID.randomUUID().toString().take(8)),
                            name = obj.optString("name", "Bộ thuật ngữ"),
                            content = obj.optString("content", ""),
                            isDefault = obj.optBoolean("isDefault", false)
                        )
                    )
                }
            } catch (_: Exception) {
                glossarySets.clear()
            }
        }

        ensureDefaultGlossaryExists()

        // Di chuyển dữ liệu bảng thuật ngữ cũ (nếu có) sang 1 bộ riêng
        if (setsJson.isNullOrBlank()) {
            val legacyGlossary = p.getString(KEY_GLOSSARY, "").orEmpty().trim()
            if (legacyGlossary.isNotEmpty()) {
                val migrated = GlossarySet(
                    id = "legacy_migrated",
                    name = "Bộ đã lưu trước đó",
                    content = legacyGlossary,
                    isDefault = false
                )
                glossarySets.add(migrated)
                activeGlossaryId = migrated.id
            } else {
                activeGlossaryId = DEFAULT_GLOSSARY_ID
            }
            saveGlossaries()
        } else {
            val savedActive = p.getString(KEY_ACTIVE_GLOSSARY_ID, DEFAULT_GLOSSARY_ID)
                ?: DEFAULT_GLOSSARY_ID
            activeGlossaryId = if (glossarySets.any { it.id == savedActive }) {
                savedActive
            } else {
                DEFAULT_GLOSSARY_ID
            }
        }
    }

    companion object {
        const val MAX_GLOSSARY_SETS = 10
        const val MAX_ANKI_CARDS = 1000
        const val DEFAULT_GLOSSARY_ID = "default_preset"
        const val DEFAULT_GLOSSARY_NAME = "Đề xuất mặc định (Truyện / Manga)"

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val GLOSSARY_DELIMITERS = listOf("=>", "->", "=", ":")

        private const val DEFAULT_GLOSSARY_CONTENT =
            "I / me -> tôi / tao / ta (theo vai vế nhân vật)\n" +
                    "you -> cậu / bạn / anh / em / mày (theo ngữ cảnh)\n" +
                    "he / him -> hắn / anh ta / cậu ấy / ông ta\n" +
                    "she / her -> cô ấy / cô ta / bà ta\n" +
                    "we / us -> chúng tôi / chúng ta / bọn tao\n" +
                    "they / them -> họ / bọn họ / bọn chúng\n" +
                    "san / kun / chan -> giữ tự nhiên hoặc đổi theo vai vế\n" +
                    "senpai -> tiền bối / đàn anh / đàn chị\n" +
                    "sensei -> thầy / cô / bác sĩ"

        private const val PREF_NAME = "context_translate_memory"
        private const val KEY_HISTORY = "history_json"
        private const val KEY_GLOSSARY = "glossary_text"
        private const val KEY_GLOSSARY_SETS = "glossary_sets_json"
        private const val KEY_ACTIVE_GLOSSARY_ID = "active_glossary_id"
        private const val KEY_ANKI_CARDS = "anki_cards_json"
    }
}
