package com.example.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

private const val TAG = "YouTubeService"

class YouTubeService {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun extractVideoId(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val match = YOUTUBE_ID_REGEX.find(trimmed)
        if (match != null) return match.groupValues[1]
        if (RAW_ID_REGEX.matches(trimmed)) return trimmed
        return null
    }

    suspend fun fetchMetadata(rawUrl: String): YouTubeMetadata? = withContext(Dispatchers.IO) {
        val videoId = extractVideoId(rawUrl) ?: return@withContext null
        val canonicalUrl = "https://www.youtube.com/watch?v=$videoId"
        val encoded = URLEncoder.encode(canonicalUrl, "UTF-8")
        val oEmbedUrl = "https://www.youtube.com/oembed?url=$encoded&format=json"

        try {
            val request = Request.Builder()
                .url(oEmbedUrl)
                .header("User-Agent", "Mozilla/5.0 SubTubeAndroid/1.0")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "oEmbed returned HTTP ${response.code} for $videoId")
                    return@withContext YouTubeMetadata(
                        videoId = videoId,
                        url = canonicalUrl,
                        title = "YouTube Video ($videoId)",
                        author = "",
                    )
                }
                val body = response.body?.string().orEmpty()
                val json = JSONObject(body)
                val title = json.optString("title").takeIf { it.isNotBlank() }
                    ?: "YouTube Video ($videoId)"
                val author = json.optString("author_name").orEmpty()
                YouTubeMetadata(
                    videoId = videoId,
                    url = canonicalUrl,
                    title = title,
                    author = author,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch YouTube oEmbed metadata for $videoId", e)
            YouTubeMetadata(
                videoId = videoId,
                url = canonicalUrl,
                title = "YouTube Video ($videoId)",
                author = "",
            )
        }
    }

    companion object {
        private val YOUTUBE_ID_REGEX = Regex(
            "(?:v=|youtu\\.be/|youtube\\.com/shorts/|youtube\\.com/embed/|youtube\\.com/live/)([A-Za-z0-9_-]{11})"
        )
        private val RAW_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    }
}
