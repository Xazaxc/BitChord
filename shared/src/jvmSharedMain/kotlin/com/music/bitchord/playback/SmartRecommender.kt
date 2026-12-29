package com.music.bitchord.playback

import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.KeyedMix
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.alignTempoOctave
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Spotify-style multi-signal recommendation ranker for AutoPlay / Up Next queues.
 *
 * Combines:
 * 1. **Session taste profile**: boosts artists/tracks the user liked or listened through,
 *    and penalizes artists the user quickly skipped (< 30s or < 25% of track).
 * 2. **Acoustic & harmonic continuity**: when [TrackAnalysis] is available, prefers smooth
 *    BPM transitions (including half/double-time octave alignment), gradual energy flow,
 *    and compatible musical keys.
 * 3. **Diversity & artist cooldown**: prevents back-to-back repeats of the same artist and
 *    applies exponential decay so one artist never monopolizes the queue.
 * 4. **Version hygiene**: filters duplicate recordings and noisy uploads (karaoke, sped-up,
 *    slowed+reverb, live covers) unless the seed track itself is one.
 */
object SmartRecommender {

    enum class TimeMood {
        MORNING_FRESH,
        DAY_FOCUS,
        EVENING_CHILL,
        LATE_NIGHT,
    }

    data class DynamicPlaylist(
        val id: String,
        val title: String,
        val subtitle: String,
        val songs: List<Song>,
    )

