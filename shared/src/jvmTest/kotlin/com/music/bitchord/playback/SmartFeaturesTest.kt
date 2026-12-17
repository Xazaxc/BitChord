package com.music.bitchord.playback

import com.music.bitchord.data.SmartMemoryCache
import com.music.bitchord.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmartFeaturesTest {

    @Test
    fun loudnessNormalizationClampsToSafeRange() {
        val boost = SmartAudioProfile.computeLoudnessGain(measuredLufs = -28.0, isPodcast = false)
        val cut = SmartAudioProfile.computeLoudnessGain(measuredLufs = -4.0, isPodcast = false)
        // +6 dB max ~= 1.995, -6 dB min ~= 0.501
        assertTrue(boost in 1.99f..2.01f)
        assertTrue(cut in 0.49f..0.51f)
    }

    @Test
    fun networkBitrateAdaptsOnStallsAndRecovers() {
        SmartAudioProfile.resetNetworkTier()
        assertEquals(SmartAudioProfile.BitrateTier.LOSSLESS_MAX, SmartAudioProfile.currentBitrateTier)
        assertEquals(SmartAudioProfile.BitrateTier.HIGH_320, SmartAudioProfile.onBufferStall())
        assertEquals(SmartAudioProfile.BitrateTier.BALANCED_160, SmartAudioProfile.onBufferStall())
        assertEquals(SmartAudioProfile.BitrateTier.SAVER_96, SmartAudioProfile.onBufferStall())
        SmartAudioProfile.resetNetworkTier()
        assertEquals(SmartAudioProfile.BitrateTier.LOSSLESS_MAX, SmartAudioProfile.onSmoothPlayback())
    }

    @Test
    fun batterySaverScalesHeavyDsp() {
        SmartAudioProfile.updateBatteryState(batteryPercent = 12, powerSaveMode = false)
        assertFalse(SmartAudioProfile.shouldUseHeavyDsp())
        SmartAudioProfile.updateBatteryState(batteryPercent = 80, powerSaveMode = false)
        assertTrue(SmartAudioProfile.shouldUseHeavyDsp())
    }

    @Test
    fun podcastResumeClearsAtNinetyFivePercentAndParsesChapters() {
        PodcastStateStore.recordPosition("ep1", "Episode 1", positionMs = 120_000L, durationMs = 600_000L)
        assertEquals(120_000L, PodcastStateStore.getResumePositionMs("ep1"))

        PodcastStateStore.recordPosition("ep1", "Episode 1", positionMs = 580_000L, durationMs = 600_000L)
        assertNull(PodcastStateStore.getResumePositionMs("ep1"))

        val chapters = PodcastStateStore.parseChapters(
            """
            00:00 Intro
            12:30 Topik Utama
            1:05:10 Tanya Jawab
            """.trimIndent(),
        )
        assertEquals(3, chapters.size)
        assertEquals("Topik Utama", chapters[1].title)
        assertEquals(750_000L, chapters[1].startMs)
        assertEquals(3_910_000L, PodcastStateStore.nextChapterStartMs(chapters, 800_000L))
    }

    @Test
    fun smartMemoryCacheAndFuzzySearchWork() {
        SmartMemoryCache.put("test:key", "cached_value", ttlMs = 60_000L, nowMs = 1_000L)
        assertEquals("cached_value", SmartMemoryCache.get<String>("test:key", nowMs = 2_000L))
        assertNull(SmartMemoryCache.get<String>("test:key", nowMs = 70_000L))

        SmartMemoryCache.putLyrics("vid1", "Hello world lyrics")
        assertEquals("Hello world lyrics", SmartMemoryCache.getLyrics("vid1"))

        assertTrue(SmartMemoryCache.fuzzyMatchScore("radtya dika", "raditya dika") > 0.8)
    }

    @Test
    fun dynamicPlaylistsAndTimeMoodWork() {
        val song = Song(
            videoId = "s1",
            title = "Song 1",
            artist = "Artist A",
            thumbnailUrl = null,
            fromAutoplay = false,
        )
        val playlists = SmartRecommender.buildDynamicPlaylists(
            recentPlays = listOf(song, song),
            unfinishedPodcasts = emptyList(),
        )
        assertNotNull(playlists.firstOrNull { it.id == "smart:most_played" })
        assertEquals(SmartRecommender.TimeMood.MORNING_FRESH, SmartRecommender.detectTimeMood(8))
        assertEquals(SmartRecommender.TimeMood.LATE_NIGHT, SmartRecommender.detectTimeMood(23))
    }
}
