package com.music.bitchord.auth

import com.music.bitchord.data.Http
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request

/**
 * Fetches the signed-in listener's YouTube / YouTube Music profile and library
 * (playlists, liked tracks, and subscriptions) using Google Play Services' native
 * OAuth access token — zero WebView or website login required.
 */
object YouTubeOAuthLibrary {
    data class LibrarySummary(
        val playlistCount: Int,
        val likedCount: Int,
        val playlistTitles: List<String>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchChannelProfile(
        accessToken: String,
        fallbackEmail: String,
        fallbackName: String?,
    ): Account? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/channels?part=snippet&mine=true")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val body = Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string().orEmpty()
            }
            val items = json.parseToJsonElement(body).jsonObject["items"]?.jsonArray.orEmpty()
            val snippet = items.firstOrNull()?.jsonObject?.get("snippet")?.jsonObject
            val title = snippet?.get("title")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: fallbackName?.takeIf { it.isNotBlank() }
                ?: fallbackEmail.substringBefore('@')
            val thumb = snippet?.get("thumbnails")?.jsonObject?.let { thumbs ->
                thumbs["high"]?.jsonObject?.get("url")?.jsonPrimitive?.content
                    ?: thumbs["medium"]?.jsonObject?.get("url")?.jsonPrimitive?.content
                    ?: thumbs["default"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            }
            Account(name = title, email = fallbackEmail, thumbnailUrl = thumb)
        }.getOrNull()
    }

    suspend fun fetchLibraryPage(accessToken: String): Result<LibraryPage> = withContext(Dispatchers.IO) {
        runCatching {
            val playlistsReq = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/playlists?part=snippet,contentDetails&mine=true&maxResults=50")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val playlistsBody = Http.client.newCall(playlistsReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("YouTube API (${resp.code}): aktifkan YouTube Data API v3 di Google Cloud Console")
                }
                resp.body?.string().orEmpty()
            }
            val playlistItems = json.parseToJsonElement(playlistsBody).jsonObject["items"]?.jsonArray.orEmpty()
            val playlistShelfItems = playlistItems.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val snippet = obj["snippet"]?.jsonObject ?: return@mapNotNull null
                val title = snippet["title"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val count = obj["contentDetails"]?.jsonObject?.get("itemCount")?.jsonPrimitive?.content
                val thumb = bestThumb(snippet["thumbnails"]?.jsonObject)
                ShelfItem(
                    title = title,
                    subtitle = count?.let { "$it lagu" } ?: "Playlist",
                    thumbnailUrl = thumb,
                    videoId = null,
                    browseId = "VL$id",
                )
            }

            val likedReq = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/videos?part=snippet,contentDetails,topicDetails&myRating=like&maxResults=50")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val likedSongs = Http.client.newCall(likedReq).execute().use { resp ->
                if (!resp.isSuccessful) emptyList()
                else {
                    val items = json.parseToJsonElement(resp.body?.string().orEmpty())
                        .jsonObject["items"]?.jsonArray.orEmpty()
                    items.mapNotNull { el ->
                        val obj = el.jsonObject
                        val videoId = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                        val snippet = obj["snippet"]?.jsonObject ?: return@mapNotNull null
                        val categoryId = snippet["categoryId"]?.jsonPrimitive?.content
                        val topics = obj["topicDetails"]?.jsonObject?.get("topicCategories")?.jsonArray
                            ?.mapNotNull { it.jsonPrimitive.content }
                            .orEmpty()
                        val title = snippet["title"]?.jsonPrimitive?.content ?: return@mapNotNull null
                        val artist = snippet["channelTitle"]?.jsonPrimitive?.content.orEmpty()
                        val isMusicOrPodcast = isMusicOrPodcastVideo(
                            categoryId = categoryId,
                            topics = topics,
                            title = title,
                            channelTitle = artist,
                        )
                        if (!isMusicOrPodcast) return@mapNotNull null
                        val thumb = bestThumb(snippet["thumbnails"]?.jsonObject)
                        Song(
                            videoId = videoId,
                            title = title,
                            artist = artist,
                            thumbnailUrl = thumb,
                        )
                    }
                }
            }

            val subsReq = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/subscriptions?part=snippet&mine=true&maxResults=50")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val rawSubs = Http.client.newCall(subsReq).execute().use { resp ->
                if (!resp.isSuccessful) emptyList()
                else {
                    val items = json.parseToJsonElement(resp.body?.string().orEmpty())
                        .jsonObject["items"]?.jsonArray.orEmpty()
                    items.mapNotNull { el ->
                        val snippet = el.jsonObject["snippet"]?.jsonObject ?: return@mapNotNull null
                        val title = snippet["title"]?.jsonPrimitive?.content ?: return@mapNotNull null
                        val desc = snippet["description"]?.jsonPrimitive?.content.orEmpty()
                        val channelId = snippet["resourceId"]?.jsonObject?.get("channelId")?.jsonPrimitive?.content
                            ?: return@mapNotNull null
                        val thumb = bestThumb(snippet["thumbnails"]?.jsonObject)
                        Triple(channelId, title to desc, thumb)
                    }
                }
            }
            val musicChannelIds = if (rawSubs.isNotEmpty()) {
                val idsParam = rawSubs.map { it.first }.distinct().take(50).joinToString(",")
                val chReq = Request.Builder()
                    .url("https://www.googleapis.com/youtube/v3/channels?part=topicDetails&id=$idsParam")
                    .header("Authorization", "Bearer $accessToken")
                    .build()
                Http.client.newCall(chReq).execute().use { resp ->
                    if (!resp.isSuccessful) emptySet()
                    else {
                        val chItems = json.parseToJsonElement(resp.body?.string().orEmpty())
                            .jsonObject["items"]?.jsonArray.orEmpty()
                        chItems.mapNotNull { el ->
                            val obj = el.jsonObject
                            val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                            val topics = obj["topicDetails"]?.jsonObject?.get("topicCategories")?.jsonArray
                                ?.mapNotNull { it.jsonPrimitive.content }
                                .orEmpty()
                            if (topics.any { it.contains("Music", ignoreCase = true) || it.contains("Podcast", ignoreCase = true) }) {
                                id
                            } else null
                        }.toSet()
                    }
                }
            } else emptySet()

            val subShelfItems = rawSubs.mapNotNull { (channelId, titleDesc, thumb) ->
                val (title, desc) = titleDesc
                val isMusicOrPodcast = channelId in musicChannelIds || isMusicOrPodcastChannel(title, desc)
                if (!isMusicOrPodcast) return@mapNotNull null
                ShelfItem(
                    title = title,
                    subtitle = "Music / Podcast",
                    thumbnailUrl = thumb,
                    videoId = null,
                    browseId = channelId,
                )
            }

            val shelves = buildList {
                if (playlistShelfItems.isNotEmpty()) {
                    add(HomeShelf(title = "Playlists", items = playlistShelfItems, layout = ShelfLayout.CARDS))
                }
                if (subShelfItems.isNotEmpty()) {
                    add(HomeShelf(title = "Subscribed Channels", items = subShelfItems, layout = ShelfLayout.CARDS))
                }
            }

            LibraryPage(
                likedSongs = likedSongs,
                librarySongs = likedSongs,
                shelves = shelves,
            )
        }
    }

    suspend fun fetchSummary(accessToken: String): Result<LibrarySummary> =
        fetchLibraryPage(accessToken).map { page ->
            val playlistTitles = page.shelves.firstOrNull { it.title == "Playlists" }
                ?.items?.map { it.title }.orEmpty()
            LibrarySummary(
                playlistCount = playlistTitles.size,
                likedCount = page.likedSongs.size,
                playlistTitles = playlistTitles,
            )
        }

    private fun isMusicOrPodcastVideo(
        categoryId: String?,
        topics: List<String>,
        title: String,
        channelTitle: String,
    ): Boolean {
        // YouTube Data API v3 categoryId "10" is Music.
        if (categoryId == "10") return true
        if (topics.any { it.contains("Music", ignoreCase = true) || it.contains("Podcast", ignoreCase = true) }) {
            return true
        }
        val combined = "$title $channelTitle".lowercase()
        return combined.contains("podcast") ||
            combined.contains("official audio") ||
            combined.contains("official music") ||
            combined.contains("music video") ||
            combined.contains(" - topic") ||
            combined.contains("vevo") ||
            combined.contains("lyrics") ||
            combined.contains("lirik")
    }

    private fun isMusicOrPodcastChannel(title: String, description: String): Boolean {
        val combined = "$title $description".lowercase()
        return combined.contains("music") ||
            combined.contains("musik") ||
            combined.contains("podcast") ||
            combined.contains("vevo") ||
            combined.contains("records") ||
            combined.contains("band") ||
            combined.contains("orchestra") ||
            combined.contains(" - topic") ||
            combined.contains("tiny desk") ||
            combined.contains("radio")
    }

    private fun bestThumb(thumbs: JsonObject?): String? = thumbs?.let {
        it["high"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            ?: it["medium"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            ?: it["default"]?.jsonObject?.get("url")?.jsonPrimitive?.content
    }
}
