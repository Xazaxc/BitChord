package com.music.bitchord.playback

import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmartRecommenderTest {

    private fun song(id: String, title: String, artist: String, isVideo: Boolean = false) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        isVideo = isVideo,
    )

    @Test
    fun `avoids early-skipped artists and boosts liked artists`() {
        val seed = song("s0", "Anchor", "Artist A")
        val candidates = listOf(
            song("c1", "Bad Vibe", "Skipped Artist"),
            song("c2", "Great Track", "Liked Artist"),
            song("c3", "Neutral Track", "Other Artist"),
        )
        val signals = SmartRecommender.TasteSignals(
            affinityArtists = mapOf("liked artist" to 3.0),
            skippedArtists = mapOf("skipped artist" to 2),
        )

        val picked = SmartRecommender.rankAndSelect(
            seedSong = seed,
            existing = listOf(seed),
            candidates = candidates,
            limit = 3,
            signals = signals,
        )

        assertEquals("c2", picked.first().videoId)
        assertEquals("c1", picked.last().videoId)
    }

    @Test
    fun `prefers BPM and energy continuity when analysis is present`() {
        val seed = song("s0", "Midnight", "Artist A")
        val candidates = listOf(
            song("far", "Speed Metal", "Artist B"),
            song("close", "Night Drive", "Artist C"),
        )
        val analyses = mapOf(
            "s0" to TrackAnalysis(
                status = TrackAnalysis.STATUS_READY,
                trackId = "s0",
                bpm = 120.0,
                energyCurve = listOf(EnergySample(0.0, 0.7)),
            ),
            "far" to TrackAnalysis(
                status = TrackAnalysis.STATUS_READY,
                trackId = "far",
                bpm = 175.0,
                energyCurve = listOf(EnergySample(0.0, 0.1)),
            ),
            "close" to TrackAnalysis(
                status = TrackAnalysis.STATUS_READY,
                trackId = "close",
                bpm = 122.0,
                energyCurve = listOf(EnergySample(0.0, 0.72)),
            ),
        )

        val picked = SmartRecommender.rankAndSelect(
            seedSong = seed,
            existing = listOf(seed),
            candidates = candidates,
            limit = 2,
            signals = SmartRecommender.TasteSignals(),
            analysisFor = { analyses[it] },
        )

        assertEquals("close", picked.first().videoId)
    }

    @Test
    fun `filters noisy variants like karaoke and sped up`() {
        val seed = song("s0", "Blinding Lights", "The Weeknd")
        val candidates = listOf(
            song("k1", "Blinding Lights (Karaoke)", "Cover Band"),
            song("k2", "Blinding Lights Sped Up", "Nightcore"),
            song("ok", "After Hours", "The Weeknd"),
        )

        val picked = SmartRecommender.rankAndSelect(
            seedSong = seed,
            existing = listOf(seed),
            candidates = candidates,
            limit = 5,
            signals = SmartRecommender.TasteSignals(),
        )

        assertEquals(listOf("ok"), picked.map { it.videoId })
        assertFalse(picked.any { it.videoId == "k1" || it.videoId == "k2" })
    }

    @Test
    fun `prevents back-to-back same artist when alternatives exist`() {
        val seed = song("s0", "Track 0", "Artist A")
        val candidates = listOf(
            song("a1", "Track 1", "Artist A"),
            song("a2", "Track 2", "Artist A"),
            song("b1", "Track 3", "Artist B"),
            song("c1", "Track 4", "Artist C"),
        )

        val picked = SmartRecommender.rankAndSelect(
            seedSong = seed,
            existing = listOf(seed),
            candidates = candidates,
            limit = 3,
            signals = SmartRecommender.TasteSignals(),
        )

        // First pick shouldn't be Artist A because seed is Artist A.
        assertTrue(picked.first().artist != "Artist A")
    }

    @Test
    fun `rewards harmonically compatible relative minor and fifths keys`() {
        assertTrue(SmartRecommender.harmonicCompatibilityBonus("C", "C") > 0.7)
        assertTrue(SmartRecommender.harmonicCompatibilityBonus("C", "Am") > 0.5)
        assertTrue(SmartRecommender.harmonicCompatibilityBonus("C", "G") > 0.4)
        assertEquals(0.0, SmartRecommender.harmonicCompatibilityBonus("C", "F#"))
    }

    @Test
    fun `orders playlist smoothly by BPM and harmonic flow`() {
        val current = song("cur", "Start", "Artist A")
        val p1 = song("p1", "Fast Jump", "Artist B")
        val p2 = song("p2", "Smooth Groove", "Artist C")
        val analyses = mapOf(
            "cur" to TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "cur", bpm = 120.0, key = "C"),
            "p1" to TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "p1", bpm = 175.0, key = "F#"),
            "p2" to TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "p2", bpm = 122.0, key = "Am"),
        )
        val ordered = SmartRecommender.orderPlaylistByBpmAndFlow(current, listOf(p1, p2)) { analyses[it] }
        assertEquals(listOf("p2", "p1"), ordered.map { it.videoId })
    }

    @Test
    fun `keeps Javanese seed song coherent instead of jumping to English pop`() {
        val seed = song("j0", "Kalih Welasku", "Denny Caknan")
        val candidates = listOf(
            song("en1", "Midnight Love Tonight", "English Pop Star"),
            song("en2", "Never Stay Away", "Global Artist"),
            song("jv1", "Nemu (Official Music Video)", "Gilga Sahid", isVideo = true),
            song("jv2", "Rungkad", "Happy Asmara", isVideo = true),
            song("jv3", "Cundamani", "Denny Caknan", isVideo = true),
        )
        // Even with strong English affinity in the user's account, Javanese seed should stay Javanese!
        val signals = SmartRecommender.TasteSignals(
            affinityArtists = mapOf("english pop star" to 2.5, "global artist" to 2.0),
            likedVideoIds = setOf("en1"),
        )
        val picked = SmartRecommender.rankAndSelect(
            seedSong = seed,
            existing = listOf(seed),
            candidates = candidates,
            limit = 3,
            signals = signals,
        )
        assertTrue(picked.all { it.videoId.startsWith("jv") }, "Expected Javanese tracks, got ${picked.map { it.videoId }}")
    }
}
