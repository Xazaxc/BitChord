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
 * (playlists, liked songs, covers, and podcasts) using Google Play Services' native
 * OAuth access token — zero WebView or website login required.
 */
object YouTubeOAuthLibrary {
    data class LibrarySummary(
        val playlistCount: Int,
        val likedCount: Int,
        val playlistTitles: List<String>,
    )

    private enum class ContentKind {
        MUSIC,
        PODCAST,
        REJECT,
    }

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
                    subtitle = count?.let { "$it items" } ?: "Playlist",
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
                        val artist = snippet["channelTitle"]?.jsonPrimitive?.content
                            ?.removeSuffix(" - Topic").orEmpty()
                        val kind = classifyContent(
                            categoryId = categoryId,
                            topics = topics,
                            title = title,
                            channelTitle = artist,
                            inPodcastPlaylist = false,
                        )
                        if (kind == ContentKind.REJECT) return@mapNotNull null
                        val thumb = bestThumb(snippet["thumbnails"]?.jsonObject)
                        Song(
                            videoId = videoId,
                            title = title,
                            artist = artist,
                            thumbnailUrl = thumb,
                            isPodcast = kind == ContentKind.PODCAST,
                        )
                    }
                }
            }

            val allPlaylistItems = buildList {
                if (likedSongs.isNotEmpty()) {
                    add(
                        ShelfItem(
                            title = "Liked Music",
                            subtitle = "${likedSongs.size} items",
                            thumbnailUrl = likedSongs.firstOrNull()?.thumbnailUrl,
                            videoId = null,
                            browseId = com.music.bitchord.data.YtMusicRepository.LIKED_MUSIC,
                        ),
                    )
                }
                addAll(playlistShelfItems)
            }
            val shelves = buildList {
                if (allPlaylistItems.isNotEmpty()) {
                    add(HomeShelf(title = "Playlists", items = allPlaylistItems, layout = ShelfLayout.CARDS))
                }
            }

            LibraryPage(
                likedSongs = likedSongs,
                librarySongs = likedSongs,
                shelves = shelves,
            )
        }
    }

    suspend fun fetchPlaylistSongs(
        accessToken: String,
        rawPlaylistId: String,
        playlistTitleHint: String = "",
    ): Result<List<Song>> = withContext(Dispatchers.IO) {
        runCatching {
            val playlistId = rawPlaylistId.removePrefix("VL")
            val req = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/playlistItems?part=snippet,contentDetails&playlistId=$playlistId&maxResults=50")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val body = Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("YouTube Playlist API (${resp.code})")
                resp.body?.string().orEmpty()
            }
            val items = json.parseToJsonElement(body).jsonObject["items"]?.jsonArray.orEmpty()
            val rawSongs = items.mapNotNull { el ->
                val obj = el.jsonObject
                val snippet = obj["snippet"]?.jsonObject ?: return@mapNotNull null
                val videoId = snippet["resourceId"]?.jsonObject?.get("videoId")?.jsonPrimitive?.content
                    ?: obj["contentDetails"]?.jsonObject?.get("videoId")?.jsonPrimitive?.content
                    ?: return@mapNotNull null
                val title = snippet["title"]?.jsonPrimitive?.content
                    ?.takeIf { it != "Deleted video" && it != "Private video" }
                    ?: return@mapNotNull null
                val artist = snippet["videoOwnerChannelTitle"]?.jsonPrimitive?.content
                    ?.removeSuffix(" - Topic")
                    ?: snippet["channelTitle"]?.jsonPrimitive?.content?.removeSuffix(" - Topic").orEmpty()
                val thumb = bestThumb(snippet["thumbnails"]?.jsonObject)
                Song(
                    videoId = videoId,
                    title = title,
                    artist = artist,
                    thumbnailUrl = thumb,
                )
            }
            if (rawSongs.isEmpty()) return@runCatching emptyList()

            val playlistIsPodcast = PODCAST_PATTERN.containsMatchIn(playlistTitleHint)
            // Enrich with categoryId and topicDetails in one batched request so playlists keep
            // songs, covers, and podcast episodes (with video) while hiding tutorials/vlogs/food vlogs.
            val metaById = fetchVideoMetadata(accessToken, rawSongs.map { it.videoId })
            rawSongs.mapNotNull { song ->
                val meta = metaById[song.videoId]
                val kind = classifyContent(
                    categoryId = meta?.categoryId,
                    topics = meta?.topics.orEmpty(),
                    title = song.title,
                    channelTitle = song.artist,
                    inPodcastPlaylist = playlistIsPodcast,
                )
                when (kind) {
                    ContentKind.REJECT -> null
                    ContentKind.PODCAST -> song.copy(isPodcast = true)
                    ContentKind.MUSIC -> song
                }
            }
        }
    }

    private data class VideoMeta(val categoryId: String?, val topics: List<String>)

    private fun fetchVideoMetadata(accessToken: String, ids: List<String>): Map<String, VideoMeta> =
        runCatching {
            val joined = ids.distinct().take(50).joinToString(",")
            if (joined.isBlank()) return@runCatching emptyMap()
            val req = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/videos?part=snippet,topicDetails&id=$joined")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val body = Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyMap()
                resp.body?.string().orEmpty()
            }
            val items = json.parseToJsonElement(body).jsonObject["items"]?.jsonArray.orEmpty()
            items.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val categoryId = obj["snippet"]?.jsonObject?.get("categoryId")?.jsonPrimitive?.content
                val topics = obj["topicDetails"]?.jsonObject?.get("topicCategories")?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.content }
                    .orEmpty()
                id to VideoMeta(categoryId, topics)
            }.toMap()
        }.getOrDefault(emptyMap())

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

    /**
     * Strict classifier keeping **songs, song covers, and podcasts** (preserving podcast video)
     * while removing tutorials, learning videos, food vlogs, gaming, and general vlogs.
     *
     * Podcast signals are evaluated *before* topic rejections so comedy/entertainment/society
     * podcasts are never accidentally hidden.
     */
    private fun classifyContent(
        categoryId: String?,
        topics: List<String>,
        title: String,
        channelTitle: String,
        inPodcastPlaylist: Boolean,
    ): ContentKind {
        val combined = "$title $channelTitle"
        val lower = combined.lowercase()

        // 1. Podcast detection FIRST (beats Entertainment/Comedy/Society Wikipedia topics).
        val hasPodcastTopic = topics.any { t ->
            t.contains("Podcast", ignoreCase = true) ||
                t.contains("Talk_show", ignoreCase = true) ||
                t.contains("Radio_program", ignoreCase = true)
        }
        if (hasPodcastTopic || inPodcastPlaylist || PODCAST_PATTERN.containsMatchIn(combined)) {
            if (!TUTORIAL_OR_FOOD_REJECT.containsMatchIn(combined)) {
                return ContentKind.PODCAST
            }
        }

        // 2. Explicit Music / Official releases (exempt from noisy vlog/tutorial heuristics).
        val hasStrongMusicSignal = categoryId == "10" ||
            lower.contains(" - topic") ||
            lower.contains("official audio") ||
            lower.contains("official music") ||
            lower.contains("vevo")
        if (hasStrongMusicSignal) return ContentKind.MUSIC

        // 3. Reject tutorials, learning videos, food vloggers, gaming, and general vlogs.
        if (NON_MUSIC_REJECT.containsMatchIn(combined)) return ContentKind.REJECT

        // 4. Keep Music Wikipedia topics and covers / official videos / lyrics / live sessions.
        val hasMusicTopic = topics.any { t ->
            MUSIC_TOPICS.any { ok -> t.contains(ok, ignoreCase = true) }
        }
        if (hasMusicTopic || MUSIC_OR_COVER_PATTERN.containsMatchIn(combined)) {
            return ContentKind.MUSIC
        }

        return ContentKind.REJECT
    }

    private fun bestThumb(thumbs: JsonObject?): String? = thumbs?.let {
        it["high"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            ?: it["medium"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            ?: it["default"]?.jsonObject?.get("url")?.jsonPrimitive?.content
    }

    private val MUSIC_TOPICS = listOf(
        "wikipedia.org/wiki/Music",
        "wikipedia.org/wiki/Song",
        "wikipedia.org/wiki/Album",
        "wikipedia.org/wiki/Musician",
        "wikipedia.org/wiki/Pop_music",
        "wikipedia.org/wiki/Hip_hop",
        "wikipedia.org/wiki/Rock_music",
        "wikipedia.org/wiki/Electronic_music",
        "wikipedia.org/wiki/Singing",
        "wikipedia.org/wiki/Jazz",
        "wikipedia.org/wiki/Rhythm_and_blues",
        "wikipedia.org/wiki/Soul_music",
        "wikipedia.org/wiki/Indie_music",
    )

    private val PODCAST_PATTERN = Regex(
        """\b(?:podcast|eps?\.?\s*\d+|episode\s*\d*|ngobrol|obrolan|talk\s*show|talkshow|interview|wawancara|audiobook|close\s+the\s+door|podkesmas|raditya\s+dika|deddy\s+corbuzier|curhat\s+bang|pwk|suara\s+berkelas)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val MUSIC_OR_COVER_PATTERN = Regex(
        """\b(?:official\s+video|music\s+video|lyrics?|lirik|m/v|mv|live\s+session|tiny\s+desk|full\s+album|acoustic|remix|cover|karaoke|instrumental|unplugged|mashup)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val TUTORIAL_OR_FOOD_REJECT = Regex(
        """\b(?:tutorial|how\s+to|cara\s+\w+|belajar|kursus|course|lesson|walkthrough|coding|programming|excel|photoshop|figma|matematika|fisika|kimia|unboxing|tips\s*(?:&|dan)\s*trik|review\s+(?:hp|laptop|gadget|kamera|makanan)|mukbang|food\s*vlog|kuliner|street\s*food|resep|recipe|masak|cooking|makan\s+(?:besar|enak|murah|pedas))\b""",
        RegexOption.IGNORE_CASE,
    )

    private val NON_MUSIC_REJECT = Regex(
        """\b(?:tutorial|how\s+to|cara\s+\w+|belajar|kursus|course|lesson|walkthrough|coding|programming|excel|photoshop|figma|matematika|fisika|kimia|unboxing|tips\s*(?:&|dan)\s*trik|review\s+(?:hp|laptop|gadget|kamera|produk|makanan)|mukbang|food\s*vlog|kuliner|street\s*food|resep|recipe|masak|cooking|makan\s+(?:besar|enak|murah|pedas)|daily\s*vlog|a\s*day\s*in\s*my\s*life|travel\s*vlog|mini\s*vlog|vlog\s*#?\d*|gameplay|playthrough|mobile\s*legends|valorant|minecraft|genshin|fortnite|pubg|roblox|skincare|makeup|ootd|haul|prank|reaction|reacting\s+to|shorts)\b""",
        RegexOption.IGNORE_CASE,
    )
}
