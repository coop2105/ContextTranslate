package com.example.contexttranslate

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class AiProvider(val displayName: String) {
    AUTO("Tự động nhận diện"),
    GEMINI("Google Gemini"),
    OPENAI("OpenAI"),
    OPENROUTER("OpenRouter"),
    GROQ("Groq"),
    DEEPSEEK("DeepSeek"),
    CLAUDE("Anthropic Claude"),
    XAI("xAI (Grok)"),
    CUSTOM("Tùy chỉnh (OpenAI-compatible)");

    companion object {
        fun fromName(name: String?): AiProvider =
            entries.firstOrNull { it.name == name } ?: AUTO
    }
}

class GeminiTranslator(
    private val memory: ContextMemoryManager
) {
    companion object {
        private const val MODE_STANDARD = "standard"
        private const val MAX_CACHE_SIZE = 400
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        private val NON_DIGIT_REGEX = Regex("[^0-9]")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val RETRY_DELAY_REGEX = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)s\"")

        private val CHINESE_REGEX = Regex("[\\u3400-\\u4DBF\\u4E00-\\u9FFF\\u3000-\\u303F]+")
        private val JAPANESE_REGEX = Regex("[\\u3040-\\u30FF\\u31F0-\\u31FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\u3000-\\u303F]+")
        private val KOREAN_REGEX = Regex("[\\u1100-\\u11FF\\u3130-\\u318F\\uAC00-\\uD7AF]+")
        private val ARABIC_REGEX = Regex("[\\u0600-\\u06FF]+")
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .build()

    // Thứ tự ưu tiên cho từng hãng AI (bạn có thể đổi mã model Gemini theo danh sách tích xanh trên AI Studio)
    private val geminiModels = listOf(
        "gemini-3.1-flash-lite",
        "gemini-3.5-flash-lite",
        "gemini-3-flash-preview",
        "gemini-3.6-flash",
        "gemini-3.8-flash"
    )
    private val openaiModels = listOf("gpt-4o-mini", "gpt-4.1-mini")
    private val openRouterModels = listOf(
        "google/gemini-2.0-flash-exp:free",
        "meta-llama/llama-3.3-70b-instruct:free",
        "openai/gpt-4o-mini"
    )
    private val groqModels = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
    private val deepseekModels = listOf("deepseek-chat")
    private val claudeModels = listOf("claude-3-5-haiku-latest", "claude-3-5-sonnet-latest")
    private val xaiModels = listOf("grok-2-latest", "grok-beta")

    private val cooldownUntil = ConcurrentHashMap<String, Long>()
    private val thinkingUnsupported = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var activeModelKey: String? = null

    var onModelChanged: ((oldModel: String?, newModel: String, reason: String?) -> Unit)? = null
    var onStatusMessage: ((String) -> Unit)? = null

    private val cache = object : LinkedHashMap<String, String>(300, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_CACHE_SIZE
    }

    // Bộ dịch thường offline (ML Kit)
    private var mlTranslator: Translator? = null
    private var mlLangPairKey: String = ""
    private val downloadedPairs = ConcurrentHashMap.newKeySet<String>()

    fun resolveProvider(selected: AiProvider, apiKey: String): AiProvider {
        if (selected != AiProvider.AUTO) return selected
        val key = apiKey.trim()
        return when {
            key.startsWith("sk-ant-") -> AiProvider.CLAUDE
            key.startsWith("sk-or-") -> AiProvider.OPENROUTER
            key.startsWith("gsk_") -> AiProvider.GROQ
            key.startsWith("xai-") -> AiProvider.XAI
            key.startsWith("AIza") || key.startsWith("AQ.") -> AiProvider.GEMINI
            key.startsWith("sk-") -> AiProvider.OPENAI
            else -> AiProvider.GEMINI
        }
    }

    private fun modelsFor(provider: AiProvider, customModel: String): List<String> = when (provider) {
        AiProvider.GEMINI, AiProvider.AUTO -> geminiModels
        AiProvider.OPENAI -> openaiModels
        AiProvider.OPENROUTER -> openRouterModels
        AiProvider.GROQ -> groqModels
        AiProvider.DEEPSEEK -> deepseekModels
        AiProvider.CLAUDE -> claudeModels
        AiProvider.XAI -> xaiModels
        AiProvider.CUSTOM -> customModel
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf("gpt-4o-mini") }
    }

    fun getCurrentModel(
        translateMode: String = "ai",
        provider: AiProvider = AiProvider.AUTO,
        apiKey: String = "",
        customModel: String = ""
    ): String {
        if (translateMode == MODE_STANDARD) return "Dịch thường (ML Kit)"
        val resolved = resolveProvider(provider, apiKey)
        val active = activeModelKey
        if (active != null && active.startsWith("${resolved.name}:")) {
            return active.substringAfter(':')
        }
        return modelsFor(resolved, customModel).first()
    }

    private fun getCached(key: String): String? = synchronized(cache) { cache[key] }

    private fun putCached(key: String, value: String) = synchronized(cache) {
        cache[key] = value
    }

    private fun saveTranslatedEntry(
        cachePrefix: String,
        srcLine: String,
        translated: String,
        srcLang: String,
        dstLang: String
    ) {
        putCached("$cachePrefix|$srcLine", translated)
        memory.addEntry(srcLine, translated, srcLang, dstLang)
    }

    suspend fun translateBatch(
        apiKey: String,
        sourceLang: String,
        lines: List<String>,
        targetLang: String = "Tiếng Việt",
        translateMode: String = "ai",
        provider: AiProvider = AiProvider.AUTO,
        customBaseUrl: String = "",
        customModel: String = ""
    ): List<String> = withContext(Dispatchers.IO) {
        if (lines.isEmpty()) return@withContext lines

        val (srcLang, dstLang) = if (sourceLang.contains(" sang ")) {
            val parts = sourceLang.split(" sang ", limit = 2)
            parts[0].trim() to parts[1].trim()
        } else {
            sourceLang.trim() to targetLang.trim()
        }

        if (srcLang == dstLang) return@withContext lines

        val cachePrefix = if (translateMode == MODE_STANDARD) "STD|$srcLang|$dstLang" else "AI|$srcLang|$dstLang"
        val out = lines.toMutableList()
        val missingIndices = mutableListOf<Int>()

        for (i in lines.indices) {
            val cached = getCached("$cachePrefix|${lines[i]}")
            if (cached != null) {
                out[i] = cached
            } else {
                missingIndices.add(i)
            }
        }

        if (missingIndices.isEmpty()) return@withContext out

        if (translateMode == MODE_STANDARD) {
            return@withContext translateWithMlKit(srcLang, dstLang, lines, out, missingIndices, cachePrefix)
        }

        val trimmedKey = apiKey.trim()
        if (trimmedKey.isBlank()) throw Exception("Chưa nhập AI API key")

        val resolvedProvider = resolveProvider(provider, trimmedKey)
        val contextPrompt = memory.buildContextPrompt().trim()
        val missingText = buildString {
            missingIndices.forEach { idx ->
                val clean = lines[idx].replace('\n', ' ').replace('|', ' ').trim()
                append(idx).append('|').append(clean).append('\n')
            }
        }.trimEnd()

        val prompt = buildString {
            append("Translate $srcLang->$dstLang (natural manga/UI style). Output ONLY `id|translation` per line.\n")
            append("Rules: keep `id`, no omissions, no source echo, no extra `|`, no pinyin/romaji/markdown/notes. Keep text already in $dstLang.\n")
            if (contextPrompt.isNotEmpty()) {
                append('\n').append(contextPrompt).append('\n')
            }
            append("\nLines:\n")
            append(missingText)
        }

        val batchStart = System.currentTimeMillis()
        val (usedModel, rawText) = executeAiWithFallback(
            provider = resolvedProvider,
            apiKey = trimmedKey,
            prompt = prompt,
            customBaseUrl = customBaseUrl,
            customModel = customModel
        )
        val batchMs = System.currentTimeMillis() - batchStart

        val cleanedText = stripCodeFences(rawText)
        val resolvedIds = HashSet<Int>()

        cleanedText.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            val firstSep = line.indexOf('|')
            if (firstSep <= 0) return@forEach

            val id = line.substring(0, firstSep).trim().replace(NON_DIGIT_REGEX, "").toIntOrNull()
                ?: return@forEach
            if (id !in out.indices) return@forEach

            val translated = cleanTranslatedLine(line.substring(firstSep + 1), srcLang, dstLang)
            if (!isSuspiciousTranslation(lines[id], translated)) {
                out[id] = translated
                saveTranslatedEntry(cachePrefix, lines[id], translated, srcLang, dstLang)
                resolvedIds.add(id)
            }
        }

        val failedIds = missingIndices.filter { it !in resolvedIds }
        val retryTargets = failedIds.take(4)
        var retryMs = 0L
        if (retryTargets.isNotEmpty()) {
            val retryStart = System.currentTimeMillis()
            val retryResults = coroutineScope {
                retryTargets.map { id ->
                    async(Dispatchers.IO) {
                        try {
                            val srcLine = lines[id].replace('\n', ' ').trim()
                            val singlePrompt = buildString {
                                append("Translate $srcLang->$dstLang. Return ONLY the final translation (no source echo, `|`, quotes, IDs, notes).\n")
                                if (contextPrompt.isNotEmpty()) append('\n').append(contextPrompt.take(250)).append('\n')
                                append("\nText:\n").append(srcLine)
                            }
                            val (_, singleRaw) = executeAiWithFallback(
                                provider = resolvedProvider,
                                apiKey = trimmedKey,
                                prompt = singlePrompt,
                                customBaseUrl = customBaseUrl,
                                customModel = customModel
                            )
                            val singleClean = cleanTranslatedLine(stripCodeFences(singleRaw), srcLang, dstLang)
                            if (!isSuspiciousTranslation(srcLine, singleClean)) {
                                id to singleClean
                            } else {
                                null
                            }
                        } catch (_: Exception) {
                            null
                        }
                    }
                }.awaitAll()
            }
            retryMs = System.currentTimeMillis() - retryStart
            for (pair in retryResults) {
                if (pair == null) continue
                val (id, singleClean) = pair
                out[id] = singleClean
                saveTranslatedEntry(cachePrefix, lines[id], singleClean, srcLang, dstLang)
                resolvedIds.add(id)
            }
        }

        android.util.Log.d(
            "CT_PERF",
            "BATCH model=$usedModel | batchMs=${batchMs}ms | retryMs=${retryMs}ms | promptLen=${prompt.length} | outLen=${rawText.length} | missing=${missingIndices.size} | failed=${failedIds.size} | resolved=${resolvedIds.size}"
        )

        if (resolvedIds.isEmpty()) {
            throw Exception("Phản hồi sai định dạng ($usedModel): ${cleanedText.take(60)}")
        }

        out
    }

    private suspend fun translateWithMlKit(
        srcLang: String,
        dstLang: String,
        lines: List<String>,
        out: MutableList<String>,
        missingIndices: List<Int>,
        cachePrefix: String
    ): List<String> {
        val srcCode = toMlKitLang(srcLang)
            ?: throw Exception("Dịch thường chưa hỗ trợ ngôn ngữ nguồn: $srcLang")
        val dstCode = toMlKitLang(dstLang)
            ?: throw Exception("Dịch thường chưa hỗ trợ ngôn ngữ đích: $dstLang")

        val pairKey = "$srcCode->$dstCode"
        val translator = synchronized(this) {
            if (mlTranslator != null && mlLangPairKey == pairKey) {
                mlTranslator!!
            } else {
                try { mlTranslator?.close() } catch (_: Exception) {}
                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(srcCode)
                    .setTargetLanguage(dstCode)
                    .build()
                Translation.getClient(options).also {
                    mlTranslator = it
                    mlLangPairKey = pairKey
                }
            }
        }

        if (!downloadedPairs.contains(pairKey)) {
            onStatusMessage?.invoke("Đang kiểm tra / tải gói dịch offline ($srcLang → $dstLang)...")
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            downloadedPairs.add(pairKey)
        }

        for (id in missingIndices) {
            val clean = lines[id].replace('\n', ' ').trim()
            if (clean.isEmpty()) continue
            val translated = translator.translate(clean).await().trim()
            if (translated.isNotEmpty()) {
                out[id] = translated
                saveTranslatedEntry(cachePrefix, lines[id], translated, srcLang, dstLang)
            }
        }
        return out
    }

    private fun toMlKitLang(label: String): String? = when (label) {
        "Tiếng Việt" -> TranslateLanguage.VIETNAMESE
        "Tiếng Anh" -> TranslateLanguage.ENGLISH
        "Tiếng Nhật" -> TranslateLanguage.JAPANESE
        "Tiếng Hàn" -> TranslateLanguage.KOREAN
        "Tiếng Trung" -> TranslateLanguage.CHINESE
        "Tiếng Tây Ban Nha" -> TranslateLanguage.SPANISH
        "Tiếng Đức" -> TranslateLanguage.GERMAN
        "Tiếng Pháp" -> TranslateLanguage.FRENCH
        "Tiếng Bồ Đào Nha" -> TranslateLanguage.PORTUGUESE
        "Tiếng Ý" -> TranslateLanguage.ITALIAN
        "Tiếng Indonesia" -> TranslateLanguage.INDONESIAN
        else -> null
    }

    private fun isNonLatinLang(lang: String): Boolean {
        val l = lang.lowercase()
        return l.contains("trung") || l.contains("chinese") ||
                l.contains("nhật") || l.contains("japanese") ||
                l.contains("hàn") || l.contains("korean") ||
                l.contains("ả rập") || l.contains("arabic")
    }

    private fun stripCodeFences(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("```")) {
            val firstNewline = text.indexOf('\n')
            text = if (firstNewline >= 0) text.substring(firstNewline + 1) else text.removePrefix("```")
        }
        if (text.endsWith("```")) {
            text = text.removeSuffix("```")
        }
        return text.trim()
    }

    private fun cleanTranslatedLine(s: String, srcLang: String = "", dstLang: String = ""): String {
        var cleaned = s.trim()

        // Nếu model lỡ nối thêm "chữ gốc | bản dịch" thì chỉ giữ lại phần bản dịch cuối cùng
        if (cleaned.contains('|')) {
            val parts = cleaned.split('|').map { it.trim() }.filter { it.isNotEmpty() }
            cleaned = if (parts.size >= 2) parts.last() else cleaned.replace('|', ' ').trim()
        }

        if (cleaned.length >= 2 &&
            ((cleaned.startsWith('"') && cleaned.endsWith('"')) ||
                    (cleaned.startsWith('\'') && cleaned.endsWith('\'')))
        ) {
            cleaned = cleaned.substring(1, cleaned.length - 1).trim()
        }

        // Nếu đích là ngôn ngữ hệ Latin nhưng model lỡ dính kèm cụm chữ hệ khác
        if (srcLang.isNotBlank() && dstLang.isNotBlank() && !isNonLatinLang(dstLang)) {
            val src = srcLang.lowercase()
            val foreignRegex = when {
                src.contains("trung") || src.contains("chinese") -> CHINESE_REGEX
                src.contains("nhật") || src.contains("japanese") -> JAPANESE_REGEX
                src.contains("hàn") || src.contains("korean") -> KOREAN_REGEX
                src.contains("ả rập") || src.contains("arabic") -> ARABIC_REGEX
                else -> null
            }
            if (foreignRegex != null) {
                val foreignCount = foreignRegex.findAll(cleaned).sumOf { it.value.length }
                val latinCount = cleaned.count { it.isLetter() && (it.code < 0x0250 || it.code in 0x1EA0..0x1EF9) }
                if (foreignCount > 0 && latinCount > foreignCount) {
                    cleaned = cleaned.replace(foreignRegex, " ")
                }
            }
        }

        return cleaned.replace(MULTI_SPACE_REGEX, " ").trim()
    }

    private fun isSuspiciousTranslation(src: String, dst: String): Boolean {
        val s = src.trim()
        val d = dst.trim()
        if (d.isEmpty()) return true
        if (s.length >= 20 && d.length <= 3) return true
        if (s.any { it.isLetterOrDigit() } && d.none { it.isLetterOrDigit() }) return true
        return false
    }

    private fun executeAiWithFallback(
        provider: AiProvider,
        apiKey: String,
        prompt: String,
        customBaseUrl: String,
        customModel: String
    ): Pair<String, String> {
        val models = modelsFor(provider, customModel)
        val now = System.currentTimeMillis()
        var lastError: Exception? = null
        var triedAny = false
        var switchReason: String? = null

        for (model in models) {
            val modelKey = "${provider.name}:$model"
            val unlockTime = cooldownUntil[modelKey] ?: 0L
            if (now < unlockTime) {
                if (switchReason == null) switchReason = "đang tạm nghỉ"
                continue
            }

            triedAny = true
            val reqStart = System.currentTimeMillis()
            try {
                var retriedWithoutThinking = false
                val (code, raw, retryAfter) = when (provider) {
                    AiProvider.GEMINI, AiProvider.AUTO -> {
                        val tryThinking = !thinkingUnsupported.contains(model)
                        var resp = callGemini(apiKey, model, prompt, tryThinking)
                        if (resp.first == 400 && tryThinking) {
                            thinkingUnsupported.add(model)
                            retriedWithoutThinking = true
                            resp = callGemini(apiKey, model, prompt, includeThinkingBudget = false)
                        }
                        resp
                    }
                    AiProvider.CLAUDE -> callClaude(apiKey, model, prompt)
                    AiProvider.OPENAI -> callOpenAiCompatible("https://api.openai.com/v1/chat/completions", apiKey, model, prompt, false)
                    AiProvider.OPENROUTER -> callOpenAiCompatible("https://openrouter.ai/api/v1/chat/completions", apiKey, model, prompt, true)
                    AiProvider.GROQ -> callOpenAiCompatible("https://api.groq.com/openai/v1/chat/completions", apiKey, model, prompt, false)
                    AiProvider.DEEPSEEK -> callOpenAiCompatible("https://api.deepseek.com/chat/completions", apiKey, model, prompt, false)
                    AiProvider.XAI -> callOpenAiCompatible("https://api.x.ai/v1/chat/completions", apiKey, model, prompt, false)
                    AiProvider.CUSTOM -> callOpenAiCompatible(normalizeCustomEndpoint(customBaseUrl), apiKey, model, prompt, false)
                }
                android.util.Log.d(
                    "CT_PERF",
                    "AI model=$model | http=$code | ms=${System.currentTimeMillis() - reqStart} | promptLen=${prompt.length} | retryNoThinking=$retriedWithoutThinking"
                )

                if (code in 200..299) {
                    val extracted = extractResponseText(provider, raw)
                    cooldownUntil.remove(modelKey)
                    val previousKey = activeModelKey
                    activeModelKey = modelKey
                    if (previousKey != modelKey) {
                        val prevName = previousKey?.substringAfter(':')
                        val reason = when {
                            prevName == null -> null
                            switchReason != null -> switchReason
                            else -> "đã hồi quota"
                        }
                        onModelChanged?.invoke(prevName, model, reason)
                    }
                    return model to extracted
                }

                val errMsg = parseApiErrorMessage(raw)
                when (code) {
                    429 -> {
                        cooldownUntil[modelKey] = System.currentTimeMillis() + parseRetryDelayMs(retryAfter, raw)
                        switchReason = "HTTP 429"
                        lastError = Exception("HTTP 429 ($model)")
                        continue
                    }
                    503 -> {
                        cooldownUntil[modelKey] = System.currentTimeMillis() + 30_000L
                        switchReason = "HTTP 503"
                        lastError = Exception("HTTP 503 ($model)")
                        continue
                    }
                    404 -> {
                        cooldownUntil[modelKey] = System.currentTimeMillis() + 6 * 3600_000L
                        switchReason = "HTTP 404"
                        lastError = Exception("HTTP 404 ($model không khả dụng)")
                        continue
                    }
                    else -> throw Exception("HTTP $code ($model): ${errMsg.take(80)}")
                }
            } catch (e: Exception) {
                val elapsed = System.currentTimeMillis() - reqStart
                val errName = e.javaClass.simpleName
                val errMsg = e.message.orEmpty()
                android.util.Log.d(
                    "CT_PERF",
                    "AI model=$model | ERR=$errName | ms=$elapsed | msg=${errMsg.take(60)}"
                )
                if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                    cooldownUntil[modelKey] = System.currentTimeMillis() + 15_000L
                    switchReason = "timeout"
                }
                lastError = e
                if (errMsg.startsWith("HTTP ") &&
                    !errMsg.startsWith("HTTP 429") &&
                    !errMsg.startsWith("HTTP 503") &&
                    !errMsg.startsWith("HTTP 404")
                ) {
                    throw e
                }
            }
        }

        if (!triedAny) {
            throw Exception("Tất cả model (${provider.displayName}) đang tạm hết quota, vui lòng thử lại sau")
        }

        throw lastError ?: Exception("Không gọi được model ${provider.displayName} nào")
    }

    private fun normalizeCustomEndpoint(rawBase: String): String {
        val base = rawBase.trim().trimEnd('/')
        if (base.isBlank()) throw Exception("Chưa nhập Base URL cho AI tùy chỉnh")
        return when {
            base.endsWith("/chat/completions", ignoreCase = true) -> base
            base.endsWith("/v1", ignoreCase = true) -> "$base/chat/completions"
            else -> "$base/v1/chat/completions"
        }
    }

    private fun callGemini(
        apiKey: String,
        model: String,
        prompt: String,
        includeThinkingBudget: Boolean
    ): Triple<Int, String, String?> {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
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
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(request).execute().use { resp ->
            return Triple(resp.code, resp.body?.string().orEmpty(), resp.header("Retry-After"))
        }
    }

    private fun callOpenAiCompatible(
        endpoint: String,
        apiKey: String,
        model: String,
        prompt: String,
        isOpenRouter: Boolean
    ): Triple<Int, String, String?> {
        val bodyJson = JSONObject().apply {
            put("model", model)
            put("temperature", 0.1)
            put("messages", JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                }
            ))
        }
        val builder = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $apiKey")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (isOpenRouter) {
            builder.header("X-Title", "ContextTranslate")
        }
        client.newCall(builder.build()).execute().use { resp ->
            return Triple(resp.code, resp.body?.string().orEmpty(), resp.header("Retry-After"))
        }
    }

    private fun callClaude(
        apiKey: String,
        model: String,
        prompt: String
    ): Triple<Int, String, String?> {
        val bodyJson = JSONObject().apply {
            put("model", model)
            put("max_tokens", 2048)
            put("temperature", 0.1)
            put("messages", JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                }
            ))
        }
        val request = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { resp ->
            return Triple(resp.code, resp.body?.string().orEmpty(), resp.header("Retry-After"))
        }
    }

    private fun extractResponseText(provider: AiProvider, raw: String): String {
        val json = JSONObject(raw)
        return when (provider) {
            AiProvider.GEMINI, AiProvider.AUTO -> {
                val candidates = json.optJSONArray("candidates") ?: run {
                    val reason = json.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                    throw Exception("Gemini không trả kết quả${if (reason.isNotBlank()) " ($reason)" else ""}")
                }
                if (candidates.length() == 0) throw Exception("Gemini trả danh sách rỗng")
                val parts = candidates.getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                buildString {
                    for (i in 0 until parts.length()) {
                        val part = parts.getJSONObject(i)
                        if (part.optBoolean("thought", false)) continue
                        val t = part.optString("text", "")
                        if (t.isNotEmpty()) append(t)
                    }
                }.trim()
            }
            AiProvider.CLAUDE -> {
                val content = json.getJSONArray("content")
                buildString {
                    for (i in 0 until content.length()) {
                        val item = content.getJSONObject(i)
                        if (item.optString("type") == "text") {
                            append(item.optString("text"))
                        }
                    }
                }.trim()
            }
            else -> json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim()
        }
    }

    private fun parseApiErrorMessage(raw: String): String = try {
        val obj = JSONObject(raw)
        val err = obj.opt("error")
        when (err) {
            is JSONObject -> err.optString("message").ifBlank { raw.take(80) }
            is String -> err
            else -> obj.optString("message").ifBlank { raw.take(80) }
        }
    } catch (_: Exception) {
        raw.take(80)
    }

    private fun parseRetryDelayMs(retryAfterHeader: String?, errorBody: String): Long {
        retryAfterHeader?.toLongOrNull()?.let { sec ->
            if (sec > 0) return sec * 1000L
        }
        RETRY_DELAY_REGEX.find(errorBody)?.groupValues?.get(1)?.toLongOrNull()?.let { sec ->
            if (sec > 0) return sec * 1000L
        }
        if (errorBody.contains("PerDay", ignoreCase = true) || errorBody.contains("daily", ignoreCase = true)) {
            return 15 * 60_000L
        }
        return 60_000L
    }

    fun close() {
        synchronized(this) {
            try { mlTranslator?.close() } catch (_: Exception) {}
            mlTranslator = null
            mlLangPairKey = ""
        }
    }
}
