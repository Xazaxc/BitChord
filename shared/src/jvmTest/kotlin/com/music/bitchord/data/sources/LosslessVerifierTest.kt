package com.music.bitchord.data.sources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LosslessVerifierTest {

    @Test
    fun `accepts genuine 16-bit FLAC with realistic file size`() {
        val format = StreamFormat(codec = "flac", sampleRateHz = 44_100, bitDepth = 16)
        // 3 minutes (180s) at ~850 kbps = ~19.125 MB
        val bytes = 19_125_000L
        val result = LosslessVerifier.verify(format, contentBytes = bytes, durationSec = 180)
        assertTrue(result.isTrueLossless)
        assertEquals(LosslessVerifier.Verdict.TRUE_LOSSLESS, result.verdict)
    }

    @Test
    fun `accepts hi-res 24-bit 96kHz FLAC`() {
        val format = StreamFormat(codec = "flac", sampleRateHz = 96_000, bitDepth = 24)
        val result = LosslessVerifier.verify(format)
        assertTrue(result.isTrueLossless)
        assertEquals(LosslessVerifier.Verdict.HI_RES_LOSSLESS, result.verdict)
    }

    @Test
    fun `rejects suspect transcode claiming FLAC with 128kbps size`() {
        val format = StreamFormat(codec = "flac", sampleRateHz = 44_100, bitDepth = 16)
        // 180s at 128 kbps = 2,880,000 bytes
        val result = LosslessVerifier.verify(format, contentBytes = 2_880_000L, durationSec = 180)
        assertFalse(result.isTrueLossless)
        assertEquals(LosslessVerifier.Verdict.SUSPECT_TRANSCODE, result.verdict)
    }

    @Test
    fun `rejects lossy codecs even at high sample rate`() {
        val format = StreamFormat(codec = "opus", kbps = 171, sampleRateHz = 48_000)
        val result = LosslessVerifier.verify(format)
        assertFalse(result.isTrueLossless)
        assertEquals(LosslessVerifier.Verdict.LOSSY, result.verdict)
    }

    @Test
    fun `flags lossy or resampled output path as not true lossless`() {
        val format = StreamFormat(codec = "flac", sampleRateHz = 44_100, bitDepth = 16)
        val result = LosslessVerifier.verify(format, outputIsLossless = false, outputIsBitExact = false)
        assertFalse(result.isTrueLossless)
        assertEquals(LosslessVerifier.Verdict.UNVERIFIED_OR_REENCODED, result.verdict)
    }
}
