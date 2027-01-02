package com.example.contexttranslate

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val tagName: String,
    val downloadUrl: String,
    val notes: String
)

object UpdateChecker {
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/coop2105/ContextTranslate/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/coop2105/ContextTranslate/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun checkLatestRelease(currentVersion: String): Result<UpdateInfo?> =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(LATEST_RELEASE_API)
                    .header("User-Agent", "ContextTranslate-Android")
                    .get()
                    .build()

                client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(Exception("HTTP ${resp.code}"))
                    }
                    val body = resp.body?.string().orEmpty()
                    val root = JSONObject(body)

                    val tagName = root.optString("tag_name", "").trim()
                    if (tagName.isEmpty()) return@withContext Result.success(null)

                    if (!isNewerVersion(remoteTag = tagName, current = currentVersion)) {
                        return@withContext Result.success(null)
                    }

                    var downloadUrl = RELEASES_PAGE_URL
                    val assets = root.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name", "")
                            val url = asset.optString("browser_download_url", "")
                            if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                                downloadUrl = url
                                break
                            }
                        }
                    }

                    val rawNotes = root.optString("body", "").trim()
                    val notes = if (rawNotes.length > 400) rawNotes.take(400) + "..." else rawNotes

                    Result.success(UpdateInfo(tagName, downloadUrl, notes))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun isNewerVersion(remoteTag: String, current: String): Boolean {
        val rParts = parseVersionParts(remoteTag)
        val cParts = parseVersionParts(current)
        if (rParts.isEmpty() || cParts.isEmpty()) return false
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim().trimStart('v', 'V').substringBefore('-')
        return cleaned.split('.').mapNotNull { it.toIntOrNull() }
    }
}