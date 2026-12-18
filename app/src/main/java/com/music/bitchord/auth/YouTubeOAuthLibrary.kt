package com.music.bitchord.auth

import com.music.bitchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request

/**
 * Fetches the signed-in listener's YouTube / YouTube Music library metadata
 * (playlists and liked tracks count) using Google Play Services' native OAuth
 * access token — zero WebView or website login required.
 */
object YouTubeOAuthLibrary {
    data class LibrarySummary(
        val playlistCount: Int,
        val likedCount: Int,
        val playlistTitles: List<String>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchSummary(accessToken: String): Result<LibrarySummary> = withContext(Dispatchers.IO) {
        runCatching {
            val playlistsReq = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/playlists?part=snippet&mine=true&maxResults=25")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val playlistsBody = Http.client.newCall(playlistsReq).execute().use { resp ->
                if (!resp.isSuccessful) error("YouTube API (${resp.code}): pastikan YouTube Data API v3 aktif di Google Cloud Console")
                resp.body?.string().orEmpty()
            }
            val playlistsJson = json.parseToJsonElement(playlistsBody).jsonObject
            val playlistItems = playlistsJson["items"]?.jsonArray.orEmpty()
            val titles = playlistItems.mapNotNull { el ->
                el.jsonObject["snippet"]?.jsonObject?.get("title")?.jsonPrimitive?.content
            }

            val likedReq = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/videos?part=id&myRating=like&maxResults=25")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val likedCount = Http.client.newCall(likedReq).execute().use { resp ->
                if (!resp.isSuccessful) 0
                else {
                    val likedJson = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    likedJson["items"]?.jsonArray?.size ?: 0
                }
            }

            LibrarySummary(
                playlistCount = titles.size,
                likedCount = likedCount,
                playlistTitles = titles,
            )
        }
    }
}
