package com.music.bitchord.auth

import android.net.Uri
import com.music.bitchord.data.Http
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap

/**
 * Fetches the signed-in listener's YouTube / YouTube Music profile and library
 * (Liked Music, music/podcast playlists, and subscribed music/cover/live/podcast
 * channels) using Google Play Services' native OAuth access token — zero WebView
 * or website login required.
 *
 * Mirrors BitChord's original upstream Library shelf structure (`Playlists`,
 * `Subscriptions`, `Podcasts`) while keeping smart filtering so covers, live
 * performances (e.g. NPR Music / Tiny Desk / COLORS / First Take), and podcasts
 * are preserved, while empty/non-music playlists (like "math" or "next video")
 * never clutter the page or surface "No tracks".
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

    private data class RawPlaylist(
        val id: String,
        val title: String,
        val itemCount: Int,
        val thumbnailUrl: String?,
    )

    private data class RawSub(
        val channelId: String,
        val title: String,
        val description: String,
        val thumbnailUrl: String?,
    )

    private data class VideoMeta(val categoryId: String?, val topics: List<String>)

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchChannelProfile(
        accessToken: String,
        fallbackEmail: String,
        fallbackName: String?,
        fallbackPhotoUrl: String? = null,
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
            val thumb = bestThumb(snippet?.get("thumbnails")?.jsonObject)
                ?: fallbackPhotoUrl?.takeIf { it.isNotBlank() }
            Account(name = title, email = fallbackEmail, thumbnailUrl = thumb)
        }.getOrNull()
    }

    suspend fun fetchLibraryPage(accessToken: String): Result<LibraryPage> = withContext(Dispatchers.IO) {
        runCatching {
            coroutineScope {
                val playlistsDeferred = async { fetchRawPlaylists(accessToken) }
                val likedDeferred = async { fetchLikedSongs(accessToken) }
                val subsDeferred = async { fetchMusicSubscriptions(accessToken) }

                val rawPlaylists = playlistsDeferred.await()
                val likedSongs = likedDeferred.await()
                val subShelfItems = subsDeferred.await()

                // Filter out empty & obviously non-music playlists (e.g. "math", "next video")
                // before sampling tracks so we never show unplayable "No tracks" cards.
                val candidatePlaylists = rawPlaylists.filter { pl ->
                    if (pl.itemCount == 0) return@filter false
                    val isExplicitMusicOrPodcast = MUSIC_PLAYLIST_KEEP.containsMatchIn(pl.title) ||
                        PODCAST_PATTERN.containsMatchIn(pl.title)
                    if (!isExplicitMusicOrPodcast && NON_MUSIC_PLAYLIST_REJECT.containsMatchIn(pl.title)) {
                        return@filter false
                    }
                    true
                }

                // Sample up to 10 items from each candidate playlist concurrently, then run
                // one chunked videos.list call to confirm it holds at least one music/cover/podcast track.
                val sampledByPlaylist = candidatePlaylists.take(MAX_VALIDATED_PLAYLISTS)
                    .chunked(PLAYLIST_PROBE_CONCURRENCY)
                    .flatMap { batch ->
                        batch.map { pl ->
                            async { pl to peekPlaylistSample(accessToken, pl.id) }
                        }.awaitAll()
                    }

                val allSampleIds = sampledByPlaylist
                    .flatMap { (_, sample) -> sample?.map { it.videoId }.orEmpty() }
                    .distinct()
                val sampleMetaById = fetchVideoMetadata(accessToken, allSampleIds)

                val musicPlaylistItems = ArrayList<ShelfItem>()
                val podcastPlaylistItems = ArrayList<ShelfItem>()

                for ((pl, sample) in sampledByPlaylist) {
                    val playlistIsPodcast = PODCAST_PATTERN.containsMatchIn(pl.title)
                    val playlistLooksMusic = MUSIC_PLAYLIST_KEEP.containsMatchIn(pl.title)
                    // If the HTTP probe itself failed transiently, keep only playlists whose
                    // title clearly looks like music or a podcast instead of dropping them.
                    if (sample == null) {
                        if (playlistIsPodcast) {
                            podcastPlaylistItems.add(
                                ShelfItem(
                                    title = pl.title,
                                    subtitle = if (pl.itemCount > 0) "${pl.itemCount} episodes" else "Podcast",
                                    thumbnailUrl = pl.thumbnailUrl,
                                    videoId = null,
                                    browseId = "VL${pl.id}",
                                ),
                            )
                        } else if (playlistLooksMusic) {
                            musicPlaylistItems.add(
                                ShelfItem(
                                    title = pl.title,
                                    subtitle = if (pl.itemCount > 0) "${pl.itemCount} tracks" else "Playlist",
                                    thumbnailUrl = pl.thumbnailUrl,
                                    videoId = null,
                                    browseId = "VL${pl.id}",
                                ),
                            )
                        }
                        continue
                    }

                    var musicCount = 0
                    var podcastCount = 0
                    for (song in sample) {
                        val meta = sampleMetaById[song.videoId]
                        when (
                            classifyContent(
                                categoryId = meta?.categoryId,
                                topics = meta?.topics.orEmpty(),
                                title = song.title,
                                channelTitle = song.artist,
                                inPodcastPlaylist = playlistIsPodcast,
                                inMusicPlaylist = playlistLooksMusic,
                                metadataAvailable = meta != null,
                            )
                        ) {
                            ContentKind.MUSIC -> musicCount++
                            ContentKind.PODCAST -> podcastCount++
                            ContentKind.REJECT -> Unit
                        }
                    }

                    if (musicCount == 0 && podcastCount == 0) continue

                    val isPodcastShelf = playlistIsPodcast || (podcastCount > 0 && podcastCount >= musicCount)
                    val countLabel = if (pl.itemCount > 0) pl.itemCount else (musicCount + podcastCount)
                    val shelfItem = ShelfItem(
                        title = pl.title,
                        subtitle = if (isPodcastShelf) "$countLabel episodes" else "$countLabel tracks",
                        thumbnailUrl = pl.thumbnailUrl ?: sample.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        videoId = null,
                        browseId = "VL${pl.id}",
                    )
                    if (isPodcastShelf) podcastPlaylistItems.add(shelfItem) else musicPlaylistItems.add(shelfItem)
                }

                val allPlaylistItems = buildList {
                    if (likedSongs.isNotEmpty()) {
                        add(
                            ShelfItem(
                                title = "Liked Music",
                                subtitle = "${likedSongs.size} tracks",
                                thumbnailUrl = likedSongs.firstOrNull()?.thumbnailUrl,
                                videoId = null,
                                browseId = YtMusicRepository.LIKED_MUSIC,
                            ),
                        )
                    }
                    addAll(musicPlaylistItems)
                }

                // Match upstream BitChord Library shelf order: Playlists -> Subscriptions -> Podcasts.
                val shelves = buildList {
                    if (allPlaylistItems.isNotEmpty()) {
                        add(HomeShelf(title = YtMusicRepository.PLAYLISTS_SHELF, items = allPlaylistItems, layout = ShelfLayout.CARDS))
                    }
                    if (subShelfItems.isNotEmpty()) {
                        add(HomeShelf(title = "Subscriptions", items = subShelfItems, layout = ShelfLayout.CARDS))
                    }
                    if (podcastPlaylistItems.isNotEmpty()) {
                        add(HomeShelf(title = "Podcasts", items = podcastPlaylistItems, layout = ShelfLayout.CARDS))
                    }
                }

                LibraryPage(
                    likedSongs = likedSongs,
                    librarySongs = likedSongs,
                    shelves = shelves,
                )
            }
        }
    }

    suspend fun fetchPlaylistSongs(
        accessToken: String,
        rawPlaylistId: String,
        playlistTitleHint: String = "",
    ): Result<List<Song>> = withContext(Dispatchers.IO) {
        runCatching {
            val playlistId = rawPlaylistId.removePrefix("VL")
            val items = fetchPagedItems(
                accessToken = accessToken,
                baseUrl = "https://www.googleapis.com/youtube/v3/playlistItems?part=snippet,contentDetails&playlistId=$playlistId&maxResults=50",
                maxPages = MAX_PLAYLIST_ITEM_PAGES,
                throwOnFirstFailure = "YouTube Playlist API",
            )
            val rawSongs = parsePlaylistSongs(items)
            if (rawSongs.isEmpty()) return@runCatching emptyList()

            val playlistIsPodcast = PODCAST_PATTERN.containsMatchIn(playlistTitleHint)
            val playlistLooksMusic = MUSIC_PLAYLIST_KEEP.containsMatchIn(playlistTitleHint)
            val metaById = fetchVideoMetadata(accessToken, rawSongs.map { it.videoId })
            rawSongs.mapNotNull { song ->
                val meta = metaById[song.videoId]
                val kind = classifyContent(
                    categoryId = meta?.categoryId,
                    topics = meta?.topics.orEmpty(),
                    title = song.title,
                    channelTitle = song.artist,
                    inPodcastPlaylist = playlistIsPodcast,
                    inMusicPlaylist = playlistLooksMusic,
                    metadataAvailable = meta != null,
                )
                when (kind) {
                    ContentKind.REJECT -> null
                    ContentKind.PODCAST -> song.copy(isPodcast = true)
                    ContentKind.MUSIC -> song
                }
            }
        }
    }

    class UnauthorizedException(message: String) : IllegalStateException(message)
    class InsufficientScopeException(message: String) : IllegalStateException(message)
    class ApiDisabledException(message: String) : IllegalStateException(message)
    class QuotaExceededException(message: String) : IllegalStateException(message)

    private val subscriptionIds = ConcurrentHashMap<String, String>()

    private fun throwForYouTubeError(code: Int, body: String, fallback: String): Nothing {
        val reason = runCatching {
            val errObj = json.parseToJsonElement(body).jsonObject["error"]?.jsonObject
            errObj?.get("errors")?.jsonArray?.firstOrNull()?.jsonObject?.get("reason")?.jsonPrimitive?.content
                ?: errObj?.get("status")?.jsonPrimitive?.content
        }.getOrNull().orEmpty()
        when {
            code == 401 -> throw UnauthorizedException("Sesi YouTube kedaluwarsa (401) — sedang menyegarkan token")
            code == 403 && (
                reason.contains("insufficientPermissions", true) ||
                    reason.contains("ACCESS_TOKEN_SCOPE_INSUFFICIENT", true) ||
                    body.contains("insufficient authentication scopes", true)
                ) -> throw InsufficientScopeException("Izin kelola akun YouTube diperlukan")
            code == 403 && (reason.contains("accessNotConfigured", true) || reason.contains("serviceDisabled", true)) ->
                throw ApiDisabledException("YouTube Data API v3 belum aktif di Google Cloud Console")
            code == 403 && (reason.contains("quotaExceeded", true) || reason.contains("dailyLimitExceeded", true)) ->
                throw QuotaExceededException("Kuota YouTube Data API v3 sedang penuh (403)")
            else -> error("$fallback ($code${if (reason.isNotBlank()) ": $reason" else ""})")
        }
    }

    /**
     * Checks whether the signed-in Google account subscribes to [channelId] on YouTube
     * and YouTube Music, caching the subscription resource ID needed for `unsubscribe`.
     */
    suspend fun fetchSubscriptionStatus(accessToken: String, channelId: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("https://www.googleapis.com/youtube/v3/subscriptions?part=id&mine=true&forChannelId=${Uri.encode(channelId)}")
                    .header("Authorization", "Bearer $accessToken")
                    .build()
                val body = Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throwForYouTubeError(resp.code, text, "YouTube Subscription API")
                    }
                    text
                }
                val items = json.parseToJsonElement(body).jsonObject["items"]?.jsonArray.orEmpty()
                val subId = items.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
                if (!subId.isNullOrBlank()) {
                    subscriptionIds[channelId] = subId
                    true
                } else {
                    subscriptionIds.remove(channelId)
                    false
                }
            }
        }

    /**
     * Subscribes the signed-in Google account to [channelId] directly via YouTube Data API v3,
     * which syncs immediately across YouTube and YouTube Music.
     */
    suspend fun subscribe(accessToken: String, channelId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = kotlinx.serialization.json.buildJsonObject {
                    put("snippet", kotlinx.serialization.json.buildJsonObject {
                        put("resourceId", kotlinx.serialization.json.buildJsonObject {
                            put("kind", kotlinx.serialization.json.JsonPrimitive("youtube#channel"))
                            put("channelId", kotlinx.serialization.json.JsonPrimitive(channelId))
                        })
                    })
                }.toString()
                val req = Request.Builder()
                    .url("https://www.googleapis.com/youtube/v3/subscriptions?part=snippet")
                    .header("Authorization", "Bearer $accessToken")
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                val body = Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        if (resp.code == 400 && text.contains("subscriptionDuplicate", ignoreCase = true)) {
                            return@runCatching
                        }
                        throwForYouTubeError(resp.code, text, "Gagal subscribe")
                    }
                    text
                }
                val id = runCatching { json.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.content }.getOrNull()
                if (!id.isNullOrBlank()) subscriptionIds[channelId] = id
            }
        }

    /**
     * Unsubscribes the signed-in Google account from [channelId] directly via YouTube Data API v3.
     */
    suspend fun unsubscribe(accessToken: String, channelId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                var subId = subscriptionIds[channelId]
                if (subId.isNullOrBlank()) {
                    val found = fetchSubscriptionStatus(accessToken, channelId).getOrThrow()
                    if (!found) return@runCatching
                    subId = subscriptionIds[channelId]
                }
                if (subId.isNullOrBlank()) return@runCatching
                val req = Request.Builder()
                    .url("https://www.googleapis.com/youtube/v3/subscriptions?id=${Uri.encode(subId)}")
                    .header("Authorization", "Bearer $accessToken")
                    .delete()
                    .build()
                Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful && resp.code != 404) {
                        throwForYouTubeError(resp.code, text, "Gagal unsubscribe")
                    }
                }
                subscriptionIds.remove(channelId)
            }
        }

    fun clearCachedSubscriptions() {
        subscriptionIds.clear()
    }

    /**
     * Searches YouTube channels by name (e.g. "NPR", "NPR Music", "KEXP", "The First Take")
     * via YouTube Data API v3 so non-Topic music/cover/live/podcast channels appear as
     * clickable artist cards with working Subscribe sync.
     */
    suspend fun searchChannels(
        accessToken: String,
        query: String,
        maxResults: Int = 8,
    ): Result<List<BrowseItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = query.trim()
            if (trimmed.length < 2) return@runCatching emptyList()
            val req = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/search?part=snippet&type=channel&maxResults=$maxResults&q=${Uri.encode(trimmed)}")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val body = Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("YouTube Channel Search (${resp.code})")
                resp.body?.string().orEmpty()
            }
            val items = json.parseToJsonElement(body).jsonObject["items"]?.jsonArray.orEmpty()
            val rawChannels = items.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonObject?.get("channelId")?.jsonPrimitive?.content
                    ?.takeIf { it.startsWith("UC") } ?: return@mapNotNull null
                val snippet = obj["snippet"]?.jsonObject ?: return@mapNotNull null
                val title = snippet["title"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val desc = snippet["description"]?.jsonPrimitive?.content.orEmpty()
                RawSub(id, title, desc, bestThumb(snippet["thumbnails"]?.jsonObject))
            }.distinctBy { it.channelId }
            if (rawChannels.isEmpty()) return@runCatching emptyList()

            val topicsById = fetchChannelTopics(accessToken, rawChannels.map { it.channelId })
            val qLower = trimmed.lowercase()
            rawChannels.mapNotNull { ch ->
                val topics = topicsById[ch.channelId].orEmpty()
                val titleLower = ch.title.lowercase()
                val exactOrPrefix = titleLower == qLower || titleLower.startsWith(qLower) || qLower in titleLower
                val hasMusicTopic = topics.any { t ->
                    MUSIC_TOPICS.any { ok -> t.contains(ok, ignoreCase = true) } ||
                        t.contains("Music", ignoreCase = true)
                }
                val hasPodcastTopic = topics.any { t ->
                    t.contains("Podcast", ignoreCase = true) ||
                        t.contains("Talk_show", ignoreCase = true) ||
                        t.contains("Radio_program", ignoreCase = true)
                }
                val isMusic = hasMusicTopic || MUSIC_CHANNEL_PATTERN.containsMatchIn(ch.title)
                val isPodcast = hasPodcastTopic || PODCAST_PATTERN.containsMatchIn(ch.title)
                val rejected = !isMusic && !isPodcast && !exactOrPrefix &&
                    NON_MUSIC_CHANNEL_REJECT.containsMatchIn("${ch.title} ${ch.description}")
                if (rejected) return@mapNotNull null
                if (!isMusic && !isPodcast && !exactOrPrefix) return@mapNotNull null
                BrowseItem(
                    browseId = ch.channelId,
                    title = ch.title.removeSuffix(" - Topic").trim(),
                    subtitle = when {
                        isPodcast && !isMusic -> "Podcast channel"
                        isMusic -> "Music channel"
                        else -> "YouTube channel"
                    },
                    thumbnailUrl = ch.thumbnailUrl,
                    type = BrowseType.ARTIST,
                )
            }
        }
    }

    suspend fun fetchSummary(accessToken: String): Result<LibrarySummary> =
        fetchLibraryPage(accessToken).map { page ->
            val playlistTitles = page.shelves.firstOrNull { it.title == YtMusicRepository.PLAYLISTS_SHELF }
                ?.items?.map { it.title }.orEmpty()
            LibrarySummary(
                playlistCount = playlistTitles.size,
                likedCount = page.likedSongs.size,
                playlistTitles = playlistTitles,
            )
        }

    private fun fetchRawPlaylists(accessToken: String): List<RawPlaylist> {
        val items = fetchPagedItems(
            accessToken = accessToken,
            baseUrl = "https://www.googleapis.com/youtube/v3/playlists?part=snippet,contentDetails&mine=true&maxResults=50",
            maxPages = MAX_LIBRARY_PAGES,
            throwOnFirstFailure = "YouTube API error",
        )
        return items.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val snippet = obj["snippet"]?.jsonObject ?: return@mapNotNull null
            val title = snippet["title"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val itemCount = obj["contentDetails"]?.jsonObject?.get("itemCount")?.jsonPrimitive?.content?.toIntOrNull() ?: -1
            RawPlaylist(
                id = id,
                title = title,
                itemCount = itemCount,
                thumbnailUrl = bestThumb(snippet["thumbnails"]?.jsonObject),
            )
        }
    }

    private fun fetchLikedSongs(accessToken: String): List<Song> {
        val items = fetchPagedItems(
            accessToken = accessToken,
            baseUrl = "https://www.googleapis.com/youtube/v3/videos?part=snippet,contentDetails,topicDetails&myRating=like&maxResults=50",
            maxPages = MAX_LIBRARY_PAGES,
            throwOnFirstFailure = null,
        )
        return items.mapNotNull { el ->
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
                inMusicPlaylist = false,
                metadataAvailable = true,
            )
            if (kind == ContentKind.REJECT) return@mapNotNull null
            Song(
                videoId = videoId,
                title = title,
                artist = artist,
                thumbnailUrl = bestThumb(snippet["thumbnails"]?.jsonObject),
                isPodcast = kind == ContentKind.PODCAST,
            )
        }
    }

    private fun fetchMusicSubscriptions(accessToken: String): List<ShelfItem> {
        val items = fetchPagedItems(
            accessToken = accessToken,
            baseUrl = "https://www.googleapis.com/youtube/v3/subscriptions?part=snippet&mine=true&maxResults=50",
            maxPages = MAX_LIBRARY_PAGES,
            throwOnFirstFailure = null,
        )
        val rawSubs = items.mapNotNull { el ->
            val snippet = el.jsonObject["snippet"]?.jsonObject ?: return@mapNotNull null
            val title = snippet["title"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val description = snippet["description"]?.jsonPrimitive?.content.orEmpty()
            val channelId = snippet["resourceId"]?.jsonObject?.get("channelId")?.jsonPrimitive?.content
                ?: return@mapNotNull null
            RawSub(
                channelId = channelId,
                title = title,
                description = description,
                thumbnailUrl = bestThumb(snippet["thumbnails"]?.jsonObject),
            )
        }.distinctBy { it.channelId }
        if (rawSubs.isEmpty()) return emptyList()

        val topicsByChannelId = fetchChannelTopics(accessToken, rawSubs.map { it.channelId })
        return rawSubs.mapNotNull { sub ->
            val topics = topicsByChannelId[sub.channelId].orEmpty()
            val hasMusicTopic = topics.any { t ->
                MUSIC_TOPICS.any { ok -> t.contains(ok, ignoreCase = true) } ||
                    t.contains("Music", ignoreCase = true)
            }
            val hasPodcastTopic = topics.any { t ->
                t.contains("Podcast", ignoreCase = true) ||
                    t.contains("Talk_show", ignoreCase = true) ||
                    t.contains("Radio_program", ignoreCase = true)
            }
            val strongMusicChannel = hasMusicTopic || MUSIC_CHANNEL_PATTERN.containsMatchIn(sub.title)
            val strongPodcastChannel = hasPodcastTopic || PODCAST_PATTERN.containsMatchIn(sub.title)
            val softMusicDesc = MUSIC_CHANNEL_PATTERN.containsMatchIn(sub.description)
            val softPodcastDesc = PODCAST_PATTERN.containsMatchIn(sub.description)
            val rejectedByName = !strongMusicChannel && !strongPodcastChannel &&
                NON_MUSIC_CHANNEL_REJECT.containsMatchIn("${sub.title} ${sub.description}")
            if (rejectedByName) return@mapNotNull null
            val isMusic = strongMusicChannel || softMusicDesc
            val isPodcast = strongPodcastChannel || softPodcastDesc
            if (!isMusic && !isPodcast) return@mapNotNull null
            ShelfItem(
                title = sub.title.removeSuffix(" - Topic").trim(),
                subtitle = if (isPodcast && !isMusic) "Podcast" else "Music",
                thumbnailUrl = sub.thumbnailUrl,
                videoId = null,
                browseId = sub.channelId,
            )
        }
    }

    private fun peekPlaylistSample(accessToken: String, playlistId: String): List<Song>? =
        runCatching {
            val req = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/playlistItems?part=snippet,contentDetails&playlistId=$playlistId&maxResults=$PLAYLIST_PROBE_ITEMS")
                .header("Authorization", "Bearer $accessToken")
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (resp.code == 403 || resp.code == 404) return@runCatching emptyList()
                if (!resp.isSuccessful) return@runCatching null
                val items = json.parseToJsonElement(resp.body?.string().orEmpty())
                    .jsonObject["items"]?.jsonArray.orEmpty()
                parsePlaylistSongs(items)
            }
        }.getOrNull()

    private fun parsePlaylistSongs(items: List<kotlinx.serialization.json.JsonElement>): List<Song> = items.mapNotNull { el ->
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
        Song(
            videoId = videoId,
            title = title,
            artist = artist,
            thumbnailUrl = bestThumb(snippet["thumbnails"]?.jsonObject),
        )
    }

    private fun fetchPagedItems(
        accessToken: String,
        baseUrl: String,
        maxPages: Int,
        throwOnFirstFailure: String?,
    ): JsonArray {
        val collected = ArrayList<kotlinx.serialization.json.JsonElement>()
        var pageToken: String? = null
        for (page in 0 until maxPages) {
            val url = if (pageToken.isNullOrBlank()) baseUrl else "$baseUrl&pageToken=${Uri.encode(pageToken)}"
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .build()
            val body = Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    // A valid Google account without a YouTube channel yet returns 404 channelNotFound
                    // on mine=true endpoints. Treat it as an empty library instead of blocking sign-in.
                    if (resp.code == 404 && text.contains("channelNotFound", ignoreCase = true)) {
                        return JsonArray(collected)
                    }
                    if (page == 0 && (throwOnFirstFailure != null || resp.code == 401 || resp.code == 403)) {
                        throwForYouTubeError(resp.code, text, throwOnFirstFailure ?: "YouTube API")
                    }
                    return JsonArray(collected)
                }
                text
            }
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: break
            root["items"]?.jsonArray?.let(collected::addAll)
            pageToken = root["nextPageToken"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            if (pageToken == null) break
        }
        return JsonArray(collected)
    }

    private fun fetchVideoMetadata(accessToken: String, ids: List<String>): Map<String, VideoMeta> {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return emptyMap()
        val out = HashMap<String, VideoMeta>(distinctIds.size)
        for (chunk in distinctIds.chunked(50)) {
            runCatching {
                val joined = chunk.joinToString(",")
                val req = Request.Builder()
                    .url("https://www.googleapis.com/youtube/v3/videos?part=snippet,topicDetails&id=$joined")
                    .header("Authorization", "Bearer $accessToken")
                    .build()
                val body = Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching
                    resp.body?.string().orEmpty()
                }
                val items = json.parseToJsonElement(body).jsonObject["items"]?.jsonArray.orEmpty()
                for (el in items) {
                    val obj = el.jsonObject
                    val id = obj["id"]?.jsonPrimitive?.content ?: continue
                    val categoryId = obj["snippet"]?.jsonObject?.get("categoryId")?.jsonPrimitive?.content
                    val topics = obj["topicDetails"]?.jsonObject?.get("topicCategories")?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.content }
                        .orEmpty()
                    out[id] = VideoMeta(categoryId, topics)
                }
            }
        }
        return out
    }

    private fun fetchChannelTopics(accessToken: String, ids: List<String>): Map<String, List<String>> {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return emptyMap()
        val out = HashMap<String, List<String>>(distinctIds.size)
        for (chunk in distinctIds.chunked(50)) {
            runCatching {
                val joined = chunk.joinToString(",")
                val req = Request.Builder()
                    .url("https://www.googleapis.com/youtube/v3/channels?part=topicDetails&id=$joined")
                    .header("Authorization", "Bearer $accessToken")
                    .build()
                val body = Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching
                    resp.body?.string().orEmpty()
                }
                val items = json.parseToJsonElement(body).jsonObject["items"]?.jsonArray.orEmpty()
                for (el in items) {
                    val obj = el.jsonObject
                    val id = obj["id"]?.jsonPrimitive?.content ?: continue
                    val topics = obj["topicDetails"]?.jsonObject?.get("topicCategories")?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.content }
                        .orEmpty()
                    out[id] = topics
                }
            }
        }
        return out
    }

    /**
     * Keeps **songs, song covers, live sessions (e.g. NPR Music / Tiny Desk / COLORS /
     * First Take), and podcasts** (preserving podcast video) while rejecting tutorials,
     * academic/math videos, food vlogs, gaming, and general vlogs.
     */
    private fun classifyContent(
        categoryId: String?,
        topics: List<String>,
        title: String,
        channelTitle: String,
        inPodcastPlaylist: Boolean,
        inMusicPlaylist: Boolean,
        metadataAvailable: Boolean,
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

        // 2. Explicit Music / Official releases / Trusted live-session & cover channels
        //    (e.g. NPR Music, KEXP, COLORS, The First Take, VEVO, - Topic).
        val hasStrongMusicSignal = categoryId == "10" ||
            lower.contains(" - topic") ||
            lower.contains("official audio") ||
            lower.contains("official music") ||
            lower.contains("vevo") ||
            MUSIC_CHANNEL_PATTERN.containsMatchIn(channelTitle)
        if (hasStrongMusicSignal) return ContentKind.MUSIC

        // 3. Reject tutorials, learning/math videos, food vloggers, gaming, and general vlogs.
        if (NON_MUSIC_REJECT.containsMatchIn(combined)) return ContentKind.REJECT

        // 4. Keep Music Wikipedia topics, covers, live sessions, and audio performances.
        val hasMusicTopic = topics.any { t ->
            MUSIC_TOPICS.any { ok -> t.contains(ok, ignoreCase = true) }
        }
        if (hasMusicTopic || MUSIC_OR_COVER_PATTERN.containsMatchIn(combined)) {
            return ContentKind.MUSIC
        }

        // 5. When videos.list metadata failed inside a music-named playlist, keep non-rejected items.
        if (!metadataAvailable && inMusicPlaylist) return ContentKind.MUSIC

        return ContentKind.REJECT
    }

    private fun bestThumb(thumbs: JsonObject?): String? = thumbs?.let {
        it["high"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            ?: it["medium"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            ?: it["default"]?.jsonObject?.get("url")?.jsonPrimitive?.content
    }

    private const val MAX_LIBRARY_PAGES = 2
    private const val MAX_PLAYLIST_ITEM_PAGES = 2
    private const val MAX_VALIDATED_PLAYLISTS = 40
    private const val PLAYLIST_PROBE_CONCURRENCY = 8
    private const val PLAYLIST_PROBE_ITEMS = 10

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
        "wikipedia.org/wiki/Independent_music",
        "wikipedia.org/wiki/Classical_music",
        "wikipedia.org/wiki/Country_music",
        "wikipedia.org/wiki/Folk_music",
        "wikipedia.org/wiki/Alternative_music",
        "wikipedia.org/wiki/Reggae",
        "wikipedia.org/wiki/Metal_music",
        "wikipedia.org/wiki/Soundtrack",
        "wikipedia.org/wiki/Music_video",
        "wikipedia.org/wiki/Cover_version",
        "wikipedia.org/wiki/Live_music",
    )

    private val MUSIC_CHANNEL_PATTERN = Regex(
        """\b(?:npr\s+music|tiny\s+desk|colors\s*(?:show|studios?)|kexp|bbc\s+radio\s+1|live\s+lounge|the\s+first\s+take|on\s+the\s+radar|mahogany|vevo|sofar\s*sounds|audiotree|paste\s+magazine|triple\s+j|boiler\s+room|cercle|genius|capital\s+fm|siriusxm|mtv|billboard|pitchfork|la\s+blogotheque|music|musik|records?|recordings?|orchestra|symphony|philharmonic|quartet|ensemble|choir|band|acoustic|covers?|sessions?|soundtrack)\b|-\s*topic$""",
        RegexOption.IGNORE_CASE,
    )

    private val PODCAST_PATTERN = Regex(
        """\b(?:podcast|eps?\.?\s*\d+|episode\s*\d*|ngobrol|obrolan|talk\s*show|talkshow|interview|wawancara|audiobook|close\s+the\s+door|podkesmas|raditya\s+dika|deddy\s+corbuzier|curhat\s+bang|pwk|suara\s+berkelas)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val MUSIC_OR_COVER_PATTERN = Regex(
        """\b(?:official\s+video|official\s+audio|music\s+video|lyric\s*video|lyrics?|lirik|m/v|mv|live\s+session|tiny\s+desk|npr\s+music|full\s+album|full\s+ep|acoustic|remix|rework|bootleg|covers?|karaoke|instrumental|unplugged|mashup|medley|rendition|piano\s+version|guitar\s+version|violin\s+version|vocal\s+version|fingerstyle|live\s+(?:at|from|in|on)\b|live\s+performance|studio\s+session|live\s+lounge|colors\s+show|first\s+take|sped\s+up|slowed|reverb|nightcore|lo-?fi|ost|soundtrack|theme\s+song|feat\.?|ft\.?|prod\.?|freestyle|cypher|concert|encore|symphony|orchestra|duet|a\s*cappella|synthwave|ballad|radio\s+edit|extended\s+mix|club\s+mix|dub\s+mix)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val MUSIC_PLAYLIST_KEEP = Regex(
        """\b(?:music|musik|lagu|songs?|albums?|covers?|playlist|mix|beats?|lo-?fi|chill|pop|rock|rap|hip\s*hop|jazz|r&b|rnb|indie|edm|hits|npr|tiny\s+desk|acoustic|karaoke|favorit(?:e|es)?|liked|vibes?|gym\s+music|drive|night\s+drive|ost|soundtrack|k-?pop|j-?pop)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val NON_MUSIC_PLAYLIST_REJECT = Regex(
        """\b(?:maths?|calculus|algebra|geometry|trigonometry|physics|chemistry|biology|matematika|fisika|kimia|biologi|kuliah|lecture|homework|tugas|kelas|pelajaran|ujian|exam|skripsi|belajar|study\s+plan|next\s+videos?|watch\s+later|nonton\s+nanti|saved\s+videos?|tutorial|how\s+to|cara\s+\w+|coding|programming|python|java|excel|photoshop|figma|course|lesson|mukbang|food\s*vlog|kuliner|resep|recipe|masak|cooking|gaming|gameplay|minecraft|valorant|roblox|genshin|mlbb|mobile\s*legends|pubg|fortnite|daily\s*vlog|travel\s*vlog|vlogs?|skincare|makeup|unboxing|review|berita|news)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val NON_MUSIC_CHANNEL_REJECT = Regex(
        """\b(?:travel(?:oka)?|gaming|gameplay|playthrough|esports?|minecraft|valorant|roblox|genshin|mobile\s*legends|pubg|fortnite|mukbang|food\s*vlog|kuliner|street\s*food|cooking|resep|masak|tech\s+review|gadget|unboxing|tutorial|coding|programming|matematika|maths?|fisika|kimia|skincare|makeup|beauty|daily\s*vlog|travel\s*vlog|news|berita|prank|comedy\s+skit)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val TUTORIAL_OR_FOOD_REJECT = Regex(
        """\b(?:tutorial|how\s+to|cara\s+\w+|belajar|kursus|course|lesson|walkthrough|coding|programming|excel|photoshop|figma|maths?|calculus|algebra|matematika|fisika|kimia|biologi|unboxing|tips\s*(?:&|dan)\s*trik|review\s+(?:hp|laptop|gadget|kamera|makanan)|mukbang|food\s*vlog|kuliner|street\s*food|resep|recipe|masak|cooking|makan\s+(?:besar|enak|murah|pedas))\b""",
        RegexOption.IGNORE_CASE,
    )

    private val NON_MUSIC_REJECT = Regex(
        """\b(?:tutorial|how\s+to|cara\s+\w+|belajar|kursus|course|lesson|walkthrough|coding|programming|excel|photoshop|figma|maths?|calculus|algebra|geometry|trigonometry|physics|chemistry|biology|matematika|fisika|kimia|biologi|kuliah|lecture|homework|tugas|pelajaran|ujian|exam|skripsi|unboxing|tips\s*(?:&|dan)\s*trik|review\s+(?:hp|laptop|gadget|kamera|produk|makanan)|mukbang|food\s*vlog|kuliner|street\s*food|resep|recipe|masak|cooking|makan\s+(?:besar|enak|murah|pedas)|daily\s*vlog|a\s*day\s*in\s*my\s*life|travel\s*vlog|mini\s*vlog|vlog\s*#?\d*|gameplay|playthrough|mobile\s*legends|valorant|minecraft|genshin|fortnite|pubg|roblox|skincare|makeup|ootd|haul|prank|reaction|reacting\s+to|shorts)\b""",
        RegexOption.IGNORE_CASE,
    )
}
