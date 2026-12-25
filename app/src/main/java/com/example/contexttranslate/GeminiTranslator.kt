package com.example.contexttranslate

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiTranslator(
    private val memory: ContextMemoryManager
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .build()

    // Ghi nhớ model có hỗ trợ thinkingConfig hay không để tránh gọi 2 lần mỗi lượt
    @Volatile
    private var thinkingSupported: Boolean = true

    // Cache bản dịch trong phiên chạy để dịch lại tức thì (0ms)
    private val cache = LinkedHashMap<String, String>(200, 0.75f, true)

    private fun getCached(key: String): String? = synchronized(cache) { cache[key] }

    private fun putCached(key: String, value: String) = synchronized(cache) {
        cache[key] = value
        if (cache.size > 300) {
            val it = cache.entries.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }

    suspend fun translateBatch(
        apiKey: String,
        sourceLang: String,
        lines: List<String>,
        targetLang: String = "Tiếng Việt"
    ): List<String> = withContext(Dispatchers.IO) {
        if (lines.isEmpty() || apiKey.isBlank()) return@withContext lines

        val (srcLang, dstLang) = if (sourceLang.contains(" sang ")) {
            val parts = sourceLang.split(" sang ", limit = 2)
            parts[0].trim() to parts[1].trim()
        } else {
            sourceLang.trim() to targetLang.trim()
        }

        val out = lines.toMutableList()
        val missingBuilder = StringBuilder()
        var missingCount = 0

        for (i in lines.indices) {
            val key = "$srcLang|$dstLang|${lines[i]}"
            val cached = getCached(key)
            if (cached != null) {
                out[i] = cached
            } else {
                val clean = lines[i].replace("\n", " ").trim()
                missingBuilder.append(i).append("|").append(clean).append("\n")
                missingCount++
            }
        }

        // Tất cả đều có trong cache -> trả về ngay lập tức
        if (missingCount == 0) return@withContext out

        val glossary = memory.glossaryText.trim()
        val prompt = buildString {
            append("Translate each line from $srcLang to $dstLang for manga/UI speech bubbles.\n")
            append("Strict format: id|translation (one per line).\n")
            append("Do NOT repeat the source text. Do NOT add extra text or quotes.\n")
            if (glossary.isNotEmpty()) {
                append("Terms:\n").append(glossary.take(300)).append("\n")
            }
            append(missingBuilder.toString().trimEnd())
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=$apiKey"

        fun executeRequest(includeThinkingBudget: Boolean): Pair<Int, String> {
            val genConfig = JSONObject().apply {
                put("temperature", 0.1)
                if (includeThinkingBudget) {
                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
            }
            val bodyJson = JSONObject().apply {
                put("contents", JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(
                        JSONObject().put("text", prompt)
                    ))
                ))
                put("generationConfig", genConfig)
            }
            val request = Request.Builder()
                .url(url)
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(request).execute().use { resp ->
                return resp.code to resp.body?.string().orEmpty()
            }
        }

        try {
            var (code, raw) = executeRequest(includeThinkingBudget = thinkingSupported)
            if (code == 400 && thinkingSupported) {
                // Model không hỗ trợ thinkingConfig -> tắt vĩnh viễn cho các lần sau
                thinkingSupported = false
                val fallback = executeRequest(includeThinkingBudget = false)
                code = fallback.first
                raw = fallback.second
            }
            if (code !in 200..299) return@withContext out

            val text = JSONObject(raw)
                .getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
                .trim()

            text.lineSequence().forEach { line ->
                val firstSep = line.indexOf('|')
                if (firstSep <= 0) return@forEach
                val id = line.substring(0, firstSep).trim().toIntOrNull() ?: return@forEach
                // Lấy phần sau dấu | cuối cùng để đảm bảo không bao giờ dính lại câu gốc
                val translated = line.substringAfterLast('|').trim()
                if (id in out.indices && translated.isNotEmpty()) {
                    out[id] = translated
                    putCached("$srcLang|$dstLang|${lines[id]}", translated)
                    memory.addEntry(lines[id], translated)
                }
            }
            out
        } catch (_: Exception) {
            out
        }
    }
}