    fun detectTimeMood(hourOfDay: Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)): TimeMood = when (hourOfDay) {
        in 5..10 -> TimeMood.MORNING_FRESH
        in 11..16 -> TimeMood.DAY_FOCUS
        in 17..21 -> TimeMood.EVENING_CHILL
        else -> TimeMood.LATE_NIGHT
    }

    enum class LanguageScene {
        JAVANESE,
        INDONESIAN,
        KOREAN,
        JAPANESE,
        CHINESE,
        THAI,
        ARABIC,
        HINDI,
        CYRILLIC,
        ENGLISH,
        UNKNOWN,
    }

    fun buildDynamicPlaylists(
        recentPlays: List<Song>,
        unfinishedPodcasts: List<PodcastStateStore.ResumeEntry>,
    ): List<DynamicPlaylist> {
        val (blocked, skipped) = synchronized(sessionSignalsLock) {
            blockedArtists.toSet() to skippedIds.toSet()
        }
        val playlists = mutableListOf<DynamicPlaylist>()
        val topMusic = recentPlays
            .filterNot { it.isPodcast || isArtistBlockedIn(it.artist, blocked) || it.videoId in skipped }
            .groupingBy { it.videoId }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .mapNotNull { entry -> recentPlays.firstOrNull { it.videoId == entry.key } }
            .take(25)
        if (topMusic.isNotEmpty()) {
            playlists += DynamicPlaylist(
                id = "smart:most_played",
                title = "Sering Diputar",
                subtitle = "${topMusic.size} lagu favoritmu",
                songs = topMusic,
            )
        }
        val continueListening = unfinishedPodcasts.mapNotNull { entry ->
            recentPlays.firstOrNull { it.videoId == entry.videoId }
        }.take(20)
        if (continueListening.isNotEmpty()) {
            playlists += DynamicPlaylist(
                id = "smart:continue_podcasts",
                title = "Lanjutkan Podcast",
                subtitle = "${continueListening.size} episode belum selesai",
                songs = continueListening,
            )
        }
        val rediscover = recentPlays
            .filterNot { it.isPodcast }
            .distinctBy { it.videoId }
            .drop(10)
            .take(20)
        if (rediscover.isNotEmpty()) {
            playlists += DynamicPlaylist(
                id = "smart:rediscover",
                title = "Putar Lagi",
                subtitle = "Lagu lama yang cocok didengar ulang",
                songs = rediscover,
            )
        }
        return playlists
    }

    data class TasteSignals(
        /** Artists the user completed or liked in this session (artist key -> weight). */
        val affinityArtists: Map<String, Double> = emptyMap(),
        /** Artists the user quickly skipped in this session (artist key -> skip count). */
        val skippedArtists: Map<String, Int> = emptyMap(),
        /** Video IDs explicitly liked or saved by the user. */
        val likedVideoIds: Set<String> = emptySet(),
        /** Video IDs explicitly skipped early by the user. */
        val skippedVideoIds: Set<String> = emptySet(),
        /** Session collaborative artist co-occurrence snapshot for deterministic ranking. */
        val coOccurrence: Map<String, Map<String, Double>> = emptyMap(),
        /** Artists permanently hidden by the user (snapshotted for race-free ranking). */
        val blockedArtists: Set<String> = emptySet(),
    )

    private val sessionSignalsLock = Any()
    private val _signalVersion = MutableStateFlow(0)
    /** Increments on every play, like, skip, block, or account taste sync so Home & Radio auto-refresh live. */
    val signalVersion: StateFlow<Int> = _signalVersion.asStateFlow()
    private val artistAffinity = mutableMapOf<String, Double>()
    private val artistSkips = mutableMapOf<String, Int>()
    private val likedIds = mutableSetOf<String>()
    private val completedIds = mutableSetOf<String>()
    private val skippedIds = mutableSetOf<String>()
    private val blockedArtists = mutableSetOf<String>()
    private val recentSeeds = ArrayDeque<Song>(MAX_RECENT_SEEDS)
    /** Session collaborative graph: tracks which artists are played together in the same session. */
    private val artistCoOccurrence = mutableMapOf<String, MutableMap<String, Double>>()

    /** Permanently hides an artist from Home, Top Picks, Radio & Autoplay (#28). */
    fun blockArtist(artist: String) = synchronized(sessionSignalsLock) {
        for (key in QueueBuilder.artistSet(artist)) {
            blockedArtists += key
            artistAffinity.remove(key)
        }
        _signalVersion.update { it + 1 }
    }

    fun unblockArtist(artist: String) = synchronized(sessionSignalsLock) {
        for (key in QueueBuilder.artistSet(artist)) {
            blockedArtists -= key
        }
        _signalVersion.update { it + 1 }
    }

    fun bumpSignal() {
        _signalVersion.update { it + 1 }
    }

    fun recentPlayedSongs(): List<Song> = synchronized(sessionSignalsLock) {
        recentSeeds.toList().reversed()
    }

    fun recordLikeId(videoId: String) = synchronized(sessionSignalsLock) {
        likedIds += videoId
        skippedIds -= videoId
        _signalVersion.update { it + 1 }
    }

    fun recordSkipId(videoId: String) = synchronized(sessionSignalsLock) {
        skippedIds += videoId
        likedIds -= videoId
        _signalVersion.update { it + 1 }
    }

    /**
     * Seeds long-term account likes gently WITHOUT polluting [recentSeeds] or forging
     * cross-language co-occurrence edges, so account taste nudges Home/Radio without
     * hijacking the active song's language or scene.
     */
    fun seedAccountTaste(songs: List<Song>) = synchronized(sessionSignalsLock) {
        if (songs.isEmpty()) return@synchronized
        var changed = false
        for (song in songs.take(40)) {
            if (isArtistBlockedIn(song.artist, blockedArtists)) continue
            if (likedIds.add(song.videoId)) changed = true
            for (artist in QueueBuilder.artistSet(song.artist)) {
                val prev = artistAffinity[artist] ?: 0.0
                // Gentle account prior capped at 2.5 so currently playing scene always leads.
                val next = min(2.5, prev + 0.55)
                if (next != prev) {
                    artistAffinity[artist] = next
                    changed = true
                }
            }
        }
        if (changed) _signalVersion.update { it + 1 }
    }

    fun isArtistBlocked(artist: String): Boolean = synchronized(sessionSignalsLock) {
        isArtistBlockedIn(artist, blockedArtists)
    }

    private fun isArtistBlockedIn(artist: String, blocked: Set<String>): Boolean {
        if (blocked.isEmpty()) return false
        return QueueBuilder.artistSet(artist).any { it in blocked }
    }

    /**
     * Generic artist-spread pass that avoids clustering the same artist back-to-back
     * whenever an alternative track is still waiting.
     */
    fun <T> spreadByArtist(items: List<T>, artistOf: (T) -> String): List<T> {
        if (items.size <= 2) return items
        val remaining = items.toMutableList()
        val spread = ArrayList<T>(remaining.size)
        var lastArtists = emptySet<String>()
        var prevArtists = emptySet<String>()
        while (remaining.isNotEmpty()) {
            val pickIdx = remaining.indexOfFirst { cand ->
                val a = QueueBuilder.artistSet(artistOf(cand))
                a.none { it in lastArtists } && a.none { it in prevArtists }
            }.takeIf { it >= 0 }
                ?: remaining.indexOfFirst { cand ->
                    QueueBuilder.artistSet(artistOf(cand)).none { it in lastArtists }
                }.takeIf { it >= 0 }
                ?: 0
            val chosen = remaining.removeAt(pickIdx)
            spread += chosen
            prevArtists = lastArtists
            lastArtists = QueueBuilder.artistSet(artistOf(chosen))
        }
        return spread
    }

    /**
     * Artist-Spread Smart Shuffle: spaces out same-artist tracks evenly across the
     * shuffled playlist and injects 1 discovery track every [interval] songs without
     * clustering the same artist back-to-back.
     */
    fun smartShuffle(
        playlistSongs: List<Song>,
        discoveryPool: List<Song>,
        interval: Int = 3,
    ): List<Song> {
        if (playlistSongs.isEmpty()) return playlistSongs
        val safeInterval = interval.coerceAtLeast(1)
        val spread = spreadByArtist(playlistSongs.shuffled()) { it.artist }
        if (discoveryPool.isEmpty()) return spread
        val seen = spread.mapTo(HashSet()) { it.videoId }
        val blocked = synchronized(sessionSignalsLock) { blockedArtists.toSet() }
        val fresh = discoveryPool.filter { it.videoId !in seen && !isArtistBlockedIn(it.artist, blocked) }
            .shuffled()
            .toMutableList()
        if (fresh.isEmpty()) return spread
        val out = ArrayList<Song>(spread.size + fresh.size)
        spread.forEachIndexed { idx, song ->
            out += song
            if ((idx + 1) % safeInterval == 0 && fresh.isNotEmpty()) {
                val prevA = QueueBuilder.artistSet(song.artist)
                val freshIdx = fresh.indexOfFirst { QueueBuilder.artistSet(it.artist).none { a -> a in prevA } }
                    .let { if (it >= 0) it else 0 }
                out += fresh.removeAt(freshIdx)
            }
        }
        return out
    }

    /**
     * Builds up to 4 automatic Daily Mix playlists grouped by language scene and artist cluster (#31).
     */
    fun buildDailyMixes(recentPlays: List<Song>): List<DynamicPlaylist> {
        val (blocked, skipped) = synchronized(sessionSignalsLock) {
            blockedArtists.toSet() to skippedIds.toSet()
        }
        val music = recentPlays.filterNot {
            it.isPodcast || isArtistBlockedIn(it.artist, blocked) || it.videoId in skipped
        }.distinctBy { it.videoId }
        if (music.size < 4) return emptyList()
        // Cluster by language scene first so Javanese/Indonesian/Korean/English stay coherent inside each mix,
        // and shuffle within each cluster so mixes rotate instead of sticking on one lead track.
        val bySceneAndArtist = music
            .groupBy { detectLanguageScene(it.title, it.artist) to (QueueBuilder.artistSet(it.artist).firstOrNull() ?: "mix") }
            .entries
            .sortedWith(compareBy({ it.key.first.ordinal }, { -it.value.size }))
            .map { it.value.shuffled() }
        val buckets = Array(4) { mutableListOf<Song>() }
        bySceneAndArtist.forEachIndexed { i, group ->
            buckets[i % 4].addAll(group)
        }
        return buckets.mapIndexedNotNull { idx, list ->
            if (list.isEmpty()) null else {
                val varied = spreadByArtist(list.shuffled()) { it.artist }.take(25)
                DynamicPlaylist(
                    id = "smart:daily_mix_${idx + 1}",
                    title = "Daily Mix ${idx + 1}",
                    subtitle = varied.map { it.artist }.distinct().take(3).joinToString(", "),
                    songs = varied,
                )
            }
        }
    }

    private const val MAX_RECENT_SEEDS = 8
    private const val MAX_COOCCURRENCE_ARTISTS = 120
    private const val MAX_COOCCURRENCE_NEIGHBORS = 20

    /** Records that the listener completed or liked [song], strengthening its taste signal & co-occurrence graph. */
    fun recordPositivePlay(song: Song, weight: Double = 1.0) = synchronized(sessionSignalsLock) {
        completedIds += song.videoId
        skippedIds -= song.videoId
        val newArtists = QueueBuilder.artistSet(song.artist)
        for (artist in newArtists) {
            artistAffinity[artist] = min(5.0, (artistAffinity[artist] ?: 0.0) + weight)
        }
        val songScene = detectLanguageScene(song.title, song.artist)
        // Strengthen session collaborative transitions only with compatible-scene recent plays.
        for (prev in recentSeeds) {
            val prevScene = detectLanguageScene(prev.title, prev.artist)
            if (!scenesCompatible(songScene, prevScene)) continue
            val prevArtists = QueueBuilder.artistSet(prev.artist)
            for (a in prevArtists) {
                for (b in newArtists) {
                    if (a != b) {
                        recordEdge(a, b, 0.35 * weight)
                        recordEdge(b, a, 0.35 * weight)
                    }
                }
            }
        }
        // True recency order: move re-played song to the back.
        recentSeeds.removeAll { it.videoId == song.videoId }
        if (recentSeeds.size >= MAX_RECENT_SEEDS) recentSeeds.removeFirst()
        recentSeeds.addLast(song)
        _signalVersion.update { it + 1 }
    }

    private fun recordEdge(from: String, to: String, delta: Double) {
        if (artistCoOccurrence.size >= MAX_COOCCURRENCE_ARTISTS && from !in artistCoOccurrence) {
            val evictKey = artistCoOccurrence.keys.firstOrNull() ?: return
            artistCoOccurrence.remove(evictKey)
        }
        val map = artistCoOccurrence.getOrPut(from) { mutableMapOf() }
        if (map.size >= MAX_COOCCURRENCE_NEIGHBORS && to !in map) {
            val weakest = map.minByOrNull { it.value }?.key ?: return
            map.remove(weakest)
        }
        map[to] = min(3.0, (map[to] ?: 0.0) + delta)
    }

    /** Records an early skip on [song], reducing similar recommendations this session. */
    fun recordEarlySkip(song: Song) = synchronized(sessionSignalsLock) {
        skippedIds += song.videoId
        likedIds -= song.videoId
        completedIds -= song.videoId
        for (artist in QueueBuilder.artistSet(song.artist)) {
            artistSkips[artist] = min(5, (artistSkips[artist] ?: 0) + 1)
            artistAffinity[artist] = max(0.0, (artistAffinity[artist] ?: 0.0) - 0.75)
        }
        _signalVersion.update { it + 1 }
    }

    fun snapshotSignals(): TasteSignals = synchronized(sessionSignalsLock) {
        TasteSignals(
            affinityArtists = artistAffinity.toMap(),
            skippedArtists = artistSkips.toMap(),
            likedVideoIds = likedIds.toSet(),
            skippedVideoIds = skippedIds.toSet(),
            coOccurrence = artistCoOccurrence.mapValues { (_, neighbors) -> neighbors.toMap() },
            blockedArtists = blockedArtists.toSet(),
        )
    }

    /**
     * Returns recent *session-played* tracks compatible with [seedSong]'s language scene,
     * so secondary seeds enrich variety without causing abrupt cross-language jumps.
     */
    fun secondarySeeds(
        excludingVideoId: String,
        maxCount: Int = 1,
        seedSong: Song? = null,
    ): List<Song> = synchronized(sessionSignalsLock) {
        val targetScene = seedSong?.let { detectLanguageScene(it.title, it.artist) } ?: LanguageScene.UNKNOWN
        recentSeeds.asReversed()
            .filter { cand ->
                cand.videoId != excludingVideoId &&
                    cand.videoId !in skippedIds &&
                    (targetScene == LanguageScene.UNKNOWN ||
                        scenesCompatible(targetScene, detectLanguageScene(cand.title, cand.artist)))
            }
            .take(maxCount)
    }

    fun clearSessionSignals() = synchronized(sessionSignalsLock) {
        artistAffinity.clear()
        artistSkips.clear()
        likedIds.clear()
        completedIds.clear()
        skippedIds.clear()
        recentSeeds.clear()
        artistCoOccurrence.clear()
        _signalVersion.update { it + 1 }
    }

    /**
     * Ranks and selects up to [limit] tracks from [candidates] to play after [seedSong]
     * given [existing] queue items.
     */
    fun rankAndSelect(
        seedSong: Song,
        existing: List<Song>,
        candidates: List<Song>,
        limit: Int,
        preferVideos: Boolean = false,
        signals: TasteSignals = snapshotSignals(),
        analysisFor: (String) -> TrackAnalysis? = { null },
        primaryCandidateIds: Set<String>? = null,
    ): List<Song> {
        if (limit <= 0 || candidates.isEmpty()) return emptyList()

        val taken = existing.toMutableList()
        val seedArtists = QueueBuilder.artistSet(seedSong.artist)
        val seedScene = detectLanguageScene(seedSong.title, seedSong.artist)
        val seedAnalysis = analysisFor(seedSong.videoId)?.takeIf { it.isUsable }
        val seedIsVariant = VARIANT_NOISE.containsMatchIn(seedSong.title)
        val seedIsPodcast = seedSong.isPodcast || PODCAST_TEXT.containsMatchIn(seedSong.title)

        // Filter out already queued/skipped/blocked recordings and unwanted variants.
        val eligible = candidates
            .asSequence()
            .filter { candidate ->
                candidate.videoId !in signals.skippedVideoIds &&
                    !isArtistBlockedIn(candidate.artist, signals.blockedArtists) &&
                    taken.none { QueueBuilder.isSameRecording(it, candidate) } &&
                    (seedIsVariant || seedIsPodcast || !VARIANT_NOISE.containsMatchIn(candidate.title))
            }
            .distinctBy { QueueBuilder.normalisedTitle(it.title) + "|" + QueueBuilder.artistSet(it.artist).sorted().joinToString(",") }
            .toList()

        // Preserve music-video-heavy regional queues (e.g. Javanese/Indonesian) instead of
        // wiping them out when only 1-2 English audio catalogue tracks appear.
        val videoFiltered = if (preferVideos) {
            val vids = eligible.filter { it.isVideo }
            if (vids.size >= QueueBuilder.MIN_VIDEO_STATION) vids else eligible
        } else {
            val audioOnly = eligible.filterNot { it.isVideo }
            if (audioOnly.size >= minOf(limit, 5) || audioOnly.size == eligible.size) audioOnly else eligible
        }

        // Score every candidate against the seed's scene, graph rank, session taste, and audio profile.
        val scored = videoFiltered.mapIndexed { index, candidate ->
            val fromSecondary = primaryCandidateIds != null && candidate.videoId !in primaryCandidateIds
            val score = scoreCandidate(
                candidate = candidate,
                sourceRankIndex = index,
                totalCandidates = videoFiltered.size,
                seedArtists = seedArtists,
                seedAnalysis = seedAnalysis,
                candidateAnalysis = analysisFor(candidate.videoId)?.takeIf { it.isUsable },
                signals = signals,
                seedIsPodcast = seedIsPodcast,
                seedScene = seedScene,
                fromSecondarySource = fromSecondary,
            )
            candidate to score
        }.sortedByDescending { it.second }

        // Greedy diversity-aware selection: enforce artist cooldown & per-artist caps.
        val out = mutableListOf<Song>()
        val perArtist = mutableMapOf<String, Int>()
        var lastSelectedArtists = seedArtists
        val remaining = scored.toMutableList()

        while (out.size < limit && remaining.isNotEmpty()) {
            var bestIdx = -1
            var bestAdjustedScore = Double.NEGATIVE_INFINITY

            for (i in remaining.indices) {
                val (candidate, baseScore) = remaining[i]
                val artists = QueueBuilder.artistSet(candidate.artist)
                val primaryKey = leadArtistKey(candidate.artist)

                if (primaryKey != null) {
                    val cap = if (artists.any { it in seedArtists }) {
                        QueueBuilder.SEED_ARTIST_LIMIT
                    } else {
                        QueueBuilder.PER_ARTIST_LIMIT
                    }
                    if ((perArtist[primaryKey] ?: 0) >= cap) continue
                }

                // Cooldown penalty for back-to-back same artist to keep the mix fresh.
                val backToBackPenalty = if (artists.any { it in lastSelectedArtists }) -1.8 else 0.0
                val repeatCount = primaryKey?.let { perArtist[it] ?: 0 } ?: 0
                val repetitionPenalty = repeatCount * -0.9

                val adjusted = baseScore + backToBackPenalty + repetitionPenalty
                if (adjusted > bestAdjustedScore) {
                    bestAdjustedScore = adjusted
                    bestIdx = i
                }
            }

            if (bestIdx < 0) break
            val chosen = remaining.removeAt(bestIdx).first
            out += chosen
            val chosenArtists = QueueBuilder.artistSet(chosen.artist)
            leadArtistKey(chosen.artist)?.let { key -> perArtist[key] = (perArtist[key] ?: 0) + 1 }
            lastSelectedArtists = chosenArtists
        }

        return out
    }

    internal fun scoreCandidate(
        candidate: Song,
        sourceRankIndex: Int,
        totalCandidates: Int,
        seedArtists: Set<String>,
        seedAnalysis: TrackAnalysis?,
        candidateAnalysis: TrackAnalysis?,
        signals: TasteSignals,
        seedIsPodcast: Boolean = false,
        seedScene: LanguageScene = LanguageScene.UNKNOWN,
        fromSecondarySource: Boolean = false,
    ): Double {
        // Anchor heavily on YouTube's direct seed neighborhood so next tracks stay genuinely
        // on-vibe, while local taste + acoustic continuity refine and re-order the top picks.
        val normalizedPos = if (totalCandidates > 1) {
            sourceRankIndex.toDouble() / totalCandidates.toDouble()
        } else {
            0.0
        }
        val rankRelevance = kotlin.math.pow(1.0 - normalizedPos * 0.88, 0.72)
        val topPickBonus = when {
            !fromSecondarySource && sourceRankIndex < 3 -> 0.55
            !fromSecondarySource && sourceRankIndex < 7 -> 0.25
            else -> 0.0
        }
        var score = rankRelevance * 2.25 + topPickBonus
        if (fromSecondarySource) score -= 1.6

        // Filter out any artist explicitly blocked by the user (#28).
        if (isArtistBlockedIn(candidate.artist, signals.blockedArtists)) return -100.0

        val candidateArtists = QueueBuilder.artistSet(candidate.artist)
        val sameSeedArtist = candidateArtists.any { it in seedArtists }

        // Language / cultural-scene coherence prevents jarring jumps (e.g. Javanese -> English).
        if (seedScene != LanguageScene.UNKNOWN && !sameSeedArtist) {
            val candScene = detectLanguageScene(candidate.title, candidate.artist)
            score += sceneCoherenceScore(seedScene, candScene)
        }

        // Taste profile signals (likes, completed plays, early skips) — capped so personal
        // favorites refine YouTube's graph without hijacking the playing song's vibe.
        if (candidate.videoId in signals.likedVideoIds) {
            score += 0.55
        }
        var bestArtistAffinity = 0.0
        var maxArtistSkips = 0
        for (artist in candidateArtists) {
            val affinity = signals.affinityArtists[artist] ?: 0.0
            if (affinity > bestArtistAffinity) bestArtistAffinity = affinity
            val skips = signals.skippedArtists[artist] ?: 0
            if (skips > maxArtistSkips) maxArtistSkips = skips
        }
        score += min(0.95, bestArtistAffinity * 0.32)
        if (maxArtistSkips > 0) {
            score -= maxArtistSkips * 1.45
        }

        // Mild seed-artist familiarity boost + same-scene session co-occurrence boost.
        if (sameSeedArtist) {
            score += 0.45
        }
        var coBoost = 0.0
        for (seedArtist in seedArtists) {
            val neighbors = signals.coOccurrence[seedArtist] ?: continue
            for (candArtist in candidateArtists) {
                coBoost += neighbors[candArtist] ?: 0.0
            }
        }
        score += min(0.95, coBoost * 0.35)

        // Acoustic & harmonic continuity when offline/cached analysis is available.
        if (seedAnalysis != null && candidateAnalysis != null) {
            if (seedAnalysis.bpm > 0 && candidateAnalysis.bpm > 0 &&
                (seedAnalysis.beatConfidence == 0.0 || seedAnalysis.beatConfidence >= 0.2) &&
                (candidateAnalysis.beatConfidence == 0.0 || candidateAnalysis.beatConfidence >= 0.2)
            ) {
                val alignedBpm = alignTempoOctave(seedAnalysis.bpm, candidateAnalysis.bpm)
                val bpmDiffRatio = abs(alignedBpm - seedAnalysis.bpm) / seedAnalysis.bpm
                score += 1.4 * exp(-(bpmDiffRatio * bpmDiffRatio) / (2.0 * 0.12 * 0.12))
            }

            if (seedAnalysis.key.isNotBlank() && candidateAnalysis.key.isNotBlank() &&
                (seedAnalysis.keyConfidence == 0.0 || seedAnalysis.keyConfidence >= 0.25) &&
                (candidateAnalysis.keyConfidence == 0.0 || candidateAnalysis.keyConfidence >= 0.25)
            ) {
                score += harmonicCompatibilityBonus(seedAnalysis.key, candidateAnalysis.key)
            }

            val seedEnergy = tailEnergy(seedAnalysis)
            val candEnergy = headEnergy(candidateAnalysis)
            if (seedEnergy != null && candEnergy != null) {
                val energyDiff = abs(seedEnergy - candEnergy)
                score += max(0.0, 0.85 - energyDiff * 1.6)
            }

            val vocalDiff = abs(seedAnalysis.vocalProbability - candidateAnalysis.vocalProbability)
            score += max(0.0, 0.35 - vocalDiff * 0.5)
            if (seedAnalysis.vocalProbability < 0.45 && candidateAnalysis.vocalProbability < 0.45) {
                score += 0.25
            }

            // Gentle wall-clock tie-breaker so time of day never overrides the playing song's vibe.
            score += timeMoodBonus(candEnergy, candidateAnalysis.bpm) * 0.4
        }

        // Duration sanity: avoid super-short clips (<45s) or >12m tracks unless listening to podcasts.
        if (!seedIsPodcast) {
            val candDur = parseDurationSeconds(candidate.durationText)
            if (candDur != null && (candDur < 45 || candDur > 720)) {
                score -= 1.0
            }
        }

        return score
    }

    internal fun detectLanguageScene(title: String, artist: String): LanguageScene {
        val text = "$title $artist"
        if (HANGUL_REGEX.containsMatchIn(text)) return LanguageScene.KOREAN
        if (KANA_REGEX.containsMatchIn(text)) return LanguageScene.JAPANESE
        if (CJK_REGEX.containsMatchIn(text)) return LanguageScene.CHINESE
        if (THAI_REGEX.containsMatchIn(text)) return LanguageScene.THAI
        if (ARABIC_REGEX.containsMatchIn(text)) return LanguageScene.ARABIC
        if (DEVANAGARI_REGEX.containsMatchIn(text)) return LanguageScene.HINDI
        if (CYRILLIC_REGEX.containsMatchIn(text)) return LanguageScene.CYRILLIC
        if (JAVANESE_SCENE_REGEX.containsMatchIn(text)) return LanguageScene.JAVANESE
        if (INDONESIAN_SCENE_REGEX.containsMatchIn(text)) return LanguageScene.INDONESIAN
        if (ENGLISH_WORDS_REGEX.findAll(title.lowercase()).take(2).count() >= 1 &&
            !INDONESIAN_WORDS_SOFT.containsMatchIn(title)
        ) {
            return LanguageScene.ENGLISH
        }
        return LanguageScene.UNKNOWN
    }

    private fun scenesCompatible(a: LanguageScene, b: LanguageScene): Boolean {
        if (a == LanguageScene.UNKNOWN || b == LanguageScene.UNKNOWN) return true
        if (a == b) return true
        return (a == LanguageScene.JAVANESE && b == LanguageScene.INDONESIAN) ||
            (a == LanguageScene.INDONESIAN && b == LanguageScene.JAVANESE)
    }

    private fun sceneCoherenceScore(seed: LanguageScene, cand: LanguageScene): Double = when {
        cand == LanguageScene.UNKNOWN -> 0.0
        seed == cand -> 1.35
        (seed == LanguageScene.JAVANESE && cand == LanguageScene.INDONESIAN) ||
            (seed == LanguageScene.INDONESIAN && cand == LanguageScene.JAVANESE) -> 0.45
        else -> -2.6
    }

    internal fun harmonicCompatibilityBonus(seedKey: String, candidateKey: String): Double {
        if (seedKey.equals(candidateKey, ignoreCase = true)) return 0.75
        val s = parseCamelotPosition(seedKey) ?: return 0.0
        val c = parseCamelotPosition(candidateKey) ?: return 0.0
        val circleDist = min(abs(s.first - c.first), 12 - abs(s.first - c.first))
        return when {
            s.first == c.first && s.second != c.second -> 0.60 // Relative major/minor
            circleDist == 1 && s.second == c.second -> 0.50    // Adjacent fifths (+/- 1)
            circleDist == 2 && s.second == c.second -> 0.25    // Camelot energy boost (+/- 2)
            else -> 0.0
        }
    }

    private fun parseCamelotPosition(raw: String): Pair<Int, Boolean>? {
        val trimmed = raw.trim().lowercase()
        val isMinor = trimmed.endsWith("minor") || trimmed.endsWith("min") ||
            (trimmed.endsWith("m") && !trimmed.endsWith("maj"))
        val root = trimmed
            .removeSuffix("minor")
            .removeSuffix("major")
            .removeSuffix("maj")
            .removeSuffix("min")
            .removeSuffix("m")
            .trim()
            .replace('♯', '#')
            .replace('♭', 'b')
        val fifthsIndex = when (root) {
            "c" -> 0
            "g" -> 1
            "d" -> 2
            "a" -> 3
            "e" -> 4
            "b", "cb" -> 5
            "f#", "gb" -> 6
            "db", "c#" -> 7
            "ab", "g#" -> 8
            "eb", "d#" -> 9
            "bb", "a#" -> 10
            "f" -> 11
            else -> return null
        }
        // Shift minor keys by -3 (+9 mod 12) on the circle of fifths so relative major/minor share the same index (e.g. Am -> C).
        val camelot = if (isMinor) (fifthsIndex + 9) % 12 else fifthsIndex
        return camelot to isMinor
    }

    private fun parseDurationSeconds(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val parts = text.trim().split(":").mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    /**
     * Orders an upcoming playlist/queue by smooth BPM progression, Camelot harmonic
     * compatibility, energy continuity, and artist diversity.
     */
    fun orderPlaylistByBpmAndFlow(
        current: Song?,
        upcoming: List<Song>,
        analysisFor: (String) -> TrackAnalysis? = { null },
    ): List<Song> {
        if (upcoming.size <= 1) return upcoming
        val remaining = upcoming.toMutableList()
        val ordered = mutableListOf<Song>()
        var anchor = current ?: remaining.removeAt(0).also { ordered += it }

        while (remaining.isNotEmpty()) {
            val anchorAnalysis = analysisFor(anchor.videoId)?.takeIf { it.isUsable }
            val anchorArtists = QueueBuilder.artistSet(anchor.artist)
            var bestIdx = 0
            var bestScore = Double.NEGATIVE_INFINITY

            for (i in remaining.indices) {
                val cand = remaining[i]
                val candAnalysis = analysisFor(cand.videoId)?.takeIf { it.isUsable }
                var score = 0.0
                if (anchorAnalysis != null && candAnalysis != null) {
                    if (anchorAnalysis.bpm > 0 && candAnalysis.bpm > 0 &&
                        (anchorAnalysis.beatConfidence == 0.0 || anchorAnalysis.beatConfidence >= 0.2) &&
                        (candAnalysis.beatConfidence == 0.0 || candAnalysis.beatConfidence >= 0.2)
                    ) {
                        val aligned = alignTempoOctave(anchorAnalysis.bpm, candAnalysis.bpm)
                        val diff = abs(aligned - anchorAnalysis.bpm) / anchorAnalysis.bpm
                        score += 2.0 * exp(-(diff * diff) / (2.0 * 0.12 * 0.12))
                    }
                    if (anchorAnalysis.key.isNotBlank() && candAnalysis.key.isNotBlank() &&
                        (anchorAnalysis.keyConfidence == 0.0 || anchorAnalysis.keyConfidence >= 0.25) &&
                        (candAnalysis.keyConfidence == 0.0 || candAnalysis.keyConfidence >= 0.25)
                    ) {
                        score += harmonicCompatibilityBonus(anchorAnalysis.key, candAnalysis.key)
                    }
                    val e1 = tailEnergy(anchorAnalysis)
                    val e2 = headEnergy(candAnalysis)
                    if (e1 != null && e2 != null) {
                        score += max(0.0, 0.8 - abs(e1 - e2) * 1.5)
                    }
                }
                val candArtists = QueueBuilder.artistSet(cand.artist)
                if (candArtists.any { it in anchorArtists }) score -= 1.2
                // Mild tie-breaker preserving original playlist proximity
                score -= i * 0.01
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            anchor = remaining.removeAt(bestIdx)
            ordered += anchor
        }
        return ordered
    }

    private fun timeMoodBonus(energy: Double?, bpm: Double): Double {
        val mood = detectTimeMood()
        return when (mood) {
            TimeMood.MORNING_FRESH -> if (bpm in 90.0..128.0) 0.25 else 0.0
            TimeMood.DAY_FOCUS -> if (energy != null && energy in 0.25..0.65) 0.25 else 0.0
            TimeMood.EVENING_CHILL -> if (energy != null && energy < 0.55) 0.25 else 0.0
            TimeMood.LATE_NIGHT -> if ((energy != null && energy < 0.45) || (bpm in 1.0..95.0)) 0.3 else 0.0
        }
    }

    private fun headEnergy(analysis: TrackAnalysis): Double? {
        if (analysis.energyCurve.isEmpty()) return null
        val end = analysis.energyCurve.first().time + 30.0
        val head = analysis.energyCurve.filter { it.time <= end && it.energy.isFinite() }
        return if (head.isNotEmpty()) head.map { it.energy }.average() else meanEnergy(analysis)
    }

    private fun tailEnergy(analysis: TrackAnalysis): Double? {
        if (analysis.energyCurve.isEmpty()) return null
        val start = analysis.energyCurve.last().time - 30.0
        val tail = analysis.energyCurve.filter { it.time >= start && it.energy.isFinite() }
        return if (tail.isNotEmpty()) tail.map { it.energy }.average() else meanEnergy(analysis)
    }

    private fun leadArtistKey(rawArtist: String): String? {
        val cleaned = rawArtist.split(ARTIST_LEAD_SPLIT).firstOrNull()?.trim().orEmpty()
        return QueueBuilder.artistSet(cleaned).firstOrNull() ?: QueueBuilder.artistSet(rawArtist).firstOrNull()
    }

    internal fun extractArtistKeys(rawSubtitle: String): Set<String> {
        if (rawSubtitle.isBlank()) return emptySet()
        val parts = rawSubtitle.split("•", "·").map { it.trim() }.filter { part ->
            part.isNotEmpty() && !SUBTITLE_META_TOKEN.containsMatchIn(part)
        }
        if (parts.isEmpty()) return emptySet()
        return parts.flatMapTo(LinkedHashSet()) { QueueBuilder.artistSet(it) }
    }

    private fun meanEnergy(analysis: TrackAnalysis): Double? {
        if (analysis.energyCurve.isEmpty()) return null
        var sum = 0.0
        var count = 0
        for (sample in analysis.energyCurve) {
            if (sample.energy.isFinite()) {
                sum += sample.energy
                count++
            }
        }
        return if (count > 0) sum / count else null
    }

    /**
     * Unified Home ranking engine: preserves every original shelf, layout type (CARDS, VIDEO,
     * LIST), pagination, and HomeLayout order while strictly filtering blocked/skipped/clutter
     * items and ranking items within each shelf (and gently ordering shelves on the main feed).
     */
    fun rankHomeShelves(
        shelves: List<HomeShelf>,
        signals: TasteSignals = snapshotSignals(),
        reorderShelves: Boolean = true,
    ): List<HomeShelf> {
        if (shelves.isEmpty()) return shelves
        val mood = detectTimeMood()
        val scoredShelves = shelves.mapNotNull { shelf ->
            if (isRegionalClutter(shelf.title, emptySet(), signals)) return@mapNotNull null
            val filteredItems = shelf.items.filterNot { item ->
                val artistKeys = extractArtistKeys(item.subtitle)
                val itemBlocked = artistKeys.any { key -> key in signals.blockedArtists } ||
                    (item.videoId != null && item.videoId in signals.skippedVideoIds)
                itemBlocked || isRegionalClutter("${item.title} ${item.subtitle}", artistKeys, signals)
            }
            if (filteredItems.isEmpty()) return@mapNotNull null

            val rankedItems = filteredItems.mapIndexed { idx, item ->
                val itemScore = scoreShelfItem(item, idx, filteredItems.size, signals, mood)
                item to itemScore
            }.sortedByDescending { it.second }.map { it.first }

            val shelfScore = scoreShelf(shelf.title, rankedItems, signals, mood)
            shelf.copy(items = rankedItems) to shelfScore
        }
        return if (reorderShelves) {
            scoredShelves.sortedByDescending { it.second }.map { it.first }
        } else {
            scoredShelves.map { it.first }
        }
    }

    /**
     * BitChord Search Ranker: filters blocked artists, prioritizes exact/prefix matches,
     * personal taste affinity & likes, and downranks skipped/noisy variants unless queried.
     */
    fun rankSearchResults(
        query: String,
        results: List<SearchResult>,
        signals: TasteSignals = snapshotSignals(),
    ): List<SearchResult> {
        if (results.isEmpty()) return results
        val q = query.trim().lowercase()
        val queryWantsVariant = q.isNotEmpty() && VARIANT_NOISE.containsMatchIn(q)
        return results
            .filterNot { result ->
                when (result) {
                    is SearchResult.TopTrack -> isArtistBlockedIn(result.song.artist, signals.blockedArtists)
                    is SearchResult.Track -> isArtistBlockedIn(result.song.artist, signals.blockedArtists)
                    is SearchResult.Browse -> extractArtistKeys(result.item.subtitle).any { it in signals.blockedArtists }
                }
            }
            .mapIndexed { idx, result ->
                var score = if (results.size > 1) (1.0 - idx.toDouble() / results.size.toDouble()) * 0.4 else 0.4
                when (result) {
                    is SearchResult.TopTrack -> {
                        score += 5.0
                        score += scoreSongMatch(q, result.song, signals, queryWantsVariant)
                    }
                    is SearchResult.Track -> {
                        score += scoreSongMatch(q, result.song, signals, queryWantsVariant)
                    }
                    is SearchResult.Browse -> {
                        val title = result.item.title.lowercase()
                        val sub = result.item.subtitle.lowercase()
                        if (q.isNotEmpty()) {
                            if (title == q) score += 2.2
                            else if (title.startsWith(q)) score += 1.4
                            else if (q in title) score += 0.7
                            if (q in sub) score += 0.5
                        }
                    }
                }
                result to score
            }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    private fun scoreSongMatch(
        q: String,
        song: Song,
        signals: TasteSignals,
        queryWantsVariant: Boolean,
    ): Double {
        var score = 0.0
        val title = song.title.lowercase()
        val artist = song.artist.lowercase()
        if (q.isNotEmpty()) {
            when {
                title == q -> score += 2.5
                title.startsWith(q) -> score += 1.6
                q in title -> score += 0.8
            }
            if (q in artist) score += 0.7
        }
        if (song.videoId in signals.likedVideoIds) score += 1.1
        if (song.videoId in signals.skippedVideoIds) score -= 2.0
        for (a in QueueBuilder.artistSet(song.artist)) {
            score += min(1.8, (signals.affinityArtists[a] ?: 0.0) * 0.5)
            val skips = signals.skippedArtists[a] ?: 0
            if (skips > 0) score -= skips * 1.2
        }
        if (!queryWantsVariant && VARIANT_NOISE.containsMatchIn(song.title)) {
            score -= 1.4
        }
        return score
    }

    /**
     * Independent BitChord Radio mix ranker: filters blocked artists and orders mixes
     * by personal taste affinity and circadian mood rather than YouTube's server order.
     */
    fun rankMixes(
        mixes: List<KeyedMix>,
        signals: TasteSignals = snapshotSignals(),
    ): List<KeyedMix> {
        if (mixes.isEmpty()) return mixes
        val mood = detectTimeMood()
        return mixes
            .filterNot {
                val keys = extractArtistKeys(it.item.subtitle)
                keys.any { k -> k in signals.blockedArtists } ||
                    isRegionalClutter("${it.englishTitle} ${it.item.title} ${it.item.subtitle}", keys, signals)
            }
            .mapIndexed { idx, mix ->
                val score = scoreShelfItem(mix.item, idx, mixes.size, signals, mood) +
                    timeTitleBonus(mix.englishTitle, mood)
                mix to score
            }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    private fun scoreShelf(
        title: String,
        items: List<ShelfItem>,
        signals: TasteSignals,
        mood: TimeMood,
    ): Double {
        if (items.isEmpty()) return -100.0
        val topAvg = items.take(5).sumOf { scoreShelfItem(it, 0, items.size, signals, mood) } /
            min(5, items.size).toDouble()
        return topAvg + timeTitleBonus(title, mood)
    }

    private fun scoreShelfItem(
        item: ShelfItem,
        sourceIndex: Int,
        total: Int,
        signals: TasteSignals,
        mood: TimeMood,
    ): Double {
        var score = if (total > 1) (1.0 - sourceIndex.toDouble() / total.toDouble()) * 0.15 else 0.15
        if (item.videoId != null && item.videoId in signals.likedVideoIds) score += 1.4
        if (item.videoId != null && item.videoId in signals.skippedVideoIds) score -= 2.5
        val artists = extractArtistKeys(item.subtitle)
        for (artist in artists) {
            score += min(2.0, (signals.affinityArtists[artist] ?: 0.0) * 0.6)
            val skips = signals.skippedArtists[artist] ?: 0
            if (skips > 0) score -= skips * 1.5
        }
        score += timeTitleBonus("${item.title} ${item.subtitle}", mood)
        return score
    }

    private fun timeTitleBonus(text: String, mood: TimeMood): Double {
        val lower = text.lowercase()
        return when (mood) {
            TimeMood.MORNING_FRESH -> if ("morning" in lower || "energy" in lower || "feel good" in lower || "upbeat" in lower || "hits" in lower) 0.55 else 0.0
            TimeMood.DAY_FOCUS -> if ("focus" in lower || "work" in lower || "study" in lower || "instrumental" in lower || "pop" in lower) 0.55 else 0.0
            TimeMood.EVENING_CHILL -> if ("chill" in lower || "relax" in lower || "commute" in lower || "romance" in lower || "acoustic" in lower) 0.55 else 0.0
            TimeMood.LATE_NIGHT -> if ("night" in lower || "sleep" in lower || "chill" in lower || "sad" in lower || "ambient" in lower || "lo-fi" in lower) 0.6 else 0.0
        }
    }

    private fun isRegionalClutter(text: String, artistKeys: Set<String>, signals: TasteSignals): Boolean {
        if (!REGIONAL_CLUTTER.containsMatchIn(text)) return false
        // Allow immediately if the user listens to or likes any artist on this shelf/item.
        return artistKeys.none { (signals.affinityArtists[it] ?: 0.0) > 0.35 }
    }

    private val REGIONAL_CLUTTER = Regex(
        """\b(?:monsoon\s+melancholy|bhojpuri|bhangra|tarling|jaipong)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val HANGUL_REGEX = Regex("""[\uAC00-\uD7AF\u1100-\u11FF]""")
    private val KANA_REGEX = Regex("""[\u3040-\u30FF]""")
    private val CJK_REGEX = Regex("""[\u4E00-\u9FFF]""")
    private val THAI_REGEX = Regex("""[\u0E00-\u0E7F]""")
    private val ARABIC_REGEX = Regex("""[\u0600-\u06FF]""")
    private val DEVANAGARI_REGEX = Regex("""[\u0900-\u097F]""")
    private val CYRILLIC_REGEX = Regex("""[\u0400-\u04FF]""")

    private val JAVANESE_SCENE_REGEX = Regex(
        """\b(?:tresno|ati|kangen|cidro|loro|kowe|iso|ora|sliramu|nresnani|rasah|dadi|banyu|langit|kalung|lintang|tatu|ambyar|sugeng|koplo|dangdut|campursari|pop\s+jawa|jawa|keroncong|ndarboy|denny\s+caknan|didi\s+kemp(?:ot)?|happy\s+asmara|guyon\s+waton|aftershine|gildcoustic|gilga\s+sahid|masdddho|ngatmombilung|losskita|damara\s+de|hendra\s+kumbara|niken\s+salindry|yeni\s+inka|lala\s+widy|cak\s+percil|sinden|javanese|nyidam|sari|bojo|sampek|tekan|wes|mbuh|kelingan|pengen|ora\s+iso|ojo|nglarani|gusti|dalan|liyan|kartonyono|widodari|kalih\s+welasku|nem(?:en|u)|rungkad|satru|lintang\s+ati|cundamani|saness?|sewu\s+kutho|pamer\s+bojo|tanjung\s+mas|mendung\s+tanpo\s+udan)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val INDONESIAN_SCENE_REGEX = Regex(
        """\b(?:cinta|rindu|hatiku|hati|aku|kamu|jangan|selalu|untuk|dengan|malam|senja|sepi|kenangan|pilu|luka|pulang|sendiri|menunggu|bersama|kasih|sakit|bahagia|pergi|tinggal|tiara\s+andini|tulus|hindia|bernadya|sheila\s+on\s+7|dewa\s+19|noah|peterpan|fiersa\s+besari|nadin\s+amizah|pamungkas|kunto\s+aji|sal\s+priadi|for\s+revenge|yura\s+yunita|mahalini|lyodra|rizky\s+febian|fabio\s+asher|judika|budi\s+doremi|andmesh|vierratale|wali|st12|armada|kangen\s+band|ungu|payung\s+teduh|fourtwnty|juicy\s+luicy|lomba\s+sihir|reality\s+club|lagu\s+indonesia|pop\s+indonesia|indo)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val INDONESIAN_WORDS_SOFT = Regex(
        """\b(?:aku|kamu|yang|dan|di|ke|tak|tidak|bisa|sudah|masih|dalam|rasa|jiwa|nanti|sampai|kalau|bila|lagi|saja|juga|tentang)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ENGLISH_WORDS_REGEX = Regex(
        """\b(?:the|you|your|me|my|love|baby|tonight|heart|don't|can't|won't|never|always|without|forever|with|from|that|this|what|when|just|like|know|feel|want|got|back|night|girl|boy|time|life|world|stay|away|gone|hold|eyes|mind|dream|need|break|down|over|again|still|lost|cold|burn|falling|lonely|beautiful|sweet|good|bad|sorry)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Require whitespace around x / × so artist names like "Alex" or "Rex" are never truncated.
    private val ARTIST_LEAD_SPLIT = Regex("""\s*(?:,|&|\bfeat\.?|\bft\.?)\s*|\s+[x×]\s+""", RegexOption.IGNORE_CASE)
    private val SUBTITLE_META_TOKEN = Regex(
        """^(?:song|single|video|album|playlist|ep|podcast|episode|\d{4}|\d+(?:\.\d+)?[kmb]?\s*(?:views|plays|songs|tracks|listeners|subscribers|ditonton|lagu).*|\d{1,2}:\d{2}(?::\d{2})?)$""",
        RegexOption.IGNORE_CASE,
    )

    private val VARIANT_NOISE = Regex(
        """\b(?:karaoke|instrumental|acapella|a\s*capella|sped\s*up|nightcore|slowed|reverb|8d\s*audio|bass\s*boosted|ringtone|acoustic\s+cover|cover\s+by)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PODCAST_TEXT = Regex(
        """\b(?:podcast|audiobook|talkshow|close\s+the\s+door|podkesmas)\b""",
        RegexOption.IGNORE_CASE,
    )
}
