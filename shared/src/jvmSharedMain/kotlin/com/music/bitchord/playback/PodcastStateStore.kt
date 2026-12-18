package com.music.bitchord.playback

import com.music.bitchord.data.model.Song

/**
 * Pure-Kotlin state manager for podcast resume timestamps (#1), dedicated
 * podcast playback speed (#6), chapter timestamp parsing (#13), and
 * chronological episode queuing (#14).
 */
object PodcastStateStore {

    data class ResumeEntry(
        val videoId: String,
        val title: String,
        val positionMs: Long,
        val durationMs: Long,
        val updatedAtMs: Long,
    )

    data class Chapter(
        val title: String,
        val startMs: Long,
    )

    private val lock = Any()
    private val resumeMap = LinkedHashMap<String, ResumeEntry>()
    private val followedShows = LinkedHashSet<String>()

    private val _speedFlow = kotlinx.coroutines.flow.MutableStateFlow(1.0f)
    val speedFlow: kotlinx.coroutines.flow.StateFlow<Float> = _speedFlow

    @Volatile
    var podcastSpeed: Float = 1.0f
        private set

    fun setPodcastSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.75f, 2.5f)
        podcastSpeed = clamped
        _speedFlow.value = clamped
    }

    fun effectiveSpeed(isPodcast: Boolean, musicSpeed: Float = 1.0f): Float =
        if (isPodcast) podcastSpeed else musicSpeed

    /**
     * Records podcast playback position (#1). Clears resume point once >= 95%
     * of the episode is complete so replaying starts from 0:00.
     */
    fun recordPosition(
        videoId: String,
        title: String,
        positionMs: Long,
        durationMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        if (positionMs < 5_000L) return@synchronized
        if (durationMs > 0L && positionMs.toDouble() / durationMs >= 0.95) {
            resumeMap.remove(videoId)
            return@synchronized
        }
        resumeMap[videoId] = ResumeEntry(videoId, title, positionMs, durationMs, nowMs)
        if (resumeMap.size > 200) {
            val oldest = resumeMap.entries.minByOrNull { it.value.updatedAtMs }?.key
            if (oldest != null) resumeMap.remove(oldest)
        }
    }

    fun getResumePositionMs(videoId: String): Long? = synchronized(lock) {
        resumeMap[videoId]?.positionMs
    }

    fun unfinishedEpisodes(): List<ResumeEntry> = synchronized(lock) {
        resumeMap.values.sortedByDescending { it.updatedAtMs }
    }

    fun followShow(browseId: String) = synchronized(lock) {
        followedShows.add(browseId)
    }

    fun unfollowShow(browseId: String) = synchronized(lock) {
        followedShows.remove(browseId)
    }

    fun followedShowIds(): List<String> = synchronized(lock) {
        followedShows.toList()
    }

    /**
     * Parses `MM:SS` or `HH:MM:SS` chapters from episode descriptions (#13).
     */
    fun parseChapters(description: String?): List<Chapter> {
        if (description.isNullOrBlank()) return emptyList()
        val chapters = mutableListOf<Chapter>()
        for (line in description.lineSequence()) {
            val match = CHAPTER_REGEX.find(line.trim()) ?: continue
            val ts = match.groupValues[1]
            val title = match.groupValues[2].trim().trimStart('-', '•', ':', ' ')
            if (title.isBlank()) continue
            val startMs = parseTimestampMs(ts) ?: continue
            chapters += Chapter(title = title, startMs = startMs)
        }
        return chapters.distinctBy { it.startMs }.sortedBy { it.startMs }
    }

    fun nextChapterStartMs(chapters: List<Chapter>, currentMs: Long): Long? =
        chapters.firstOrNull { it.startMs > currentMs + 1_500L }?.startMs

    fun prevChapterStartMs(chapters: List<Chapter>, currentMs: Long): Long? =
        chapters.lastOrNull { it.startMs < currentMs - 3_000L }?.startMs

    /**
     * Orders subsequent episodes from the same podcast show cleanly (#14)
     * starting right after [currentEpisode] without mixing music tracks.
     */
    fun chronologicalQueue(currentEpisode: Song, showEpisodes: List<Song>): List<Song> {
        val idx = showEpisodes.indexOfFirst { it.videoId == currentEpisode.videoId }
        if (idx < 0) return showEpisodes.filter { it.videoId != currentEpisode.videoId }
        return showEpisodes.drop(idx + 1)
    }

    private fun parseTimestampMs(ts: String): Long? {
        val parts = ts.split(':').mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60L + parts[1]) * 1_000L
            3 -> (parts[0] * 3_600L + parts[1] * 60L + parts[2]) * 1_000L
            else -> null
        }
    }

    private val CHAPTER_REGEX = Regex("""^(?:\[?(\d{1,2}:\d{2}(?::\d{2})?)\]?)\s+(.+)$""")
}
